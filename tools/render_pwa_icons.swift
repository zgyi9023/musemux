#!/usr/bin/env swift
import AppKit
import Foundation

// Regenerates the mobile PWA icons from the 1024px MuseMux master
// (icons/AppIcon.iconset/icon_512x512@2x.png) by resizing only.

let rootDir = URL(fileURLWithPath: CommandLine.arguments[0]).deletingLastPathComponent().deletingLastPathComponent()
let mobilePubDir = rootDir.appendingPathComponent("src/mobile/public", isDirectory: true)
let masterURL = rootDir.appendingPathComponent("icons/AppIcon.iconset/icon_512x512@2x.png")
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

let outputs: [(URL, Int)] = [
  (mobilePubDir.appendingPathComponent("apple-touch-icon.png"), 180),
  (mobilePubDir.appendingPathComponent("icon-192.png"), 192),
  (mobilePubDir.appendingPathComponent("icon-512.png"), 512),
]
for (url, sz) in outputs {
  try resizedPNG(pixelSize: sz).write(to: url, options: .atomic)
  print("Rendered \(url.path) (\(sz)x\(sz))")
}
