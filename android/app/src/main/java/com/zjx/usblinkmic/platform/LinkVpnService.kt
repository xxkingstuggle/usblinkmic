package com.zjx.usblinkmic.platform

import android.content.Intent
import android.net.*
import android.os.*
import com.genymobile.gnirehtet.Forwarder
import com.genymobile.gnirehtet.RelayTunnelListener
import com.zjx.usblinkmic.contracts.*
import kotlin.concurrent.thread

class LinkVpnService : VpnService() {
 private var tun:ParcelFileDescriptor?=null
 private var forwarder:Forwarder?=null
 private var request:Request?=null
 @Volatile private var stateThread:Thread?=null
 @Volatile private var closed=false
 @Volatile private var tunnelConnected=false
 override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
  if(intent?.action=="STOP"){request?.cancelled=true;stopSelf();return START_NOT_STICKY}
  val r=Runtime.vpnRequest
  if(r==null || r.cancelled || !r.accepted || intent?.getStringExtra("session")!=r.session || prepare(this)!=null){stopSelf();return START_NOT_STICKY}
  if(tun!=null) return START_NOT_STICKY
  request=r;closed=false
  startForeground(LiveStatus.VPN.id,Notifications.create(
   this,
   "USB LinkMic · 反向供网",
   Intent(this,LinkVpnService::class.java).setAction("STOP"),
   subtitle = "正在连接 Mac 的 USB 供网隧道",
   stopLabel = "停止供网",
  ))
  try {
   val builder=Builder().setSession("USB LinkMic v4").addAddress("10.0.0.2",32).setMtu(16384).setBlocking(true)
   r.settings.dns.split(",").forEach{builder.addDnsServer(it.trim())}
   r.settings.routes.split(",").forEach { val parts=it.trim().split("/");builder.addRoute(parts[0],parts[1].toInt()) }
   tun=builder.establish() ?: error("VPN_ESTABLISH_DENIED")
   Runtime.update{it.copy(macInternet=ModuleStatus(TaskPhase.CONNECTING,"VPN接口已建立，等待USB转发通道"))}
   val handler=Handler(Looper.getMainLooper()){message ->
    if(!closed && Runtime.vpnRequest===r){
     tunnelConnected=message.what==0
     if(!tunnelConnected){Runtime.fail(r,"RELAY_DISCONNECTED: USB转发断开");stopSelf()}
    };true
   }
   forwarder=Forwarder(this,tun!!.fileDescriptor,RelayTunnelListener(handler));forwarder!!.forward()
   stateThread=thread(name="linkmic-vpn-state", isDaemon = true) {connectionLoop(r)}
  }catch(e:Exception){Runtime.fail(r,e.message ?: "VPN_FAILED");stopSelf()}
  return START_NOT_STICKY
 }
 private fun connectionLoop(r:Request) {
  val cm=getSystemService(ConnectivityManager::class.java)
  var startup=0
  var connectedLogged=false
  var runningReported=false
  val startMs=SystemClock.elapsedRealtime()
  var lastHealthMs=startMs
  while(!closed && !r.cancelled && Runtime.vpnRequest===r){
   try {
    val network=cm.allNetworks.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN)==true }
    if(network==null || !tunnelConnected){check(startup++<15){"VPN_NETWORK_TIMEOUT"};Thread.sleep(1000);continue}
    val nowMs=SystemClock.elapsedRealtime()
    if(!connectedLogged){
     connectedLogged=true
     Runtime.log("vpn","tunnelEstablished","VPN接口与USB转发隧道已建立；实际外网可用性取决于Mac出口",session=r.session,elapsedMs=(nowMs-startMs).coerceAtLeast(0L))
    } else if(nowMs-lastHealthMs>=45_000L){
     lastHealthMs=nowMs
     Runtime.log("vpn","healthSummary","tunnelConnected=true vpnActive=true",session=r.session,elapsedMs=(nowMs-startMs).coerceAtLeast(0L))
    }
    if(!runningReported && !closed && !r.cancelled){
     runningReported=true
     Runtime.update{
      if(closed || r.cancelled || Runtime.vpnRequest!==r || !tunnelConnected) return@update it
      Notifications.show(this,LiveStatus.VPN,Intent(this,LinkVpnService::class.java).setAction("STOP"))
      it.copy(macInternet=ModuleStatus(TaskPhase.RUNNING,"隧道已建立","VPN接口与USB转发隧道已就绪；外网连通取决于Mac当前出口"))
     }
    }
    Thread.sleep(5000)
   }catch(_:InterruptedException){
    return
   }catch(e:Exception){if(!closed && !r.cancelled){Runtime.fail(r,"VPN_CONNECTION: ${e.message}",source="vpn");stopSelf()};return}
  }
 }
 override fun onRevoke(){request?.let{Runtime.fail(it,"VPN_REVOKED: 系统收回VPN授权",source="system")};stopSelf();super.onRevoke()}
 override fun onDestroy(){
  closed=true
  stopForeground(STOP_FOREGROUND_REMOVE)
  stateThread?.interrupt();stateThread=null;request?.let{Runtime.log("vpn","sessionEnd","VPN服务结束 cancelled=${it.cancelled} error=${it.error.ifBlank{"none"}}",session=it.session)};try{forwarder?.stop()}catch(e:Exception){Runtime.log("vpn","cleanup",e.message ?: "转发关闭异常")};forwarder=null;try{tun?.close()}catch(e:Exception){Runtime.log("vpn","cleanup",e.message ?: "VPN关闭异常")};tun=null;request?.cancelled=true;if(Runtime.vpnRequest===request)Runtime.vpnRequest=null;Runtime.update{if(it.macInternet.phase==TaskPhase.FAILED)it else it.copy(macInternet=ModuleStatus())};super.onDestroy()}
}
