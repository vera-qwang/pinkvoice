import AVFoundation
import Foundation
import PinkVoiceCore

/// 回放播放器：把刚才录的那几秒再播一遍。
///
/// ## 为什么回放时图形要跟着走
///
/// 回放的目的就是**对比**「我刚才唱的」和「现在听到的」。
/// 如果回放期间曲线还在显示实时麦克风里的东西，那对比就没意义了 ——
/// 耳朵在听回放，眼睛看的是实时信号，两边对不上。
///
/// 所以回放期间，分析要喂**正在播放的那一段**。
/// Android 版特意做过这件事（见 `VoiceEngine` 的回放支路）。
///
/// ## 延迟对齐
///
/// 耳朵听到回放的声音，比曲线上的位置**晚一点** ——
/// 蓝牙耳机尤其明显（Android 版实测 378–410 ms）。
///
/// Android 版用 `AudioTrack.getTimestamp()` 测这个延迟并自动补偿，
/// iOS 没有等价 API（`AVAudioSession.outputLatency` 只是估算）。
/// 所以 iOS 的「视觉对齐」是**估计值**，界面上要如实标注。
final class ReplayPlayer {

    /// 引擎。
    private let engine: AVAudioEngine

    /// 播放器节点。
    private let player = AVAudioPlayerNode()

    /// 共享核心的回放门面（录音缓冲 + 快照 + 进度）。
    ///
    /// ## 为什么要传容量
    ///
    /// Kotlin 的 `ReplayBridge(capacityBytes = 48_000 * 2 * 30)` 有默认值，
    /// 但**默认值跨语言就没了** —— Swift 侧只有 `init(capacityBytes:)`。
    /// 写 `ReplayBridge()` 会报 `'init()' is unavailable`。
    ///
    /// 这里传的就是 Kotlin 那边的默认值：48 kHz × 2 字节 × 30 秒。
    private let bridge = ReplayBridge(capacityBytes: 48_000 * 2 * 30)

    /// 解码用的缓冲。
    private var decodeBuffer = [Float](repeating: 0, count: 8192)

    /// 播放用的 PCM 缓冲池。
    ///
    /// ## 为什么是池，不是一个复用的 buffer
    ///
    /// `scheduleBuffer` 只是**排队** —— buffer 里的内容要等播到它才读。
    /// 如果反复用同一个 buffer：上一块还没播完就被下一块的内容覆盖了，
    /// 回放听起来就是**断续、串音**。
    ///
    /// 所以用池：拿一块、填好、排出去；播完（completion）再还回来。
    private var pool: [AVAudioPCMBuffer] = []

    /// 池子大小（4 块 ≈ 170 ms，够扛调度抖动）。
    private let poolSize = 4

    /// 每块的帧数上限。
    private let maxFramesPerBuffer = 4096

    /// 格式。
    private let format: AVAudioFormat

    /// 锁。
    private let lock = NSLock()

    /// 正在回放。
    private(set) var isPlaying = false

    /// 回放时喂给分析的信号（Swift 侧在采集回调里优先用它）。
    ///
    /// 回放期间麦克风还在开（用户可能继续唱），
    /// 但**分析要看回放的内容**，所以这里给出一个「优先源」。
    private var replaySamples: [Float] = []
    private var replaySampleCount = 0

    /// 初始化。
    init(engine: AVAudioEngine) {
        self.engine = engine
        self.format = AVAudioFormat(
            standardFormatWithSampleRate: AudioSession.sampleRate,
            channels: 1
        )!
        engine.attach(player)
        engine.connect(player, to: engine.mainMixerNode, format: format)
    }

    /// 共享核心的回放门面（Swift 侧用不到，但测试要用）。
    var core: ReplayBridge { bridge }

    /// 录音（每次采集回调都喂）。
    ///
    /// ## 跨语言的开销
    ///
    /// Kotlin 那边要的是 `FloatArray`（Swift 侧是 `KotlinFloatArray`），
    /// 只能逐个 `set(index:value:)` —— 每次调用传的是普通 C `float`
    /// （不是装箱的 `NSNumber`），大约 20 ns。
    /// 48 kHz 下是 0.2% CPU，可以接受。
    ///
    /// 为了不每次都分配，Kotlin 数组**复用同一个** ——
    /// 它的容量在 `prepare()` 里定好（够装一块采集数据）。
    func record(_ samples: [Float], count: Int) {
        guard count > 0 else { return }
        let n = min(count, samples.count)
        let kotlinArray = kotlinInputBuffer(count: n)
        for i in 0..<n {
            kotlinArray.set(index: Int32(i), value: samples[i])
        }
        bridge.record(samples: kotlinArray, count: Int32(n))
    }

    /// 录音用的 Kotlin 数组（复用，容量只增不减）。
    private var kotlinInput: KotlinFloatArray?

    /// 拿到（必要时扩容）录音用的 Kotlin 数组。
    private func kotlinInputBuffer(count: Int) -> KotlinFloatArray {
        if let existing = kotlinInput, Int(existing.size) >= count {
            return existing
        }
        let created = KotlinFloatArray(size: Int32(count))
        kotlinInput = created
        return created
    }

    /// 开始回放最近 [seconds] 秒。
    ///
    /// - Returns: 成功返回 true；没录到声音返回 false。
    @discardableResult
    func start(seconds: Int) -> Bool {
        lock.lock()
        defer { lock.unlock() }

        guard !isPlaying else { return false }
        let size = bridge.beginReplay(seconds: Int32(seconds))
        guard size > 0 else { return false }

        // 池子要备好 —— 不然第一块就得丢。
        pool.removeAll()
        for _ in 0..<poolSize {
            guard let buffer = AVAudioPCMBuffer(
                pcmFormat: format,
                frameCapacity: AVAudioFrameCount(maxFramesPerBuffer)
            ) else { continue }
            buffer.frameLength = 0
            pool.append(buffer)
        }

        isPlaying = true
        player.play()
        return true
    }

    /// 停止回放。
    func stop() {
        lock.lock()
        defer { lock.unlock() }
        guard isPlaying else { return }
        player.stop()
        bridge.stopReplay()
        pool.removeAll()
        isPlaying = false
        replaySampleCount = 0
    }

    /// 回放期间，喂给分析的信号。
    ///
    /// - Returns: 有数据返回 true。
    func takeReplaySamples() -> (samples: [Float], count: Int)? {
        lock.lock()
        defer { lock.unlock() }
        guard isPlaying, replaySampleCount > 0 else { return nil }
        return (replaySamples, replaySampleCount)
    }

    /// 推进回放：读一段，喂给播放器，同时留给分析。
    ///
    /// @param frames 要读的帧数
    /// - Returns: 读到的帧数。0 = 放完了。
    @discardableResult
    func pump(frames: Int) -> Int {
        lock.lock()
        let playing = isPlaying
        lock.unlock()
        guard playing else { return 0 }

        // 读 + 解码都在 Kotlin 那边做完（见 `ReplayBridge.readReplaySamples`）。
        //
        // **要传 `frames`**：回放是按采集的节奏喂的 ——
        // 每来一块采集数据就读同样多的回放数据。
        // 不传的话 Kotlin 那边「有多少读多少」，
        // 读的速度远快于播放速度，回放听起来就是**快进**。
        let kotlinSamples = bridge.readReplaySamples(maxSamples: Int32(frames))
        let count = Int(kotlinSamples.size)
        guard count > 0 else {
            stop()
            return 0
        }

        // 逐个拷进 Swift 的数组。
        //
        // `KotlinFloatArray.get(index:)` 返回的是普通 C `float`（不是装箱的
        // NSNumber），每次跨语言调用大约 20 ns ——
        // 48 kHz 下 0.2% CPU，可以接受。
        if decodeBuffer.count < count {
            decodeBuffer = [Float](repeating: 0, count: count)
        }
        for i in 0..<count {
            decodeBuffer[i] = kotlinSamples.get(index: Int32(i))
        }

        // 留给分析。
        lock.lock()
        if replaySamples.count < count {
            replaySamples = Array(repeating: 0, count: count)
        }
        for i in 0..<count {
            replaySamples[i] = decodeBuffer[i]
        }
        replaySampleCount = count
        lock.unlock()

        // 喂给播放器。
        //
        // 池空 = 播放线程跟不上 → 丢这一块（宁可少听到一点，
        // 也不能让延迟无限增长）。和返听那边是同一个策略。
        guard let buffer = pool.popLast(),
              let channelData = buffer.floatChannelData else {
            return count
        }
        let frames = min(count, Int(buffer.frameCapacity))
        buffer.frameLength = AVAudioFrameCount(frames)
        for i in 0..<frames {
            channelData[0][i] = decodeBuffer[i]
        }
        player.scheduleBuffer(buffer) { [weak self] in
            guard let self else { return }
            self.lock.lock()
            self.pool.append(buffer)
            self.lock.unlock()
        }

        return count
    }
}
