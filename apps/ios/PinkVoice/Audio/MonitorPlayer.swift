import AVFoundation
import Foundation
import PinkVoiceCore

/// 返听播放器：把麦克风的声音**延迟一点点**播回去。
///
/// ## 为什么不能直接用扬声器返听
///
/// 用手机内置扬声器返听，麦克风会拾取自己的监听声，形成**正反馈啸叫**；
/// 而且分析到的也是被延迟污染的声音（自己听到的已经不是自己的声音了）。
///
/// 所以**没有耳机就不返听** —— 只做音高监测。
/// （Android 版是同一套逻辑：见 `VoiceEngine` 的 `liveMonitorOn`。）
///
/// ## 延迟有多大
///
/// 返听路径是：麦克风 → 缓冲 → 播放。目标是**几十毫秒**。
/// Android 版实测是 30–80 ms。用户在耳机里听到自己的声音时，
/// 那点延迟是「像自己」和「像机器人」的分界线。
///
/// ## 缓冲为什么用「池」而不是「队列」
///
/// `AVAudioPlayerNode.scheduleBuffer` 接管那个 buffer ——
/// **播放没结束之前不能再拿它**（要等 completionHandler 回调）。
/// 所以这里维护一个固定大小的池：写出去一个，播完还回来。
/// 池空了说明播放线程跟不上了（调度卡顿），这时**丢掉这一块** ——
/// 宁可少听到一点，也不能让延迟无限增长。
///
/// 这和 Android 版的环形缓冲语义一样：满了丢最旧的内容。
final class MonitorPlayer {

    /// 引擎（和采集共用一个 —— `AVAudioEngine` 的输入输出必须在同一个引擎里，
    /// 否则两个引擎抢音频会话会打架）。
    private let engine: AVAudioEngine

    /// 播放器节点。
    private let player = AVAudioPlayerNode()

    /// 缓冲池（还没被播放的）。
    private var pool: [AVAudioPCMBuffer] = []

    /// 已经交给播放器、还在播的。
    private var inFlight = 0

    /// 池子的大小。
    ///
    /// 4 块 × 20 ms = 80 ms 的缓冲 ——
    /// 够稳（调度抖动不会断流），又不至于延迟太大。
    private let poolSize = 4

    /// 每块的帧数。
    private let framesPerBuffer: AVAudioFrameCount

    /// 缓冲格式。
    private let format: AVAudioFormat

    /// 锁（采集线程写、播放线程回调都碰它）。
    private let lock = NSLock()

    /// 有没有在返听。
    private(set) var isRunning = false

    /// 初始化。
    init(engine: AVAudioEngine) {
        self.engine = engine
        // 一块的容量要和**采集 tap 的块大小**对齐（2048 帧）。
        //
        // 之前是 20 ms = 960 帧，而 tap 一次给 2048 帧 ——
        // `write` 里 `min(count, frameCapacity)` 就把后面 1088 帧丢了，
        // 返听听起来是断续的（等于只播了一半）。
        self.framesPerBuffer = AVAudioFrameCount(AudioSession.sampleRate * 0.043)
        self.format = AVAudioFormat(
            standardFormatWithSampleRate: AudioSession.sampleRate,
            channels: 1
        )!

        engine.attach(player)
        engine.connect(player, to: engine.mainMixerNode, format: format)
    }

    /// 开始返听。
    func start() {
        guard !isRunning else { return }
        lock.lock()
        pool.removeAll()
        inFlight = 0
        lock.unlock()

        player.play()
        isRunning = true
    }

    /// 停止返听。
    func stop() {
        guard isRunning else { return }
        player.stop()
        lock.lock()
        pool.removeAll()
        inFlight = 0
        lock.unlock()
        isRunning = false
    }

    /// 静音（AI 说话时打开）。
    ///
    /// AI 的声音从耳机里出来，会被麦克风收回去 ——
    /// 不静音的话，耳机里是「自己的声音 + 延迟的回声」。
    var isMuted: Bool = false {
        didSet { player.volume = isMuted ? 0 : volume }
    }

    /// 音量（0..1）。
    var volume: Float = 1.0 {
        didSet { player.volume = isMuted ? 0 : max(0, min(1, volume)) }
    }

    /// 写入一块采集数据（返听用）。
    ///
    /// - Note: 降噪和增强都在这里做 —— **只影响耳朵里听到的**。
    ///   分析走的是另一条路（原始信号），所以读数不受影响。
    ///   （Android 版是同一套逻辑：见 `VoiceEngine` 的采集循环。）
    ///
    /// - Parameters:
    ///   - samples: 采集到的样本
    ///   - count: 有效样本数
    func write(_ samples: [Float], count: Int) {
        guard isRunning, count > 0 else { return }

        // 降噪（共享实现，参数与 Android 版一致）。
        //
        // ## 为什么复用缓冲
        //
        // 这段代码在**音频线程**上跑。每块都新分配数组的话，
        // 分配器抖动可能造成爆音 —— 50 块/秒 × 3 个数组不算多，
        // 但音频线程上的分配能少就少。
        //
        // （剩下那一次在 Kotlin 侧的 `copyOf` 里，改不了 ——
        // 那边的约定是「返回一份拷贝」。真要再省，
        // 得让共享核心直接吐 PCM16 字节，Swift 用 Int16 格式播。）
        // 要播的数据与它的长度。
        //
        // 不再复制到新数组 —— 直接指向 `outputBuffer` 或原始 `samples`。
        var source: [Float]
        var sourceCount: Int
        if noiseGate.level > 0 {
            let kotlinArray = inputBuffer(count: count)
            for i in 0..<count {
                kotlinArray.set(index: Int32(i), value: samples[i])
            }
            let processed = noiseGate.process(samples: kotlinArray, count: Int32(count))
            let n = Int(processed.size)
            if outputBuffer.count < n {
                outputBuffer = [Float](repeating: 0, count: n)
            }
            for i in 0..<n {
                outputBuffer[i] = processed.get(index: Int32(i))
            }
            source = outputBuffer
            sourceCount = n
        } else {
            source = samples
            sourceCount = count
        }

        // 人声增强（共享实现，参数与 Android 版一致）。
        //
        // 真机实测：麦克风采到的电平在 -45 dBFS 左右，
        // 耳机里听着就是「嗯…？听不见」。增强器会自动把人声提到
        // 舒服的音量，再补一点清晰度。
        //
        // 放在降噪**之后**：先去掉环境底噪，剩下的才是人声，
        // 自动增益才不会把房间的嗡嗡声也一起抬起来。
        if voiceEnhancer.strength > 0 {
            let kotlinArray = enhanceInputBuffer(count: sourceCount)
            for i in 0..<sourceCount {
                kotlinArray.set(index: Int32(i), value: source[i])
            }
            let processed = voiceEnhancer.process(samples: kotlinArray, count: Int32(sourceCount))
            let n = Int(processed.size)
            if enhanceOutputBuffer.count < n {
                enhanceOutputBuffer = [Float](repeating: 0, count: n)
            }
            for i in 0..<n {
                enhanceOutputBuffer[i] = processed.get(index: Int32(i))
            }
            source = enhanceOutputBuffer
            sourceCount = n
        }

        let n = min(count, sourceCount)
        guard n > 0 else { return }

        // **分块**：一块装不下就排多块。
        //
        // 不这么做的话，`min(块大小, 容量)` 会把超出的部分直接丢掉 ——
        // 采集块偶尔比缓冲容量大（tap 的块大小不保证恒定），
        // 丢掉就是断续。
        var offset = 0
        while offset < n {
            lock.lock()
            // 池空 = 播放线程跟不上 → 丢剩下的。
            guard let buffer = pool.popLast() else {
                lock.unlock()
                return
            }
            inFlight += 1
            lock.unlock()

            guard let channelData = buffer.floatChannelData else { return }
            let frames = min(n - offset, Int(buffer.frameCapacity))
            buffer.frameLength = AVAudioFrameCount(frames)
            for i in 0..<frames {
                channelData[0][i] = source[offset + i]
            }

            // 播完还回池子。
            player.scheduleBuffer(buffer) { [weak self] in
                guard let self else { return }
                self.lock.lock()
                self.inFlight -= 1
                self.pool.append(buffer)
                self.lock.unlock()
            }

            offset += frames
        }
    }

    /// 降噪用的输入缓冲（复用）。
    private var inputBufferStore: KotlinFloatArray?

    /// 降噪用的输出缓冲（复用）。
    private var outputBuffer: [Float] = []

    /// 增强用的输入缓冲（复用）。
    private var enhanceInputStore: KotlinFloatArray?

    /// 增强用的输出缓冲（复用）。
    private var enhanceOutputBuffer: [Float] = []

    /// 拿到（必要时扩容）降噪用的 Kotlin 数组。
    private func inputBuffer(count: Int) -> KotlinFloatArray {
        if let existing = inputBufferStore, Int(existing.size) >= count {
            return existing
        }
        let created = KotlinFloatArray(size: Int32(count))
        inputBufferStore = created
        return created
    }

    /// 拿到（必要时扩容）增强用的 Kotlin 数组。
    private func enhanceInputBuffer(count: Int) -> KotlinFloatArray {
        if let existing = enhanceInputStore, Int(existing.size) >= count {
            return existing
        }
        let created = KotlinFloatArray(size: Int32(count))
        enhanceInputStore = created
        return created
    }

    /// 降噪（共享实现）。
    private let noiseGate = NoiseGateBridge(sampleRate: 48000)

    /// 降噪强度（0..1）。
    var noiseReductionLevel: Double = 0 {
        didSet { noiseGate.level = Float(noiseReductionLevel) }
    }

    /// 人声增强（共享实现）。
    private let voiceEnhancer = VoiceEnhancerBridge(sampleRate: 48000)

    /// 人声增强强度（0..1）。
    ///
    /// 0 = 关闭（完全透明），1 = 最强。
    var voiceEnhanceLevel: Double = 0 {
        didSet { voiceEnhancer.strength = Float(voiceEnhanceLevel) }
    }

    /// 启动引擎前把池子填满。
    ///
    /// 必须在 `engine.start()` **之前**调用 ——
    /// 引擎一起就可能有数据要写，池子是空的就得丢第一块。
    func prepare() {
        lock.lock()
        pool.removeAll()
        inFlight = 0
        for _ in 0..<poolSize {
            guard let buffer = AVAudioPCMBuffer(
                pcmFormat: format,
                frameCapacity: framesPerBuffer
            ) else { continue }
            buffer.frameLength = 0
            pool.append(buffer)
        }
        lock.unlock()
    }
}
