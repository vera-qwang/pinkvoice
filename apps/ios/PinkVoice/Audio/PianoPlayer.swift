import AVFoundation
import Foundation
@preconcurrency import PinkVoiceCore

/// 钢琴参考音播放器。
///
/// 用户在曲线上点一下左边的音名，就用这里的采样播那个音 ——
/// 听着参考音唱，是练音准最直接的办法。
///
/// ## 为什么用 AVAudioPlayer 而不是 AVAudioEngine
///
/// - **够用**：一个参考音不需要混音、EQ、变调；
///   `AVAudioEngine` + `AVAudioPlayerNode` 那套是为了同时播很多路，
///   这里用不上。
/// - **省心**：AVAudioPlayer 自己管解码和缓冲，
///   `play()` 到出声只有几十毫秒。
///
/// ## 采样从哪来
///
/// Meta Piano 采样包（CC0 1.0 公共领域），由
/// `tools/build_piano_assets.py` 转码成 AAC/m4a 进包
/// （iOS 不认 Ogg —— `AVAudioPlayer` 只吃 AAC / ALAC / MP3 / PCM）。
final class PianoPlayer: NSObject, AVAudioPlayerDelegate {

    /// 全局一份。
    ///
    /// ## 为什么不跟着界面走
    ///
    /// 采样解码完要占内存（57 个半音一共约 9 MB）。
    /// 跟着界面创建/销毁的话，每次进 F0 页都要重新解码一遍 ——
    /// 用户点音名时又得等几十毫秒才响。
    static let shared = PianoPlayer()

    /// MIDI → 播放器。
    private var players: [Int32: AVAudioPlayer] = [:]

    /// 当前正在响的那个参考音。
    ///
    /// 连续点格子时不能叠着放：每个采样峰值 −1 dBFS，两个一起响就会
    /// 让系统混音器削波，听起来就是「爆破音」。参考音本来就是单个、
    /// 用来听音高的，所以后一个把前一个停掉（单音）。
    private var activePlayer: AVAudioPlayer?

    /// 每次点音递增。旧的「淡出后开新音」定时器醒来时，
    /// 如果已经不是最新的那次点击，就什么都别做。
    ///
    /// （`DispatchWorkItem.cancel()` 并不会阻止已提交的 block 跑 ——
    /// 之前连点两下时两个 block 都会启动，旧的那个又 `stop()` 新音，
    /// 所以「还是有一点」爆破音。）
    private var playSequence = 0

    /// 锁：播放器的创建要保证只有一个线程在做。
    private let lock = NSLock()

    /// 这次播放是我们自己激活的会话吗（播完要关掉）。
    private var ownsSession = false

    private override init() {
        super.init()
    }

    /// 播一个键。
    ///
    /// - Parameters:
    ///   - midi: MIDI 号。
    ///   - sessionHeldByCaller: 调用方（监听中的参考音通道）已经把会话
    ///     切到 `.playback` 并保证激活 —— 这里不要再改类别或注册
    ///     「播完自动 deactivate」，否则会把调用方的会话停掉。
    /// - Returns: 这个音的时长（毫秒）；没有采样时返回 0。
    ///   调用方用它来决定「什么时候恢复音高分析」。
    @discardableResult
    func play(midi: Int32, sessionHeldByCaller: Bool = false) -> Int {
        guard PianoNotes.shared.isAvailable(midi: midi) else { return 0 }
        guard let player = player(for: midi) else { return 0 }

        if sessionHeldByCaller {
            // 会话归调用方管：之前没监听时自己借的会话别在播放完后被顺手关掉。
            ownsSession = false
        } else {
            ensureSession()
        }
        let durationMs = Int((player.duration * 1000).rounded())

        // 直接 `stop()` 一个正在响的音会把波形从当前幅度瞬间切成 0 ——
        // 那就是连点时听到的「爆破音」（pop）。先让上一个音在 20 ms 内
        // 淡到 0，停掉后再开新音；同一时间只有一个参考音。
        // 连点两下时也要只让最后一次点击启动新音（见 playSequence）。
        playSequence += 1
        let sequence = playSequence
        if let previous = activePlayer, previous.isPlaying {
            previous.setVolume(0, fadeDuration: 0.02)
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.026) { [weak self] in
                guard let self, self.playSequence == sequence else { return }
                previous.stop()
                previous.volume = 1
                self.start(player)
            }
            return durationMs + 26
        }
        start(player)
        return durationMs
    }

    /// 真正开始播一个采样（已经处理过淡出 / 会话）。
    private func start(_ player: AVAudioPlayer) {
        player.currentTime = 0
        player.volume = 1
        player.play()
        activePlayer = player
    }

    /// 拿到（必要时创建）某个键的播放器。
    private func player(for midi: Int32) -> AVAudioPlayer? {
        lock.lock()
        defer { lock.unlock() }
        if let existing = players[midi] { return existing }

        let key = PianoNotes.shared.assetKey(midi: midi)
        guard let url = Bundle.main.url(
            forResource: "piano_\(key)",
            withExtension: "m4a"
        ) else {
            NSLog("[PianoPlayer] 找不到采样：piano_\(key).m4a")
            return nil
        }
        guard let player = try? AVAudioPlayer(contentsOf: url) else {
            NSLog("[PianoPlayer] 打不开采样：piano_\(key).m4a")
            return nil
        }
        player.delegate = self
        player.prepareToPlay()
        players[midi] = player
        return player
    }

    /// 播完了 —— 把会话关掉（只关我们自己激活的那次）。
    ///
    /// ## 为什么用代理而不是 `play(completionHandler:)`
    ///
    /// `AVAudioPlayer` **没有**那个方法（只有 `play()` 和 `play(at:)`）。
    /// 「放完了」的通知走代理 `audioPlayerDidFinishPlaying(_:successfully:)`。
    func audioPlayerDidFinishPlaying(_ player: AVAudioPlayer, successfully flag: Bool) {
        DispatchQueue.main.async { [weak self] in
            guard let self, self.activePlayer === player else { return }
            self.activePlayer = nil
            self.releaseSessionIfNeeded()
        }
    }

    /// 确保音频会话是活动状态。
    ///
    /// ## 两种情况
    ///
    /// - **正在监听**：会话已经是 `.playAndRecord` 且是活动的
    ///   （`AudioSession.configure` 里激活过），这里什么都不用做。
    ///   注意**不能**改类别 —— 改了就断了采集。
    /// - **没在监听**：会话是停用的（停止监听时会 `deactivate`）。
    ///   这时候借一条媒体播放通道（和回放一样），播完再关。
    private func ensureSession() {
        let session = AVAudioSession.sharedInstance()
        if session.category == .playAndRecord {
            try? session.setActive(true)
            return
        }
        lock.lock()
        ownsSession = true
        lock.unlock()
        try? session.setCategory(.playback, mode: .default)
        try? session.setActive(true)
    }

    /// 播完把会话关掉（只关我们自己激活的那次）。
    private func releaseSessionIfNeeded() {
        lock.lock()
        let owned = ownsSession
        ownsSession = false
        lock.unlock()
        guard owned else { return }
        try? AVAudioSession.sharedInstance().setActive(
            false,
            options: .notifyOthersOnDeactivation
        )
    }
}
