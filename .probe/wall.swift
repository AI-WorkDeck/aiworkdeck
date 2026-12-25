import AppKit
let url = URL(fileURLWithPath: CommandLine.arguments[1])
for s in NSScreen.screens { try NSWorkspace.shared.setDesktopImageURL(url, for: s, options: [.imageScaling: NSImageScaling.scaleProportionallyUpOrDown.rawValue, .allowClipping: true]) }
print(NSScreen.screens.map { "\($0.frame) x\($0.backingScaleFactor)" })
