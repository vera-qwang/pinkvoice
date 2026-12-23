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
    /// 采样解码完要占内存（29 个键一共约 7 MB）。
    /// 跟着界面创建/销毁的话，每次进 F0 页都要重新解码一遍 ——
    /// 用户点音名时又得等几十毫秒才响。
    static let shared = PianoPlayer()

    /// MIDI → 播放器。
    private var players: [Int32: AVAudioPlayer] = [:]

    /// 锁：播放器的创建要保证只有一个线程在做。
    private let lock = NSLock()

    /// 这次播放是我们自己激活的会话吗（播完要关掉）。
    private var ownsSession = false

    private override init() {
        super.init()
    }

    /// 播一个键。
    ///
    /// - Parameter midi: MIDI 号。
    /// - Returns: 这个音的时长（毫秒）；没有采样时返回 0。
    ///   调用方用它来决定「什么时候恢复音高分析」。
    @discardableResult
    func play(midi: Int32) -> Int {
        guard PianoNotes.shared.isAvailable(midi: midi) else { return 0 }
        guard let player = player(for: midi) else { return 0 }

        ensureSession()
        player.currentTime = 0
        let durationMs = Int((player.duration * 1000).rounded())
        player.play()
        return durationMs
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
            self?.releaseSessionIfNeeded()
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
