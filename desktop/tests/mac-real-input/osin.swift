// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Test only (dev-board#3089). System mouse and keyboard events through CGEvent; one command per stdin line, one JSON reply.
import AppKit
import Carbon
setbuf(stdout, nil)
let src = CGEventSource(stateID: .hidSystemState)
func now() -> Int { Int(Date().timeIntervalSince1970 * 1000) }
func ms(_ n: Int) { if n > 0 { usleep(UInt32(n * 1000)) } }
let codes: [Character: Int] = ["a":0,"s":1,"d":2,"f":3,"h":4,"g":5,"z":6,"x":7,"c":8,"v":9,"b":11,"q":12,"w":13,"e":14,"r":15,"y":16,"t":17,"1":18,"2":19,"3":20,"4":21,"6":22,"5":23,"9":25,"7":26,"8":28,"0":29,"o":31,"u":32,"i":34,"p":35,"l":37,"j":38,"k":40,"n":45,"m":46," ":49]
func key(_ code: Int, _ flags: CGEventFlags = [], hold: Int = 12) {
  for down in [true, false] {
    let e = CGEvent(keyboardEventSource: src, virtualKey: CGKeyCode(code), keyDown: down)!
    e.flags = flags; e.post(tap: .cghidEventTap); if down { ms(hold) }
  }
}
func type(_ s: String, _ gap: Int) -> [Int] {
  var at: [Int] = []
  for c in s { guard let k = codes[Character(c.lowercased())] else { continue }; at.append(now()); key(k, c.isUppercase ? .maskShift : []); ms(max(1, gap - 12)) }
  return at
}
func click(_ x: Double, _ y: Double, _ n: Int = 1) -> Int {
  let p = CGPoint(x: x, y: y)
  CGEvent(mouseEventSource: src, mouseType: .mouseMoved, mouseCursorPosition: p, mouseButton: .left)!.post(tap: .cghidEventTap); ms(40)
  var t = 0
  for i in 1...n { for ty in [CGEventType.leftMouseDown, .leftMouseUp] {
    let e = CGEvent(mouseEventSource: src, mouseType: ty, mouseCursorPosition: p, mouseButton: .left)!
    e.setIntegerValueField(.mouseEventClickState, value: Int64(i)); e.post(tap: .cghidEventTap); if ty == .leftMouseDown { ms(35) } else { t = now() } } }
  return t
}
func flags(_ s: String) -> CGEventFlags { var f: CGEventFlags = []; if s.contains("c") { f.insert(.maskCommand) }; if s.contains("a") { f.insert(.maskAlternate) }; if s.contains("s") { f.insert(.maskShift) }; if s.contains("k") { f.insert(.maskControl) }; return f }
func counters() -> [String: Int] { ["keyDown": Int(CGEventSource.counterForEventType(.hidSystemState, eventType: .keyDown)), "leftMouseDown": Int(CGEventSource.counterForEventType(.hidSystemState, eventType: .leftMouseDown))] }
func front() -> [String: Any] { let a = NSWorkspace.shared.frontmostApplication; return ["name": a?.localizedName ?? "", "pid": Int(a?.processIdentifier ?? 0)] }
func layout() -> String { let s = TISCopyCurrentKeyboardInputSource().takeRetainedValue(); return Unmanaged<CFString>.fromOpaque(TISGetInputSourceProperty(s, kTISPropertyInputSourceID)).takeUnretainedValue() as String }
func say(_ o: [String: Any]) { print(String(data: try! JSONSerialization.data(withJSONObject: o), encoding: .utf8)!) }
while let line = readLine() {
  RunLoop.current.run(until: Date(timeIntervalSinceNow: 0.001))
  let a = line.split(separator: " ", omittingEmptySubsequences: false).map(String.init)
  var r: [String: Any] = ["cmd": line, "start": now()]
  switch a[0] {
  case "state":
    let s = CGSessionCopyCurrentDictionary() as? [String: Any]
    r["onConsole"] = s?["kCGSSessionOnConsoleKey"] as? Bool ?? false; r["loginDone"] = s?["kCGSessionLoginDoneKey"] as? Bool ?? false
    r["locked"] = s?["CGSSessionScreenIsLocked"] as? Bool ?? false; r["hasSession"] = s != nil
    r["mayPostEvents"] = CGPreflightPostEventAccess(); r["axTrusted"] = AXIsProcessTrusted(); r["mayCaptureScreen"] = CGPreflightScreenCaptureAccess(); r["layout"] = layout()
    let b = CGDisplayBounds(CGMainDisplayID()); r["display"] = [b.width, b.height, NSScreen.main?.backingScaleFactor ?? 0]
  case "click": r["clickedAt"] = click(Double(a[1])!, Double(a[2])!, a.count > 3 ? Int(a[3])! : 1)
  case "type": r["at"] = type(a[2], Int(a[1])!)
  // clicktype x y wait gap text: the wait runs from mouse up to the first key, inside one process
  case "clicktype": r["clickedAt"] = click(Double(a[1])!, Double(a[2])!); ms(Int(a[3])!); r["at"] = type(a[5], Int(a[4])!)
  // keytype code flags wait gap text
  case "keytype": r["clickedAt"] = now(); key(Int(a[1])!, flags(a[2])); ms(Int(a[3])!); r["at"] = type(a[5], Int(a[4])!)
  case "key": let n = a.count > 3 ? Int(a[3])! : 1; for _ in 0..<n { key(Int(a[1])!, flags(a.count > 2 ? a[2] : "")); ms(120) }
  // clickkeys x y wait code:flags,code:flags,...
  case "clickkeys": r["clickedAt"] = click(Double(a[1])!, Double(a[2])!); ms(Int(a[3])!); var at: [Int] = []; for k in a[4].split(separator: ",") { let p = k.split(separator: ":", omittingEmptySubsequences: false); at.append(now()); key(Int(p[0])!, flags(p.count > 1 ? String(p[1]) : "")); ms(90) }; r["at"] = at
  default: r["error"] = "unknown"
  }
  r["end"] = now(); r["front"] = front(); r["counters"] = counters(); say(r)
}
