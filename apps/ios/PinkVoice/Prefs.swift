import Foundation

/// 设置的持久化（`UserDefaults`）。
///
/// ## 为什么单独一个文件
///
/// 键名、取值范围、坏值的修法**只在这里出现一次**。
///
/// 以前它们散在 `PinkVoiceModel` 的各个 `didSet` 里 ——
/// 「写的时候用一个键、读的时候用另一个键」这种错最难查，
/// 而且**没写持久化的那几项**（返听音量）就悄悄漏在了外面。
/// 现在读写都从这里过，模型只管「值变了要做什么」。
///
/// ## 和 Android 的对应
///
/// | Android | iOS |
/// |---|---|
/// | `Prefs.kt`（SharedPreferences） | 本文件（UserDefaults） |
///
/// 两端**各自实现**（设置持久化归平台自持，见 `docs/ios-port.md` §2），
/// 但**键的语义一一对应**。
///
/// ## 坏值怎么办
///
/// 存进去的值可能来自旧版本，也可能被外部改过（备份恢复、调试、手改 defaults）。
/// 所以**读的时候一律校验**，不合法就退回默认值 ——
/// 绝不把坏值带进业务逻辑：
/// `rangeMin = 0` 会让 `midiOf(0) = -∞`，`Int(-∞)` 直接运行时 trap。
///
/// ## 写的时候也夹一下
///
/// 读端校验只能挡住「已经存坏的」，挡不住「这次写进去就是坏的」。
/// 所以 `set*` 一律把值夹回合法区间 —— 两端都做，才不留隐患。
enum Prefs {

    // MARK: 键名

    /// 键名。
    ///
    /// ## 为什么不直接用属性名
    ///
    /// 用属性名的话，改个属性名就等于**静默丢掉用户的设置**（旧键还在，
    /// 新键读不出来 → 退回默认值）。加 `pinkvoice.` 前缀是为了：
    ///
    /// - 不和别的模块/系统键撞名；
    /// - 将来加别的设置时一眼看得出是本 App 的。
    enum Key {
        /// 回放窗口（秒）。
        static let windowSeconds = "pinkvoice.windowSeconds"
        /// 外观（`ThemeMode` 的 rawValue）。
        static let theme = "pinkvoice.theme"
        /// 频率范围下限（Hz）。
        static let rangeMin = "pinkvoice.rangeMin"
        /// 频率范围上限（Hz）。
        static let rangeMax = "pinkvoice.rangeMax"
        /// 返听音量（0…4，即 0–400%）。
        static let monitorVolume = "pinkvoice.monitorVolume"
    }

    // MARK: 合法范围

    /// 回放窗口的合法范围（秒）。
    ///
    /// 和 Android 的 `Prefs.replayWindowSeconds` 一样（1…300）。
    /// 界面上的选择器只有 10/20/30，这里的上限是给「外部写坏的值」兜底。
    static let windowSecondsRange: ClosedRange<Int> = 1...300

    /// 频率范围的下限（Hz）。
    ///
    /// 和 Android 的 `FrequencyRange.MIN_HZ` 一致。
    static let minRangeHz: Double = 40
    /// 频率范围的上限（Hz）。
    ///
    /// 和 Android 的 `FrequencyRange.MAX_HZ` 一致。
    static let maxRangeHz: Double = 1000
    /// 频率范围的最小跨度（Hz）。
    ///
    /// 上下限至少差这么多 —— 再窄就没有音高可看了。
    static let minRangeSpanHz: Double = 20

    /// 返听音量的合法范围（**增益** 1–4 倍；界面上是 0–100% 的刻度）。
    ///
    /// 上限 4 对应 `VoiceProcessingChain.maxGain` ——
    /// 超过 100% 的部分走软件增益（配软削波），再高就削顶了。
    ///
    /// 存的是**增益**而不是界面刻度 ——
    /// 换刻度不用迁移用户的设置（见 `VolumeScale`）。
    static let monitorVolumeRange: ClosedRange<Double> = 1...4

    // MARK: 回放窗口

    /// 读回放窗口（秒）。
    ///
    /// - Parameter fallback: 没存过、或者存的值不合法时用这个。
    static func windowSeconds(
        default fallback: Int,
        in defaults: UserDefaults = .standard
    ) -> Int {
        guard
            let v = defaults.object(forKey: Key.windowSeconds) as? Int,
            windowSecondsRange.contains(v)
        else { return fallback }
        return v
    }

    /// 写回放窗口（秒）。
    static func setWindowSeconds(
        _ seconds: Int,
        in defaults: UserDefaults = .standard
    ) {
        defaults.set(
            min(max(seconds, windowSecondsRange.lowerBound), windowSecondsRange.upperBound),
            forKey: Key.windowSeconds
        )
    }

    // MARK: 外观

    /// 读外观（`ThemeMode` 的 rawValue）。
    ///
    /// 这里存的是**字符串**而不是枚举 ——
    /// `Prefs` 不该知道 `ThemeMode` 长什么样（它住在 `PinkVoiceModel.swift` 里），
    /// 免得这一层反向依赖界面层。模型自己转成枚举。
    static func themeRaw(in defaults: UserDefaults = .standard) -> String? {
        defaults.string(forKey: Key.theme)
    }

    /// 写外观（`ThemeMode` 的 rawValue）。
    static func setThemeRaw(
        _ raw: String,
        in defaults: UserDefaults = .standard
    ) {
        defaults.set(raw, forKey: Key.theme)
    }

    // MARK: 频率范围

    /// 读频率范围（并顺手修掉坏值）。
    ///
    /// - Returns: `(下限, 上限)`，保证是合法的。
    static func frequencyRange(
        defaultMin: Double,
        defaultMax: Double,
        in defaults: UserDefaults = .standard
    ) -> (min: Double, max: Double) {
        let lo = defaults.object(forKey: Key.rangeMin) as? Double ?? defaultMin
        let hi = defaults.object(forKey: Key.rangeMax) as? Double ?? defaultMax
        let fixed = sanitize(
            lower: lo,
            upper: hi,
            defaultMin: defaultMin,
            defaultMax: defaultMax
        )
        // 修好了就地写回去 —— 免得每次启动都带着坏值跑一遍。
        if fixed.min != lo || fixed.max != hi {
            defaults.set(fixed.min, forKey: Key.rangeMin)
            defaults.set(fixed.max, forKey: Key.rangeMax)
        }
        return fixed
    }

    /// 写频率范围下限（Hz）。
    static func setRangeMin(
        _ hz: Double,
        in defaults: UserDefaults = .standard
    ) {
        defaults.set(
            clamp(hz, to: minRangeHz...maxRangeHz),
            forKey: Key.rangeMin
        )
    }

    /// 写频率范围上限（Hz）。
    static func setRangeMax(
        _ hz: Double,
        in defaults: UserDefaults = .standard
    ) {
        defaults.set(
            clamp(hz, to: minRangeHz...maxRangeHz),
            forKey: Key.rangeMax
        )
    }

    /// 修掉不合法频率范围。
    ///
    /// 修三种「正常 UI 写不出来、但旧版本/外部写入能造出来」的坏值：
    /// 1. NaN / ±∞；
    /// 2. 超出 40–1000；
    /// 3. 上下限倒过来（滑块能拖成「400–100」并持久化）。
    ///
    /// 坏值不修会直接崩：`rangeMin = 0` → `midiOf(0) = -∞` →
    /// `Int(-∞)` 运行时 trap（曲线刻度就是这么算的）。
    ///
    /// - Returns: 修好的 `(下限, 上限)`。
    static func sanitize(
        lower: Double,
        upper: Double,
        defaultMin: Double,
        defaultMax: Double
    ) -> (min: Double, max: Double) {
        var lo = lower
        var hi = upper
        if !lo.isFinite { lo = defaultMin }
        if !hi.isFinite { hi = defaultMax }
        if lo < minRangeHz { lo = minRangeHz }
        if hi > maxRangeHz { hi = maxRangeHz }
        if hi - lo < minRangeSpanHz {
            hi = min(maxRangeHz, lo + minRangeSpanHz)
            lo = min(lo, hi - minRangeSpanHz)
        }
        return (lo, hi)
    }

    // MARK: 返听音量

    /// 读返听音量（0…4）。
    ///
    /// - Parameter fallback: 没存过、或者存的值不合法时用这个。
    static func monitorVolume(
        default fallback: Double,
        in defaults: UserDefaults = .standard
    ) -> Double {
        guard
            let v = defaults.object(forKey: Key.monitorVolume) as? Double,
            v.isFinite,
            monitorVolumeRange.contains(v)
        else { return fallback }
        return v
    }

    /// 写返听音量（0…4）。
    ///
    /// ## 为什么音量要存
    ///
    /// 音量是**耳朵里的手感** —— 用户按自己的耳机/环境调过一次，
    /// 下次开 App 不该又变回默认（和 Android 存「人声增强」是同一个道理）。
    ///
    /// ## 为什么 NaN 直接不写
    ///
    /// `NaN` 夹不住（`min(max(NaN, 0), 4)` 还是 `NaN`），
    /// 而 `NaN` 传进 `AVAudioPlayerNode.volume` 会让增益变成非数 ——
    /// 宁可这一次改动不生效，也不能写进去。
    static func setMonitorVolume(
        _ volume: Double,
        in defaults: UserDefaults = .standard
    ) {
        guard volume.isFinite else { return }
        defaults.set(
            clamp(volume, to: monitorVolumeRange),
            forKey: Key.monitorVolume
        )
    }

    // MARK: 内部

    /// 把值夹回区间（`NaN` 交给调用方处理）。
    private static func clamp(_ v: Double, to range: ClosedRange<Double>) -> Double {
        min(max(v, range.lowerBound), range.upperBound)
    }
}
