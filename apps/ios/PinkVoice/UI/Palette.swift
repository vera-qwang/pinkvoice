import SwiftUI

/// 配色 —— **与 Android 版逐个色值对齐**。
///
/// 色值取自 `docs/design-spec.md` 和 `apps/android/.../ui/Theme.kt`
/// （从原始 logo 逐像素采样），深浅两档的差异也照抄那份规范：
///
/// - 品牌浅色在白底上只有 1.8:1，**不能画描边** → 用「描边档」（更深的一档）；
/// - 品牌浅色上**不能用白字** → 主色按钮是「浅蓝底 + 深墨蓝字」。
///
/// 两端配色不一样会让「同一个产品」的印象打折，
/// 所以这份表是照着规范抄的，不是随手挑的。
enum Palette {

    // MARK: 品牌填充档

    /// 主色（浅色主题）。
    static let brandBlue = Color(hex: 0x5CCEFA)
    /// 主色（深色主题）。
    static let brandBlueSoft = Color(hex: 0x8BDCFB)
    /// 辅色（浅色主题）。
    static let brandPink = Color(hex: 0xF5A8B8)
    /// 辅色（深色主题）。
    static let brandPinkSoft = Color(hex: 0xFFC2D3)
    /// 品牌浅色上的文字色。
    static let inkOnBrand = Color(hex: 0x063043)

    // MARK: 中性区（判定 165–185 Hz；背景渐变 160–190 Hz）

    /// 中性区色带的渐变（浅色主题；上端 190 Hz → 下端 160 Hz）。
    /// 取用户给的参考图「天蓝 → 近白 → 浅粉」那一段映射到 160–190 Hz：
    /// 中段是很宽的柔和近白（`#F2EFF4`），不是硬白线；
    /// 两端微调成相邻平色带（`#FCE5EA` / `#D8F3FE`），所以没有台阶。
    static let transitionBandStopsLight: [Color] = [
        Color(hex: 0xFCE5EA),
        Color(hex: 0xF8E8ED),
        Color(hex: 0xF6E9EF),
        Color(hex: 0xF5ECF1),
        Color(hex: 0xF2EFF4),
        Color(hex: 0xF0F2F7),
        Color(hex: 0xEBF3F9),
        Color(hex: 0xE3F4FB),
        Color(hex: 0xD8F3FE),
    ]
    /// 中性区色带的渐变（深色主题；上端 190 Hz → 下端 160 Hz）。
    /// 深色之前用 HSL 色相插值，中间会明显发紫；改用 OKLab 线性插值
    /// （感知均匀）：从深蓝到深粉经过很轻的蓝灰色，不发紫也不发脏。
    static let transitionBandStopsDark: [Color] = [
        Color(hex: 0x43363F),
        Color(hex: 0x403740),
        Color(hex: 0x3C3741),
        Color(hex: 0x383842),
        Color(hex: 0x353844),
        Color(hex: 0x313945),
        Color(hex: 0x2C3946),
        Color(hex: 0x283A47),
        Color(hex: 0x233A48),
    ]
    /// 中性区上的音名 / 参考线 / 当前音高指示（浅色主题）：比女声粉再深一点的粉。
    static let transitionInkLight = Color(hex: 0xC13869)
    /// 中性区上的音名 / 参考线 / 当前音高指示（深色主题）。
    static let transitionInkDark = Color(hex: 0xFFD0DE)

    // MARK: 品牌描边档

    /// 蓝色描边（浅色主题）。
    static let brandBlueInk = Color(hex: 0x2A8FC4)
    /// 粉色描边（浅色主题）。
    static let brandPinkInk = Color(hex: 0xDB5480)

    // MARK: 界面

    /// 背景顶部（浅色主题）。
    static let backgroundTopLight = Color(hex: 0xF4F8FE)
    /// 背景底部（浅色主题）。
    static let backgroundBottomLight = Color(hex: 0xFDF6F9)
    /// 背景顶部（深色主题）。
    static let backgroundTopDark = Color(hex: 0x0D1118)
    /// 背景底部（深色主题）。
    static let backgroundBottomDark = Color(hex: 0x16101A)

    /// 主文字（浅色主题）。
    static let primaryTextLight = Color(hex: 0x0F1115)
    /// 主文字（深色主题）。
    static let primaryTextDark = Color(hex: 0xF2F4F8)
}

/// 深浅主题下的语义色。
///
/// 字段与 Android 的 `VoicePalette` **一一对应**（`Theme.kt`）。
///
/// ## 为什么是 `Equatable`
///
/// SwiftUI 的一个优化：**输入没变的子视图会被跳过**（不重新求值 body）。
/// 曲线卡分成了静态层（色带 / 辅助线 / 音高刻度）和动态层（曲线本体），
/// 静态层要**排文字**，最贵 —— 它 `Equatable` 之后，
/// 曲线数据每 30 帧更新一次也不会带着文字重排一遍。
///
/// （`Color` 本身是 `Hashable` 的，所以这些字段可以逐个比较 ✓。）
struct VoicePalette: Equatable {
    /// 男声参考区背景。
    let maleBand: Color
    /// 女声参考区背景。
    let femaleBand: Color
    /// 165–185 Hz 中性区的色带渐变（从上端 185 Hz 到下端 165 Hz）。
    /// 两端接回相邻的平色带（不生硬），中段加浓。
    let transitionBandStops: [Color]
    /// 曲线轨迹。
    let trace: Color
    /// 第二条轨迹线。
    let traceSecondary: Color
    /// 网格线。
    let grid: Color
    /// 坐标轴与刻度文字。
    let axisLabel: Color
    /// 唱准。
    let inTune: Color
    /// 接近。
    let nearTune: Color
    /// 偏差。
    let offTune: Color
    /// 电平表底槽。
    let meterTrack: Color
    /// 电平表填充。
    let meterFill: Color
    /// 指针内芯。
    let needleInner: Color
    /// 卡片描边。
    let cardBorder: Color
    /// 当前音高指示。
    let primaryInk: Color
    /// 中性区上的音名 / 参考线 / 当前音高指示（粉色系）。
    let transitionInk: Color
    /// 正文的主文字色（读数、标题）。
    let primaryText: Color
    /// 品牌主色（大按钮的底色）。
    let brandBlue: Color
    /// 品牌浅色上的文字色。
    let inkOnBrand: Color
    /// 背景顶部。
    let backgroundTop: Color
    /// 背景底部。
    let backgroundBottom: Color
    /// 卡片底色（Android `colorScheme.surface`）。
    let surface: Color
    /// 次级填充（按钮底、芯片底，Android `surfaceVariant`）。
    let surfaceVariant: Color
    /// 描边（Android `outline`）。
    let outline: Color

    /// 浅色主题的一套。
    static let light = VoicePalette(
        maleBand: Palette.brandBlue.opacity(0.24),
        femaleBand: Palette.brandPink.opacity(0.30),
        transitionBandStops: Palette.transitionBandStopsLight,
        trace: Palette.brandPinkInk,
        traceSecondary: Palette.brandBlueInk,
        grid: Color(hex: 0x0F1115),
        axisLabel: Color(hex: 0x6B7280),
        inTune: Color(hex: 0x0E9F5E),
        nearTune: Color(hex: 0xC2410C),
        offTune: Color(hex: 0xE5484D),
        meterTrack: Color(hex: 0xE9ECF3),
        meterFill: Palette.brandBlueInk,
        needleInner: .white,
        cardBorder: Color(hex: 0x0F1115).opacity(0.06),
        primaryInk: Palette.brandBlueInk,
        transitionInk: Palette.transitionInkLight,
        primaryText: Palette.primaryTextLight,
        brandBlue: Palette.brandBlue,
        inkOnBrand: Palette.inkOnBrand,
        backgroundTop: Palette.backgroundTopLight,
        backgroundBottom: Palette.backgroundBottomLight,
        surface: Color(hex: 0xFFFFFF),
        surfaceVariant: Color(hex: 0xEDEFF6),
        outline: Color(hex: 0xD9DDE7)
    )

    /// 深色主题的一套。
    ///
    /// 深色主题下品牌浅色在深底上有 11:1 以上的对比度，直接用浅色档即可。
    static let dark = VoicePalette(
        maleBand: Palette.brandBlue.opacity(0.18),
        femaleBand: Palette.brandPink.opacity(0.20),
        transitionBandStops: Palette.transitionBandStopsDark,
        trace: Palette.brandPinkSoft,
        traceSecondary: Palette.brandBlueSoft,
        grid: .white,
        axisLabel: Color(hex: 0x9AA3B2),
        inTune: Color(hex: 0x32D583),
        nearTune: Color(hex: 0xFDB022),
        offTune: Color(hex: 0xF97066),
        meterTrack: Color(hex: 0x2A3040),
        meterFill: Palette.brandBlueSoft,
        needleInner: Color(hex: 0x0E1014),
        cardBorder: .white.opacity(0.10),
        primaryInk: Palette.brandBlueSoft,
        transitionInk: Palette.transitionInkDark,
        primaryText: Palette.primaryTextDark,
        brandBlue: Palette.brandBlueSoft,
        inkOnBrand: Palette.inkOnBrand,
        backgroundTop: Palette.backgroundTopDark,
        backgroundBottom: Palette.backgroundBottomDark,
        surface: Color(hex: 0x171A21),
        surfaceVariant: Color(hex: 0x222732),
        outline: Color(hex: 0x2C313C)
    )

    /// 按当前主题取一套。
    static func of(_ scheme: ColorScheme) -> VoicePalette {
        scheme == .dark ? .dark : .light
    }

    /// 三段参考区里某个频率的语义色。
    ///
    /// 两个边界都由调用方从共享核心的 `VoiceBands` 取来 ——
    /// Android 用 `VoiceBands.bandOf`，iOS 在这里按同样的两步比较，
    /// 两端不会出现「曲线说灰色、读数说蓝色」。
    func bandColor(
        for hz: Double,
        transitionBandStartHz: Double,
        femaleBandStartHz: Double
    ) -> Color {
        if hz >= femaleBandStartHz { return trace }
        if hz >= transitionBandStartHz { return transitionInk }
        return primaryInk
    }
}

extension Color {
    /// 从 `0xRRGGBB` 构造颜色。
    init(hex: UInt32) {
        self.init(
            .sRGB,
            red: Double((hex >> 16) & 0xFF) / 255.0,
            green: Double((hex >> 8) & 0xFF) / 255.0,
            blue: Double(hex & 0xFF) / 255.0,
            opacity: 1.0
        )
    }
}
