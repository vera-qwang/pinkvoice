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
    /// 6 块 × 170 ms = 1 秒的缓冲 ——
    /// 够稳（调度抖动不会断流），又不至于延迟太大。
    private let poolSize = 6

    /// 每块的帧数。
    ///
    /// ## 为什么是 8192（0.17 秒）
    ///
    /// **必须装得下一整块采集数据**。
    ///
    /// 实测（模拟器）：输入 tap 给的是 **4800 帧**一块 ——
    /// 比按 43 ms 算出来的 2064 帧大得多，
    /// 于是每块都有一大半被丢掉（57%！），返听就是碎的。
    ///
    /// （真机上是 2048 帧一块，所以真机没这个问题 ——
    ///  但 tap 的块大小只是**建议**，不保证被遵守，
    ///  所以缓冲要按「比可能的最大块还大」来配。）
    private let framesPerBuffer: AVAudioFrameCount

    /// 缓冲格式。
    private let format: AVAudioFormat

    /// 锁（采集线程写、播放线程回调都碰它）。
    private let lock = NSLock()

    /// 有没有在返听。
    private(set) var isRunning = false

    /// 累计排给播放器的缓冲数 —— **给测试用**。
    ///
    /// 返听不出声的时候，这个数不涨 ——
    /// 是「池子空了 / 块被丢了」的第一手证据。
    /// （`ReplayPlayer.core` 也是这么给测试留的。）
    private(set) var scheduledCount = 0

    /// 初始化。
    init(engine: AVAudioEngine) {
        self.engine = engine
        // 一块的容量要**装得下一整块采集数据**。
        //
        // 之前是 20 ms = 960 帧，而 tap 一次给 2048 帧 ——
        // `write` 里 `min(count, frameCapacity)` 就把后面 1088 帧丢了，
        // 返听听起来是断续的（等于只播了一半）。
        //
        // 后来按 43 ms = 2064 帧配上了，**真机**（tap 给 2048 帧）没问题，
        // 但**模拟器**的 tap 给的是 4800 帧 —— 还是装不下，
        // 于是又丢 57%。
        //
        // tap 的块大小只是**建议**，不保证被遵守 ——
        // 所以这里按「比可能的最大块还大」来配（0.17 秒 = 8192 帧）。
        self.framesPerBuffer = AVAudioFrameCount(AudioSession.sampleRate * 0.17)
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
        // **池子必须是有货的**。
        //
        // 空池子 = `write` 里「池空 = 丢」那条路把**每一块**都丢掉 ——
        // 表现是「曲线在动，耳机里一点声音都没有」。
        //
        // （以前这里是 `pool.removeAll()`，把 `prepare()` 刚填好的缓冲全扔了 ——
        //  池子从此永远是空的。这条路 iOS 上从来没被真机验证过，
        //  所以一直没被发现。）
        NSLog("[PVPerf] monitor: refill begin")
        refillPool()
        NSLog("[PVPerf] monitor: refill done, play begin")
        controlQueue.async { [weak self] in
            self?.player.play()
        }
        isRunning = true
        NSLog("[PVPerf] monitor: play done")
    }

    /// 停止返听。
    func stop() {
        guard isRunning else { return }
        isRunning = false
        // **`player.stop()` 放后台**（见 `controlQueue`）。
        // 它要同步到播放器的命令队列，而那个队列在等渲染线程 ——
        // 渲染线程不响应时主线程会死等（真机实测：回放中点停止，
        // 间歇性卡住、难复现）。
        controlQueue.async { [weak self] in
            self?.player.stop()
        }
        lock.lock()
        inFlight = 0
        lock.unlock()
        // **不清池子** —— 缓冲留着下次 `start()` 接着用
        // （`player.stop()` 会丢掉还在排队的那些，它们的完成回调未必会来，
        //  所以缺口由 `refillPool()` 补）。
        isRunning = false
    }

    /// 把池子补满（不足 [poolSize] 块就补）。
    ///
    /// 池子是「还没被播放的缓冲」——
    /// 空的池子会让 `write` 丢掉每一块数据（见 `start()` 的说明）。
    private func refillPool() {
        lock.lock()
        inFlight = 0
        while pool.count < poolSize {
            guard let buffer = AVAudioPCMBuffer(
                pcmFormat: format,
                frameCapacity: framesPerBuffer
            ) else { break }
            buffer.frameLength = 0
            pool.append(buffer)
        }
        lock.unlock()
    }

    /// 静音（AI 说话时打开）。
    ///
    /// AI 的声音从耳机里出来，会被麦克风收回去 ——
    /// 不静音的话，耳机里是「自己的声音 + 延迟的回声」。
    var isMuted: Bool = false {
        didSet { player.volume = isMuted ? 0 : volume }
    }

    /// 音量（**0..4，即 0–400%**）。
    ///
    /// ## 为什么能到 200%
    ///
    /// 播放器的硬件音量上限是 1.0，超过 100% 的部分走**软件增益**
    /// （`VoiceProcessingChain.gain`，配软削波）——
    /// 和 Android 的 `applyPcm16Gain` 是同一个思路。
    ///
    /// 麦克风原始电平约 -45 dBFS，只到 100% 的话一点余量都没有；
    /// Android 那边滑块是 0–200%，两端现在一致了。
    var volume: Float = 1.0 {
        didSet {
            let v = max(0, min(VoiceProcessingChain.maxGain, volume))
            player.volume = isMuted ? 0 : min(1, v)
            // >100% 的软件增益在 `write` 里叠加（见那里的说明）。
        }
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
        let total = min(count, samples.count)
        guard isRunning, total > 0 else { return }

        // **不做任何二次处理** —— 电平交给系统 AGC。
        //
        // ## 为什么去掉了降噪门和人声增强
        //
        // 会话模式是 `.voiceChat`，系统已经做了高通 + 降噪 + **AGC**。
        // 我们后面再做一遍降噪门和 AGC，等于三套增益叠加：
        //
        // - 系统 AGC 把电平拉到 -20 dBFS 左右；
        // - 我们的 AGC 再往上补最多 9 dB；
        // - 回放还要按 RMS 归一化再放大 5~50 倍。
        //
        // 结果是**长期贴着限幅器跑**，听感就是「刺啦刺啦」的削波失真；
        // 底噪也被反复放大。
        //
        // 现在只保留**音量（软件增益）**和**限幅器**（防 400% 时数字削顶），
        // 其余全部交给系统。
        //
        // 音量 >100% 的部分仍然是软件增益（硬件音量上限 1.0）。
        let gain = max(1, min(VoiceProcessingChain.maxGain, volume))
        // `sourceScratch` 是复用的工作区，不是「一整块采集数据」的容器。
        // 每块也不超过一个池 buffer，处理完一块再处理下一块 ——
        // 这样任意大小的输入块都不会写越 8192 个元素，且不用在音频线程分配。
        let chunkLimit = min(sourceScratch.count, Int(framesPerBuffer))
        var sourceOffset = 0
        while sourceOffset < total {
            let chunkCount = min(total - sourceOffset, chunkLimit)

            if gain > 1.001 {
                for i in 0..<chunkCount {
                    sourceScratch[i] = samples[sourceOffset + i] * gain
                }
                // limiter 是属性，状态会跨块保留 —— 不能每块重新创建。
                limiter.process(&sourceScratch, count: chunkCount)
            } else {
                for i in 0..<chunkCount {
                    sourceScratch[i] = samples[sourceOffset + i]
                }
            }

            // **分块**：一块装不下就排多块。
            //
            // 不这么做的话，`min(块大小, 容量)` 会把超出的部分直接丢掉 ——
            // 采集块偶尔比缓冲容量大（tap 的块大小不保证恒定），
            // 丢掉就是断续。
            var offset = 0
            while offset < chunkCount {
                lock.lock()
                // 池空 = 播放线程跟不上 → 丢剩下的。
                guard let buffer = pool.popLast() else {
                    lock.unlock()
                    return
                }
                inFlight += 1
                scheduledCount += 1
                lock.unlock()

                guard let channelData = buffer.floatChannelData else {
                    // 拿不到通道数据 = 这块用不了：还回去，别漏掉。
                    lock.lock()
                    inFlight -= 1
                    pool.append(buffer)
                    lock.unlock()
                    return
                }
                let frames = min(chunkCount - offset, Int(buffer.frameCapacity))
                buffer.frameLength = AVAudioFrameCount(frames)
                for i in 0..<frames {
                    channelData[0][i] = sourceScratch[offset + i]
                }

                // 播完还回池子。
                //
                // ## **绝不能在这里（tap 回调 / 音频线程）直接 scheduleBuffer**
                //
                // tap 回调是 `AVAudioEngine` 的 `RealtimeMessenger` 调的 ——
                // 它调用回调时**握着**自己的锁；而 `scheduleBuffer` 要拿引擎的图锁。
                // 主线程的 `removeTap`（路由变化 → `engine.stop()` → `teardown()`）
                // 正好反过来：拿着图锁等 `RealtimeMessenger` 的锁。
                // 两边一交叉就死锁，主线程卡满 5 秒会被看门狗杀掉
                //（`0x8BADF00D`，build 12 真机实测：监听中插拔耳机）。
                //
                // 所以 `scheduleBuffer` 一律扔到 `controlQueue`（串行）上做 ——
                // 和 `play()` / `stop()` 同一条队列，顺序和结束后的清理都由它保证。
                // 音频线程只负责填 buffer，不碰引擎。
                controlQueue.async { [weak self] in
                    guard let self else { return }
                    // 停止之后才轮到的调度：把 buffer 还回池子，不要再排。
                    guard self.isRunning else {
                        self.lock.lock()
                        self.inFlight -= 1
                        self.pool.append(buffer)
                        self.lock.unlock()
                        return
                    }
                    self.player.scheduleBuffer(buffer) { [weak self] in
                        guard let self else { return }
                        self.lock.lock()
                        self.inFlight -= 1
                        self.pool.append(buffer)
                        self.lock.unlock()
                    }
                }

                offset += frames
            }

            sourceOffset += chunkCount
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

    /// 返听用的复用缓冲（避免音频线程每块分配）。
    private var sourceScratch = [Float](repeating: 0, count: 8192)

    /// 峰值限幅器（防音量拖到 400% 时数字削顶）。
    private var limiter = PeakLimiter()

    /// 播放器控制队列（`play` / `stop` 都走它，见 `stop` 的说明）。
    private let controlQueue = DispatchQueue(label: "pinkvoice.monitor.control")


    /// 启动引擎前把池子填满。
    ///
    /// 必须在 `engine.start()` **之前**调用 ——
    /// 引擎一起就可能有数据要写，池子是空的就得丢第一块。
    func prepare() {
        refillPool()
    }
}
