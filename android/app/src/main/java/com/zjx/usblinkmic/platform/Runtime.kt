package com.zjx.usblinkmic.platform

import android.content.Context
import android.content.Intent
import android.media.AudioRecord
import android.media.AudioFormat
import android.media.MediaRecorder
import android.net.LocalServerSocket
import android.os.Build
import androidx.compose.runtime.mutableStateOf
import com.zjx.usblinkmic.contracts.*
import com.zjx.usblinkmic.support.*
import org.json.JSONObject
import android.util.Log
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.InetAddress
import java.util.UUID
import android.os.SystemClock
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

data class Request(val session: String, val token: String, val mode: String, val settings: Settings, @Volatile var cancelled: Boolean = false, @Volatile var accepted: Boolean = false, @Volatile var error: String = "")
object Runtime {
 private val TOKEN_REGEX = Regex("[a-fA-F0-9]{32}")
 val state = mutableStateOf(AppSnapshot())
 val audioMeter = mutableStateOf(AudioMeterState())
 val requests = ConcurrentHashMap<String, Request>()
 val cancelledSessions = ConcurrentHashMap<String, String>()
 @Volatile var audioRequest: Request? = null
 @Volatile var vpnRequest: Request? = null
 private var phoneSharing: PhoneSharingNotice? = null
 private data class ControlLaunch(val intent: Intent, val created: Long)
 private val controlLaunches = LinkedHashMap<String, ControlLaunch>()
 @Synchronized fun stageAdbCommand(intent: Intent): String {
  val now=SystemClock.elapsedRealtime()
  controlLaunches.entries.removeAll { now-it.value.created>15000 }
  while(controlLaunches.size>=16) controlLaunches.remove(controlLaunches.keys.first())
  val ticket=UUID.randomUUID().toString()
  controlLaunches[ticket]=ControlLaunch(Intent(intent),now)
  return ticket
 }
 @Synchronized fun consumeAdbCommand(ticket: String): Intent? {
  val launch=controlLaunches.remove(ticket) ?: return null
  return launch.intent.takeIf { SystemClock.elapsedRealtime()-launch.created<=15000 }
 }
 private var server: ServerSocket? = null
 private var localServer: LocalServerSocket? = null
 private val controlCommandLock = Any()
 private val main: android.os.Handler? by lazy {
  try {
   android.os.Handler(android.os.Looper.getMainLooper())
  } catch (_: Throwable) {
   null
  }
 }
 private var diagnosticFile: File? = null
 val bootId: String = UUID.randomUUID().toString().replace("-", "").take(8).lowercase()
 private val bootElapsedMs: Long = try { SystemClock.elapsedRealtime() } catch (_: Throwable) { 0L }
 private val rateLimitLastMs = ConcurrentHashMap<String, Long>()
 private val rateLimitSuppressed = ConcurrentHashMap<String, Int>()
 @Volatile private var audioUiVisible = false
 @Volatile private var audioMeterTabVisible = true
 @Volatile var wifiAutoConnector: WifiAutoConnector? = null
 private val logIoLock = Any()
 private val logIoExecutor = ThreadPoolExecutor(
  1,
  1,
  0L,
  TimeUnit.MILLISECONDS,
  ArrayBlockingQueue(128),
  { runnable -> Thread(runnable, "linkmic-diagnostics-io").apply { isDaemon = true } },
  ThreadPoolExecutor.DiscardOldestPolicy()
 )

 fun getWifiAutoConnector(context: Context): WifiAutoConnector {
  val existing = wifiAutoConnector
  if (existing != null) return existing
  synchronized(this) {
   val doubleCheck = wifiAutoConnector
   if (doubleCheck != null) return doubleCheck
   val app = context.applicationContext
   val store = com.zjx.usblinkmic.support.WifiTrustStore(app)
   val created = WifiAutoConnector(app, store)
   wifiAutoConnector = created
   return created
  }
 }
 private data class PendingAudioMeter(val request: Request, val update: (AppSnapshot) -> AppSnapshot)
 private data class PendingAudioMeterState(val request: Request, val meter: AudioMeterState)
 private val audioMeterLock = Any()
 private var pendingAudioMeter: PendingAudioMeter? = null
 private var pendingAudioMeterState: PendingAudioMeterState? = null
 private var audioMeterDrainScheduled = false
 private val audioMeterDrain = Runnable { drainAudioMeter() }

 fun sessionAlias(session: String?): String {
  val raw = session?.trim().orEmpty()
  if (raw.isEmpty()) return "none"
  if (raw == "wifi") return "wifi"
  return raw.replace("-", "").take(8).lowercase()
 }

 private fun uptimeMs(): Long = try {
  (SystemClock.elapsedRealtime() - bootElapsedMs).coerceAtLeast(0L)
 } catch (_: Throwable) {
  0L
 }

 @Synchronized fun attach(context: Context) {
  if(diagnosticFile!=null)return
  phoneSharing = (context.applicationContext as? android.app.Application)?.let(::PhoneSharingNotice)
  val file=File(context.applicationContext.filesDir,"diagnostics.jsonl")
  diagnosticFile=file
  try {
   if(file.isFile && file.length()<=262144) {
    val history=file.readLines().takeLast(500).mapNotNull {line -> try {
     val row=JSONObject(line)
     LogEntry(row.getLong("timestamp"),row.getString("module"),row.getString("stage"),LogRedactor.redact(row.getString("message")))
    }catch(_:Exception){null} }
    update {it.copy(logs=(history+it.logs).takeLast(500))}
   }
  }catch(e:Exception){Log.e("USBLinkMic","diagnostics load failed: ${e.javaClass.simpleName}")}
 }

 internal fun isCriticalLogRow(line: String): Boolean {
  return try {
   val row = JSONObject(line)
   val stage = row.optString("stage").lowercase()
   stage.contains("start") ||
    stage.contains("stop") ||
    stage.contains("fail") ||
    stage.contains("error") ||
    stage.contains("deny") ||
    stage.contains("denied") ||
    stage.contains("reject") ||
    stage.contains("cancel") ||
    stage.contains("handshake") ||
    stage.contains("settings") ||
    stage.contains("destroy") ||
    stage.contains("revoke")
  } catch (_: Exception) {
   false
  }
 }

 internal fun compactDiagnosticsLogLines(
  lines: List<String>,
  maxBytes: Int = 262144,
  targetBytes: Int = 196608
 ): List<String> {
  val clean = lines.map { it.trim() }.filter { it.isNotEmpty() }
  if (clean.isEmpty()) return emptyList()
  val budget = minOf(maxBytes, maxOf(targetBytes, 1024))
  val criticalBudget = maxOf(budget * 35 / 100, 256)
  val selectedIndices = mutableSetOf<Int>()
  var usedBytes = 0
  for (i in clean.indices.reversed()) {
   if (!isCriticalLogRow(clean[i])) continue
   val lineBytes = clean[i].toByteArray(Charsets.UTF_8).size + 1
   if (usedBytes + lineBytes > criticalBudget) break
   selectedIndices.add(i)
   usedBytes += lineBytes
  }
  for (i in clean.indices.reversed()) {
   if (selectedIndices.contains(i)) continue
   val lineBytes = clean[i].toByteArray(Charsets.UTF_8).size + 1
   if (usedBytes + lineBytes > budget) {
    if (selectedIndices.isEmpty() && i == clean.lastIndex && lineBytes <= maxBytes) {
     selectedIndices.add(i)
    }
    break
   }
   selectedIndices.add(i)
   usedBytes += lineBytes
  }
  return clean.indices.filter { selectedIndices.contains(it) }.map { clean[it] }
 }

 private fun persistAsync(entry: LogEntry) {
  if (diagnosticFile == null) return
  try {
   logIoExecutor.execute { persist(entry) }
  } catch (_: Throwable) {
  }
 }

 private fun persist(entry: LogEntry) {
  val file = diagnosticFile ?: return
  synchronized(logIoLock) {
   try {
    val row = JSONObject().put("timestamp", entry.timestamp).put("module", entry.module).put("stage", entry.stage).put("message", entry.message)
    val line = row.toString() + "\n"
    val lineBytes = line.toByteArray(Charsets.UTF_8).size
    if (file.exists() && file.length() + lineBytes > 262144) {
     val compacted = compactDiagnosticsLogLines(file.readLines() + row.toString(), maxBytes = 262144, targetBytes = 196608)
     val payload = if (compacted.isEmpty()) "" else compacted.joinToString("\n", postfix = "\n")
     file.writeText(payload, Charsets.UTF_8)
    } else {
     file.appendText(line, Charsets.UTF_8)
    }
   } catch (e: Exception) {
    Log.e("USBLinkMic", "diagnostics write failed: ${e.javaClass.simpleName}")
   }
  }
 }

 fun exportRedactedLogs(): String {
  val entries = state.value.logs
  val header = "# USBLinkMic Android Diagnostics v=${Capabilities.VERSION} rev=${Capabilities.RUNTIME_REVISION} protocol=${Capabilities.PROTOCOL_VERSION} boot=$bootId entries=${entries.size}"
  if (entries.isEmpty()) return header
  val body = entries.joinToString("\n") { entry ->
   "${entry.timestamp} [${LogRedactor.redact(entry.module)}/${LogRedactor.redact(entry.stage)}] ${LogRedactor.redact(entry.message)}"
  }
  return "$header\n$body"
 }

 fun clearLogs() {
  update { it.copy(logs = emptyList()) }
  val file = diagnosticFile ?: return
  try {
   logIoExecutor.execute {
    synchronized(logIoLock) {
     try { file.writeText("") } catch (e: Exception) { Log.e("USBLinkMic", "diagnostics clear failed: ${e.javaClass.simpleName}") }
    }
   }
  } catch (_: Throwable) {
   synchronized(logIoLock) {
    try { file.writeText("") } catch (e: Exception) { Log.e("USBLinkMic", "diagnostics clear failed: ${e.javaClass.simpleName}") }
   }
  }
 }
 fun update(block: (AppSnapshot) -> AppSnapshot) {
  val handler = main
  if (handler != null) {
   handler.post {
    val current = state.value
    val next = block(current)
    if (next != current) {
     state.value = next
     if (current.phoneInternet.phase != next.phoneInternet.phase) phoneSharing?.setRunning(next.phoneInternet.phase == TaskPhase.RUNNING)
    }
   }
  } else {
   val current = state.value
   val next = block(current)
   if (next != current) state.value = next
  }
 }
 fun setAudioUiVisible(visible: Boolean) {
  audioUiVisible = visible
  if (!visible) synchronized(audioMeterLock) { pendingAudioMeter = null; pendingAudioMeterState = null }
 }
 fun setAudioMeterTabVisible(visible: Boolean) {
  audioMeterTabVisible = visible
  if (!visible) synchronized(audioMeterLock) { pendingAudioMeter = null; pendingAudioMeterState = null }
 }
 fun isAudioUiVisible(): Boolean = audioUiVisible && audioMeterTabVisible
 fun resetAudioMeter() {
  synchronized(audioMeterLock) {
   pendingAudioMeter = null
   pendingAudioMeterState = null
  }
  val handler = main
  val empty = AudioMeterState()
  if (handler != null) {
   handler.post { if (audioMeter.value != empty) audioMeter.value = empty }
  } else {
   if (audioMeter.value != empty) audioMeter.value = empty
  }
 }
 fun updateAudio(request: Request, block: (AppSnapshot) -> AppSnapshot) {
  val handler = main
  if (handler != null) {
   handler.post {
    if(audioRequest === request && !request.cancelled) {
     val current = state.value
     val next = block(current)
     if (next != current) state.value = next
    }
   }
  } else {
   if(audioRequest === request && !request.cancelled) {
    val current = state.value
    val next = block(current)
    if (next != current) state.value = next
   }
  }
 }
 fun updateAudioMeterState(request: Request, meter: AudioMeterState) {
  val shouldPost = synchronized(audioMeterLock) {
   if (!isAudioUiVisible() || audioRequest !== request || request.cancelled) return
   pendingAudioMeterState = PendingAudioMeterState(request, meter)
   if (audioMeterDrainScheduled) false else {
    audioMeterDrainScheduled = true
    true
   }
  }
  val handler = main
  if (shouldPost) {
   if (handler == null) {
    drainAudioMeter()
   } else if (!handler.post(audioMeterDrain)) {
    synchronized(audioMeterLock) {
     pendingAudioMeterState = null
     audioMeterDrainScheduled = false
    }
   }
  }
 }
 fun updateAudioMeter(request: Request, block: (AppSnapshot) -> AppSnapshot) {
  val shouldPost = synchronized(audioMeterLock) {
   if (!isAudioUiVisible() || audioRequest !== request || request.cancelled) return
   pendingAudioMeter = PendingAudioMeter(request, block)
   if (audioMeterDrainScheduled) false else {
    audioMeterDrainScheduled = true
    true
   }
  }
  val handler = main
  if (shouldPost) {
   if (handler == null) {
    drainAudioMeter()
   } else if (!handler.post(audioMeterDrain)) {
    synchronized(audioMeterLock) {
     pendingAudioMeter = null
     audioMeterDrainScheduled = false
    }
   }
  }
 }
 private fun drainAudioMeter() {
  var pendingSnapshot: PendingAudioMeter? = null
  var pendingMeter: PendingAudioMeterState? = null
  synchronized(audioMeterLock) {
   pendingSnapshot = pendingAudioMeter.also { pendingAudioMeter = null }
   pendingMeter = pendingAudioMeterState.also { pendingAudioMeterState = null }
  }
  val meterUpdate = pendingMeter
  if (meterUpdate != null && isAudioUiVisible() && audioRequest === meterUpdate.request && !meterUpdate.request.cancelled) {
   if (audioMeter.value != meterUpdate.meter) {
    audioMeter.value = meterUpdate.meter
   }
  }
  val snapshotUpdate = pendingSnapshot
  if (snapshotUpdate != null && isAudioUiVisible() && audioRequest === snapshotUpdate.request && !snapshotUpdate.request.cancelled) {
   val current = state.value
   val next = snapshotUpdate.update(current)
   if (next != current) state.value = next
  }
  val shouldPostAgain = synchronized(audioMeterLock) {
   if (pendingAudioMeter == null && pendingAudioMeterState == null) {
    audioMeterDrainScheduled = false
    false
   } else true
  }
  val handler = main
  if (shouldPostAgain) {
   if (handler == null) {
    drainAudioMeter()
   } else if (!handler.post(audioMeterDrain)) {
    synchronized(audioMeterLock) {
     pendingAudioMeter = null
     pendingAudioMeterState = null
     audioMeterDrainScheduled = false
    }
   }
  }
 }
 fun log(
  module: String,
  stage: String,
  message: String,
  session: String? = null,
  source: String? = null,
  errorCode: String? = null,
  elapsedMs: Long? = null
 ) {
  var safe=message
  for (req in requests.values) {
   val token = req.token
   if (token.isNotEmpty() && safe.contains(token)) safe = safe.replace(token, "[REDACTED]")
  }
  for (token in cancelledSessions.values) {
   if (token.isNotEmpty() && safe.contains(token)) safe = safe.replace(token, "[REDACTED]")
  }
  val activeSession = session ?: when (module) {
   "audio", "wifi", "microphone" -> audioRequest?.session
   "vpn", "macInternet" -> vpnRequest?.session
   else -> null
  }
  val meta = buildList {
   add("v=${Capabilities.VERSION}")
   add("rev=${Capabilities.RUNTIME_REVISION}")
   add("boot=$bootId")
   add("upMs=${uptimeMs()}")
   if (!activeSession.isNullOrBlank()) add("session=${sessionAlias(activeSession)}")
   if (!source.isNullOrBlank()) add("source=$source")
   if (!errorCode.isNullOrBlank()) add("code=$errorCode")
   if (elapsedMs != null) add("elapsedMs=$elapsedMs")
  }.joinToString(" ")
  safe=LogRedactor.redact("$meta | $safe").take(2048)
  val entry=LogEntry(module=module,stage=stage,message=safe)
  persistAsync(entry)
  try { Log.i("USBLinkMic","$module/$stage: $safe") } catch (_: Throwable) {}
  update {it.copy(logs=(it.logs+entry).takeLast(500))}
 }

 fun logRateLimited(
  key: String,
  cooldownMs: Long = 10_000L,
  module: String,
  stage: String,
  message: String,
  session: String? = null,
  source: String? = null,
  errorCode: String? = null
 ) {
  val now = uptimeMs()
  val last = rateLimitLastMs[key]
  if (last != null && now - last < cooldownMs) {
   rateLimitSuppressed[key] = (rateLimitSuppressed[key] ?: 0) + 1
   return
  }
  val suppressed = rateLimitSuppressed.remove(key) ?: 0
  rateLimitLastMs[key] = now
  val decorated = if (suppressed > 0) "$message (suppressed=$suppressed)" else message
  log(module = module, stage = stage, message = decorated, session = session, source = source, errorCode = errorCode)
 }
 fun parametersSupported(p: AudioParameters): Boolean {
  val encoding = if (p.format == PCMFormat.I16) AudioFormat.ENCODING_PCM_16BIT else AudioFormat.ENCODING_PCM_FLOAT
  val channels = if (p.channels == 1) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO
  return p.sampleRate in Capabilities.SAMPLE_RATES && p.channels in Capabilities.CHANNELS && AudioRecord.getMinBufferSize(p.sampleRate, channels, encoding) > 0
 }
 internal fun isAllowedLocalControlUid(uid: Int, appUid: Int) = uid == 0 || uid == 2000 || uid == appUid
 @Synchronized fun beginControl(context: Context, port: Int) {
  val appContext=context.applicationContext
  if (server?.localPort==port && localServer!=null) return
  check(server==null || requests.values.none{it.accepted && !it.cancelled}) { "CONTROL_PORT_BUSY" }
  val tcp = ServerSocket(port, 8, InetAddress.getByName("127.0.0.1"))
  val local = try {
   LocalServerSocket(Capabilities.controlSocketName(port))
  } catch (error: IOException) {
   tcp.close()
   throw error
  }
  val previousTcp=server
  val previousLocal=localServer
  server=tcp
  localServer=local
  previousTcp?.close()
  previousLocal?.close()
  thread(name = "linkmic-control", isDaemon = true) {
   while (true) {
    val client = try { tcp.accept() } catch (error: IOException) {
     if (!tcp.isClosed) logControlFailure(error)
     break
    }
    try {
     client.use { socket ->
      socket.soTimeout = 3000
      handleControl(appContext, socket.getInputStream(), socket.getOutputStream())
     }
    } catch (error: Exception) { logControlFailure(error) }
   }
  }
  thread(name = "linkmic-local-control", isDaemon = true) {
   while (true) {
    val client = try { local.accept() } catch (error: IOException) {
     if (synchronized(this) { localServer === local }) logControlFailure(error)
     break
    }
    try {
     client.use { socket ->
      socket.soTimeout = 3000
      if (isAllowedLocalControlUid(socket.peerCredentials.uid, android.os.Process.myUid())) {
       handleControl(appContext, socket.inputStream, socket.outputStream)
      }
     }
    } catch (error: Exception) { logControlFailure(error) }
   }
  }
 }
 private fun logControlFailure(error: Exception) {
  logRateLimited(key = "control.requestFailed", module = "control", stage = "requestFailed", message = error.message ?: error.javaClass.simpleName)
 }
 private fun handleControl(appContext: Context, input: InputStream, output: OutputStream) {
  val buffered = BufferedInputStream(input, 512)
  val bytes = ByteArrayOutputStream(256)
  while (bytes.size() <= 8192) {
   val byte = buffered.read()
   if (byte < 0 || byte == 10) break
   bytes.write(byte)
  }
  require(bytes.size() <= 8192) { "CONTROL_TOO_LARGE" }
  val command = JSONObject(bytes.toString(Charsets.UTF_8.name()))
  val reply = synchronized(controlCommandLock) { controlResponse(appContext, command) }
  reply.put("controlRevision",Capabilities.CONTROL_REVISION)
  output.write((reply.toString() + "\n").toByteArray(Charsets.UTF_8))
 }
 private fun controlResponse(appContext: Context, command: JSONObject): JSONObject {
  if (command.optInt("controlRevision",-1)!=Capabilities.CONTROL_REVISION) return JSONObject().put("error","CONTROL_REVISION_MISMATCH")
  val session=command.optString("session")
  val token=command.optString("token").toByteArray()
  val request=requests[session]
  if (request==null) {
   val tombstone=cancelledSessions[session]
   if (tombstone!=null && java.security.MessageDigest.isEqual(token,tombstone.toByteArray())) {
    return JSONObject().put("protocol",4).put("session",session).put("cancelled",true).put("accepted",false).put("cancelAccepted",true).put("producerStopped",true).put("error","")
   }
  }
  if (request==null || !java.security.MessageDigest.isEqual(token, request.token.toByteArray())) return JSONObject().put("error", "AUTH_REQUIRED")
  val microphonePermission = if(request.mode=="audio" || request.mode=="wifi") {
   if(appContext.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)==android.content.pm.PackageManager.PERMISSION_GRANTED) PermissionState.ALLOWED
   else when(state.value.microphonePermission) {
    PermissionState.WAITING -> PermissionState.WAITING
    PermissionState.DENIED -> PermissionState.DENIED
    PermissionState.SETTINGS_REQUIRED -> PermissionState.SETTINGS_REQUIRED
    else -> PermissionState.DENIED
   }
  } else state.value.microphonePermission
  if(command.optString("command")=="ncmState" && request.mode=="ncm" && request.accepted && !request.cancelled) update { it.copy(phoneInternet=if(command.optString("network")=="connected") ModuleStatus(TaskPhase.RUNNING,"USB共享已连接") else ModuleStatus(TaskPhase.CONNECTING,"正在等待USB连接")) }
  if (command.optString("command") == "stop") { request.cancelled = true; stop(appContext, request, source = "macControl") }
  val snapshot = state.value
  val response = JSONObject().put("protocol", 4).put("session", request.session).put("cancelled", request.cancelled).put("cancelAccepted",request.cancelled).put("producerStopped",when(request.mode){"audio","wifi" -> !MicrophoneService.hasCapture(request);"vpn" -> vpnRequest !== request;else -> true}).put("error", request.error)
   .put("accepted",request.accepted).put("recording", MicrophoneService.isRecording(request))
   .put("microphonePermission", permission(microphonePermission)).put("notificationPermission", permission(snapshot.notificationPermission)).put("vpnPermission", permission(snapshot.vpnPermission))
   .put("network", when(snapshot.macInternet.phase) { TaskPhase.RUNNING -> "connected"; TaskPhase.FAILED -> "failed"; else -> "preparing" })
  if(request.mode=="audio" || request.mode=="wifi") MicrophoneService.addStatusFields(response,request)
  return response
 }
 private fun permission(p: PermissionState) = when(p) { PermissionState.NOT_REQUESTED -> "notRequested"; PermissionState.WAITING -> "waiting"; PermissionState.ALLOWED -> "allowed"; PermissionState.DENIED -> "denied"; PermissionState.SETTINGS_REQUIRED -> "settingsRequired" }
 fun stop(context: Context, request: Request, source: String = "system") {
  request.cancelled = true
  log(request.mode, "stop", "停止会话 mode=${request.mode}", session = request.session, source = source)
  update { when(request.mode){"ncm" -> it.copy(phoneInternet=ModuleStatus());"vpn" -> it.copy(macInternet=ModuleStatus());else -> if(audioRequest === request || audioRequest == null) it.copy(microphone=ModuleStatus(),level=0.0,waveform=emptyList(),controlledByMac=false) else it} }
  if (request.mode == "audio" || request.mode == "wifi") resetAudioMeter()
  when(request.mode) {
   "audio", "wifi" -> if(audioRequest === request) {
    context.stopService(Intent(context, MicrophoneService::class.java))
    MicrophoneService.stopCapture(request)
    audioRequest = null
    wifiAutoConnector?.onMicrophoneServiceStopped(request.session, request.error)
   }
   "vpn" -> if(vpnRequest === request) context.stopService(Intent(context, LinkVpnService::class.java))
   "ncm" -> update { it.copy(phoneInternet=ModuleStatus()) }
  }
 }
 fun onMicrophoneServiceStopped(session: String, error: String = "") {
  val current = audioRequest
  if (current != null && current.session == session) {
   current.cancelled = true
   if (error.isNotBlank() && current.error.isBlank()) {
    current.error = error
   }
   audioRequest = null
   resetAudioMeter()
   update {
    if (it.microphone.phase != TaskPhase.FAILED) {
     it.copy(microphone = ModuleStatus(), level = 0.0, waveform = emptyList(), controlledByMac = false)
    } else it
   }
  }
  wifiAutoConnector?.onMicrophoneServiceStopped(session, error)
 }
 fun handleAdbCancel(context: Context, intent: Intent): Boolean {
  val session = intent.getStringExtra("session") ?: return false
  val token = intent.getStringExtra("token") ?: return false
  if (!TOKEN_REGEX.matches(token) || session.isBlank() || session.length > 64) {
   log("control", "invalidCommand", "会话标识或凭据格式无效", session = session, source = "adb", errorCode = "INVALID_COMMAND")
   return false
  }
  val previous = requests[session]
  if (previous != null && !java.security.MessageDigest.isEqual(previous.token.toByteArray(), token.toByteArray())) {
   log("control", "cancelRejected", "取消凭据与原会话不符", session = session, source = "adb", errorCode = "CANCEL_TOKEN_MISMATCH")
   return false
  }
  if (previous != null) stop(context, previous, source = "adbCancel")
  else cancelledSessions[session] = token
  try {
   beginControl(context, intent.getIntExtra("controlPort", 48125))
  } catch (e: Exception) {
   log("control", "cancelReceiptFailed", e.message ?: "控制通道不可用", session = session, source = "adb", errorCode = "CANCEL_RECEIPT_FAILED")
  }
  log("control", "cancelReceived", "已处理本次取消请求", session = session, source = "adb")
  return true
 }
 fun fail(request: Request, error: String, source: String = "runtime") {
  request.error = error
  val code = error.substringBefore(':').trim().takeIf { it.all { ch -> ch.isUpperCase() || ch == '_' || ch.isDigit() } } ?: "SESSION_FAILED"
  log(request.mode, "failed", error, session = request.session, source = source, errorCode = code)
  update { if (request.mode == "ncm") it.copy(phoneInternet=ModuleStatus(TaskPhase.FAILED,"共享失败",error,"NCM_FAILED")) else if (request.mode == "vpn") it.copy(macInternet = ModuleStatus(TaskPhase.FAILED,"供网失败",error,"NETWORK_FAILED")) else if(audioRequest === request || audioRequest == null || requests[request.session] === request) it.copy(microphone = ModuleStatus(TaskPhase.FAILED,"音频失败",error,"AUDIO_FAILED"), level=0.0,waveform=emptyList(),controlledByMac=false) else it }
 }
 fun source(p: AudioParameters) = when(p.source) { RecordingSource.MICROPHONE -> MediaRecorder.AudioSource.MIC; RecordingSource.UNPROCESSED -> MediaRecorder.AudioSource.UNPROCESSED; RecordingSource.VOICE_RECOGNITION -> MediaRecorder.AudioSource.VOICE_RECOGNITION }
}
