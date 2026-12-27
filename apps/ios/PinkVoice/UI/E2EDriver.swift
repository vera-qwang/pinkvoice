#if DEBUG
import SwiftUI
import UIKit

/// 真机上的**端到端驱动器**（DEBUG 专用）。
///
/// ## 为什么要有
///
/// iOS 的曲线时间轴这轮连着出了好几个问题，而**看代码看不出来** ——
/// 有几处注释和实际行为正好相反（比如「数据速率回到 46.9 Hz」，
/// 实测是 9.8 Hz）。
///
/// 所以定规矩：**先量，再改**。
/// 这个驱动器把关键数值和**真机上的界面截图**都落盘，
/// 拉回本地逐项核对（见 `docs/e2e-test-plan.md`）。
///
/// ## 怎么用
///
/// ```bash
/// # 跑一个场景
/// xcrun devicectl device process launch --device <udid> --console \
///     com.vera.pinkvoice -- -PVE2E scenario=B3
///
/// # 拉产物（App 沙箱里的 Documents/e2e）
/// xcrun devicectl device copy --device <udid> \
///     --domain-type appDataContainer --domain-identifier com.vera.pinkvoice \
///     --source Documents/e2e --destination /tmp/e2e
/// ```
///
/// 产物：
/// - `events.jsonl` —— 每个关键时刻的数值（横轴右边界、最新数据点的 x、
///   游标的 x、平移量、冻结锚点……）
/// - `*.png` —— 关键时刻的**曲线截图**（用 `ImageRenderer` 渲染，
///   物理设备不支持系统截图，但这个可以）
enum E2E {

    /// 一个关键时刻的记录。
    struct Event: Codable {
        var t: Double            // 相对启动的秒数
        var tag: String          // 标记（"before-freeze" / "after-freeze" / …）
        var latestTimeNs: Int64  // 历史里最后一个点的时刻
        var shift: Int64         // 显示时间轴的平移量
        /// 冻结锚点；**−1 = 没冻结**。
        ///
        /// 用 −1 而不是 `nil`：`JSONEncoder` 默认**省略** nil 字段，
        /// 下标按名字取会 KeyError。
        var freezeAnchor: Int64
        var axisEndNs: Int64     // 横轴右边界（= 现在用的那个锚点）
        var newestPointX: Double?// 最新数据点在画布上的 x（0~1）
        var cursorX: Double?     // 回放游标的 x（0~1）
        var pointCount: Int      // 曲线上的点数
        var voicedCount: Int     // **有声**的点数（曲线真正画出来的部分）
        var ambientRms: Double   // 环境响度（麦克风在不在工作）
        var outputOffsetNs: Int64 // 输出延迟补偿（纳秒）
        var replaying: Bool
        var running: Bool        // 采集是不是开着（停止后历史会被重置）
        var routeKind: String    // 当前输出设备的种类（speaker / bluetooth / …）
        /// **实时**轴的右边界（忽略回放冻结）——
        /// 用来验「回放冻结的轴 == 实时轴」（点回放不跳）。
        var liveAxisEndNs: Int64
        /// 回放锚点那一瞬的实时轴（0 = 没回放过）。
        var replayAnchorLiveAxisNs: Int64
    }

    /// 跑一个场景。返回 false = 场景名不认识。
    @MainActor
    static func run(scenario: String, model: PinkVoiceModel) async -> Bool {
        let recorder = Recorder(scenario: scenario)
        Recorder.shared = recorder
        scenarioPrefix = scenario
        // 打开**合成音源** —— 真机上麦克风可能收不到声音，
        // 那样曲线是空的，截图验不了任何东西。
        model.e2eSyntheticTone = true
        // 落盘目录：App 沙箱的 Documents/e2e
        let dir = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("e2e", isDirectory: true)
        // **先清空** —— 否则上一次场景的截图会混进来，
        // 拉回本地之后分不清哪个是哪次的。
        try? FileManager.default.removeItem(at: dir)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)

        await scenarioBody(scenario, model: model, recorder: recorder, dir: dir)
        recorder.finish(dir: dir)
        print("[PVE2E] scenario \(scenario) done → \(dir.path)")
        return true
    }

    @MainActor
    private static func scenarioBody(
        _ scenario: String,
        model: PinkVoiceModel,
        recorder: Recorder,
        dir: URL
    ) async {
        switch scenario {

        // —— 组 A：实时曲线 ——
        case "A1":
            model.start()
            await sleep(1.0)
            recorder.mark("listening", model)
            // 连续 20 次采样，看横轴右边界是否匀速
            for i in 0..<20 {
                await sleep(0.1)
                recorder.mark("tick\(i)", model)
            }
            await capture(model, dir: dir, name: "listening")

        // —— 组 B：参考音冻结 ——
        case "B1", "B3", "B5":
            model.start()
            // B5：刚监听就弹（历史是空的）→ 不能永久冻结
            let waitBeforeNote: Double = (scenario == "B5") ? 0.2 : 2.5
            await sleep(waitBeforeNote)
            recorder.mark("before-freeze", model)
            await capture(model, dir: dir, name: "before")
            model.playPianoNote(midi: 60)
            await sleep(0.2)
            recorder.mark("frozen", model)
            await capture(model, dir: dir, name: "frozen")
            // 冻结期间连采 8 次 —— 画面应该一模一样
            for i in 0..<8 {
                await sleep(0.08)
                recorder.mark("frozen\(i)", model)
            }
            await capture(model, dir: dir, name: "frozen-late")
            // 等它弹完
            await sleep(1.2)
            recorder.mark("after-resume", model)
            await capture(model, dir: dir, name: "after")
            // 再等一会儿，确认**没有永久冻结**
            await sleep(2.0)
            recorder.mark("after-resume-2s", model)
            await capture(model, dir: dir, name: "after-2s")

        // —— 组 C：回放 ——
        case "C1", "C2", "C5":
            model.start()
            await sleep(3.0)
            recorder.mark("before-replay", model)
            await capture(model, dir: dir, name: "before")
            _ = model.startReplay()
            recorder.mark("replay-start", model)
            await capture(model, dir: dir, name: "replay-start")
            // 游标扫过**整个窗口**（10 秒）—— 采样要够久，
            // 否则游标只走到 30% 就停了，看起来像「没走完」。
            for i in 0..<44 {
                await sleep(0.25)
                // 标签带 `replay1-` 前缀 —— 以前叫 `replay\(i)`，
                // 那样第 2 个样本的标签就是 `replay2`，
                // 和第二轮的 `replay2-` **撞车**，
                // 算「两次回放的速度」时两轮混在一起。
                recorder.mark("replay1-\(i)", model)
            }
            await capture(model, dir: dir, name: "replay-end")
            model.stopReplay()
            recorder.mark("replay-stopped", model)
            await sleep(1.5)
            recorder.mark("after-replay", model)
            await capture(model, dir: dir, name: "after")
            if scenario == "C5" {
                // 第二次回放
                await sleep(1.0)
                recorder.mark("before-replay2", model)
                _ = model.startReplay()
                recorder.mark("replay2-start", model)
                for i in 0..<44 {
                    await sleep(0.25)
                    recorder.mark("replay2-\(i)", model)
                }
                await capture(model, dir: dir, name: "replay2")
                model.stopReplay()
                recorder.mark("after-replay2", model)
            }

        // —— 组 B/C：蓝牙路径 ——
        //
        // 蓝牙下的时间轴和扬声器**不一样**：
        // - 采样率变成 16 kHz（HFP）；
        // - 链路上多出几十到几百毫秒的延迟，
        //   而 iOS 报的 `outputLatency` **不含**这部分（实测还是 10 ms）；
        // - 采集块大小也可能变。
        //
        // 所以要单独跑一遍，确认「蓝牙下曲线照样是匀速的、
        // 冻结照样停得住、回放游标照样对得上」。
        case "BT":
            model.start()
            await sleep(2.5)
            recorder.mark("before", model)
            await capture(model, dir: dir, name: "before")
            // 冻结（弹参考音）
            model.playPianoNote(midi: 60)
            await sleep(0.2)
            recorder.mark("frozen", model)
            // 采样要**比参考音短**（C4 是 0.6 秒）——
            // 否则最后几个采样已经落在「音放完、冻结结束」之后，
            // 判据会误报「冻结期间数据在动」。
            // 真正的判据是「冻结锚点还在不在」，见 tools/e2e_verify.py。
            for i in 0..<10 {
                await sleep(0.05)
                recorder.mark("frozen\(i)", model)
            }
            await capture(model, dir: dir, name: "frozen")
            await sleep(1.5)
            recorder.mark("after", model)
            // 回放
            await sleep(1.5)
            _ = model.startReplay()
            recorder.mark("replay-start", model)
            for i in 0..<44 {
                await sleep(0.25)
                recorder.mark("replay1-\(i)", model)
            }
            await capture(model, dir: dir, name: "replay")
            model.stopReplay()
            recorder.mark("replay-stopped", model)
            await sleep(1.5)
            recorder.mark("after-replay", model)
            await capture(model, dir: dir, name: "after-replay")

        // —— 组 D：交叉场景 ——
        case "D1":
            model.start()
            await sleep(2.0)
            model.playPianoNote(midi: 64)
            recorder.mark("note", model)
            await sleep(1.5)
            recorder.mark("after-note", model)
            _ = model.startReplay()
            recorder.mark("replay", model)
            await sleep(3.0)
            model.stopReplay()
            recorder.mark("after-replay", model)
            await sleep(2.0)
            recorder.mark("final", model)
            await capture(model, dir: dir, name: "final")

        // —— 组 A：停止 / 重新开始 ——
        case "A3":
            model.start()
            await sleep(2.0)
            recorder.mark("running", model)
            await capture(model, dir: dir, name: "running")
            model.stop()
            await sleep(0.4)
            recorder.mark("stopped", model)
            await capture(model, dir: dir, name: "stopped")
            await sleep(1.0)
            recorder.mark("stopped-1s", model)
            await capture(model, dir: dir, name: "stopped-1s")

        // —— 组 A：连续监听，验证横轴匀速 ——
        case "A5":
            model.start()
            await sleep(1.0)
            for i in 0..<40 {
                await sleep(0.25)
                recorder.mark("tick\(i)", model)
            }
            await capture(model, dir: dir, name: "final")

        // —— 组 B：连续弹两个音 ——
        case "B4":
            model.start()
            await sleep(2.0)
            recorder.mark("before", model)
            model.playPianoNote(midi: 60)
            await sleep(0.6)
            recorder.mark("note1", model)
            model.playPianoNote(midi: 67)
            await sleep(0.6)
            recorder.mark("note2", model)
            await sleep(2.0)
            recorder.mark("after", model)
            await capture(model, dir: dir, name: "after")

        // —— 组 C：回放完的接续 ——
        case "C6":
            model.start()
            await sleep(3.0)
            recorder.mark("before-replay", model)
            _ = model.startReplay()
            await sleep(2.0)
            recorder.mark("during-replay", model)
            await capture(model, dir: dir, name: "during")
            model.stopReplay()
            recorder.mark("stopped", model)
            await sleep(0.5)
            recorder.mark("after-0.5s", model)
            await capture(model, dir: dir, name: "after-0.5s")
            await sleep(2.0)
            recorder.mark("after-2.5s", model)
            await capture(model, dir: dir, name: "after-2.5s")

        default:
            print("[PVE2E] 不知道的场景：\(scenario)")
        }
    }

    // MARK: - 采集

    /// 记录一个时刻的状态。
    @MainActor
    static func mark(_ tag: String, _ model: PinkVoiceModel) {
        Recorder.shared?.mark(tag, model)
    }

    /// 把**当前画面**渲染成 PNG。
    ///
    /// ## 为什么不用屏幕快照
    ///
    /// `snapshotView(afterScreenUpdates:)` + `drawHierarchy` 抓不到
    /// Metal 画的内容 —— 实测拉回来的图**全白**。
    ///
    /// `ImageRenderer` 能画 `Canvas`（只要视图不走 `TimelineView` 分支，
    /// 见 `curveSnapshotView()` 的说明）。
    /// 当前场景名（截图文件名前缀用）。
    nonisolated(unsafe) static var scenarioPrefix = "E2E"

    /// 把**当前画面**渲染成 PNG（见下面的说明）。
    @MainActor
    static func capture(_ model: PinkVoiceModel, dir: URL, name: String) {
        // ## 抓**真实屏幕**
        //
        // 用 `ImageRenderer` 渲染曲线视图有两个问题：
        // 1. 它渲染不了 `TimelineView`（曲线的 Canvas 在里面）→
        //    实测坐标轴出来了、曲线是空的（所以快照视图要走静态分支）；
        // 2. 它每次都**重新渲染** → 停止监听后轴还在走 →
        //    两张截图不一样，而**真实屏幕是不重绘的**（留着最后一帧）。
        //
        // 所以 A 级（画面逐像素一致）必须抓真屏幕。
        guard let window = UIApplication.shared.connectedScenes
            .compactMap({ $0 as? UIWindowScene })
            .flatMap({ $0.windows })
            .first(where: { $0.isKeyWindow })
        else {
            print("[PVE2E] 找不到窗口：\(name)")
            return
        }
        let renderer = UIGraphicsImageRenderer(bounds: window.bounds)
        let image = renderer.image { _ in
            // `drawHierarchy` 能画 CoreGraphics 的内容（包括 SwiftUI 的 Canvas）。
            window.drawHierarchy(in: window.bounds, afterScreenUpdates: true)
        }
        guard let data = image.pngData() else {
            print("[PVE2E] 编码失败：\(name)")
            return
        }
        let url = dir.appendingPathComponent("\(scenarioPrefix)-\(name).png")
        try? data.write(to: url)
        print("[PVE2E] 截图 → \(url.lastPathComponent) (\(data.count) bytes)")
    }

    static func sleep(_ seconds: Double) async {
        try? await Task.sleep(nanoseconds: UInt64(seconds * 1_000_000_000))
    }

    /// 事件记录器。
    final class Recorder {
        /// 当前场景的记录器（由 [run] 设置）。
        static var shared: Recorder?
        private let lock = NSLock()
        private var events: [Event] = []
        private let start = Date()
        let scenario: String

        init(scenario: String) {
            self.scenario = scenario
        }

        @MainActor
        func mark(_ tag: String, _ model: PinkVoiceModel) {
            let ev = Event(
                t: Date().timeIntervalSince(start),
                tag: tag,
                latestTimeNs: model.analyzerLatestTimeNs,
                shift: model.curveTimeline.shift,
                freezeAnchor: model.curveTimeline.freezeAnchor ?? -1,
                axisEndNs: model.curveAxisEndNs,
                newestPointX: model.curveNewestPointXRatio,
                cursorX: model.curveCursorXRatio,
                pointCount: model.curvePointCount,
                voicedCount: model.curveVoicedPointCount,
                ambientRms: model.ambientRms,
                outputOffsetNs: model.curveOutputOffsetNs,
                replaying: model.isReplaying,
                running: model.state.isRunning,
                routeKind: model.output.kind.name,
                liveAxisEndNs: model.curveLiveAxisEndNs,
                replayAnchorLiveAxisNs: model.replayAnchorLiveAxisNs
            )
            lock.lock(); defer { lock.unlock() }
            events.append(ev)
            print("[PVE2E] \(tag): latest=\(ev.latestTimeNs) shift=\(ev.shift) " +
                  "freeze=\(ev.freezeAnchor ?? -1) axisEnd=\(ev.axisEndNs) " +
                  "newestX=\(ev.newestPointX ?? -1) cursorX=\(ev.cursorX ?? -1) " +
                  "n=\(ev.pointCount) voiced=\(ev.voicedCount) amb=\(ev.ambientRms) " +
                  "outOff=\(ev.outputOffsetNs / 1_000_000)ms")
        }

        func finish(dir: URL) {
            lock.lock(); defer { lock.unlock() }
            let encoder = JSONEncoder()
            encoder.outputFormatting = [.prettyPrinted, .sortedKeys]
            if let data = try? encoder.encode(events) {
                try? data.write(to: dir.appendingPathComponent("events.jsonl"))
            }
            print("[PVE2E] 事件 \(events.count) 条 → events.jsonl")
        }
    }
}
#endif
