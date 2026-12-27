import AVFoundation
import Foundation
import SwiftUI
import UIKit
// `@preconcurrency` —— 共享核心是 Kotlin/Native 编的 framework，
// 它的类（`PitchAnalyzerBridge`）没有 Sendable 标注，
// 于是 Swift 6 的并发检查会说「把非 Sendable 的类型带过隔离边界」。
//
// 实际上它是**安全**的：Kotlin 那边自己用 `DspLock` 管着历史环，
// 共享核心的读写本来就是设计成多线程的（采集线程写、主线程读）。
//
// `@preconcurrency import` 的意思是「这个模块我信它」——
// 编译器不再对它导出的类型做 Sendable 检查。
@preconcurrency import PinkVoiceCore

/// 监听状态。
enum ListenState: Equatable {
    /// 没在监听。
    case idle
    /// 正在监听。
    case running
    /// 出错了。
    case failed(String)

    var isRunning: Bool { self == .running }
}

/// 外观主题。
enum ThemeMode: String, CaseIterable {
    case system
    case light
    case dark

    var displayName: String {
        switch self {
        case .system: return "跟随系统"
        case .light: return "浅色"
        case .dark: return "深色"
        }
    }
}

/// App 的主模型。
///
/// ## 它管什么
///
/// - 采集引擎的起停；
/// - 共享核心的音高分析器（`PitchAnalyzerBridge`）；
/// - 界面要显示的读数；
/// - 设置项。
///
/// ## 它**不**管什么
///
/// 分析算法、频率换算、音名 —— 全在共享核心里（`PinkVoiceCore`），
/// 和 Android 共用同一份实现。这样两端读数必然一致。
/// 从共享核心读的默认值。
///
/// 单独放一个 enum 是因为 `PinkVoiceModel` 的属性初始化器
/// 不能访问实例成员（`analyzer` 是实例属性）。
private enum PinkVoiceDefault {
    /// -50 dBFS 对应的降噪档位。
    static let noiseLevel: Double = PitchAnalyzerBridge(
        captureRate: 48000, analysisRate: 16000
    ).defaultNoiseLevel
}

@MainActor
final class PinkVoiceModel: ObservableObject {

    // MARK: 共享核心

    /// 音高分析器（Kotlin/Native 的门面）。
    ///
    /// ## 为什么是 `nonisolated(unsafe)`
    ///
    /// 它被**三个线程**碰：
    ///
    /// | 线程 | 干什么 |
    /// |---|---|
    /// | 音频线程 | `submit()` —— 灌采集数据 |
    /// | 主 actor | 读数、曲线、窗口统计 |
    /// | 后台重启队列 | `reset()` —— 重建后清空 |
    ///
    /// Kotlin 那边自己用 `DspLock` 管着历史环（读数统计和采集落库
    /// 是互斥的），所以**并发访问是设计如此**，不是 bug。
    ///
    /// 但 Swift 看不见 Kotlin 的锁 —— `PitchAnalyzerBridge` 没有
    /// `Sendable` 标注，这里只能**手动声明**「它可以跨隔离边界用」。
    ///
    /// （文件头的 `@preconcurrency import PinkVoiceCore` 只解决
    /// 「从 Kotlin 模块传出来的类型不带 Sendable」那一类诊断；
    /// 属性本身在 `@MainActor` 类上，还得单独标。）
    nonisolated(unsafe) private let analyzer = PitchAnalyzerBridge(
        captureRate: 48000,
        analysisRate: 16000
    )

    // MARK: 采集

    /// 采集引擎。
    ///
    /// ## 为什么是 `nonisolated`
    ///
    /// 和 `analyzer` 一样，它也是**多线程共用**的：
    ///
    /// - 主 actor：起停、返听/回放设置；
    /// - 后台重启队列：路由变了要重建整张音频图
    ///   （`rebuildEngine()` —— 必须离开主线程，见 `restartCapture`）；
    /// - 音频线程：取回放数据（`replay.takeReplaySamples()`）。
    ///
    /// 引擎的**生命周期操作**是串行的（主 actor 只负责发起，
    /// 重建本身在专用队列上做），渲染图由 CoreAudio 自己管；
    /// 所以这里标成「不隔离」是安全的。
    ///
    /// （`AudioEngine` 是 `@unchecked Sendable` —— 它声明了这一点，
    /// 这里才能用 `nonisolated let` 挂在一个 `@MainActor` 的类上。）
    nonisolated let engine = AudioEngine()

    // MARK: 状态

    /// 监听状态。
    @Published private(set) var state: ListenState = .idle

    /// 麦克风权限状态。
    @Published private(set) var micPermission: MicPermissionState = .unknown

    /// 当前输出设备（类型 + 名字）。
    ///
    /// 名字是**设备真名**（蓝牙时是「AirPods Pro」这样的），
    /// 界面上直接显示它 —— 插着哪副耳机一目了然。
    @Published private(set) var output: AudioSession.OutputDevice =
        AudioSession.OutputDevice(kind: .speaker, name: "扬声器")

    /// 曲线数据。
    ///
    /// ## 为什么**不是** `@Published`
    ///
    /// 曲线每帧都在动。要是 `@Published`，
    /// 每帧都会让**整个界面**重新算一遍 ——
    /// 读数卡的大音名、指针、电平表、按钮，全都要重新 diff。
    /// 真机上这一下就是几百微秒，30 帧/秒的话能吃掉一大块 CPU。
    ///
    /// Android 版是同样的道理：
    /// 数据由引擎线程写，**不走 Compose 状态**，
    /// 曲线那一层绘制时直接去历史环里读。
    ///
    /// iOS 这边对应的是：
    /// 曲线视图用 `TimelineView`（对齐 vsync），
    /// 每帧通过 `pointsProvider` 现取这份数据。
    ///
    /// 只在**主线程**上改（`refreshReadouts` 在主 actor 里），
    /// 读也是主线程 → 不需要加锁。
    private(set) var curvePoints: [CurvePoint] = []

    #if DEBUG
    /// 诊断：上一次看到的 `latestTimeNs`（算历史写入的步长用）。
    private var diagLastLatestNs: Int64 = 0

    /// 端到端测试：**用合成音替换麦克风的样本**。
    ///
    /// 真机上麦克风可能收不到声音 → 曲线是空的 → 截图验不了。
    ///
    /// 实现在 `AudioEngine` 里（最上游）——
    /// 这样**录音环和分析拿到的是同一份**，
    /// 回放时放出来的也是这段音，游标对不对声音才验得了。
    var e2eSyntheticTone: Bool {
        get { engine.e2eSyntheticTone }
        set { engine.e2eSyntheticTone = newValue }
    }

    // MARK: - 端到端测试用的诊断值

    /// 历史里最后一个点的时刻。
    var analyzerLatestTimeNs: Int64 { analyzer.latestTimeNs() }

    /// 横轴的右边界（纳秒）—— 和视图里用的**完全同一个值**。
    ///
    /// 视图的优先级是「回放冻结 → 冻结锚点 → 墙钟 − 平移量 − 输出延迟」，
    /// 这里必须**一模一样**，否则测出来的和画出来的对不上
    /// （之前就因为漏了回放冻结，判出来的「回放跳 352 ms」是假的）。
    /// **实时**轴的右边界（忽略回放冻结）——
    /// 用来验「回放冻结的轴 == 实时轴」（点回放不该跳）。
    var curveLiveAxisEndNs: Int64 {
        if let frozen = curveTimeline.freezeAnchor { return frozen }
        return AudioEngine.nowNs() - curveTimeline.shift - curveOutputOffsetNs
    }

    var curveAxisEndNs: Int64 {
        if let frozen = replayFreezeNs { return frozen }
        if let frozen = curveTimeline.freezeAnchor { return frozen }
        return AudioEngine.nowNs() - curveTimeline.shift - curveOutputOffsetNs
    }

    /// 最新数据点在画布上的横向位置（0 = 最左，1 = 最右）。
    ///
    /// 算的是**最后一点**的 x —— 用来验证「数据点紧贴右边缘」
    /// 或者「冻结时它不动」。
    ///
    /// ⚠️ 点源必须和视图**完全一致**（回放时是快照，平时是实时曲线）——
    /// 否则测出来的和画出来的对不上（之前就因为这个误判过）。
    var curveNewestPointXRatio: Double? {
        let points = isReplaying ? replayCurvePoints : curvePoints
        guard let last = points.last else { return nil }
        let axisEnd = curveAxisEndNs
        guard axisEnd > 0 else { return nil }
        let secondsAgo = Double(axisEnd - last.timeNs) / 1_000_000_000.0
        let window = max(windowSecondsDouble, 0.001)
        return 1.0 - secondsAgo / window
    }

    /// 回放游标的横向位置（0~1）；不在回放 = nil。
    var curveCursorXRatio: Double? {
        guard isReplaying, let progress = Optional(replayProgress) else { return nil }
        let start = min(max(replayCursorStart, 0), 1)
        return start + (1 - start) * min(max(progress, 0), 1)
    }

    /// 曲线上的点数。
    var curvePointCount: Int { curvePoints.count }

    /// **有声**的点数 —— 曲线真正画出来的那部分。
    ///
    /// 没有声音时全是静音点 → 曲线是空的 →
    /// 截图看起来「什么都没画」，但那不是 bug，是**没人唱**。
    var curveVoicedPointCount: Int {
        curvePoints.filter {
            $0.hz > 0 && $0.clarity >= voicedClarity && $0.rms >= voicedMinRms
        }.count
    }

    /// 一个能独立渲染的曲线视图（端到端截图用）。
    func curveSnapshotView() -> some View {
        PitchCurveView(
            pointsProvider: { [weak self] in
                guard let self else { return [] }
                return self.isReplaying ? self.replayCurvePoints : self.curvePoints
            },
            isRunning: state.isRunning,
            windowSeconds: windowSecondsDouble,
            range: frequencyRange,
            currentHz: currentHz,
            bandTransitionStartHz: transitionBandStartHz,
            femaleBandStartHz: femaleBandStartHz,
            transitionGradientStartHz: transitionGradientStartHz,
            transitionGradientEndHz: transitionGradientEndHz,
            voicedMinRms: voicedMinRms,
            voicedClarity: voicedClarity,
            palette: VoicePalette.of(.dark),
            // 快照要**走非 TimelineView 的那条分支**——
            // `ImageRenderer` / 屏幕快照渲染不了 `TimelineView`
            // （实测：坐标轴出来了，曲线是空的 —— 因为曲线的 Canvas
            //  在 `TimelineView` 里面，坐标轴在外面）。
            //
            // 传一个具体的锚点 = 静态渲染当前这一帧。
            frozenNowNs: replayFreezeNs ?? curveTimeline.freezeAnchor
                ?? (AudioEngine.nowNs() - curveTimeline.shift - curveOutputOffsetNs),
            replayProgress: isReplaying ? replayProgress : nil,
            replayCursorStart: replayCursorStart,
            shiftProvider: { [weak self] in self?.curveTimeline.shift ?? 0 },
            outputOffsetProvider: { [weak self] in self?.curveOutputOffsetNs ?? 0 },
            freezeAnchorProvider: { [weak self] in self?.curveTimeline.freezeAnchor }
        )
        .frame(width: 320, height: 420)
    }
    #endif

    /// 当前频率（Hz）。0 = 没检出。
    @Published private(set) var currentHz: Double = 0

    /// 当前音名。
    @Published private(set) var currentNote: String = ""

    /// 当前偏差（音分）。
    @Published private(set) var currentCents: Double = 0

    /// 窗口内的平均音高（Hz）。
    @Published private(set) var averageHz: Double = 0

    /// 窗口内的**中位**音高（Hz）。
    ///
    /// 论文口径：对八度误判免疫（平均数会被离群帧拉走）。
    @Published private(set) var medianHz: Double = 0

    /// 窗口内音高的 5 百分位（Hz）。
    @Published private(set) var p5Hz: Double = 0

    /// 窗口内音高的 95 百分位（Hz）。
    @Published private(set) var p95Hz: Double = 0

    /// 窗口内的平均响度。
    @Published private(set) var averageRms: Double = 0

    /// 窗口内的峰值响度。
    @Published private(set) var peakRms: Double = 0

    /// 窗口内的**响度范围**（dB）= 有声帧 P95 / P5 的比值。
    ///
    /// 0 表示没有数据（有声帧不足两帧）—— 界面显示「—」。
    @Published private(set) var loudnessRangeDb: Double = 0

    /// 窗口内的**环境响度** —— 用户没出声时房间有多吵。
    @Published private(set) var ambientRms: Double = 0

    /// 输入电平（0..1）。
    @Published private(set) var level: Double = 0

    /// 偏差指针的显示值（capped 到 ±50）。
    @Published private(set) var displayCents: Double = 0

    /// 正在回放。
    @Published private(set) var isReplaying: Bool = false

    /// 回放时把曲线横轴冻结住的参考时刻（nil = 正常实时滚动）。
    ///
    /// 回放不再把播放样本喂给分析器，所以曲线不能继续按墙钟滚动——
    /// 否则旧曲线很快滚出窗口，屏幕上就什么都没了。
    private(set) var replayFreezeNs: Int64?

    /// 上一次回放用的曲线快照。
    ///
    /// 回放结束后实时分析会继续（而且重建引擎时历史会被清掉），
    /// 不能只保留录音环里的音频——否则再点回放就只有声音、没有曲线。
    /// 重复回放时复用这份快照，等实时监听出现新的有声曲线再替换。
    private(set) var replayCurvePoints: [CurvePoint] = []

    /// 上一次回放曲线快照对应的横轴右端时刻。
    private var replayCurveAnchorNs: Int64 = 0

    /// 抓取曲线快照时，实时分析历史走到了哪里。
    private var replayCurveSourceLatestNs: Int64 = 0

    /// 这份**快照**本身的数据时刻（快照里最后一个点的时刻）。
    ///
    /// 跟 [replayCurveSourceLatestNs]（上一次回放时的实时时刻）不是一回事 ——
    /// 复用快照时要把快照挪到当前位置，挪多远得按它自己的源时刻算。
    private var replayCurveSnapshotLatestNs: Int64 = 0

    #if DEBUG
    /// 锚点那一瞬的实时轴（端到端测试用；0 = 没回放过）。
    private(set) var replayAnchorLiveAxisNs: Int64 = 0
    #endif

    /// 抓取快照时的窗口长度；窗口设置变了就不能复用旧快照。
    private var replayCurveWindowSeconds: Int = 0

    /// 回放期间暂停显示时间轴后累计的平移量（纳秒）。
    ///
    /// 回放结束后实时分析恢复，但墙钟已经过去了回放时长；新样本和
    /// 曲线横轴都减去这个值，画面才能从冻结处接着走、而不是整体左跳。
    /// 显示时间轴的累计平移量（**诊断用**）。
    ///
    /// 界面画曲线时读的是 [curveTimeline] 里的实时值（绘制那一刻现取）——
    /// 这个 @Published 落后一帧，只用来显示/诊断。
    @Published private(set) var curveTimeShiftNs: Int64 = 0

    /// 曲线显示时间轴的状态（平移量 / 冻结锚点 / 待接续的冻结点）。
    ///
    /// 音频线程写、界面读 —— 所以是**带锁的盒子**，不是 @Published，
    /// 也不是几个裸变量（跨线程写就是数据竞争）。
    /// 见 [CurveTimelineBox] 的说明。
    nonisolated let curveTimeline = CurveTimelineBox()

    /// 上一次采集块看到的「是否挂起」。
    ///
    /// **只在音频线程里读写**（`handleSamples`），所以不需要加锁。
    /// 它的作用是**检测跳变**：挂起 → 恢复的那一刻，曲线要接回冻结点。
    nonisolated(unsafe) private var lastAnalysisSuspended = false

    /// 采集/回放/停止等用户意图的代次。
    ///
    /// 路由变化后的重启在后台慢跑，期间用户可能按了停止、开始或回放。
    /// 每次意图变化都 `bump()` 一下；后台任务在操作引擎前和发布状态前
    /// 都要检查自己捕获的代次是否仍是当前值，过期就彻底放弃。
    nonisolated let captureGeneration = CaptureGeneration()

    /// 回放播放进度（0...1）。由 30 Hz 的界面刷新从播放器取实际播放位置。
    @Published private(set) var replayProgress: Double = 0

    /// 游标在绘图区中的起点（0...1）。实际只录到 9.13 秒而窗口是 10 秒时，
    /// 冻结曲线只占右边 91.3%，游标必须从曲线起点开始。
    @Published private(set) var replayCursorStart: Double = 0

    /// 回放按钮是否可用（有没有录到声音）。
    @Published private(set) var canReplay: Bool = false

    // MARK: 设置

    /// 显示窗口（秒）。
    @Published var windowSeconds: Int = 10 {
        didSet {
            // Kotlin 的 Int 在 Swift 侧是 Int32。
            analyzer.windowSeconds = Int32(windowSeconds)
            updateCurvePointCount()
            Prefs.setWindowSeconds(windowSeconds)
        }
    }

    /// 设置面板是否在前台。
    ///
    /// ## 为什么要有这个标志
    ///
    /// `SettingsSheet` 也是 `@ObservedObject model` —— 只要模型里的读数
    /// `@Published` 每 1/30 秒变一次，整个面板就要跟着重画一次。
    /// 面板里的分段控件（回放窗口 10/20/30）在这种高频重画里会**漏掉点击**
    ///（真机反馈：有时候点了切不过去）。
    ///
    /// 面板盖住主界面的时候，背后的读数和曲线本来也看不见，所以面板打开期间
    /// 直接跳过读数发布（回放状态的收尾对账还要继续，见 `refreshReadouts`），
    /// 关掉面板后下一拍自动恢复。
    private var isSettingsSheetPresented = false

    /// 设置面板出现 / 消失时由 `SettingsSheet` 调用。
    func setSettingsSheetPresented(_ presented: Bool) {
        isSettingsSheetPresented = presented
    }

    /// 外观。
    @Published var themeMode: ThemeMode = ThemeMode(rawValue: Prefs.themeRaw() ?? "system") ?? .system {
        didSet { Prefs.setThemeRaw(themeMode.rawValue) }
    }

    /// **系统**当前的配色方案（深 / 浅）。
    ///
    /// ## 它只是「一个信号」
    ///
    /// 系统外观变了 → 系统会给 App 发通知 → 这里更新 →
    /// 依赖它的界面重画。
    ///
    /// **不要拿它当「系统现在是什么」的答案** ——
    /// 强制深/浅色时它会过期（见 [currentSystemScheme]）。
    @Published private(set) var systemScheme: ColorScheme

    /// 更新系统配色（由 `SystemSchemeWatcher` 调用）。
    ///
    /// 单独一个方法，而不是把 setter 放开 ——
    /// 这样「谁在改系统配色」只有一处。
    func updateSystemScheme(_ scheme: ColorScheme) {
        guard scheme != systemScheme else { return }
        systemScheme = scheme
    }

    /// **系统现在**是什么配色（深 / 浅）。
    ///
    /// ## 为什么必须从 `UIScreen` 读
    ///
    /// SwiftUI 环境里的 `colorScheme` **会被 App 自己的覆盖污染**：
    /// 强制深色时，App 里所有地方读到的都是「深」——
    /// 包括那些「本该读到系统值」的地方。
    ///
    /// 实测（强制深色、系统是浅色时）：
    ///
    /// | 来源 | 读到的 |
    /// |---|---|
    /// | `UITraitCollection.current` | 深 ← 被污染 |
    /// | `@Environment(\.colorScheme)` | 深 ← 被污染 |
    /// | **`UIScreen.main.traitCollection`** | **浅 ✓ 系统的真值** |
    ///
    /// 屏幕的 trait 不受 App 的覆盖影响，所以只有它靠得住。
    static func currentSystemScheme() -> ColorScheme {
        UIScreen.main.traitCollection.userInterfaceStyle == .dark ? .dark : .light
    }

    /// 主界面用的配色方案。
    ///
    /// ## 「跟随系统」为什么是 `nil`
    ///
    /// `nil` = **不施加覆盖** = 让系统说话。
    ///
    /// 这一条很关键：如果这里也给一个具体的值（浅/深），
    /// App 就把外观**钉死**了 —— 系统再变，App 收不到通知，
    /// 「跟随系统」就名存实亡。
    ///
    /// （覆盖会污染整个 App 的环境，连「系统是什么」都读不出来。）
    var rootScheme: ColorScheme? {
        switch themeMode {
        case .system: return nil
        case .light: return .light
        case .dark: return .dark
        }
    }

    /// 设置面板用的配色方案（**永远是具体的深/浅**）。
    ///
    /// ## 为什么不能是 `nil`
    ///
    /// sheet 会在自己弹出的时候把环境「拍个快照」。
    /// 撤掉覆盖（`nil`）**不会**让它重新读一次环境 ——
    /// 实测「深色 → 跟随系统」时，主界面变回浅色了，
    /// **面板却卡在深色**。
    ///
    /// 所以面板这里永远给**具体的值**：
    /// 「跟随系统」就等于「系统现在这个具体的深/浅」。
    var sheetScheme: ColorScheme {
        switch themeMode {
        case .system: return PinkVoiceModel.currentSystemScheme()
        case .light: return .light
        case .dark: return .dark
        }
    }

    /// 频率范围下限（Hz）。
    /// 默认频率范围。
    ///
    /// ## 和 Android 保持一致
    ///
    /// 以前这里是 80–270，和 Android 的 `rememberFrequencyRange(defaultMin, defaultMax)`
    /// （80f / 270f）**一样**；后来 iOS 这边先改成了 90–280，
    /// Android 那边还是老值，两端的默认视野差了一档。
    ///
    /// 现在两端都是 **90–300** —— 同一段录音在两个手机上看起来一样。
    /// 要改的话改 `FrequencyRange.kt` 的默认参数。
    ///
    /// 这几个数字以前在界面里抄了 5 份（复位、判「有没有改过」、持久化默认值……），
    /// 任何一处改漏都会让「复位」和「改过没有」对不上。现在只有这一份。
    static let defaultRangeMin: Double = 90
    static let defaultRangeMax: Double = 300

    @Published var rangeMin: Double = PinkVoiceModel.defaultRangeMin {
        didSet { Prefs.setRangeMin(rangeMin) }
    }

    /// 频率范围上限（Hz）。
    @Published var rangeMax: Double = PinkVoiceModel.defaultRangeMax {
        didSet { Prefs.setRangeMax(rangeMax) }
    }

    /// 最小跨度（对数空间，≈ 1.22 倍 = 约 3.5 个半音）。
    static let minLogSpan: Double = 0.2

    /// 按**对数空间**平移（保持视觉跨度不变）。
    ///
    /// ## 为什么必须在对数空间
    ///
    /// 频率轴是**对数**的（人耳对音高是等比感知）。
    /// 之前是直接给上下限加一个固定的 Hz 值（`高度 × 0.4`）——
    /// 跨度不变的线性平移，落在对数轴上等价于**改变了缩放级别**：
    /// 90–300 往上拖 100 pt 会变成 41–232，看起来是"放大了"而不是"平移了"。
    ///
    /// Android 一直是在对数空间平移的（`FrequencyRange.pan`），
    /// 这里对齐。
    func panRange(deltaY: Double, height: Double) {
        guard height > 0, deltaY != 0 else { return }
        var lo = log(rangeMin)
        var hi = log(rangeMax)
        let span = hi - lo
        let delta = deltaY * span / height
        lo += delta
        hi += delta
        applyLogRange(lo, hi, span: span)
    }

    /// 捏合缩放（`scale > 1` 放大，看得更细）。
    func zoomRange(scale: Double) {
        guard scale > 0 else { return }
        var lo = log(rangeMin)
        var hi = log(rangeMax)
        let center = (lo + hi) / 2
        var span = (hi - lo) / scale
        span = min(max(span, PinkVoiceModel.minLogSpan), maxLogSpan())
        lo = center - span / 2
        hi = center + span / 2
        applyLogRange(lo, hi, span: span)
    }

    /// 整个可用的对数跨度。
    private func maxLogSpan() -> Double {
        log(Prefs.maxRangeHz) - log(Prefs.minRangeHz)
    }

    /// 把对数范围夹回合法区间（不改变跨度）。
    private func applyLogRange(_ newLo: Double, _ newHi: Double, span: Double) {
        let lo = log(Prefs.minRangeHz)
        let hi = log(Prefs.maxRangeHz)
        var a = newLo
        var b = newHi
        if b - a < PinkVoiceModel.minLogSpan {
            // 太窄：以中心为轴撑到最小跨度。
            let center = (a + b) / 2
            a = center - PinkVoiceModel.minLogSpan / 2
            b = center + PinkVoiceModel.minLogSpan / 2
        }
        if a < lo { a = lo; b = lo + span }
        if b > hi { b = hi; a = hi - span }
        rangeMin = exp(a)
        rangeMax = exp(b)
    }

    /// 频率范围（供曲线视图用）。
    var frequencyRange: ClosedRange<Double> {
        let lo = min(rangeMin, rangeMax)
        let hi = max(rangeMin, rangeMax)
        return lo...max(hi, lo + 1)
    }

    /// 按「窗口长度 × 帧率」算曲线要多少个点。
    ///
    /// ## 为什么不能写死
    ///
    /// YIN 每秒出 62.5 帧（16 kHz ÷ 256 跳距）。
    /// 10 秒窗口就是 625 个点 —— 只给 240 个的话，
    /// 曲线只覆盖最近 **3.8 秒**，左边一大片是空的，
    /// 看起来像「数据丢了」。
    ///
    /// 多留 8 个点的余量：分析帧偶尔会丢一帧（切页、暂停），
    /// 留点余量就不会把最左边那一小段切掉。
    private func updateCurvePointCount() {
        // **帧率是 62.5，不是 62**。
        //
        // 核心的 `framesPerSecond` 是 `sampleRate / hopSize` 的 Int 除法
        // （16000 / 256 = 62，真值 62.5）。用它算点数的话：
        //   62 × 30 + 8 = 1868，而 30 秒窗口有 1875 帧
        // → 最左边少 7 个点（约 110 ms）。Android 用固定 4096 缓冲不受影响，
        // 于是 30 秒档两端曲线覆盖的时间跨度不一样。
        //
        // 这里按 62.5 算（YIN 的 hop 是 16 ms，1 / 0.016 = 62.5），
        // 再垫 8 个点余量。
        let framesPerSecond = analyzer.frameRateHz
        let needed = Int((Double(windowSeconds) * framesPerSecond).rounded(.up)) + 8
        analyzer.curvePoints = Int32(needed)
    }

    /// 频率 → 音名。
    ///
    /// 走共享核心的 `PitchMath` —— 和 Android 同一份实现，
    /// 所以「平均音高」这一格的音名两端一定一致。
    func noteName(for hz: Double) -> String {
        analyzer.noteName(hz: hz)
    }

    /// 中性区下界（Hz，含）。以下仍是男声参考区。
    ///
    /// 取自共享核心的 `VoiceBands.TRANSITION_START_HZ` —— 曲线画色带、
    /// 读数上色都用这一个数，不会再出现「曲线说灰色、读数说蓝色」。
    var transitionBandStartHz: Double {
        analyzer.transitionBandStartHz
    }

    /// 女声区下界（Hz，含）。以下到中性区下界之间是中性区。
    ///
    /// 同样取自共享核心的 `VoiceBands.FEMALE_START_HZ`。
    var femaleBandStartHz: Double {
        analyzer.femaleBandStartHz
    }

    /// 背景渐变的可见下界（Hz）。= 160，比判定边界各外扩 5 Hz。
    var transitionGradientStartHz: Double {
        analyzer.transitionGradientStartHz
    }

    /// 背景渐变的可见上界（Hz）。= 190。
    var transitionGradientEndHz: Double {
        analyzer.transitionGradientEndHz
    }

    /// 采集 + 播放的固有延迟（毫秒）—— **估计值**。
    ///
    /// iOS 拿不到 Android 那种实测延迟，所以界面必须标「估计」。
    var estimatedLatencyMs: Double {
        AudioSession.estimatedLatencyMs
    }

    /// 窗口的秒数。
    var windowSecondsDouble: Double { Double(windowSeconds) }

    /// **输出延迟**补偿（纳秒）—— 让横轴的右边界对应「**你现在听到**」的那一刻。
    ///
    /// ## 为什么
    ///
    /// Android 那边一直有这个补偿（`autoOffsetMs`，
    /// 蓝牙实测额外 378~410 ms），iOS 这边以前**完全没有** ——
    /// `AudioSession.estimatedLatencyMs` 算了但没人用。
    ///
    /// 后果：蓝牙耳机下，曲线比听到的声音**早** 300~400 ms ——
    /// 唱的时候会觉得曲线「抢跑」。
    ///
    /// ## 只减输出延迟，不减输入延迟
    ///
    /// 输入那一侧已经算过了：点的时刻来自采集时刻（`captureTimeNs`），
    /// 采集时刻本身就是「麦克风收到声音」的时刻；
    /// 输出延迟则是「写进去到耳朵听见」的那一段。
    ///
    /// ## 只动**轴**，不动点
    ///
    /// 轴 = 墙钟 − 平移量 − 输出延迟；
    /// 点的显示时刻 = 数据时刻 − 平移量（**不减**输出延迟）。
    ///
    /// 两者都减平移量 → 相对位置不变；
    /// 只轴减输出延迟 → 整条曲线相对右边界往左挪，
    /// 挪的量正好是「声音还在路上」的那一段。
    ///
    /// ## 必须**锁值**，不能实时读
    ///
    /// `AVAudioSession.outputLatency` 在**会话模式切换**时会大变：
    /// 录音模式（`.playAndRecord`）实测 10 ms，
    /// 播放模式（`.playback`，回放时）实测 **333 ms**。
    ///
    /// 实时读的话，曲线会在切模式的那一刻**整条跳一截**。
    /// 所以只在**开始监听**（会话刚配好、还是录音模式）时测一次，
    /// 之后一直用这个值；路由变了（重新配置会话）才重测。
    ///
    /// `nonisolated`：采集线程（冻结锚点）也要用这个值。
    nonisolated var curveOutputOffsetNs: Int64 {
        curveTimeline.outputOffset
    }

    /// 重新测一次输出延迟（会话配好之后调用）。
    private func latchOutputLatency() {
        let value = Int64(AudioSession.outputLatencyMs * 1_000_000)
        curveTimeline.setOutputOffset(value)
        #if DEBUG
        NSLog("[PVDiag] output latency latched = %.1f ms",
              Double(value) / 1e6)
        #endif
    }

    // MARK: 钢琴参考音

    /// 正在播钢琴参考音的**截止时刻**。
    ///
    /// 用来判断「这个音是不是已经放完了」——
    /// 连点两个音时，后一个会把前一个的恢复定时器作废。
    private var referenceNoteUntil: Date?

    /// 这次参考音是不是借了媒体播放通道（.playback）—— 扬声器 / 有线时用。
    ///
    /// 监听中的 `.playAndRecord` + `.voiceChat` 走的是通话音量曲线，
    /// 同一格音量比媒体播放低 6~10 dB。钢琴参考音播放的这几秒本来就要
    /// 停掉分析，干脆和回放一样临时切成 `.playback`，播完再重建采集。
    private var referenceNoteUsesMediaPath = false

    /// 播一个钢琴参考音（用户点了曲线左边的音名）。
    ///
    /// ## 为什么要停掉音高分析
    ///
    /// 扬声器放出来的钢琴声会被麦克风收回去 ——
    /// 曲线上会出现钢琴的音高轨迹，和用户自己的声音混在一起。
    /// 更糟的是钢琴的基频很弱、泛音比基频响（见 `technical-notes`），
    /// 检测器可能报出**高八度**的音 —— 曲线上冒出一个根本不存在的音。
    ///
    /// 所以弹的时候挂起分析：画面冻结在弹之前那一帧，弹完自动恢复
    /// （中间那段是干净的空档）。
    ///
    /// 和 Android 的 `VoiceEngine.referenceNotePlaying` 同一套做法。
    func playPianoNote(midi: Int32) {
        guard PianoNotes.shared.isAvailable(midi: midi) else { return }

        // 蓝牙时保留 .playAndRecord：蓝牙耳机切到 .playback 会改走 A2DP 的
        // 媒体音量，和通话音量是两套（回放那边踩过）。扬声器 / 有线才走
        // 临时媒体通道。
        let useMediaPath = state.isRunning
            && output.kind != .bluetooth
            && !isReplaying
            && !isRestartingCapture
            && !referenceNoteUsesMediaPath
        if useMediaPath {
            // 切会话类别会发路由变化通知 —— 先立 flag，别让观察者又去重启采集。
            captureGeneration.bump()
            routeRestartWorkItem?.cancel()
            routeRestartWorkItem = nil
            engine.stop()
            referenceNoteUsesMediaPath = true
            AudioSession.configureForPlayback()
        }

        let durationMs = PianoPlayer.shared.play(
            midi: midi,
            sessionHeldByCaller: state.isRunning
        )
        guard durationMs > 0 else {
            // 极少数情况（包缺文件）切了通道却没播出来：立刻还原采集中。
            if useMediaPath {
                referenceNoteUsesMediaPath = false
                restartCapture(reconfigureSession: true, preserveHistory: true)
            }
            return
        }

        analyzer.suspended = true
        // 冻结期间曲线的横轴右边界要**钉住** —— 墙钟一直在走，
        // 不钉住的话冻结的曲线会一直往左滑（看着像「曲线没停住」）。
        //
        // **谁钉**：
        // - 采集还开着（蓝牙）：**音频线程**在检测到挂起跳变时钉
        //   （见 `handleSamples`）—— 那边才知道确切时刻。
        // - 采集停着（扬声器 / 有线，借了媒体通道）：音频线程根本不会跑，
        //   只能**主线程**钉。
        if referenceNoteUsesMediaPath {
            curveTimeline.setFreezeAnchor(AudioEngine.nowNs() - curveTimeline.shift)
        }
        let until = Date().addingTimeInterval(Double(durationMs) / 1000.0)
        referenceNoteUntil = until

        #if DEBUG
        // —— 诊断：冻结到底生效没有 ——
        //
        // `latestTimeNs` 是**最后一条写进历史的帧的时刻**。
        // 挂起期间它应该**不动** —— 动了就说明曲线没冻住。
        print("[PVDiag] note start midi=\(midi) dur=\(durationMs)ms latest=\(analyzer.latestTimeNs()) running=\(state.isRunning) output=\(output.kind) mediaPath=\(referenceNoteUsesMediaPath)")
        #endif

        Task { @MainActor [weak self] in
            try? await Task.sleep(nanoseconds: UInt64(durationMs) * 1_000_000)
            guard let self else { return }
            // 期间又弹了新的音 → 那个音的定时器管恢复，这里别插手。
            if self.referenceNoteUntil == until {
                // 恢复后把显示时间轴接回冻结点：曲线从停住的地方接着滚，
                // 而不是跳到右边、中间留一段空白。
                //
                // 挂起期间不写历史 → `analyzer.latestTimeNs()` 停在冻结那一刻；
                // 但墙钟还在走，不扣掉这段时间的话，恢复后的新帧会比冻结点
                // 晚整整一段（弹参考音是 0.7 s），曲线就跳走了。
                let usesMediaPath = self.referenceNoteUsesMediaPath
                // **只记冻结点，不算平移量。**
                //
                // 平移量由**采集线程**算（见 `handleSamples`）——
                // 只有它知道「下一块采集数据的确切时刻」，
                // 而这个时刻正是平移量的基准。
                //
                // 扬声器 / 有线那条路（借了媒体通道）尤其重要：
                // 采集在弹音期间是**停着**的，恢复时还要重建引擎
                // （真机实测要几百毫秒）。主线程算的话，
                // 基准时刻取的是「解封的那一刻」，
                // 而第一块数据要晚几百毫秒才来 → 曲线会往前跳那一段。
                //
                // 所以两条路统一：**主线程记冻结点，采集线程算平移量。**
                // （跟 Android 一样：待接续的冻结点由两边喂，
                //  平移量统一在采集循环里算。）
                if usesMediaPath {
                    // 采集停着 —— 音频线程要等**采集重启后的第一块**数据
                    // 才会算平移量（它才知道那一刻的确切时刻）。
                    // 所以这里只**记冻结点**，不算平移量。
                    let frozenAt = self.analyzer.latestTimeNs()
                    if frozenAt > 0 {
                        self.curveTimeline.setPendingShiftSource(frozenAt)
                    } else {
                        // 没有冻结点（历史还是空的）—— 没有平移量要算，
                        // 锚点直接放开，**别把曲线永久冻住**。
                        self.curveTimeline.setFreezeAnchor(nil)
                    }
                }
                // 蓝牙路径：锚点的钉住和放开都在**音频线程**里做
                // （见 `handleSamples`）—— 主线程插手就会跟它抢。
                self.analyzer.suspended = false
                self.referenceNoteUntil = nil
                #if DEBUG
                print("[PVDiag] note end mediaPath=\(usesMediaPath) shift=\(self.curveTimeline.shift) now=\(AudioEngine.nowNs())")
                #endif
                if usesMediaPath {
                    self.referenceNoteUsesMediaPath = false
                    // 和回放结束一样：先把会话配置回录音通道，再重建采集。
                    self.restartCapture(reconfigureSession: true, preserveHistory: true)
                }
            }
        }
    }

    // MARK: 生命周期

    #if DEBUG
    /// 调试用的自动操作（命令行触发）。
    ///
    /// ## 用法
    ///
    ///     # 启动后自动弹一个参考音（会**自动开始监听**）
    ///     xcrun devicectl device process launch --device <udid> --console \
    ///         com.vera.pinkvoice -- -PVDebugAutoNote 60
    ///
    ///     # 自动连播两次回放（第二次游标不对就是它查出来的）
    ///     xcrun devicectl device process launch --device <udid> --console \
    ///         com.vera.pinkvoice -- -PVDebugAutoReplay
    ///
    /// 之前只能靠手点 —— 改一版就要重装一次，
    /// 而且「点在哪」「点的时机」每次都不一样，没法复现。
    private func runDebugHarnessIfRequested() {
        let args = ProcessInfo.processInfo.arguments
        // —— 调试用：`-PVDebugAutoNote <midi>` → 启动 1.5 秒后自动弹一个参考音 ——
        //
        // 有了它就能从命令行复现「弹参考音」这条路径：
        //
        //     xcrun devicectl device process launch --device <udid> \
        //         --console com.vera.pinkvoice -PVDebugAutoNote 60
        //
        // 之前只能靠手点 —— 改一版就要重新装一次，
        // 而且「点在哪」「点的时机」每次都不一样，没法复现。
        if let i = args.firstIndex(of: "-PVDebugFreeze"), i + 1 < args.count,
           let seconds = Double(args[i + 1]) {
            // 把分析挂起 N 秒（**不放音**）—— 用来在模拟器/真机上
            // 观察「冻结期间曲线到底动不动」：
            //
            //     ... -- -PVDebugFreeze 8
            //
            // 然后在冻结期间连拍几张，看曲线是不是一模一样。
            Task { @MainActor [weak self] in
                try? await Task.sleep(nanoseconds: 3_000_000_000)
                self?.start()
                try? await Task.sleep(nanoseconds: 2_000_000_000)
                print("[PVDiag] freeze for \(seconds)s")
                self?.analyzer.suspended = true
                self?.curveTimeline.setFreezeAnchor(
                    AudioEngine.nowNs() - (self?.curveTimeline.shift ?? 0)
                )
                try? await Task.sleep(nanoseconds: UInt64(seconds * 1_000_000_000))
                self?.analyzer.suspended = false
                print("[PVDiag] freeze over")
            }
        }
        if let i = args.firstIndex(of: "-PVE2E"), i + 1 < args.count {
            let spec = args[i + 1]
            let scenario = spec.contains("scenario=")
                ? String(spec.dropFirst("scenario=".count))
                : spec
            Task { @MainActor [weak self] in
                guard let self else { return }
                _ = await E2E.run(scenario: scenario, model: self)
            }
        }
        if args.contains("-PVDebugAutoReplay") {
            // 自动连播**两次**回放 —— 第二次游标位置不对就是这里查出来的。
            Task { @MainActor [weak self] in
                try? await Task.sleep(nanoseconds: 3_000_000_000)
                self?.start()
                try? await Task.sleep(nanoseconds: 4_000_000_000)
                print("[PVDiag] replay #1 -> \(self?.startReplay() ?? false)")
                try? await Task.sleep(nanoseconds: 9_000_000_000)
                print("[PVDiag] replay #2 -> \(self?.startReplay() ?? false)")
                try? await Task.sleep(nanoseconds: 3_000_000_000)
                print("[PVDiag] cursorStart=\(self?.replayCursorStart ?? -1) " +
                      "anchor=\(self?.replayFreezeNs ?? -1)")
            }
        }
        if let i = args.firstIndex(of: "-PVDebugAutoNote"), i + 1 < args.count,
           let midi = Int32(args[i + 1]) {
            Task { @MainActor [weak self] in
                try? await Task.sleep(nanoseconds: 1_000_000_000)
                print("[PVDiag] auto note midi=\(midi)")
                // **先开始监听** —— 不监听的话采集根本不跑，
                // 历史里一条记录都没有（「冻结」和「没数据」看起来一样）。
                self?.start()
                try? await Task.sleep(nanoseconds: 2_500_000_000)
                print("[PVDiag] state=\(self?.state.isRunning ?? false) output=\(self?.output.kind ?? .other)")
                self?.playPianoNote(midi: midi)
            }
        }
    }
    #endif

    init() {
        // 系统的初始配色。
        //
        // 真正的值由 `SystemSchemeWatcher` 在第一帧之前送来 ——
        // 这里只是给个起点，免得第一帧用的是错的。
        //
        // **必须最先赋值**：Swift 要求所有存储属性都初始化完
        // 才能访问 `self`（下面那几行要用 `self.windowSeconds`）。
        systemScheme = UITraitCollection.current.userInterfaceStyle == .dark ? .dark : .light

        let defaults = UserDefaults.standard
        windowSeconds = Prefs.windowSeconds(default: 10, in: defaults)
        // 持久化值可能被写坏（旧版本 / 外部写入）——
        // `Prefs.frequencyRange` 读的时候就地修好并写回去。
        let range = Prefs.frequencyRange(
            defaultMin: PinkVoiceModel.defaultRangeMin,
            defaultMax: PinkVoiceModel.defaultRangeMax,
            in: defaults
        )
        rangeMin = range.min
        rangeMax = range.max
        monitorVolume = Prefs.monitorVolume(
            default: PinkVoiceModel.defaultMonitorVolume,
            in: defaults
        )
        analyzer.windowSeconds = Int32(windowSeconds)
        updateCurvePointCount()

        engine.onSamples = { [weak self] samples, offset, count, timeNs in
            self?.handleSamples(samples, offset: offset, count: count, timeNs: timeNs)
        }

        #if DEBUG
        runDebugHarnessIfRequested()
        #endif

        engine.observeRouteChanges { [weak self] device in
            Task { @MainActor in
                guard let self else { return }
                // 旧的输出设备（下面 `self.output` 会被新的覆盖）——
                // 用来判断这次路由变化是不是真的换了设备。
                let previousOutput = self.output
                NSLog("[PVPerf] route change: applying (running=%@)", self.state.isRunning ? "Y" : "N")
                // 先立刻反映到界面（顶部芯片要马上变）。
                self.output = device

                // **输出设备真的切了（扬声器 ↔ 耳机 / 蓝牙）→ 清空回放缓存。**
                //
                // 回放缓存里录的是**旧路由**下的声音：外放时麦克风会收进扬声器的
                // 回声，切到耳机后再回放它，听到的就不是你刚刚的声音；反过来
                //（耳机 → 外放）也一样，旧路由下的内容不该从新路由放出来。
                //
                // 只比较 OutputDevice，并且两边都必须是已知设备：
                // - 回放开始 / 结束时切会话类别也会发路由变化通知，但输出设备没变
                //   （相等），不会误清 —— 否则连按两次回放，第二次就没东西可放；
                // - 会话刚切换的瞬间 `currentRoute.outputs` 可能是空的（→「未知」），
                //   那不是真的换了设备，跳过。
                if previousOutput != device,
                   previousOutput.kind != .other,
                   device.kind != .other {
                    self.engine.replay.core.clear()
                }

                // 插拔耳机要立刻反映到返听上：
                // 插上 → 自动开返听；拔掉 → 自动退回「仅监测」。
                // **回放期间一律不动采集**。
                //
                // 切到 `.playback` 本身就会触发路由变化通知 ——
                // 那时会话没有输入，重启采集必然报「采集设备不可用」
                //（真机实测：8 次重试全失败，然后弹错误）。
                // 回放结束后由 `stopReplay()` 负责把采集切回来。
                guard !self.isReplaying, !self.referenceNoteUsesMediaPath else { return }
                if self.state.isRunning {
                    // ## 路由变化的处理顺序（真机踩出来的）
                    //
                    // 三条都是实测结论：
                    //
                    // 1. **不要在停引擎之前动返听** —— `.voiceChat` + 切到 HFP 时，
                    //    先 `applyMonitoring()` 再 `engine.stop()` 会卡死；
                    // 2. **不要延后停引擎** —— 把 `engine.stop()` 放进后台重启里
                    //    同样会卡死；
                    // 3. **不要在这里 `deactivate()` + `configure()`** —— 也会卡死。
                    //
                    // 可靠的顺序只有一种：**立即同步停引擎**（这一步很快），
                    // 然后交给 `restartCapture` 在后台「重建 → 启动 → 恢复返听」。
                    // 返听由那次重建的收尾统一恢复，这里不要提前开。
                    if self.isRestartingCapture {
                        return
                    }

                    // 新的路由变化：让旧意图失效，再停引擎、防抖重启。
                    // 重启进行中产生的路由通知直接忽略（否则我们自己
                    // setActive / engine.start 发出的通知会触发重启死循环）。
                    self.captureGeneration.bump()
                    self.engine.stop()
                    self.scheduleCaptureRestart()
                }
            }
        }

        // **音频打断**（来电、闹钟、Siri、别的 App 抢麦）。
        //
        // ## 为什么必须处理
        //
        // 打断发生时系统会停掉 AVAudioEngine 的 IO，input tap 不再回调，
        // 于是曲线/读数/电平**全部冻结** —— 但 `state` 还是 `.running`，
        // 按钮还写着「停止监听」。用户以为自己在唱，其实什么都没录。
        //
        // Android 那边一直有处理（`ERROR_DEAD_OBJECT` → `fail(message)`），
        // iOS 之前**一条都没有**（全仓只有 routeChange）——
        // 这是「接个电话回来 App 就废了」的根源。
        observeInterruptions()
        refreshPermission()

        #if DEBUG
        // —— 诊断：这块屏到底给多少帧 ——
        //
        // ProMotion 机型要在 Info.plist 里声明
        // `CADisableMinimumFrameDurationOnPhone` 才允许跑 120 Hz；
        // 没声明、或者系统开了「限制帧速率」/低电量模式，
        // 这里读出来就只有 60。
        NSLog("[PVPerf] display maxFPS=%d promoKey=%@",
              UIScreen.main.maximumFramesPerSecond,
              String(describing: Bundle.main.object(
                  forInfoDictionaryKey: "CADisableMinimumFrameDurationOnPhone"
              )))
        #endif
    }

    /// 监听音频打断（来电 / Siri / 别的 App 抢麦）。
    private func observeInterruptions() {
        NotificationCenter.default.addObserver(
            forName: AVAudioSession.interruptionNotification,
            object: nil,
            queue: .main
        ) { [weak self] note in
            guard
                let raw = note.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt,
                let type = AVAudioSession.InterruptionType(rawValue: raw)
            else { return }

            Task { @MainActor in
                guard let self else { return }
                switch type {
                case .began:
                    // **把状态收干净**，不要停在「监听中」。
                    // 系统已经停了 IO，这里再 stop 只是收尾（幂等）。
                    let wasRunning = self.state.isRunning
                    self.captureGeneration.bump()
                    self.routeRestartWorkItem?.cancel()
                    self.routeRestartWorkItem = nil
                    self.engine.monitor.stop()
                    self.engine.stop()
                    AudioSession.deactivate()
                    self.stopRefreshTimer()
                    UIApplication.shared.isIdleTimerDisabled = false
                    if wasRunning {
                        self.state = .failed("音频被系统中断（来电或别的 App 占用了麦克风）")
                    }

                case .ended:
                    // 被打断的会话**不自动恢复** —— 恢复要重新配置会话、
                    // 重装 tap，而这一刻路由/权限可能还没结算好。
                    // 让用户自己点一次「开始监听」更可靠（也是 Android 的行为）。
                    //
                    // 但要把「可以重试」这个信息给出来：
                    if case .failed = self.state {
                        self.state = .idle
                    }

                @unknown default:
                    break
                }
            }
        }
    }

    /// 麦克风权限状态。
    enum MicPermissionState: Equatable {
        case unknown
        case granted
        case denied
    }

    /// 查一次麦克风权限。
    func refreshPermission() {
        switch AVAudioApplication.shared.recordPermission {
        case .granted:
            micPermission = .granted
        case .denied:
            micPermission = .denied
        case .undetermined:
            micPermission = .unknown
        @unknown default:
            micPermission = .unknown
        }
    }

    /// 申请麦克风权限。
    func requestPermission() {
        AVAudioApplication.requestRecordPermission { [weak self] granted in
            Task { @MainActor in
                self?.micPermission = granted ? .granted : .denied
            }
        }
    }

    // MARK: 监听

    /// 开始监听。
    func start() {
        guard !state.isRunning else { return }
        guard micPermission == .granted else {
            requestPermission()
            return
        }

        // 这是新的“当前采集意图”：让仍在后台跑的路由重启立刻过期。
        captureGeneration.bump()
        routeRestartWorkItem?.cancel()
        routeRestartWorkItem = nil

        do {
            try AudioSession.configure(allowBluetooth: true)
            // 输出延迟在**录音模式**下测 —— 会话刚配好，
            // 这时候读到的才是「返听/外放」那条路的延迟
            // （切到 `.playback` 再读会变成 333 ms，见 `latchOutputLatency`）。
            latchOutputLatency()
            analyzer.reset()
            // 同 `stop()`：历史清了，待接续的冻结点也得清。
            curveTimeline.reset()
            lastAnalysisSuspended = false
            replayCurvePoints = []
            replayCurveAnchorNs = 0
            replayCurveSourceLatestNs = 0
            replayCurveWindowSeconds = 0
            curveTimeShiftNs = 0
            replayCursorStart = 0
            // **每次开始监听都清空录音环**。
            //
            // 不清的话它会跨会话累积：上次唱的还留在里面，
            // 这次的回放窗口把两段都包进去 → 听起来像"放了两遍"。
            engine.replay.core.clear()
            try engine.start()
            output = engine.outputDevice
            // 设置要显式推一遍 ——
            // `@Published` 的初始赋值**不会**触发 didSet，
            // 所以不推的话，用户第一次听到的就是「没增强/没降噪」。
            pushMonitorSettings()
            applyMonitoring()
            state = .running
            // 练声时不能息屏 —— 息屏就看不到曲线了。
            UIApplication.shared.isIdleTimerDisabled = true
            startRefreshTimer()
        } catch {
            state = .failed(error.localizedDescription)
        }
    }

    /// 停止监听。
    func stop() {
        guard state.isRunning else { return }
        // 先让后台重启过期，再拆引擎。否则它稍后启动成功会把状态改回
        // `.running`，而这里的刷新定时器已经停了 —— 界面就永久冻住。
        captureGeneration.bump()
        routeRestartWorkItem?.cancel()
        routeRestartWorkItem = nil

        // 回放也要停 —— `engine.stop()` 里会做，这里显式写一遍意图。
        isReplaying = false
        referenceNoteUsesMediaPath = false
        replayFreezeNs = nil
        replayProgress = 0
        replayCurvePoints = []
        replayCurveAnchorNs = 0
        replayCurveSourceLatestNs = 0
        replayCurveSnapshotLatestNs = 0
        replayCurveWindowSeconds = 0
        curveTimeShiftNs = 0
        replayCursorStart = 0
        NSLog("[PVPerf] stop: monitor.stop begin")
        engine.monitor.stop()
        NSLog("[PVPerf] stop: monitor.stop done")
        NSLog("[PVPerf] stop: engine.stop begin")
        engine.stop()
        NSLog("[PVPerf] stop: engine.stop done")
        AudioSession.deactivate()
        UIApplication.shared.isIdleTimerDisabled = false
        stopRefreshTimer()
        state = .idle

        // **保留最后一帧**（曲线和读数都不清）。
        //
        // ## 为什么不清
        //
        // Android 那边是故意保留的：`VoiceEngine` 的注释写着
        // 「停止后读数归零会让人误以为出错」，`PitchCurve` 停机时
        // 还会补画最后一帧（`tick++`）。
        //
        // 用户点「停止」之后最常见的动作就是**回看刚才唱的那一段** ——
        // 清掉等于把结果扔了。清空的时机应该是**下一次开始监听**
        // （`start()` 里正在做 `analyzer.reset()`）。
        //
        // 只把「实时」相关的状态收掉：
        isReplaying = false
        displayCents = 0
        // 分析器整体复位（历史、跟踪器、抽取器）——
        // 放在这里而不是拖延到下次 start，避免「停止后历史还在长」的错觉。
        // 注意：`curvePoints` 是上面已经取好的快照，不受影响。
        analyzer.reset()
        // 挂起分析也要解除 —— 否则停止监听后分析还冻着，
        // 下次开始监听时曲线不动（Android 那边在 `stop()` 里也做同样的事）。
        analyzer.suspended = false
        referenceNoteUntil = nil
        // 待接续的冻结点也清掉 —— 历史已经清了，
        // 再拿它算平移量会把曲线整体推歪。
        curveTimeline.reset()
        lastAnalysisSuspended = false
    }

    /// 要不要返听。
    ///
    /// 跟耳机状态联动：没耳机就强制关掉。
    @Published var monitoringEnabled: Bool = true {
        didSet { applyMonitoring() }
    }

    /// 切到「仅监测」还是「监测 + 返听」。
    ///
    /// 没接耳机时**不能返听** —— 扬声器会把麦克风的声音再播回来，
    /// 形成啸叫，而且分析到的也是被延迟污染的声音。
    var canMonitor: Bool { output.canMonitor }

    /// 「有声」的电平门限（RMS）—— 来自共享核心，曲线与读数共用。
    var voicedMinRms: Double { analyzer.voicedMinRms }

    /// 「有声」的清晰度门槛 —— 同样来自共享核心。
    var voicedClarity: Double { analyzer.voicedClarity }

    /// 当前是不是「仅监测」模式。
    var isMonitorOnly: Bool { !canMonitor }

    /// 返听音量的默认值（增益 1.5 倍 = 界面上的 50%）。
    ///
    /// 为什么不是 100%，见下面 [monitorVolume] 的说明。
    static let defaultMonitorVolume: Double = VolumeScale.defaultGain

    /// 返听音量（**增益 1–4 倍**；界面上是 0–100% 的刻度）。
    ///
    /// 界面刻度和增益的换算见 [VolumeScale] ——
    /// 存的是增益，所以换刻度不用迁移用户的设置。
    ///
    /// ## 默认 150% 而不是 100%
    ///
    /// 电平现在完全由系统 AGC（`.voiceChat`）决定，它比之前
    /// 「我们的 AGC + RMS 归一化」那套低 3~6 dB —— 真机上
    /// 回放（尤其耳机）偏小。
    ///
    /// 默认给 +3.5 dB，滑块的上限还留 12 dB 余量。
    ///
    /// ## 要存下来
    ///
    /// 音量是**耳朵里的手感** —— 用户按自己的耳机调过一次，
    /// 下次开 App 不该又变回默认（和 Android 存「人声增强」是同一个道理）。
    @Published var monitorVolume: Double = PinkVoiceModel.defaultMonitorVolume {
        didSet {
            engine.monitor.volume = Float(monitorVolume)
            engine.replay.volume = Float(monitorVolume)
            Prefs.setMonitorVolume(monitorVolume)
        }
    }

    /// 降噪强度（0..1）—— **iOS 暂时不再使用**。
    ///
    /// iOS 用 `.voiceChat` 会话模式，系统已经做了降噪 + AGC；
    /// 我们再做一遍就是三套增益叠加（真机听感是「刺啦」的削波失真）。
    /// 保留这个属性只是为了让设置界面与 Android 的数据结构一致，
    /// 实际不再推给播放器 —— 见 `VoiceProcessingChain` 的说明。
    @Published var noiseReductionLevel: Double = PinkVoiceDefault.noiseLevel

    /// 人声增强强度（0..1）—— **iOS 暂时不再使用**（同上）。
    @Published var voiceEnhanceLevel: Double = 0.5

    /// 开始回放最近 [windowSeconds] 秒。
    ///
    /// - Returns: 没录到声音就放不了。
    @discardableResult
    func startReplay() -> Bool {
        // 路由重启还在后台操作引擎时别开始回放：即便有 lifecycle 锁，
        // 让两个状态机同时改会话/播放器也只会产生更难解释的中间状态。
        guard state.isRunning, !isRestartingCapture, !referenceNoteUsesMediaPath else {
            return false
        }

        // 回放期间禁止后台采集重启冒出来；让任何进行中的重启立即过期。
        captureGeneration.bump()

        // ## 先把「正在回放」立起来 —— **在动会话之前**
        //
        // 下面 `configureForPlayback()` 会切会话类别 → 系统发路由变化通知 →
        // 路由变化的处理里有一句 `guard !self.isReplaying else { return }`。
        //
        // 以前 `isReplaying = true` 是在函数**末尾**才置的，
        // 于是「切会话」引来的那条通知看到的是 `isReplaying == false` ——
        // 它就当成了「设备插拔」，去重启采集、重装 tap。
        //
        // **采集回来 = tap 又开始泵回放数据**（tap 一次要 4800 帧，
        // 定时器一次只要 1920），快照被吃快一倍多 → 回放提前结束、
        // 听起来像快进。真机抓到过：6.4 秒的快照只播了 3.46 秒。
        //
        // 提前置位顺带修掉另一个毛病：失败回滚路径上的 `stopReplay()`
        // 原本会因为 `isReplaying` 还是 false 而**直接返回**，
        // 什么都不会清理。
        // 回放结束后实时分析会继续，之前那 10 秒的曲线会滚走甚至被清掉。
        // ## 每次都抓**当前实时窗口**（跟 Android 一样）
        //
        // 以前 iOS 是「复用上次的快照，再把它平移回当前窗口」——
        // 那样点回放时画面会**跳一下**，而且第二次回放偏得更厉害
        // （平移量一次次累加）。
        //
        // Android 早就改成每次都抓当前窗口了：
        // 「不再复用旧快照再把它平移回当前窗口——那样点回放时画面会跳一下。
        //  当前窗口里原本就还留着刚才那段曲线（实时显示的时间轴已经扣掉过
        //  回放暂停的时长），抓它下来画面不动。」
        // ## 抓曲线快照 + 算锚点 —— **在采集停下的这一刻**
        //
        // 顺序很重要：下面切会话、重建引擎要花 ~500 ms（真机实测）。
        // 这段时间里**墙钟还在走、但采集已经停了** →
        // 如果锚点在这之后才算，实时轴会往前走 500 ms，
        // **曲线会整条滑过去再停住**（实测 543 ms）。
        //
        // 所以锚点必须在**采集刚停**的时候就算 (= 那一刻的实时轴)，
        // 这样画面**一点都不会滑**。
        //
        // 音频快照可以晚点取 —— 录音环里存的就是采集停下之前的那些音频，
        // 音频窗口和曲线窗口天然是同一段 ✓（游标才对得上）。
        //
        // 锚点 = **此刻的横轴右边界**，公式必须和视图的 `anchorNowNs()`、
        // 冻结锚点**一模一样**：`墙钟 − 平移量 − 输出延迟`。
        //
        // 以前这里用的是 `最新数据时刻 − 输出延迟`（**数据时间**）——
        // 和实时轴（**墙钟**）不是同一个口径，两个口径差着
        // 「采集管线延迟」（iOS 上 ~100 ms），于是**点回放时曲线会跳一截**。
        //
        // Android 那边没这个问题，是因为它的实时轴本来就是数据时间
        // （`latest − autoOffsetMs`）—— 两端的口径必须一样。
        //
        // **每次都抓当前实时窗口**（跟 Android 一样）——
        // 以前是「复用旧快照再平移回当前窗口」，点回放时画面会跳一下，
        // 而且第二次回放偏得更多（平移量一次次累加）。
        //
        // 当前窗口里本来就还留着刚才那段曲线
        // （实时显示的时间轴已经扣掉过回放暂停的时长），抓它下来画面不动。
        let latestNs = analyzer.latestTimeNs()
        let endNs = AudioEngine.nowNs() - curveTimeline.shift - curveOutputOffsetNs
        #if DEBUG
        // 锚点那一瞬的**实时轴** —— 端到端测试用它验证
        // 「冻结的轴 == 实时轴的同一套公式」（而不是别的口径）。
        replayAnchorLiveAxisNs = endNs
        #endif
        replayCurvePoints = curvePoints
        replayCurveAnchorNs = endNs
        // 冻结点 = 最后一个点的**显示时刻**（数据时间）——
        // 回放结束后算平移量要用它（不是墙钟锚点！）。
        replayCurveSnapshotLatestNs = latestNs
        replayCurveSourceLatestNs = latestNs
        replayCurveWindowSeconds = windowSeconds
        // **音频**也每次重新取（`reuseSnapshot: false`）——
        // Android 那边是同一套：「音频也按同一个窗口取，继续对得上」。
        // 以前 iOS 复用旧音频快照，但曲线已经挪到当前位置了 →
        // 游标画的位置和实际播的声音**不是同一段**。
        let freshCurve = true

        #if DEBUG
        NSLog("[PVDiag] replay anchor=%lld latestNs=%lld now=%lld outOff=%lld",
              endNs, latestNs, AudioEngine.nowNs(), curveOutputOffsetNs)
        #endif

        isReplaying = true
        // 从此刻起曲线冻结：回放的是原录音，不是重新分析出来的新曲线。
        replayFreezeNs = replayCurveAnchorNs
        replayProgress = 0

        // 待执行的采集重启也要取消 —— 它是「路由变了要重启采集」的防抖任务，
        // 在回放期间执行就等于把麦克风又请回来了。
        routeRestartWorkItem?.cancel()
        routeRestartWorkItem = nil

        // 回放前把录音环裁到显示窗口 —— 保证「回放 == 曲线上那一段」。
        engine.replay.core.trimRecording(seconds: Int32(windowSeconds))

        // ## 按输出分流 + **回放期间一律不采集**
        //
        // 分流解决**音量**，挂起采集解决**卡死**（两者缺一不可）：
        //
        // | 输出 | 链路 | 为什么 |
        // |---|---|---|
        // | 扬声器 / 有线 | `.playback` 媒体通道 | `.voiceChat` 给扬声器的输出增益明显偏低，外放又小又闷 |
        // | 蓝牙 | 留在 `.playAndRecord` | 通话音量和媒体音量是两套，切过去回放会莫名其妙变小 |
        //
        // 两种情况下都要把采集挂起/停掉：音频线程不再回调，
        // 就不可能和播放器抢锁（真机实测过「边采边放」的卡死）。
        // 回放不走实时那条路 —— 待接续的冻结点在这里没有意义，
        // 留着会被回放之后的第一块实时数据拿去算平移量（用错了冻结点）。
        curveTimeline.setPendingShiftSource(-1)
        let useMediaPath = (output.kind != .bluetooth)
        if useMediaPath {
            engine.stop()                      // 停引擎 + 摘 tap
            AudioSession.configureForPlayback()
            do {
                try engine.startPlaybackOnly()
            } catch {
                NSLog("[PVPerf] replay: playback engine failed: %@", "\(error)")
                stopReplay()
                state = .failed(error.localizedDescription)
                return false
            }
        } else {
            engine.monitor.stop()
            engine.suspendCapture()            // 只摘 tap，引擎继续跑输出
        }
        // 扬声器补偿：耳机听着「正合适」的时候，外放偏小。
        //
        // 手机**内置扬声器**的声压比耳机的同一副耳朵低一截
        // （同样数字电平下差 8–10 dB），所以外放要补 **3.5 倍（+11 dB）**。
        // 耳机 / 蓝牙路径**不补** —— 那里本来就合适。
        //
        // 倍数是按用户的耳朵定的：
        // 2.5 倍（+8 dB）时评价「差不多合适，稍微有点小」，
        // 于是再加 3 dB → 3.5 倍。
        //
        // 真机实测（iPhone 15 Pro Max / 外放 / 系统音量 0.55 / 滑块 100%）：
        //   录音快照 peak=0.0333 rms=0.0048（crest 16.7 dB）
        //   回放输出（2.5 倍时）outPeak 0.0029–0.0222、outRms −33…−50 dBFS
        // —— 回放是「录音原样 × 音量」，一点补偿都没有，
        // 正好差在扬声器那 8–10 dB 上。
        engine.replay.outputBoost = output.kind == .speaker ? 3.5 : 1

        #if DEBUG
        let session = AVAudioSession.sharedInstance()
        NSLog("[PVPerf] replay vol sys=%.2f player=%.2f mediaPath=%@ route=%@",
              session.outputVolume,
              engine.replay.volume,
              useMediaPath ? "Y" : "N",
              AudioSession.describeRoute())
        #endif

        guard engine.replay.start(
            seconds: windowSeconds,
            reuseSnapshot: !freshCurve
        ) else {
            NSLog("[PVPerf] replay: no data, rolling back")
            stopReplay()
            return false
        }
        // 游标从**窗口最左端**扫到最右端（Android：`plotLeft + plotWidth * progress`）——
        // 音频不足一个窗口时前面补静音（Android 的做法），游标从 0% 起。
        //
        // 以前 iOS 用 `replayCursorStart`（= 1 − 录音时长/窗口）从中间起扫，
        // 而音频是**完整窗口**（前面补静音）—— 两边对不上，游标就偏了。
        replayCursorStart = 0
        // 采集已挂起，没有 tap 驱动 → 用播放器自己的定时泵喂数据。
        engine.replay.beginAutoPump()
        return true
    }

    /// 停止回放（并把采集切回录音通道）。
    func stopReplay() {
        // 回放结束：把这段墙钟时间从显示时间轴里扣掉，曲线从冻结处续上。
        //
        // 冻结点用的是 `replayCurveSnapshotLatestNs`（**最后一个点的显示时刻**），
        // 不是墙钟锚点 `replayCurveAnchorNs` —— 后者是「横轴右边界」，
        // 拿它算平移量会把「输出延迟」也算进去，曲线会往回跳一截。
        //
        // 墙钟要**扣掉分析延迟**（48.7 ms），两边才同一个口径 ——
        // 否则恢复后的第一帧会比冻结点早一个延迟，曲线会往回跳一截。
        //
        // 公式和采集线程里的 `resumeShiftNs` 是同一个
        // （`墙钟 − 分析延迟 − 冻结点`）—— 两处必须一致。
        if isReplaying, replayCurveSnapshotLatestNs > 0 {
            let delayNs = Int64(analyzer.analysisDelayInputSamples)
                * 1_000_000_000 / Int64(AudioSession.sampleRate)
            let newShift = AudioEngine.nowNs() - delayNs - replayCurveSnapshotLatestNs
            #if DEBUG
            NSLog("[PVDiag] replay stop: now=%lld frozenAt=%lld delay=%lld newShift=%lld anchor=%lld",
                  AudioEngine.nowNs(), replayCurveSnapshotLatestNs, delayNs, newShift,
                  replayCurveAnchorNs)
            #endif
            // 一次做完：换平移量、清待接续、放开冻结锚点。
            curveTimeline.commitShift(newShift)
            curveTimeShiftNs = newShift
        }
        replayFreezeNs = nil
        replayProgress = 0
        replayCursorStart = 0
        guard isReplaying else { return }
        captureGeneration.bump()
        engine.replay.stop()
        isReplaying = false

        // 媒体通道进来的：会话是 `.playback`，要切回录音通道并重建采集；
        // 蓝牙路径只挂起了 tap，重装即可。
        if AudioSession.isPlaybackMode {
            restartCapture(reconfigureSession: true, preserveHistory: true)
        } else {
            do {
                try engine.resumeCapture()
                applyMonitoring()
            } catch {
                NSLog("[PVPerf] replay stop: resume capture failed: %@", "\(error)")
                restartCapture(reconfigureSession: true, preserveHistory: true)
            }
        }
    }

    /// 路由变化后，把采集**整个重启**一遍（防抖 0.3 秒）。
    ///
    /// ## 为什么必须重启
    ///
    /// 连蓝牙 / 插拔耳机时，系统会把音频引擎废掉 ——
    /// input tap 不再回调，界面看起来就是「卡住了」
    /// （曲线和读数冻在最后一帧，真机实测 `dataArrival=0.0Hz`）。
    ///
    /// 而且格式可能变了（蓝牙 HFP 是 24 kHz），
    /// 旧引擎还缓存着 48 kHz 的格式，直接重装 tap 会闪退
    /// （`Failed to create tap due to format mismatch`）——
    /// 所以走 `engine.rebuildEngine()` + `engine.start()` 这条完整路径。
    ///
    /// 防抖 0.3 秒：一次路由切换会连着来好几条通知，
    /// 每条都重启的话会把引擎反复拆装。
    private func scheduleCaptureRestart() {
        routeRestartWorkItem?.cancel()
        let item = DispatchWorkItem { [weak self] in
            // **保留历史**。
            //
            // 路由变了（比如弹参考音激活了蓝牙 A2DP 播放通道）要重建采集，
            // 但**历史里是用户刚唱的那段曲线** —— 抹掉它就：
            //
            // 1. 画面上刚才那段直接消失；
            // 2. 「从冻结点接着滚」没有冻结点可接（`latestTimeNs` 变成 0），
            //    曲线看起来就是「没冻住」。
            //
            // 真正该清空历史的是**用户主动停止**（`stop()` 里的
            // `analyzer.reset()`）；路由变化不是用户意图。
            self?.restartCapture(preserveHistory: true)
        }
        routeRestartWorkItem = item
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.3, execute: item)
    }

    private func restartCapture(
        reconfigureSession: Bool = false,
        preserveHistory: Bool = false
    ) {
        // 回放期间**不重启采集** ——
        //
        // 采集一回来，input tap 就又开始回调，而 tap 那边还有一条
        // 「泵回放数据」的路径（一次要 4800 帧）——
        // 两路一起吃快照，回放会快进、提前结束。
        //
        // （根因在 `startReplay` 里已经堵了：标志位提前置位 +
        // 取消待执行的重启。这里是兜底 —— 任何路径都不许在回放中重启采集。）
        guard !isReplaying else {
            NSLog("[PVPerf] restart capture skipped (replaying)")
            return
        }
        guard state.isRunning, !isRestartingCapture, !referenceNoteUsesMediaPath else { return }
        isRestartingCapture = true
        let generationBox = captureGeneration
        let generation = generationBox.current()
        NSLog("[PVPerf] restart capture (reconfigure=%@ preserveHistory=%@)",
              reconfigureSession ? "Y" : "N", preserveHistory ? "Y" : "N")

        // ## 为什么整段搬到后台队列
        //
        // 这一串 `AVAudioEngine` 操作原先在主线程上做，实测有两个问题：
        //
        // 1. **慢**：`deactivate` + `configure` 就 700 ms（已去掉）；
        // 2. **会死等**：路由刚变时渲染线程不响应，
        //    `engine.stop()` / `removeTap` 这类「同步等渲染线程」的调用
        //    能把主线程永久卡住（真机实测：监听中戴 AirPods 直接冻住，
        //    连日志都不再输出）。
        //
        // 放到后台串行队列之后：界面主线程**一秒都不会冻**，
        // 引擎那边就算卡住也只是这次切换失败，用户点一下停止再开始即可。
        let engine = self.engine
        let analyzer = self.analyzer
        let timeline = self.curveTimeline
        let t0 = DispatchTime.now().uptimeNanoseconds
        audioRestartQueue.async { [weak self] in
            // “代次仍有效”和“操作引擎”必须放在同一个 lifecycle 临界区里：
            // 如果只是在外面 check 一下，主线程可能在 check 和真正 rebuild/
            // installTap 之间把停止操作插进来。
            engine.withLifecycleLock {
                guard generationBox.isCurrent(generation) else { return }
                engine.stop()
                if reconfigureSession {
                    // 从 `.playback` 切回录音通道（回放结束后走这里）。
                    //
                    // **必须先 deactivate**：会话还处于激活状态时改类别，
                    // 系统的输入处理（`.measurement` 模式）不会真正生效 ——
                    // 真机实测：切回来后环境底噪的 rms 从 0.0003 跳到 0.0076
                    //（放大约 20 倍，说明系统 AGC 又开上了），
                    // 于是 100 Hz 嗡声越过门限被当成音高，读数全是错的。
                    AudioSession.deactivate()
                    try? AudioSession.configure(allowBluetooth: true)
                    // 会话重新配好了 → 输出延迟重新锁一次
                    // （回到录音模式，读到的才是「返听/外放」那条路）。
                    //
                    // ⚠️ 这里在**后台队列**上，不能直接碰主线程的状态 ——
                    // 输出延迟存进了 `curveTimeline`（带锁），所以安全。
                    let measured = Int64(AudioSession.outputLatencyMs * 1_000_000)
                    timeline.setOutputOffset(measured)
                    #if DEBUG
                    NSLog("[PVDiag] output latency latched = %.1f ms",
                          Double(measured) / 1e6)
                    #endif
                }
                engine.rebuildEngine()
                if preserveHistory {
                    // 回放结束后继续显示刚冻结的那段曲线，只清掉流式滤波/检测器
                    // 里的半帧；全部清空会把屏幕上刚恢复的曲线一起抹掉。
                    analyzer.resetStreaming()
                } else {
                    analyzer.reset()
                }
            }

            // **带重试**：刚切完会话时输入设备还没就绪
            //（`inputNumberOfChannels == 0`），立刻装 tap 会报
            //「采集设备不可用」。系统通常 100~300 ms 内就绪。
            var failure: String?
            var started = false
            for attempt in 0..<8 {
                guard generationBox.isCurrent(generation) else { break }
                do {
                    let launched = try engine.withLifecycleLock { () throws -> Bool in
                        guard generationBox.isCurrent(generation) else { return false }
                        try engine.start()
                        return true
                    }
                    if launched {
                        started = true
                    }
                    break
                } catch {
                    failure = error.localizedDescription
                    #if DEBUG
                    NSLog("[PVPerf] capture start attempt %d failed: %@",
                          attempt + 1, error.localizedDescription)
                    #endif
                    Thread.sleep(forTimeInterval: 0.1)
                }
            }
            let ms = Double(DispatchTime.now().uptimeNanoseconds - t0) / 1e6
            let failureMessage = started ? nil : failure
            Task { @MainActor in
                guard let self else { return }
                self.isRestartingCapture = false

                // 后台重启期间用户已经停止/开始/回放/打断：这次结果作废。
                // 尤其不能覆盖 `.idle` 或重新 applyMonitoring。
                guard self.captureGeneration.isCurrent(generation) else {
                    NSLog("[PVPerf] restart capture discarded (stale)")
                    return
                }
                guard self.state.isRunning, !self.isReplaying else { return }

                if let failure = failureMessage {
                    NSLog("[PVPerf] restart capture failed in %.0f ms: %@", ms, failure)
                    self.state = .failed(failure)
                } else {
                    NSLog("[PVPerf] restart capture done in %.0f ms", ms)
                    self.output = self.engine.outputDevice
                    self.pushMonitorSettings()
                    self.applyMonitoring()
                    self.state = .running
                }
            }
        }
    }

    /// 把设置推给播放器（重建引擎后要重新推一遍 —— 新实例没有这些值）。
    private func pushMonitorSettings() {
        engine.monitor.volume = Float(monitorVolume)
        engine.replay.volume = Float(monitorVolume)
        // 电平交给系统 AGC（`.voiceChat`）—— 我们不再做降噪/人声增强。
    }

    /// 把「有没有耳机」这个事实落实到返听开关上。
    private func applyMonitoring() {
        let want = monitoringEnabled && canMonitor
        NSLog("[PVPerf] applyMonitoring want=%@", want ? "Y" : "N")
        engine.monitoringEnabled = want
        if want {
            NSLog("[PVPerf] monitor.start begin")
            engine.monitor.start()
            NSLog("[PVPerf] monitor.start done")
        } else {
            NSLog("[PVPerf] monitor.stop begin")
            engine.monitor.stop()
            NSLog("[PVPerf] monitor.stop done")
        }
    }

    // MARK: 内部

    /// 采集回调（在音频线程上）。
    ///
    /// - Parameters:
    ///   - offset: 有效样本在 `samples` 里的起始下标
    ///     （硬件给的块比分析需要的大，会被切成小块分次送来）
    ///   - count: 有效样本数
    private nonisolated func handleSamples(
        _ samples: [Float],
        offset: Int,
        count: Int,
        timeNs: Int64
    ) {
        // **回放优先**：回放期间分析要看「正在播的那一段」，
        // 不是麦克风里的实时声音 —— 否则耳朵在听回放、眼睛看的是实时信号，
        // 两边对不上，回放就没有对比的意义了。
        //
        // （Android 版特意做过这件事，见 `VoiceEngine` 的回放支路。）
        let replaySamples = engine.replay.takeReplaySamples()
        let feed: [Float]
        let feedOffset: Int
        let feedCount: Int
        let isReplay: Bool
        if let replaySamples, replaySamples.count > 0 {
            feed = replaySamples.samples
            feedOffset = 0
            feedCount = replaySamples.count
            isReplay = true
        } else {
            // 共享核心的分析是**同步**的，必须在音频线程上做完
            // —— 放到别处会积压，延迟就上去了。
            feed = samples
            feedOffset = offset
            feedCount = count
            isReplay = false
        }

        // 灌给共享核心。
        //
        // 跨语言的成本：`KFloatArray.set(index:value:)` 传的是普通 C
        // `float`（不是装箱的 NSNumber），每次约 20 ns —— 48 kHz 下 0.2% CPU。
        // 数组复用，不每次分配。
        let kotlinArray = analyzerInput.buffer(count: feedCount)
        for i in 0..<feedCount {
            kotlinArray.set(index: Int32(i), value: feed[feedOffset + i])
        }


        // **减去分析支路的固有延迟**（≈48.7 ms）。
        //
        // 分析不是即时的：一块采集数据进来，
        // 要先过 FIR 抽取，再等 YIN 攒够一个窗口才出结果 ——
        // 这段时间里**声音已经过去了这么多**。
        //
        // 落库时不减的话，曲线上的时间戳就比真实声音晚 48.7 ms：
        // 唱的时候「嘴张开」和「曲线动起来」对不上，
        // 唱得越准越觉得慢半拍。
        //
        // Android 一直减（`VoiceEngine.captureLoop`：
        // `analysedFrame = totalRead - analysisDelayInputSamples`），
        // iOS 之前**没减** —— 真机上「滞后感」的来源。
        //
        // 只对**实时**支路减：回放支路的时间戳是另一套
        // （回放的对齐问题单独处理，见 `AudioEngine` 的回放说明）。
        let delayNs: Int64 = isReplay
            ? 0
            : Int64(analyzer.analysisDelayInputSamples) * 1_000_000_000
                / Int64(AudioSession.sampleRate)

        // —— 显示时间轴：挂起 → 恢复的接续 ——
        //
        // ## 为什么在**这里**（音频线程）算，而不在主线程
        //
        // Android 那边是在**采集循环**里检测「挂起 → 恢复」的跳变的
        // （`VoiceEngine.captureLoop`：`suspended != lastAnalysisSuspended`），
        // 本来就该一样 —— 两端的算法必须逐帧一致。
        //
        // 在主线程上算有两个问题，都会让曲线**接不上**：
        //
        // 1. **有缝**：主线程「解冻」和「改平移量」是两步，
        //    中间可能已经有一块数据进来了 —— 那一块会用**旧的平移量**写入，
        //    时间戳往前跳一大截；之后每一块（新平移量）都比它早，
        //    `PitchHistory.add` 的「时间必须递增」会把它们**全部拒收**
        //    → `latestTimeNs` 不再前进 → **曲线从此不动**。
        // 2. **时钟口径错**：平移量要用「已扣掉分析延迟」的时刻来算
        //    （Android 的 `captureNs` 就是那个口径），否则会多算一次延迟，
        //    恢复后第一帧比冻结点**早 48.7 ms** → 同样是时间倒退 → 一样接不上。
        //
        // 在这里算，两个问题一起没了：跳变检测、读冻结点、算平移量、
        // 写入历史，**全在同一个块里**。
        var displayShiftNs: Int64 = 0
        if !isReplay {
            // —— 挂起 / 恢复的接续，全在**采集线程**里做 ——
            //
            // Android 那边就是在采集循环里检测「挂起 → 恢复」的跳变的
            // （`VoiceEngine.captureLoop`：`suspended != lastAnalysisSuspended`），
            // 两端必须逐帧一致。
            //
            // **在主线程上做有两个问题**，都会让曲线接不上：
            //
            // 1. **有缝**：主线程「解冻」和「改平移量」是两步，
            //    中间可能已经有一块数据进来了 —— 那一块会用**旧的平移量**写入，
            //    时间戳往前跳一大截；之后每一块（新平移量）都比它早，
            //    `PitchHistory.add` 的「时间必须递增」会把它们**全部拒收**
            //    → `latestTimeNs` 不再前进 → **曲线从此不动**。
            // 2. **时钟口径错**：平移量要用「已扣掉分析延迟」的时刻来算
            //    （Android 的 `captureNs` 就是那个口径），否则会多算一次延迟，
            //    恢复后第一帧比冻结点**早 48.7 ms** → 同样是时间倒退 → 一样接不上。
            //
            // 在这里算，两个问题一起没了：跳变检测、读冻结点、算平移量、
            // 写入历史，**全在同一个块里**。

            let suspended = analyzer.suspended
            if suspended != lastAnalysisSuspended {
                lastAnalysisSuspended = suspended
                if suspended {
                    // 挂起：**钉住**横轴的右边界 —— 冻结期间曲线就停在这里，
                    // 不跟着墙钟往左滑（看着像「曲线没停住」）。
                    // 用墙钟口径（`now - shift`），跟冻结前连续，不会跳。
                    // 公式必须和视图的 `anchorNowNs()` **一模一样** ——
                    // 冻结点就是「冻结那一刻的横轴右边界」。
                    let anchor = AudioEngine.nowNs() - curveTimeline.shift
                        - curveOutputOffsetNs
                    curveTimeline.setFreezeAnchor(anchor)
                    #if DEBUG
                    NSLog("[PVDiag] freeze pinned at %lld", anchor)
                    #endif
                } else {
                    // 恢复：冻结点 = 最后一条写进历史的帧的时刻（显示时刻）。
                    // **必须在这一块写入之前读** —— 所以放在 `submit` 前面。
                    let frozenAt = analyzer.latestTimeNs()
                    if frozenAt > 0 {
                        curveTimeline.setPendingShiftSource(frozenAt)
                    } else {
                        // 没有冻结点（历史是空的）—— 没有平移量要算，
                        // 锚点直接放开，**别把曲线永久冻住**。
                        curveTimeline.setFreezeAnchor(nil)
                    }
                }
            }

            displayShiftNs = curveTimeline.shift
            let shiftSource = curveTimeline.pendingShiftSource
            if shiftSource >= 0 {
                // `analysedNs` = 已扣掉分析延迟的采集时刻（跟 Android 同一个口径）。
                let analysedNs = timeNs - delayNs
                if analysedNs > shiftSource {
                    displayShiftNs = CurveTimeline.shared.resumeShiftNs(
                        wallClockNs: analysedNs,
                        frozenDisplayNs: shiftSource
                    )
                    #if DEBUG
                    NSLog("[PVDiag] resume: analysedNs=%lld shiftSource=%lld newShift=%lld",
                          analysedNs, shiftSource, displayShiftNs)
                    #endif
                    // 一次做完：换平移量、清待接续、**放开冻结锚点**。
                    // 三件事必须原子 —— 中间态会让界面有一帧用旧平移量画，
                    // 曲线会跳一下。
                    curveTimeline.commitShift(displayShiftNs)
                    #if DEBUG
                    NSLog("[PVDiag] shift committed %lld (frozen=%lld)",
                          displayShiftNs, shiftSource)
                    #endif
                    // `curveTimeShiftNs` 是主线程上的 @Published（诊断用），
                    // 音频线程不能直接写 —— 派回主线程。
                    // （一次参考音才发生一次，不是每帧。）
                    Task { @MainActor [weak self] in
                        self?.curveTimeShiftNs = displayShiftNs
                    }
                }
            }
        }

        #if DEBUG
        let t0 = DispatchTime.now().uptimeNanoseconds
        #endif
        analyzer.submit(
            samples: kotlinArray,
            count: Int32(feedCount),
            timeNs: timeNs - delayNs - displayShiftNs
        )
        #if DEBUG
        // —— 诊断：音频线程上的分析耗时 ——
        // 每块（21 ms）要在这上面花多久。超过 ~8 ms 就得考虑
        // 把分析搬到独立线程（`AudioEngine.analysisChunkFrames`）。
        let elapsed = DispatchTime.now().uptimeNanoseconds - t0
        audioDiag.totalNanos += Int64(elapsed)
        audioDiag.count += 1
        if audioDiag.count % 50 == 0, audioDiag.totalNanos > 0 {
            NSLog("[PVPerf] analyze avg=%.2f ms (blocks=1k, per 1024 frames)",
                  Double(audioDiag.totalNanos) / 1e6 / Double(audioDiag.count))
            audioDiag.totalNanos = 0
            audioDiag.count = 0
        }
        #endif

        // **不在这里刷新界面。**
        //
        // 之前每个音频块都 `Task { @MainActor in refreshReadouts() }` ——
        // 50 块/秒就是 50 个 Task、50 次主线程跳转，
        // 而且和 30 Hz 的定时器重复干活。
        //
        // 现在界面统一由定时器刷（见 `startRefreshTimer`）：
        // 音频线程只做分析，不碰 UI，也不制造 Task。
        // 这对避免音频爆音是实打实的（主线程忙的时候不会反压到音频线程）。
    }

    /// 分析用的 Kotlin 数组（复用，容量只增不减）。
    ///
    /// ## 它在哪个线程上用
    ///
    /// **音频线程**（采集回调里）。不是 UI 状态，所以不该被 @MainActor 管着。
    ///
    /// ## 为什么是 `nonisolated`
    ///
    /// 这份缓冲**只在音频线程上用**（采集回调里），
    /// 别的线程根本不碰它 —— 所以它是**可以安全共享**的，
    /// 标成 `nonisolated let`（类型是 `Sendable`）就行。
    ///
    /// 之前它是一个普通属性，于是 `handleSamples`（`nonisolated` 方法）
    /// 读它就被编译器拦下：「main actor-isolated property can not be
    /// referenced from a nonisolated context」。
    ///
    /// 类型本身为什么要单独一个 —— 见 `AnalyzerInputBuffer`。
    nonisolated let analyzerInput = AnalyzerInputBuffer()

    /// 音频线程上的诊断计数（只在音频线程碰）。
    ///
    /// 同上：**只有音频线程碰**，所以可以安全共享。
    nonisolated let audioDiag = AudioThreadDiag()

    /// 回放状态要**跟着引擎走**。
    ///
    /// ## 为什么不能只靠 start/stop 改
    ///
    /// 回放会**自己播完**（数据读完就没了）——
    /// 那时候没人调 `stopReplay()`，
    /// 界面就会一直显示「■ 停止」，看着像卡住了。
    ///
    /// 所以界面刷新时 30 Hz 对一次账：引擎说放完了就**走完整的收尾**
    ///（`stopReplay` 里还要把音频会话从 `.playback` 切回 `.playAndRecord`
    ///  并重建采集 —— 只改标志位的话采集永远起不来）。
    ///
    /// 设置面板打开时读数刷新会暂停，但这条对账**不能**停
    /// （否则回放播完后会卡在停止状态）。
    private func reconcileReplayState() {
        if isReplaying != engine.replay.isReplayingNow {
            if engine.replay.isReplayingNow {
                isReplaying = true
            } else {
                stopReplay()
            }
        }
    }

    /// 刷新界面读数。
    private func refreshReadouts() {
        // 设置面板在前台：读数没人看得见，但回放状态的收尾对账还得继续，
        // 所以只跳过读数发布（见 `isSettingsSheetPresented` 的说明）。
        if isSettingsSheetPresented {
            reconcileReplayState()
            if isReplaying { replayProgress = engine.replay.playbackProgress }
            return
        }
        #if DEBUG
        let mainT0 = DispatchTime.now().uptimeNanoseconds
        #endif

        #if DEBUG
        // —— 诊断：界面刷新率 vs **数据到达**率 ——
        //
        // 注意：这测的是「数据多久来一批」，**不是**显示的卡顿。
        // iOS 内置麦每次给 4800 帧（100 ms），所以数据到达率天然只有 ~10 Hz；
        // 界面是 30 Hz —— 两者的差由「曲线按墙钟滚动」来吸收。
        diagRefresh += 1
        let latestNow = analyzer.latestTimeNs()
        if latestNow != diagLastLatest {
            diagData += 1
            diagLastLatest = latestNow
        }
        if diagRefresh % 30 == 0 {
            NSLog("[PVPerf] refresh=%.1fHz dataArrival=%.1fHz (iOS 内置麦每 100 ms 一批)",
                  Double(diagRefresh), Double(diagData))
            diagRefresh = 0
            diagData = 0
        }
        #endif

        // **读数一律按「有声」门控**（clarity ≥ 0.3），和曲线、统计同一个判据。
        //
        // 之前 iOS 只看 `hz > 0`：YIN 的松弛路径会给出 hz>0、clarity≈0.2 的
        // 噪声帧，于是读数卡显示一个具体音名，而曲线在同一时刻是断的 ——
        // 同一屏幕上自相矛盾。Android 那边一直是这么门控的
        // （`VoiceScreen.kt`: `s.hz <= 0f || s.clarity < 0.3f` → 归零）。
        let voiced = analyzer.currentIsVoiced()
        currentHz = voiced ? analyzer.currentHz() : 0
        currentNote = voiced ? analyzer.currentNoteName() : ""
        currentCents = voiced ? analyzer.currentCents() : 0
        averageHz = analyzer.averageHz()
        medianHz = analyzer.medianHz()
        p5Hz = analyzer.p5Hz()
        p95Hz = analyzer.p95Hz()
        averageRms = analyzer.averageRms()
        peakRms = analyzer.peakRms()
        loudnessRangeDb = analyzer.loudnessRangeDb()
        ambientRms = analyzer.ambientRms()

        // 回放按钮：录到过声音就能放。
        //
        // 环形缓冲里只要有数据就够回放（哪怕只有 0.1 秒）。
        canReplay = engine.replay.core.recordedBytes() > 0

        // 回放状态要**跟着引擎走** —— 详见 `reconcileReplayState()`。
        reconcileReplayState()
        if isReplaying {
            replayProgress = engine.replay.playbackProgress
        }

        // 偏差指针：夹到 ±50（量程之外没有意义）。
        displayCents = max(-50, min(50, currentCents))

        // 电平：RMS 归一化（-60 dB → 0，满刻度 → 1）。
        let rms = analyzer.currentRms()
        if rms > 0 {
            let db = 20 * log10(rms)
            level = max(0, min(1, (db + 60) / 60))
        } else {
            level = 0
        }

        // 曲线数据**每 3 次刷新重建一次**（≈10 Hz）。
        //
        // 数据本身每 102 ms 才来一批（iOS 内置麦的缓冲是 4800 帧），
        // 30 Hz 重建纯属浪费 —— 曲线视图按 vsync 重绘，
        // 滚动的匀速由**帧的时刻**决定，不由数据到达决定。
        // **每次刷新都重建曲线数据**（30 Hz）。
        //
        // 之前是每 3 次才重建一次（≈10 Hz）—— 真机上看着一顿一顿，
        // 因为数据 100 ms 才更新一次、而画面按 vsync 在跑。
        //
        // 当时节流是担心开销，但实测一次重建只要 0.12~0.31 ms
        //（主线程刷新总耗时也在 0.3 ms 量级），30 Hz 下约 1% CPU，
        // 完全没有省的必要。
        refreshCurve()

        #if DEBUG
        // —— 诊断：当前读数（每 10 次刷新打一行，约 3 次/秒）——
        if diagRefresh % 10 == 0 {
            NSLog("[PVPerf] pitch hz=%.1f note=%@ cents=%.0f rms=%.4f",
                  currentHz, currentNote, currentCents, analyzer.currentRms())
        }

        // —— 诊断：主线程上一次刷新花了多久 ——
        //
        // 30 Hz 刷新的话，每次的预算只有 33 ms；
        // 这里超过 8 ms 就说明主线程被这些读数拖住了，
        // 曲线的帧就会被挤掉（`curveFPS` 掉下来）。
        let mainElapsed = DispatchTime.now().uptimeNanoseconds - mainT0
        diagMainNanos += Int64(mainElapsed)
        diagMainCount += 1
        if diagMainCount % 30 == 0 {
            NSLog("[PVPerf] mainRefresh avg=%.2f ms",
                  Double(diagMainNanos) / 1e6 / Double(diagMainCount))
            diagMainNanos = 0
            diagMainCount = 0
        }
        #endif
    }

    /// 刷新曲线数据。
    ///
    /// ## 多久刷一次
    ///
    /// 数据本身每 102 ms 才来一批（iOS 内置麦的缓冲是 4800 帧），
    /// 所以**没必要 30 Hz 重建一遍数组** ——
    /// 10 Hz 重建（= 数据到达的节奏）就够，
    /// 曲线视图自己会按 vsync 重绘（`TimelineView`），
    /// 滚动的匀速由**帧的时刻**决定，不由数据的到达决定。
    private func refreshCurve() {
        #if DEBUG
        // —— 诊断：历史到底多久写一次 ——
        // 实测这个步长，就能判断「数据时间能不能当横轴右边界」
        // （步长越大，用它当锚点时的台阶越明显）。
        let latest = analyzer.latestTimeNs()
        let last = diagLastLatestNs
        if last > 0, latest > last {
            NSLog("[PVDiag] hist step=%lldms", (latest - last) / 1_000_000)
        }
        diagLastLatestNs = latest
        #endif
        var points: [CurvePoint] = []
        // 容量照实际要装的点数来（= 帧率 × 窗口秒数 + 余量），
        // 不然每次刷新都要 realloc + 拷贝一遍。
        points.reserveCapacity(Int(analyzer.curvePoints))

        analyzer.readCurve(
            listener: CurvePointCollector(into: &points)
        )
        curvePoints = points

        #if DEBUG
        // —— 诊断：曲线的实际时间跨度 ——
        if diagRefresh % 10 == 0, let first = points.first, let last = points.last {
            let now = AudioEngine.nowNs()
            NSLog("[PVPerf] curve n=%d ago=%.3f..%.3f s",
                  points.count,
                  Double(now - first.timeNs) / 1e9,
                  Double(now - last.timeNs) / 1e9)
        }
        #endif
    }

    /// 路由变化后的重启任务（防抖用）。
    private var routeRestartWorkItem: DispatchWorkItem?

    /// 路由切换后重建采集的**串行后台队列**。
    ///
    /// 放后台是为了**不让主线程死等**（见 `restartCapture` 的说明）。
    private let audioRestartQueue = DispatchQueue(
        label: "pinkvoice.audio-restart",
        qos: .userInitiated
    )

    /// 正在重启采集。
    ///
    /// 重启过程中会 `setActive` / `engine.start()`，这些**自己就会发路由通知** ——
    /// 不挡住的话就是「重启 → 通知 → 重启」的死循环。
    private var isRestartingCapture = false


    #if DEBUG
    private var diagRefresh = 0
    private var diagData = 0
    private var diagLastLatest: Int64 = -1
    private var diagMainNanos: Int64 = 0
    private var diagMainCount = 0
    #endif

    /// 刷新定时器（界面读数 30 Hz 刷新一次就够，不用每帧刷）。
    private var refreshTimer: Timer?
    private var lastRefresh = Date.distantPast

    /// 启动刷新定时器。
    private func startRefreshTimer() {
        stopRefreshTimer()
        let timer = Timer(timeInterval: 1.0 / 30.0, repeats: true) { [weak self] _ in
            // 定时器挂在 `RunLoop.main` 上，回调**就在主线程**，
            // 所以可以直接进主 actor ——
            // 不用再 `Task { @MainActor in }` 绕一圈。
            //
            // 那个 Task 跳转不是免费的：它要排一次主 actor 队列，
            // 忙的时候能多出几毫秒的抖动 ——
            // 曲线的 x 轴是按「刷新时刻」算的，
            // 抖动就变成了曲线每帧抖一点。
            MainActor.assumeIsolated {
                guard let self, self.state.isRunning else { return }
                // 读数 + 曲线都在这儿刷。30 Hz 足够 ——
                // 人眼分辨不出更快的刷新，而曲线上一次才 15 ms 的位移。
                self.refreshReadouts()
            }
        }
        RunLoop.main.add(timer, forMode: .common)
        refreshTimer = timer
    }

    /// 停掉刷新定时器。
    private func stopRefreshTimer() {
        refreshTimer?.invalidate()
        refreshTimer = nil
    }
}
