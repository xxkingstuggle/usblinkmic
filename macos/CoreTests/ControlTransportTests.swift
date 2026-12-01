import XCTest
import Foundation
import Contracts
@testable import Core

final class ControlTransportTests:XCTestCase {
 private func waitForFile(_ file:URL) async throws -> String {
  let deadline=ContinuousClock.now + .seconds(5)
  repeat {
   if let content=try? String(contentsOf:file,encoding:.utf8),!content.isEmpty {return content}
   try await Task.sleep(for:.milliseconds(20))
  } while ContinuousClock.now<deadline
  throw LinkError.failure("TEST_FILE_TIMEOUT","Missing \(file.lastPathComponent)")
 }

 private func fixture() throws -> URL {
  let root=FileManager.default.temporaryDirectory.appendingPathComponent("usblinkmic-control-\(UUID())")
  for directory in ["platform-tools","state"] {
   try FileManager.default.createDirectory(at:root.appendingPathComponent(directory),withIntermediateDirectories:true)
  }
  return root
 }

 private func installScript(_ content:String,at url:URL) throws {
  try content.write(to:url,atomically:true,encoding:.utf8)
  try FileManager.default.setAttributes([.posixPermissions:0o755],ofItemAtPath:url.path)
 }

 private func serve(_ root:URL,_ behavior:String) async throws -> (Process,Int) {
  let process=Process()
  process.executableURL=URL(fileURLWithPath:"/usr/bin/python3")
  process.arguments=["-c","""
  import json, pathlib, socket, sys, time
  root = pathlib.Path(sys.argv[1])
  with socket.socket() as server:
      server.bind(("127.0.0.1", 0))
      server.listen()
      (root / "port").write_text(str(server.getsockname()[1]))
      while True:
          conn, _ = server.accept()
          with conn:
              request = json.loads(conn.makefile("rb").readline())
  \(behavior.split(separator:"\n").map{"            "+$0}.joined(separator:"\n"))
  """,root.path]
  try process.run()
  do {
   let text=try await waitForFile(root.appendingPathComponent("port"))
   return (process,try XCTUnwrap(Int(text)))
  }
  catch {process.terminate();throw error}
 }

 func testClosedIsDistinctFromReceiveTimeout() async throws {
  let root=try fixture()
  defer {try? FileManager.default.removeItem(at:root)}
  let (server,port)=try await serve(root,"""
  if request.get("command") == "hold":
      conn.recv(1)
  """)
  defer {server.terminate()}
  for (command,expected) in [("close","CONTROL_CLOSED"),("hold","CONTROL_TIMEOUT")] {
   do {
    _ = try await ControlClient.request(port:port,body:["command":command])
    XCTFail("Expected \(expected)")
   } catch LinkError.failure(let code,_) {XCTAssertEqual(code,expected)}
  }
 }

 @MainActor func testAdvertisedPrefixValidation() {
  XCTAssertEqual(SessionController.controlAbstractPrefix("Result: Bundle[{controlAbstractPrefix=usblinkmic-control-v4-,protocol=4}]"),"usblinkmic-control-v4-")
  for invalid in ["x:1","x/1","x$1","x 1","",String(repeating:"a",count:103)] {
   XCTAssertNil(SessionController.controlAbstractPrefix("Result: Bundle[{controlAbstractPrefix=\(invalid)}]"))
  }
 }

 func testBackoffIncreasesAndManualRetryResetsIt() {
  var backoff=PendingRecoveryBackoff()
  var now:TimeInterval=100
  XCTAssertTrue(backoff.begin(at:now,force:false))
  for delay:TimeInterval in [15,30,60,120,120] {
   backoff.failed(at:now)
   XCTAssertFalse(backoff.begin(at:now+delay-0.01,force:false))
   XCTAssertTrue(backoff.begin(at:now+delay,force:false))
   now+=delay
  }
  backoff.failed(at:now)
  XCTAssertFalse(backoff.begin(at:now,force:false))
  XCTAssertTrue(backoff.begin(at:now,force:true))
  XCTAssertEqual(backoff.failures,0)
  backoff.failed(at:now)
  XCTAssertFalse(backoff.begin(at:now+14,force:false))
  XCTAssertTrue(backoff.begin(at:now+15,force:false))
 }

 @MainActor func testLegacyCancellationWakesBeforeAnyControlRequest() async throws {
  let root=try fixture()
  defer {try? FileManager.default.removeItem(at:root)}
  let (server,port)=try await serve(root,"""
  stages = (root / "stages").read_text() if (root / "stages").exists() else ""
  if stages == "whitelist\\nwake\\n" and request.get("command") == "stop":
      reply = dict(protocol=4, controlRevision=1, session=request["session"], cancelAccepted=True, producerStopped=True)
      conn.sendall(json.dumps(reply).encode() + bytes([10]))
  else:
      (root / "wrong-order").touch()
  """)
  defer {server.terminate()}
  try installScript("""
  #!/bin/sh
  case "$*" in
   "devices -l") echo 'test-device device';;
   "forward --list") echo 'test-device tcp:\(port) tcp:48125';;
   "-s test-device shell cmd deviceidle tempwhitelist -d 30000 com.zjx.usblinkmic") echo whitelist >> '\(root.path)/stages';;
   "-s test-device shell content call "*) echo wake >> '\(root.path)/stages';;
   "-s test-device forward --remove tcp:\(port)") echo removed > '\(root.path)/removed';;
   *) exit 1;;
  esac
  """,at:root.appendingPathComponent("platform-tools/adb"))
  let journal=root.appendingPathComponent("state/owned-sessions.json")
  try """
  [{"id":"historical","serial":"test-device","token":"fixture","controlForward":\(port),"controlTarget":48125,"module":"macInternet"}]
  """.write(to:journal,atomically:true,encoding:.utf8)
  let controller=SessionController(resourceRoot:root,stateDirectory:journal.deletingLastPathComponent())
  controller.boot()
  let removed=try await waitForFile(root.appendingPathComponent("removed"))
  _ = await controller.shutdown(timeout:1)
  XCTAssertEqual(removed,"removed\n")
  XCTAssertFalse(FileManager.default.fileExists(atPath:root.appendingPathComponent("wrong-order").path))
  XCTAssertEqual(try String(contentsOf:journal,encoding:.utf8),"[]")
  XCTAssertFalse(controller.snapshot.logs.contains{$0.stage=="adbTransportReconnect"})
 }

 @MainActor func testAbstractLaunchRetriesEOFAndCleansUpItsOwnMapping() async throws {
  try await verifyLaunchRetriesEOFAndCleansUpItsOwnMapping(abstract:true)
 }

 @MainActor func testLegacyLaunchRetriesEOFWithoutProbingADB() async throws {
  try await verifyLaunchRetriesEOFAndCleansUpItsOwnMapping(abstract:false)
 }

 @MainActor private func verifyLaunchRetriesEOFAndCleansUpItsOwnMapping(abstract:Bool) async throws {
  let root=try fixture()
  defer {try? FileManager.default.removeItem(at:root)}
  let (server,port)=try await serve(root,"""
  if not (root / "first-request").exists():
      (root / "first-request").touch()
      continue
  reply = dict(protocol=4, controlRevision=1, session=request["session"], accepted=True, network="connected", cancelAccepted=True, producerStopped=True)
  conn.sendall(json.dumps(reply).encode() + bytes([10]))
  """)
  defer {server.terminate()}
  let java=root.appendingPathComponent("runtime/bin/java")
  try FileManager.default.createDirectory(at:java.deletingLastPathComponent(),withIntermediateDirectories:true)
  try installScript("#!/bin/sh\nexec /bin/sleep 60\n",at:java)
  try Data().write(to:root.appendingPathComponent("relay.jar"))
  let controlPort=Settings().controlPort
  let remote=abstract ? "localabstract:usblinkmic-control-v4-\(controlPort)" : "tcp:\(controlPort)"
  let advertisedPrefix=abstract ? ", controlAbstractPrefix=usblinkmic-control-v4-" : ""
  try installScript("""
  #!/bin/sh
  printf '%s\\n' "$*" >> '\(root.path)/adb.log'
  case "$*" in
   devices*) echo 'test-device device';;
   "-s test-device shell pm list packages com.zjx.usblinkmic") echo 'package:com.zjx.usblinkmic';;
   "-s test-device shell content call "*) echo 'Result: Bundle[{protocol=4, runtimeRevision=\(abstract ? 417 : 416), controlComponent=\(Capabilities.androidControlComponent), controlRevision=1\(advertisedPrefix)}]';;
   "-s test-device forward tcp:0 \(remote)") echo '\(port)';;
   "forward --list") echo 'test-device tcp:\(port) \(remote)';;
   "-s test-device forward --remove tcp:\(port)") echo removed > '\(root.path)/removed';;
   "-s test-device reverse "*|"-s test-device shell am start "*|"-s test-device shell cmd deviceidle tempwhitelist "*) exit 0;;
   *) exit 1;;
  esac
  """,at:root.appendingPathComponent("platform-tools/adb"))
  let state=root.appendingPathComponent("state")
  let journal=state.appendingPathComponent("owned-sessions.json")
  let controller=SessionController(resourceRoot:root,stateDirectory:state)
  controller.boot()
  var deadline=ContinuousClock.now + .seconds(5)
  while controller.recovering,ContinuousClock.now<deadline {try await Task.sleep(for:.milliseconds(20))}
  controller.send(.start(.macInternet))
  deadline=ContinuousClock.now + .seconds(5)
  while controller.snapshot.macInternet.phase != .running,ContinuousClock.now<deadline {try await Task.sleep(for:.milliseconds(20))}
  XCTAssertEqual(controller.snapshot.macInternet.phase,.running)
  let sessions=try JSONSerialization.jsonObject(with:Data(contentsOf:journal)) as? [[String:Any]]
  XCTAssertEqual(sessions?.first?["controlRemote"] as? String,remote)
  XCTAssertTrue(controller.snapshot.logs.contains{$0.stage=="controlRegistrationPending" && $0.message.contains("CONTROL_CLOSED")})
  await controller.stop(.macInternet)
  let calls=try String(contentsOf:root.appendingPathComponent("adb.log"),encoding:.utf8)
  _ = await controller.shutdown(timeout:1)
  XCTAssertTrue(calls.contains("forward tcp:0 \(remote)"))
  XCTAssertTrue(calls.contains("forward --remove tcp:\(port)"))
  XCTAssertFalse(calls.contains("usblinkmic-adb-ready"))
  XCTAssertEqual(calls.contains("tempwhitelist"),!abstract)
  XCTAssertEqual(try String(contentsOf:journal,encoding:.utf8),"[]")
 }

 @MainActor func testNCMControlRestorePreservesAbstractRemote() async throws {
  let root=try fixture()
  defer {try? FileManager.default.removeItem(at:root)}
  let (server,port)=try await serve(root,"""
  reply = dict(protocol=4, controlRevision=1, session=request["session"], accepted=True, cancelAccepted=True, producerStopped=True)
  conn.sendall(json.dumps(reply).encode() + bytes([10]))
  """)
  defer {server.terminate()}
  let controlPort=Settings().controlPort
  let remote="localabstract:usblinkmic-control-v4-\(controlPort)"
  try installScript("""
  #!/bin/sh
  printf '%s\\n' "$*" >> '\(root.path)/adb.log'
  case "$*" in
   devices*) echo 'test-device device';;
   "-s test-device shell -T echo usblinkmic-adb-ready") echo 'usblinkmic-adb-ready';;
   "-s test-device shell pm list packages com.zjx.usblinkmic") echo 'package:com.zjx.usblinkmic';;
   "-s test-device shell pm path com.zjx.usblinkmic") echo 'package:/data/app/base.apk';;
   "-s test-device shell content call "*) echo 'Result: Bundle[{protocol=4, runtimeRevision=417, controlComponent=\(Capabilities.androidControlComponent), controlRevision=1, controlAbstractPrefix=usblinkmic-control-v4-}]';;
   "-s test-device shell svc usb getFunctions") echo 'ncm';;
   "-s test-device shell getprop sys.usb.state"|"-s test-device shell getprop sys.usb.config") echo 'adb';;
   "-s test-device shell getprop ro.build.version.sdk") echo '37';;
   "-s test-device shell dumpsys ethernet") echo 'usb0';;
   "-s test-device shell env CLASSPATH="*)
    session=$(printf '%s' "$*" | awk '{print $NF}' | tr -d "'")
    if [ -f '\(root.path)/restored' ]; then exit 1; fi
    printf '{"action":"status","session":"%s","ok":true,"tethered":["usb0"]}\\n' "$session"
    ;;
   "-s test-device forward tcp:0 \(remote)") echo '\(port)';;
   "forward --list")
    if [ -f '\(root.path)/restored' ]; then echo 'test-device tcp:\(port) \(remote)'; fi
    ;;
   "-s test-device forward --no-rebind tcp:\(port) \(remote)") echo '\(remote)' > '\(root.path)/restored';;
   "-s test-device forward --remove tcp:\(port)") echo removed > '\(root.path)/removed';;
   "-s test-device get-state") echo 'device';;
   "-s test-device shell am start "*) exit 0;;
   *) exit 1;;
  esac
  """,at:root.appendingPathComponent("platform-tools/adb"))
  let state=root.appendingPathComponent("state")
  let controller=SessionController(resourceRoot:root,stateDirectory:state)
  controller.boot()
  let deadline=ContinuousClock.now + .seconds(5)
  while controller.recovering,ContinuousClock.now<deadline {try await Task.sleep(for:.milliseconds(20))}
  controller.send(.start(.phoneInternet))
  let restored=try await waitForFile(root.appendingPathComponent("restored"))
  XCTAssertEqual(restored,"\(remote)\n")
  await controller.stop(.phoneInternet)
  _ = await controller.shutdown(timeout:1)
  let calls=try String(contentsOf:root.appendingPathComponent("adb.log"),encoding:.utf8)
  XCTAssertTrue(calls.contains("forward --no-rebind tcp:\(port) \(remote)"))
  XCTAssertFalse(calls.contains("forward --no-rebind tcp:\(port) tcp:\(controlPort)"))
 }
}
