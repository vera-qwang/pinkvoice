// 生成 App Store Connect 的「创意素材」（产品页面标题 / 搜索结果 / 通用素材）
// 和一张矢量重绘的 1024 图标。
//
// 规格来自 Apple 的《创意素材规范》：
// https://developer.apple.com/cn/help/app-store-connect/reference/app-information/creative-assets-specifications
//
//   版位              比例   分辨率                        Art Safe Area
//   产品页面标题      21:9   3840 × 1646                  1646 × 661  (x:1097, y:493)
//   搜索结果          3:2    1920×1280 ~ 3840×2560        最大 2168 × 1030 (x:836, y:765)
//   通用素材          16:9   5244 × 2950                  1402 × 962  (x:1921, y:660)
//
// 两条硬要求：
//   1. 图像**不能有 Alpha 通道** —— 所以用 24bpp RGB 位图上下文；
//   2. 关键图案必须落在 Art Safe Area 里 —— 画完用 tools/verify_store_assets.py 复核。
//
// 跑法（模块缓存要能写）：
//   CLANG_MODULE_CACHE_PATH=.build-cache/swift swift tools/render_store_assets.swift

import AppKit
import CoreGraphics
import CoreText
import Foundation
import ImageIO
import UniformTypeIdentifiers

// MARK: - 品牌色（取自 apps/ios/PinkVoice/UI/Palette.swift）

/// 掩膜模式：只画「关键图案」（logo + 文字），全白、纯黑底。
/// verify_store_assets.py 拿它来核对 Art Safe Area —— 因为装饰曲线
/// 和品牌粉同色，光看成品图分不出哪些是关键元素。
var maskMode = false

func rgb(_ hex: UInt32) -> NSColor {
    NSColor(srgbRed: CGFloat((hex >> 16) & 0xFF) / 255.0,
            green: CGFloat((hex >> 8) & 0xFF) / 255.0,
            blue: CGFloat(hex & 0xFF) / 255.0,
            alpha: 1)
}

let brandBlue = rgb(0x5CCEFA)
let brandPink = rgb(0xF5A8B8)
let darkPrimaryText = rgb(0xF2F4F8)
let darkAxisLabel = rgb(0x9AA3B2)
let darkBackgroundTop = rgb(0x0D1118)
let darkBackgroundBottom = rgb(0x16101A)

// MARK: - Logo 几何
//
// 从 1024 图标逐像素量出来的（tools/parse_logo.py）：
// 5 根胶囊柱，宽 110、圆角 55（半圆端），x 起点 125/291/457/623/789。
// 整块 logo 的外接框 = x 125…899、y 267…833（774 × 566）。

struct Bar {
    let x: Double
    let y: Double
    let w: Double
    let h: Double
    let color: NSColor
}

let logoBars: [Bar] = [
    Bar(x: 125, y: 481, w: 110, h: 192, color: brandBlue),
    Bar(x: 291, y: 347, w: 110, h: 406, color: brandBlue),
    Bar(x: 457, y: 267, w: 110, h: 566, color: brandPink),
    Bar(x: 623, y: 427, w: 110, h: 272, color: brandPink),
    Bar(x: 789, y: 373, w: 110, h: 380, color: brandPink),
]

let logoBox = CGRect(x: 125, y: 267, width: 774, height: 566)  // 1024 坐标系里 logo 的外接框

// MARK: - 画布
//
// 上下文做了翻转：**用户坐标 y 向下**（和图片编辑器的习惯一致），
// 画布尺寸用 canvas.size。

final class Canvas {
    let size: CGSize
    let ctx: CGContext

    init(width: Int, height: Int) {
        size = CGSize(width: width, height: height)
        let space = CGColorSpaceCreateDeviceRGB()
        // noneSkipLast：每像素 4 字节但**跳过第 4 个（alpha）**。
        // 写出来的 PNG 是 3 通道、hasAlpha: no —— 正好满足 Apple
        // 「图像不能包含 Alpha 通道或透明度」的要求。
        // （实测：none / premultipliedLast 都带 alpha；noneSkipLast 不带。）
        guard let c = CGContext(
            data: nil,
            width: width,
            height: height,
            bitsPerComponent: 8,
            bytesPerRow: width * 4,
            space: space,
            bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue
        ) else {
            fatalError("建不了位图上下文")
        }
        ctx = c
        ctx.translateBy(x: 0, y: CGFloat(height))
        ctx.scaleBy(x: 1, y: -1)  // 现在 y 向下
        // 底下先铺满，避免任何未初始化像素。
        ctx.setFillColor(rgb(0x000000).cgColor)
        ctx.fill(CGRect(x: 0, y: 0, width: width, height: height))
    }

    /// 快照要**在画完之后**取 —— 所以是计算属性，不是 init 里存一份。
    var image: CGImage { ctx.makeImage()! }

    func write(to url: URL) {
        let dest = CGImageDestinationCreateWithURL(
            url as CFURL, UTType.png.identifier as CFString, 1, nil
        )!
        CGImageDestinationAddImage(dest, image, nil)
        precondition(CGImageDestinationFinalize(dest), "写 PNG 失败：\(url.path)")
    }
}

// MARK: - 绘制工具

func cgColor(_ color: NSColor, alpha: CGFloat) -> CGColor {
    // 先归一到 sRGB：系统命名色（.white 等）不在 RGB 色彩空间里，
    // 直接取 redComponent 会抛 NSColorRaiseWithColorSpaceError。
    let c = color.usingColorSpace(.sRGB) ?? color
    return CGColor(colorSpace: CGColorSpaceCreateDeviceRGB(),
                   components: [c.redComponent, c.greenComponent, c.blueComponent, alpha])
        ?? color.cgColor
}

func fillGradient(
    _ canvas: Canvas,
    top: NSColor,
    bottom: NSColor,
    from: CGPoint,
    to: CGPoint
) {
    guard let gradient = CGGradient(
        colorsSpace: CGColorSpaceCreateDeviceRGB(),
        colors: [top.cgColor, bottom.cgColor] as CFArray,
        locations: [0, 1]
    ) else { return }
    let ctx = canvas.ctx
    ctx.saveGState()
    ctx.drawLinearGradient(
        gradient, start: from, end: to,
        options: [.drawsBeforeStartLocation, .drawsAfterEndLocation]
    )
    ctx.restoreGState()
}

/// 径向柔光（y 向下坐标）。
func glow(
    _ canvas: Canvas,
    color: NSColor,
    center: CGPoint,
    radius: Double,
    peakAlpha: CGFloat
) {
    guard let gradient = CGGradient(
        colorsSpace: CGColorSpaceCreateDeviceRGB(),
        colors: [cgColor(color, alpha: peakAlpha), cgColor(color, alpha: 0)] as CFArray,
        locations: [0, 1]
    ) else { return }
    let ctx = canvas.ctx
    ctx.saveGState()
    ctx.drawRadialGradient(
        gradient,
        startCenter: center, startRadius: 0,
        endCenter: center, endRadius: CGFloat(radius),
        options: [.drawsBeforeStartLocation, .drawsAfterEndLocation]
    )
    ctx.restoreGState()
}

/// 画 logo（5 根胶囊柱），按目标外接框等比缩放。
@discardableResult
func drawLogo(_ canvas: Canvas, in target: CGRect) -> CGRect {
    let scale = target.height / logoBox.height
    let ctx = canvas.ctx
    for bar in logoBars {
        let rect = CGRect(
            x: target.minX + (bar.x - logoBox.minX) * scale,
            y: target.minY + (bar.y - logoBox.minY) * scale,
            width: bar.w * scale,
            height: bar.h * scale
        )
        ctx.addPath(CGPath(roundedRect: rect,
                           cornerWidth: rect.width / 2,
                           cornerHeight: rect.width / 2,
                           transform: nil))
        ctx.setFillColor(maskMode ? rgb(0xFFFFFF).cgColor : bar.color.cgColor)
        ctx.fillPath()
    }
    return target
}

/// logo 按给定高度画时的宽度。
func logoWidth(height: Double) -> Double {
    logoBox.width * height / logoBox.height
}

// MARK: - 文字

struct TextRun {
    let string: String
    let font: NSFont
    let color: NSColor
    let tracking: Double
}

private func attributedString(_ run: TextRun) -> NSAttributedString {
    // NSFont → CTFont：走 fontDescriptor（带 weight trait），比重建名字稳。
    let ctFont = CTFontCreateWithFontDescriptor(
        run.font.fontDescriptor as CTFontDescriptor, run.font.pointSize, nil
    )
    var attrs: [NSAttributedString.Key: Any] = [
        .init(kCTFontAttributeName as String): ctFont,
        .foregroundColor: maskMode ? rgb(0xFFFFFF) : run.color,
    ]
    if run.tracking != 0 {
        attrs[.init(kCTKernAttributeName as String)] = run.tracking
    }
    return NSAttributedString(string: run.string, attributes: attrs)
}

/// 一行文字的排版宽度（用 typographic bounds，位置才准）。
func measure(_ run: TextRun) -> Double {
    let line = CTLineCreateWithAttributedString(attributedString(run))
    return Double(CTLineGetTypographicBounds(line, nil, nil, nil))
}

/// 画一行文字。`x` 是**左边**起点，`baselineY` 是基线（y 向下坐标）。
func drawText(_ canvas: Canvas, _ run: TextRun, x: Double, baselineY: Double) {
    let line = CTLineCreateWithAttributedString(attributedString(run))
    let ctx = canvas.ctx
    ctx.saveGState()
    // 翻转的文字矩阵 + 基线平移 = 在 y 向下的上下文里把字摆正。
    ctx.textMatrix = CGAffineTransform(scaleX: 1, y: -1)
    ctx.translateBy(x: 0, y: CGFloat(baselineY))
    ctx.textPosition = CGPoint(x: x, y: 0)
    CTLineDraw(line, ctx)
    ctx.restoreGState()
}

/// 居中画一行文字。
func drawTextCentered(_ canvas: Canvas, _ run: TextRun, centerX: Double, baselineY: Double) {
    let w = measure(run)
    drawText(canvas, run, x: centerX - w / 2, baselineY: baselineY)
}

/// 依次画一串 run，返回总宽度（用来排「Pink」「Voice」这种并排的词）。
func drawRunSequence(
    _ canvas: Canvas,
    runs: [TextRun],
    totalWidth: Double,
    leftX: Double,
    baselineY: Double,
    gap: Double
) {
    var x = leftX
    for run in runs {
        drawText(canvas, run, x: x, baselineY: baselineY)
        x += measure(run) + gap
    }
}

// MARK: - 曲线与网格

/// 把一组控制点画成平滑曲线（Catmull-Rom → 三次贝塞尔）。
func drawPitchCurve(
    _ canvas: Canvas,
    points: [CGPoint],
    stroke: NSColor,
    lineWidth: Double,
    glowColor: NSColor? = nil
) {
    guard points.count >= 2 else { return }
    let ctx = canvas.ctx
    let path = CGMutablePath()
    path.move(to: points[0])
    for i in 0..<(points.count - 1) {
        let p0 = points[max(i - 1, 0)]
        let p1 = points[i]
        let p2 = points[i + 1]
        let p3 = points[min(i + 2, points.count - 1)]
        let c1 = CGPoint(x: p1.x + (p2.x - p0.x) / 6, y: p1.y + (p2.y - p0.y) / 6)
        let c2 = CGPoint(x: p2.x - (p3.x - p1.x) / 6, y: p2.y - (p3.y - p1.y) / 6)
        path.addCurve(to: p2, control1: c1, control2: c2)
    }
    if let glowColor {
        ctx.saveGState()
        ctx.setStrokeColor(cgColor(glowColor, alpha: 0.22))
        ctx.setLineWidth(CGFloat(lineWidth * 3.4))
        ctx.setLineCap(.round)
        ctx.setLineJoin(.round)
        ctx.addPath(path)
        ctx.strokePath()
        ctx.restoreGState()
    }
    ctx.addPath(path)
    ctx.setStrokeColor(cgColor(stroke, alpha: 1))
    ctx.setLineWidth(CGFloat(lineWidth))
    ctx.setLineCap(.round)
    ctx.setLineJoin(.round)
    ctx.strokePath()
}

/// 背景上那层淡网格（呼应 App 里的半音辅助线）。
func drawGrid(_ canvas: Canvas, spacing: Double, alpha: CGFloat) {
    let ctx = canvas.ctx
    ctx.saveGState()
    ctx.setStrokeColor(cgColor(rgb(0xFFFFFF), alpha: alpha))
    ctx.setLineWidth(1)
    var y: Double = 0
    while y <= Double(canvas.size.height) {
        ctx.move(to: CGPoint(x: 0, y: y))
        ctx.addLine(to: CGPoint(x: Double(canvas.size.width), y: y))
        y += spacing
    }
    ctx.strokePath()
    ctx.restoreGState()
}

// MARK: - 通用背景

func drawBackground(_ canvas: Canvas, W: Double, H: Double, gridSpacing: Double) {
    fillGradient(canvas, top: darkBackgroundTop, bottom: darkBackgroundBottom,
                 from: CGPoint(x: 0, y: 0), to: CGPoint(x: W, y: H))
    glow(canvas, color: brandBlue, center: CGPoint(x: W * 0.16, y: H * 0.14),
         radius: H * 0.9, peakAlpha: 0.17)
    glow(canvas, color: brandPink, center: CGPoint(x: W * 0.87, y: H * 0.88),
         radius: H * 0.9, peakAlpha: 0.17)
    drawGrid(canvas, spacing: gridSpacing, alpha: 0.05)
}

// MARK: - 文案

let wordmarkPink = "Pink"
let wordmarkVoice = "Voice"
let tagline = "实时音高曲线 · 音分指针 · 同步返听"

// MARK: - 产品页面标题（21:9，3840×1646）

func renderHeader(to dir: URL) {
    let W = 3840.0, H = 1646.0
    let canvas = Canvas(width: 3840, height: 1646)
    if !maskMode {
        drawBackground(canvas, W: W, H: H, gridSpacing: 92)

        // 底部装饰曲线（安全区之外）
        let curveY = H * 0.87
        drawPitchCurve(canvas, points: [
            CGPoint(x: -100, y: curveY + 110),
            CGPoint(x: W * 0.13, y: curveY - 30),
            CGPoint(x: W * 0.26, y: curveY - 145),
            CGPoint(x: W * 0.40, y: curveY + 40),
            CGPoint(x: W * 0.55, y: curveY - 85),
            CGPoint(x: W * 0.71, y: curveY + 65),
            CGPoint(x: W * 0.86, y: curveY - 55),
            CGPoint(x: W + 100, y: curveY + 25),
        ], stroke: brandPink, lineWidth: 7, glowColor: brandPink)
    }

    // ---- Art Safe Area: 1646 × 661 @ (1097, 493) ----
    let safe = CGRect(x: 1097, y: 493, width: 1646, height: 661)
    let centerX = safe.midX

    let logoH = 340.0
    let markW = logoWidth(height: logoH)
    let wordSize = 160.0
    let wordFont = NSFont.systemFont(ofSize: wordSize, weight: .bold)
    let pinkRun = TextRun(string: wordmarkPink, font: wordFont, color: brandPink, tracking: 4)
    let voiceRun = TextRun(string: wordmarkVoice, font: wordFont, color: darkPrimaryText, tracking: 4)
    let wordGap = 16.0
    let totalW = markW + 44 + measure(pinkRun) + wordGap + measure(voiceRun)
    let leftX = centerX - totalW / 2
    // 内容块（logo + 标语）整体在安全区里**垂直居中**。
    let contentH = logoH + 88 + 16
    let markTop = safe.midY - contentH / 2

    drawLogo(canvas, in: CGRect(x: leftX, y: markTop, width: markW, height: logoH))
    drawRunSequence(canvas, runs: [pinkRun, voiceRun], totalWidth: totalW,
                    leftX: leftX + markW + 44, baselineY: markTop + logoH * 0.74, gap: wordGap)

    drawTextCentered(canvas,
        TextRun(string: tagline, font: NSFont.systemFont(ofSize: 54, weight: .medium),
                color: darkAxisLabel, tracking: 2),
        centerX: centerX, baselineY: markTop + logoH + 88)

    let suffix = maskMode ? "-keyart" : ""
    canvas.write(to: dir.appendingPathComponent("pinkvoice-header-3840x1646\(suffix).png"))
}

// MARK: - 搜索结果（3:2，3840×2560）

func renderSearch(to dir: URL) {
    let W = 3840.0, H = 2560.0
    let canvas = Canvas(width: 3840, height: 2560)
    if !maskMode {
        drawBackground(canvas, W: W, H: H, gridSpacing: 110)

        drawPitchCurve(canvas, points: [
            CGPoint(x: -100, y: H * 0.79),
            CGPoint(x: W * 0.12, y: H * 0.83),
            CGPoint(x: W * 0.24, y: H * 0.76),
            CGPoint(x: W * 0.38, y: H * 0.85),
            CGPoint(x: W * 0.52, y: H * 0.78),
            CGPoint(x: W * 0.66, y: H * 0.86),
            CGPoint(x: W * 0.80, y: H * 0.77),
            CGPoint(x: W * 0.92, y: H * 0.84),
            CGPoint(x: W + 100, y: H * 0.78),
        ], stroke: brandPink, lineWidth: 8, glowColor: brandPink)
    }

    // ---- Art Safe Area: 最大 2168 × 1030 @ (836, 765) ----
    let safe = CGRect(x: 836, y: 765, width: 2168, height: 1030)
    let centerX = safe.midX

    let logoH = 430.0
    let markW = logoWidth(height: logoH)
    let wordSize = 200.0
    let wordFont = NSFont.systemFont(ofSize: wordSize, weight: .bold)
    let pinkRun = TextRun(string: wordmarkPink, font: wordFont, color: brandPink, tracking: 5)
    let voiceRun = TextRun(string: wordmarkVoice, font: wordFont, color: darkPrimaryText, tracking: 5)
    let wordGap = 18.0
    let totalW = markW + 52 + measure(pinkRun) + wordGap + measure(voiceRun)
    let leftX = centerX - totalW / 2
    // 内容块（logo + 两行字）在安全区里垂直居中。
    let contentH = logoH + 240 + 20
    let markTop = safe.midY - contentH / 2

    drawLogo(canvas, in: CGRect(x: leftX, y: markTop, width: markW, height: logoH))
    drawRunSequence(canvas, runs: [pinkRun, voiceRun], totalWidth: totalW,
                    leftX: leftX + markW + 52, baselineY: markTop + logoH * 0.74, gap: wordGap)

    drawTextCentered(canvas,
        TextRun(string: tagline, font: NSFont.systemFont(ofSize: 82, weight: .semibold),
                color: darkPrimaryText, tracking: 1),
        centerX: centerX, baselineY: markTop + logoH + 148)

    drawTextCentered(canvas,
        TextRun(string: "10 / 20 / 30 秒内存回放 · 音域统计 · 深浅色主题",
                font: NSFont.systemFont(ofSize: 52, weight: .regular),
                color: darkAxisLabel, tracking: 1),
        centerX: centerX, baselineY: markTop + logoH + 240)

    let suffix = maskMode ? "-keyart" : ""
    canvas.write(to: dir.appendingPathComponent("pinkvoice-search-3840x2560\(suffix).png"))
}

// MARK: - 通用素材（16:9，5244×2950）

func renderUniversal(to dir: URL) {
    let W = 5244.0, H = 2950.0
    let canvas = Canvas(width: 5244, height: 2950)
    if !maskMode {
        drawBackground(canvas, W: W, H: H, gridSpacing: 128)

        drawPitchCurve(canvas, points: [
            CGPoint(x: -100, y: H * 0.80),
            CGPoint(x: W * 0.10, y: H * 0.72),
            CGPoint(x: W * 0.22, y: H * 0.79),
            CGPoint(x: W * 0.35, y: H * 0.69),
            CGPoint(x: W * 0.48, y: H * 0.77),
            CGPoint(x: W * 0.62, y: H * 0.68),
            CGPoint(x: W * 0.76, y: H * 0.76),
            CGPoint(x: W * 0.88, y: H * 0.66),
            CGPoint(x: W + 100, y: H * 0.74),
        ], stroke: brandPink, lineWidth: 9, glowColor: brandPink)
    }

    // ---- Art Safe Area: 1402 × 962 @ (1921, 660) ----
    let safe = CGRect(x: 1921, y: 660, width: 1402, height: 962)
    let centerX = safe.midX

    let logoH = 300.0
    let markW = logoWidth(height: logoH)
    let wordSize = 150.0
    let wordFont = NSFont.systemFont(ofSize: wordSize, weight: .bold)
    let pinkRun = TextRun(string: wordmarkPink, font: wordFont, color: brandPink, tracking: 4)
    let voiceRun = TextRun(string: wordmarkVoice, font: wordFont, color: darkPrimaryText, tracking: 4)
    let wordGap = 14.0
    let totalW = markW + 40 + measure(pinkRun) + wordGap + measure(voiceRun)
    let leftX = centerX - totalW / 2
    let contentH = logoH + 82 + 14
    let markTop = safe.midY - contentH / 2

    drawLogo(canvas, in: CGRect(x: leftX, y: markTop, width: markW, height: logoH))
    drawRunSequence(canvas, runs: [pinkRun, voiceRun], totalWidth: totalW,
                    leftX: leftX + markW + 40, baselineY: markTop + logoH * 0.74, gap: wordGap)

    drawTextCentered(canvas,
        TextRun(string: tagline, font: NSFont.systemFont(ofSize: 50, weight: .medium),
                color: darkAxisLabel, tracking: 2),
        centerX: centerX, baselineY: markTop + logoH + 82)

    let suffix = maskMode ? "-keyart" : ""
    canvas.write(to: dir.appendingPathComponent("pinkvoice-universal-5244x2950\(suffix).png"))
}

// MARK: - 1024 图标（矢量重绘，比放大版清晰）

func renderIcon(to dir: URL) {
    let canvas = Canvas(width: 1024, height: 1024)
    canvas.ctx.setFillColor(NSColor.white.cgColor)
    canvas.ctx.fill(CGRect(x: 0, y: 0, width: 1024, height: 1024))
    // 用 logo 的**原生 1024 坐标**（外接框 125…899 / 267…833），
    // 不缩放 —— 这样和现在的图标版式完全一致，只是边缘不糊。
    drawLogo(canvas, in: logoBox)
    canvas.write(to: dir.appendingPathComponent("AppIcon-1024.png"))
}

// MARK: - 入口

let repoRoot = URL(fileURLWithPath: FileManager.default.currentDirectoryPath)
let outDir = repoRoot.appendingPathComponent("docs/appstore-assets")
try? FileManager.default.createDirectory(at: outDir, withIntermediateDirectories: true)

// 成品
maskMode = false
renderHeader(to: outDir)
renderSearch(to: outDir)
renderUniversal(to: outDir)
renderIcon(to: outDir)

// 关键图案掩膜（纯白 + 纯黑底）—— 给 verify_store_assets.py 核对 Art Safe Area
maskMode = true
renderHeader(to: outDir)
renderSearch(to: outDir)
renderUniversal(to: outDir)
maskMode = false

print("已生成到 \(outDir.path)")
for f in ["pinkvoice-header-3840x1646.png", "pinkvoice-search-3840x2560.png",
          "pinkvoice-universal-5244x2950.png", "AppIcon-1024.png"] {
    let url = outDir.appendingPathComponent(f)
    let attrs = try? FileManager.default.attributesOfItem(atPath: url.path)
    let bytes = (attrs?[.size] as? Int) ?? 0
    print(String(format: "  %-42@ %6.1f MB", f as NSString, Double(bytes) / 1_048_576.0))
}
