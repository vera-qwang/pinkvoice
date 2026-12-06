import AVFoundation
import Foundation
import PinkVoiceCore

/// 实时语音的音频发送器（上行）。
///
/// ## 上行是什么格式
///
/// 百炼实时语音要的是 **16 kHz / 16 bit / 单声道 PCM**（小端）。
///
/// 而我们的采集是 48 kHz —— 但**不用再抽一次**：
/// 共享分析流水线里已经抽到 16 kHz 了（`FirDecimator` 的输出），
/// 那份数据既用来分析，也用来上传。
///
/// 所以「AI 听到的」和「App 分析的」必然是**同一段声音** ——
/// 这不是巧合，是共用同一条流水线的结果。
///
/// ## 回声压低
///
/// AI 说话时，它的声音会被麦克风收回去。模型听见自己就会不停打断自己
/// （还会把这段回声当成用户说的话）。
///
/// 所以 AI 说话期间把**上行**音量压到很低，用户自己的声音（更近更响）
/// 依然能被听见 —— 插话照样能打断 AI。
///
/// （降噪只影响播放，不影响上行；上行要的是**真实**的声音。）
final class RealtimeAudioSender {

    /// 上行的增益（AI 说话时调低）。
    private var inputGain: Float = 1.0

    /// 正在发送。
    private(set) var isRunning = false

    /// 攒帧缓冲 —— 凑够 100 ms 才发一条。
    ///
    /// ## 为什么要攒
    ///
    /// 分析域每块大约 20–40 ms，一块发一条的话是 **25–50 条/秒**，
    /// 全是几十字节的小消息。而 Android 那边是**攒够 100 ms 发一条**
    /// （`FRAME_BYTES = 3200`，16 kHz × 16 bit × 100 ms）。
    ///
    /// 两端应该给服务端一样的输入节奏，不然「同一个 App 两个平台」
    /// 只是看起来一样。
    ///
    /// 3200 字节 = 1600 个样本 = 16 kHz 下 100 ms。
    private static let frameBytes = 3200

    /// 攒帧缓冲。
    private var pending = [UInt8](repeating: 0, count: frameBytes)

    /// 已经攒了多少字节。
    private var filled = 0

    /// 发送回调（真正的网络发送交给调用方 —— 各平台传输层不同）。
    var onAudio: (([UInt8]) -> Void)?

    /// 开始发送。
    func start() {
        isRunning = true
        inputGain = 1.0
        filled = 0
    }

    /// 停止发送。
    func stop() {
        isRunning = false
        filled = 0
    }

    /// AI 正在说话吗（用来压低上行增益）。
    var aiSpeaking: Bool = false {
        didSet { inputGain = aiSpeaking ? 0.05 : 1.0 }
    }

    /**
     * 喂一块分析域数据（16 kHz）。
     *
     * @param samples 分析域样本（**复用同一个缓冲** —— 这里立刻转走）
     * @param count 有效样本数
     */
    func feed(samples: KFloatArray, count: Int) {
        guard isRunning, count > 0 else { return }

        // 转成 PCM16（共享实现，两端参数一致）。
        let kotlin = KFloatArray(size: Int32(count))
        for i in 0..<count {
            kotlin.set(index: Int32(i), value: samples.get(index: Int32(i)))
        }
        // Kotlin 的 Int 在 Swift 侧是 Int32 —— 这里要显式转。
        let pcm = Pcm16.shared.fromFloats(
            samples: kotlin,
            count: Int32(count),
            gain: inputGain
        )

        // 攒进 100 ms 的帧里；攒满就发一条。
        //
        // 逐字节拷进来（不做中间数组），少一次分配。
        let n = Int(pcm.size)
        var offset = 0
        while offset < n {
            let take = min(n - offset, Self.frameBytes - filled)
            for i in 0..<take {
                pending[filled + i] = UInt8(bitPattern: pcm.get(index: Int32(offset + i)))
            }
            offset += take
            filled += take
            if filled == Self.frameBytes {
                onAudio?(pending)
                filled = 0
            }
        }
    }
}

/// 实时语音的播放器（下行）。
///
/// ## 播放的是什么
///
/// 服务端下发的 AI 语音是 **24 kHz / 16 bit / 单声道 PCM**（没有 WAV 头）。
///
/// iOS 的 `AVAudioPlayerNode` 能直接播裸 PCM（给它一个 `AVAudioFormat` 就行），
/// 不需要自己拼 WAV 头 —— 这比 Android 那边简单
/// （Android 要自己写 44 字节的 WAV 头，见 `RealtimeAudioPlayer`）。
///
/// ## 播放缓冲
///
/// 用一个固定大小的池：写出去一个，播完还回来。
/// 池空了说明播放线程跟不上 —— 这时**丢掉这一块**，
/// 宁可 AI 的话有一点点断，也不能让延迟无限增长。
final class RealtimeAudioPlayer {

    /// 播放器节点。
    private let player = AVAudioPlayerNode()

    /// 引擎。
    private let engine: AVAudioEngine

    /// 缓冲池。
    private var pool: [AVAudioPCMBuffer] = []

    /// 锁。
    private let lock = NSLock()

    /// 池子大小（4 块 × 约 60 ms ≈ 240 ms）。
    private let poolSize = 4

    /// 每块的帧数（24 kHz 下 60 ms）。
    private let framesPerBuffer: AVAudioFrameCount = 1440

    /// 格式（24 kHz 单声道）。
    private let format: AVAudioFormat

    /// 构造。
    init(engine: AVAudioEngine) {
        self.engine = engine
        self.format = AVAudioFormat(
            standardFormatWithSampleRate: 24000,
            channels: 1
        )!
        engine.attach(player)
        engine.connect(player, to: engine.mainMixerNode, format: format)
    }

    /// 启动（要先 prepare 再 start —— 池子要备好）。
    func start() {
        lock.lock()
        pool.removeAll()
        for _ in 0..<poolSize {
            guard let buffer = AVAudioPCMBuffer(
                pcmFormat: format,
                frameCapacity: framesPerBuffer
            ) else { continue }
            buffer.frameLength = 0
            pool.append(buffer)
        }
        lock.unlock()

        player.play()
    }

    /// 停止。
    func stop() {
        player.stop()
        lock.lock()
        pool.removeAll()
        lock.unlock()
    }

    /// 音量（0..1）。
    var volume: Float = 1.0 {
        didSet { player.volume = max(0, min(1, volume)) }
    }

    /**
     * 写一块 AI 的音频（24 kHz PCM16）。
     *
     * @param bytes PCM16 数据
     */
    func write(_ bytes: [UInt8]) {
        let totalFrames = bytes.count / 2
        guard totalFrames > 0 else { return }

        // **分块**：一块装不下就排多块。
        //
        // 服务端下发的一片可以是任意长度（实测 20–200 ms 不等）。
        // 截断的话 AI 的话会断断续续。
        var offset = 0
        while offset < totalFrames {
            lock.lock()
            guard let buffer = pool.popLast() else {
                lock.unlock()
                return
            }
            lock.unlock()

            guard let channelData = buffer.floatChannelData else { return }

            let frames = min(totalFrames - offset, Int(buffer.frameCapacity))
            buffer.frameLength = AVAudioFrameCount(frames)

            // 小端 PCM16 → Float。
            for i in 0..<frames {
                let src = (offset + i) * 2
                let lo = UInt16(bytes[src])
                let hi = UInt16(bytes[src + 1])
                let sample = Int16(bitPattern: (hi << 8) | lo)
                channelData[0][i] = Float(sample) / 32768.0
            }

            player.scheduleBuffer(buffer) { [weak self] in
                guard let self else { return }
                self.lock.lock()
                self.pool.append(buffer)
                self.lock.unlock()
            }

            offset += frames
        }
    }
}
