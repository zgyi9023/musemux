#!/usr/bin/env swift
import AppKit
import CoreGraphics
import Foundation

// Regenerates the MuseMux icon set from the 1024px master
// (icons/AppIcon.iconset/icon_512x512@2x.png, white background, six blue
// squares around the toggle hub). The master is the source of truth; this
// tool only resizes it and redraws the monochrome tray template glyph.

let rootDir = URL(fileURLWithPath: CommandLine.arguments[0]).deletingLastPathComponent().deletingLastPathComponent()
let iconsDir = rootDir.appendingPathComponent("icons", isDirectory: true)
let iconsetDir = iconsDir.appendingPathComponent("AppIcon.iconset", isDirectory: true)
let masterURL = iconsetDir.appendingPathComponent("icon_512x512@2x.png")
guard let master = NSImage(contentsOf: masterURL) else {
  fputs("master icon not found: \(masterURL.path)\n", stderr)
  exit(1)
}

func resizedPNG(pixelSize: Int) -> Data {
  let rep = NSBitmapImageRep(
    bitmapDataPlanes: nil, pixelsWide: pixelSize, pixelsHigh: pixelSize,
    bitsPerSample: 8, samplesPerPixel: 4, hasAlpha: true, isPlanar: false,
    colorSpaceName: .deviceRGB, bytesPerRow: 0, bitsPerPixel: 0
  )!
  NSGraphicsContext.saveGraphicsState()
  NSGraphicsContext.current = NSGraphicsContext(bitmapImageRep: rep)
  NSGraphicsContext.current?.imageInterpolation = .high
  master.draw(in: NSRect(x: 0, y: 0, width: pixelSize, height: pixelSize))
  NSGraphicsContext.restoreGraphicsState()
  return rep.representation(using: .png, properties: [:])!
}

/// Monochrome template glyph: six rounded squares around the toggle hub,
/// toggle dot knocked out. Black on transparent; macOS tints it.
func renderTrayIcon(pixelSize: Int) -> Data {
  let s = CGFloat(pixelSize)
  let cs = CGColorSpaceCreateDeviceRGB()
  let ctx = CGContext(
    data: nil, width: pixelSize, height: pixelSize,
    bitsPerComponent: 8, bytesPerRow: pixelSize * 4,
    space: cs, bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
  )!
  ctx.setAllowsAntialiasing(true)
  ctx.setShouldAntialias(true)
  ctx.setFillColor(CGColor(red: 0, green: 0, blue: 0, alpha: 1))
  // (cx, cy) top-left-origin fractions; CGContext origin is bottom-left.
  let centers: [(CGFloat, CGFloat)] = [
    (0.50, 0.18), (0.22, 0.345), (0.78, 0.345),
    (0.22, 0.655), (0.78, 0.655), (0.50, 0.82),
  ]
  let sq = s * 0.205
  for (fx, fy) in centers {
    let rect = CGRect(x: fx * s - sq / 2, y: (1 - fy) * s - sq / 2, width: sq, height: sq)
    ctx.addPath(CGPath(roundedRect: rect, cornerWidth: sq * 0.28, cornerHeight: sq * 0.28, transform: nil))
    ctx.fillPath()
  }
  let cr = s * 0.132
  ctx.fillEllipse(in: CGRect(x: s / 2 - cr, y: s / 2 - cr, width: cr * 2, height: cr * 2))
  ctx.saveGState()
  ctx.setBlendMode(.clear)
  let dr = s * 0.045
  ctx.fillEllipse(in: CGRect(x: 0.548 * s - dr, y: s / 2 - dr, width: dr * 2, height: dr * 2))
  ctx.restoreGState()
  return NSBitmapImageRep(cgImage: ctx.makeImage()!).representation(using: .png, properties: [:])!
}

let iconsetSpecs: [(String, Int)] = [
  ("icon_16x16.png", 16),
  ("icon_16x16@2x.png", 32),
  ("icon_32x32.png", 32),
  ("icon_32x32@2x.png", 64),
  ("icon_128x128.png", 128),
  ("icon_128x128@2x.png", 256),
  ("icon_256x256.png", 256),
  ("icon_256x256@2x.png", 512),
  ("icon_512x512.png", 512),
  // icon_512x512@2x.png is the 1024 master itself; never overwrite it here.
]
var cache: [Int: Data] = [:]
for (name, px) in iconsetSpecs {
  let data = cache[px] ?? resizedPNG(pixelSize: px)
  cache[px] = data
  try data.write(to: iconsetDir.appendingPathComponent(name))
}
for px in [16, 32, 48, 128, 256, 512] {
  let data = cache[px] ?? resizedPNG(pixelSize: px)
  try data.write(to: iconsDir.appendingPathComponent("icon\(px).png"))
}
try renderTrayIcon(pixelSize: 18).write(to: iconsDir.appendingPathComponent("trayTemplate.png"))
try renderTrayIcon(pixelSize: 36).write(to: iconsDir.appendingPathComponent("trayTemplate@2x.png"))
print("Rendered MuseMux icons from master into \(iconsDir.path)")
