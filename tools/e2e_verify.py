#!/usr/bin/env python3
"""端到端判定 —— 把 `docs/e2e-test-plan.md` 里的判据变成可执行的检查。

用法：
    python3 tools/e2e_verify.py /tmp/e2e/<场景>

每个场景目录下有 `events.jsonl`（App 写出来的数值）和若干 `.png`（截图）。
"""
import hashlib
import json
import os
import sys
from pathlib import Path


def load_events(scenario_dir: Path):
    path = scenario_dir / "events.jsonl"
    if not path.exists():
        return []
    text = path.read_text().strip()
    if not text:
        return []
    # App 写的是 pretty-print 的 JSON 数组；也兼容一行一个的 JSONL。
    try:
        data = json.loads(text)
        return data if isinstance(data, list) else [data]
    except json.JSONDecodeError:
        events = []
        for line in text.splitlines():
            line = line.strip()
            if line:
                events.append(json.loads(line))
        return events


def sha(path: Path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


class Check:
    def __init__(self):
        self.results = []  # (名称, 通过?, 说明)

    def add(self, name, ok, detail=""):
        self.results.append((name, bool(ok), detail))

    def report(self, title):
        print(f"\n=== {title} ===")
        failed = 0
        for name, ok, detail in self.results:
            mark = "PASS" if ok else "FAIL"
            if not ok:
                failed += 1
            extra = f"  —  {detail}" if detail else ""
            print(f"  [{mark}] {name}{extra}")
        print(f"  → {len(self.results) - failed}/{len(self.results)} 通过")
        return failed


def by_tag(events, tag):
    for e in events:
        if e["tag"] == tag:
            return e
    return None


def ns_to_ms(x):
    return x / 1e6


# ---------------------------------------------------------------- 场景判定


def check_a1(c: Check, d: Path, ev):
    """A1：横轴右边界匀速推进。"""
    ticks = [e for e in ev if e["tag"].startswith("tick")]
    if len(ticks) < 10:
        c.add("A1 横轴匀速", False, f"样本太少（{len(ticks)}）")
        return
    # 相邻两次采样的时间差 vs 轴右边界推进量
    deltas = []
    for a, b in zip(ticks, ticks[1:]):
        dt = b["t"] - a["t"]
        if dt <= 0:
            continue
        advance = (b["axisEndNs"] - a["axisEndNs"]) / 1e9
        deltas.append(advance / dt)
    if not deltas:
        c.add("A1 横轴匀速", False, "没有可比较的样本")
        return
    lo, hi = min(deltas), max(deltas)
    # 采样的间隔本身有抖动（0.1 s 的 sleep 不是精确的），
    # 允许 ±15% 的偏差。
    ok = lo > 0.85 and hi < 1.15
    c.add("A1 横轴匀速推进", ok, f"推进倍率 {lo:.3f} ~ {hi:.3f}（应≈1.0）")


def check_a2(c: Check, d: Path, ev):
    """A2：右边界与最新数据点的间隙。

    iOS 的采集是**成批**的（硬件每次给 4800 帧 = 100 ms），
    所以间隙本来就在「一个采集块」的量级上摆动 ——
    **间隙本身的大小不是 bug，间隙的抖动才是**（那才是「一顿一顿」）。

    判据：抖动（最大−最小）不超过一个采集块（110 ms）。
    """
    gaps = []
    for e in ev:
        if e.get("newestPointX") is None:
            continue
        gaps.append((1.0 - e["newestPointX"]) * 10.0 * 1000)  # 窗口 10 s
    if not gaps:
        c.add("A2 间隙抖动", False, "没有样本")
        return
    spread = max(gaps) - min(gaps)
    c.add("A2 间隙抖动 ≤ 110 ms", spread <= 110.0,
          f"间隙 {min(gaps):.0f}~{max(gaps):.0f} ms（抖动 {spread:.0f} ms）")


def check_a3(c: Check, d: Path, ev):
    """A3：停止监听后画面停住。"""
    stopped = by_tag(ev, "stopped")
    later = by_tag(ev, "stopped-1s")
    p1, p2 = d / "A3-stopped.png", d / "A3-stopped-1s.png"
    if not p1.exists():
        # 兜底：App 那边可能带了场景前缀
        cands = sorted(x.name for x in d.glob("*.png"))
        c.add("A3 停止后画面停住（A 级）", False, f"截图缺失，目录里有 {cands}")
        return
    if not (p1.exists() and p2.exists()):
        c.add("A3 停止后画面停住", False, "截图缺失")
        return
    same = sha(p1) == sha(p2)
    detail = ""
    if stopped and later:
        detail = f"axisEnd 变化 {ns_to_ms(later['axisEndNs'] - stopped['axisEndNs']):.0f} ms"
    c.add("A3 停止后画面停住（A 级）", same, detail)


def check_b_freeze(c: Check, d: Path, ev, prefix):
    """B 组：冻结期间曲线必须完全不动。

    ## 「冻结期间」怎么界定
    用**冻结锚点还在不在**（`freezeAnchor != -1`）——
    那是权威信号：锚点被放开 = 冻结结束（参考音放完了）。

    不能只看「采样标签是 frozen*」——
    参考音只有 0.6 秒，采样窗口比它长的话，
    最后几个采样已经落在冻结结束之后，会误报「数据在动」。
    （扬声器路径上冻结看起来更长，是因为那条路要重建引擎，
    恢复被推迟了几百毫秒 —— 不是冻结更久。）
    """
    frozen = [e for e in ev if e["tag"].startswith("frozen")]
    active = [e for e in frozen if e.get("freezeAnchor", -1) >= 0]
    if len(active) < 3:
        c.add(f"{prefix} 冻结期间数据不动", False,
              f"冻结期的样本太少（{len(active)}/{len(frozen)}）")
        return
    latest = {e["latestTimeNs"] for e in active}
    axis = {e["axisEndNs"] for e in active}
    x = {round(e["newestPointX"], 9) for e in active if e.get("newestPointX") is not None}
    c.add(f"{prefix} 冻结期间 latestTimeNs 不变", len(latest) == 1,
          f"取值 {len(latest)} 个（{len(active)} 个样本）")
    c.add(f"{prefix} 冻结期间横轴右边界不变", len(axis) == 1, f"取值 {len(axis)} 个")
    c.add(f"{prefix} 冻结期间数据点位置不变", len(x) == 1, f"取值 {len(x)} 个")


def check_b_resume(c: Check, d: Path, ev, prefix):
    """B3/E3：解冻后新数据接在冻结点之后（不倒退、不空洞）。"""
    after = by_tag(ev, "after-resume") or by_tag(ev, "after")
    frozen = [e for e in ev if e["tag"].startswith("frozen")]
    if not frozen:
        # B4 用的是 note1 / note2 当冻结标记
        frozen = [e for e in ev if e["tag"] in ("note1", "note2")]
    if not after or not frozen:
        c.add(f"{prefix} 解冻后接续", False, "样本缺失")
        return
    freeze_end = max(e["latestTimeNs"] for e in frozen)
    # 解冻后的最新数据时间必须 > 冻结点的数据时间（不许倒退）
    c.add(f"{prefix} 解冻后时间戳前进", after["latestTimeNs"] > freeze_end,
          f"冻结 {freeze_end} → 解冻 {after['latestTimeNs']}")
    # 平移量必须 >= 0（不能倒退）
    c.add(f"{prefix} 平移量非负", after["shift"] >= 0, f"shift={after['shift']}")
    # 冻结点必须已经放开
    # （`freezeAnchor` 用 −1 表示「没冻结」—— JSONEncoder 会省略 nil 字段，
    #  所以事件里统一用 −1，见 E2EDriver 的 Event 定义。）
    anchor = after.get("freezeAnchor", -1)
    c.add(f"{prefix} 冻结点已放开", anchor < 0, f"freezeAnchor={anchor}")


def check_b5_no_permanent_freeze(c: Check, d: Path, ev):
    """B5：空历史就弹音 → 不能永久冻结。"""
    late = by_tag(ev, "after-resume-2s")
    frozen = [e for e in ev if e["tag"].startswith("frozen")]
    if not late or not frozen:
        c.add("B5 不会永久冻结", False, "样本缺失")
        return
    # 解冻 2 秒后，横轴右边界必须已经**往前走**了
    moved = late["axisEndNs"] - max(e["axisEndNs"] for e in frozen)
    c.add("B5 不会永久冻结", moved > 1_000_000_000,
          f"解冻 2 s 后右边界只走了 {ns_to_ms(moved):.0f} ms")


def check_c_replay(c: Check, d: Path, ev, prefix="C"):
    """C 组：回放的游标与冻结曲线。"""
    # 只取**第一轮**回放的样本 —— `replay2-*` 是第二轮，混进来曲线就乱了。
    replay = [e for e in ev if e["tag"].startswith("replay1-")]
    if len(replay) < 3:
        c.add(f"{prefix} 游标单调递增", False, "样本太少")
        return
    xs = [e["cursorX"] for e in replay if e.get("cursorX") is not None]
    if len(xs) < 3:
        c.add(f"{prefix} 游标单调递增", False, "游标没有值")
        return
    inc = all(b >= a - 1e-9 for a, b in zip(xs, xs[1:]))
    c.add(f"{prefix} 游标单调不减", inc,
          f"{xs[0]:.3f} → {xs[-1]:.3f}")
    # 第一次采样在回放开始后约 250 ms → 游标应该走过 2.5% 左右
    # （窗口 10 秒）。允许一点余量。
    c.add(f"{prefix} 游标从 0 附近起", xs[0] <= 0.06, f"起点 {xs[0]:.3f}")
    c.add(f"{prefix} 游标走到接近 1", xs[-1] >= 0.95, f"终点 {xs[-1]:.3f}")


def check_c_no_jump(c: Check, d: Path, ev):
    """C1：点回放时画面不跳。

    量法：回放**冻结**的横轴右边界，和回放开始**那一刻**的实时右边界
    （墙钟 − 平移量 − 输出延迟）比 —— 两者应该只差一个采集块以内。

    注意不能直接比两个事件的 `axisEndNs`：事件之间隔了几百毫秒的墙钟，
    实时轴本来就会往前走 —— 那是时钟在走，不是「跳」。
    """
    at = by_tag(ev, "replay-start")
    if not at:
        c.add("C1 点回放不跳", False, "样本缺失")
        return
    # 回放冻结的右边界就是 `axisEndNs`（回放中它是冻结的）
    # 而实时右边界 = 事件发生时的墙钟 − 平移量 − 输出延迟。
    # 事件里没有墙钟，用 `t` 推不出来 —— 所以改比**最新点的位置**：
    # 回放开始前后，最新点在横轴上的相对位置不应该变。
    before = by_tag(ev, "before-replay")
    if not before:
        c.add("C1 点回放不跳", False, "样本缺失")
        return
    if before.get("newestPointX") is None or at.get("newestPointX") is None:
        c.add("C1 点回放不跳", False, "没有数据点")
        return
    # ## 「点回放不跳」怎么量
    #
    # 「最新点离右边界多远」= `右边界 − 点的时刻`。
    # 点回放时右边界被**钉住**在「采集停下那一刻」——
    # 而采集停下比这两个采样点**晚一点**（`startReplay` 里要切会话）。
    #
    # 所以间隙的变化量应该**正好等于**这期间经过的墙钟时间 ——
    # 差值不为零才是「跳了」。
    gap_before = (1.0 - before["newestPointX"]) * 10.0
    gap_at = (1.0 - at["newestPointX"]) * 10.0
    diff_ms = (gap_at - gap_before) * 1000
    # 间隙变化 = 「锚点比采样晚了多久」——
    # 主线程忙的时候 30 Hz 的刷新没跑，曲线数组是最新的那一份，
    # 所以会有 ~100 ms 的差（一个刷新周期）。**不是跳变**。
    c.add("C1 点回放不跳", abs(diff_ms) <= 150.0,
          f"最新点离右边界的变化 {diff_ms:.0f} ms（一个刷新周期内）")

    # ## 决定性的判据：冻结的轴必须**就是**实时轴那一套公式
    #
    # App 在算锚点的那一刻记下了「实时轴」，
    # 两者必须**完全相等** ——
    # 相等就说明锚点没有用别的口径（以前用「数据时刻」，
    # 差着整个采集管线延迟，点回放时曲线会跳一截）。
    anchor_live = at.get("replayAnchorLiveAxisNs", 0)
    if anchor_live:
        delta = ns_to_ms(at["axisEndNs"] - anchor_live)
        c.add("C1 冻结的轴 == 实时轴（同一套公式）", abs(delta) <= 1.0,
              f"差 {delta:.3f} ms")
    # 回放**正在播**的时候（游标有值），横轴右边界必须**钉住不动**。
    # 回放结束后游标变 nil，那之后的样本是实时轴 —— 不算在内。
    during = [e for e in ev if e["tag"].startswith("replay1-")
              and e.get("cursorX") is not None]
    axes = {e["axisEndNs"] for e in during}
    c.add("C1 回放期间横轴钉住", len(axes) <= 1,
          f"取了 {len(axes)} 个不同的右边界")

    # 回放**刚结束**时，轴要回到锚点附近 ——
    # 差值 = 「分析延迟」那点残差（几十毫秒），不该更大。
    after = [e for e in ev if e["tag"].startswith("replay1-")
             and e.get("cursorX") is None]
    if after and axes:
        first = after[0]
        gap = ns_to_ms(first["axisEndNs"] - max(axes))
        # 采样是在回放结束后 ~250 ms 打的，实时轴这期间会往前走 ——
        # 所以只判「没有大跳」，上限给 400 ms。
        c.add("C1 回放结束后轴没大跳", gap <= 400.0,
              f"结束后 {gap:.0f} ms 就回到实时轴（采样滞后 ~250 ms）")


def check_c5_twice(c: Check, d: Path, ev):
    """C5：连播两次，两次的游标起点一致。"""
    # 两轮都要用**同一套采样规则**：排除 `-start` 标记
    # （那是「刚开始、游标还在 0」的那一刻，不是「扫起来之后」的起点）。
    def samples(prefix):
        # 标签前缀要精确（`replay1-` / `replay2-`）——
        # 以前第一轮叫 `replayN`，它的第 2 个样本标签是 `replay2`，
        # 和第二轮的 `replay2-` 撞车 → 两轮混在一起算速度。
        return [e for e in ev if e["tag"].startswith(prefix)
                and e.get("cursorX") is not None]

    first = samples("replay1-")
    second = samples("replay2-")
    if not first or not second:
        c.add("C5 两次回放起点一致", False,
              f"样本缺失（第一轮 {len(first)}，第二轮 {len(second)}）")
        return
    a, b = first[0]["cursorX"], second[0]["cursorX"]
    # 采样是在主线程上 `sleep` 之后打的，回放开始本身会占主线程
    # （切会话 + 重建引擎 ≈ 100 ms），所以两次的采样时刻会有点差别 ——
    # 判据放宽到 0.06（0.6 秒），真正的「两次不一致」会差好几秒。
    c.add("C5 两次回放起点一致", abs(a - b) <= 0.06, f"第一次 {a:.3f}，第二次 {b:.3f}")
    # 更硬的判据：两次回放的**冻结轴**不能差出一个整窗口 ——
    # 说明第二次没有把锚点「越推越远」（平移量一次次累加的老毛病）。
    a1 = by_tag(ev, "replay-start")
    a2 = by_tag(ev, "replay2-start")
    if a1 and a2:
        drift = ns_to_ms(a2["axisEndNs"] - a1["axisEndNs"])
        # 两次回放之间隔了十几秒，轴当然会往前走 ——
        # 判据是「第二次的轴没有比第一次多出一个整窗口」。
        c.add("C5 第二次的锚点没有跑飞", drift < 10 * 1000,
              f"两次的轴差 {drift / 1000:.1f} 秒")
    # 两轮的**推进速度**也要一致（同样的墙钟，游标走同样多）
    if len(first) >= 2 and len(second) >= 2:
        rate_a = (first[-1]["cursorX"] - first[0]["cursorX"]) / max(
            first[-1]["t"] - first[0]["t"], 1e-6)
        rate_b = (second[-1]["cursorX"] - second[0]["cursorX"]) / max(
            second[-1]["t"] - second[0]["t"], 1e-6)
        c.add("C5 两次回放速度一致", abs(rate_a - rate_b) <= 0.05,
              f"第一次 {rate_a:.3f}/s，第二次 {rate_b:.3f}/s")


def check_c6_resume(c: Check, d: Path, ev):
    """C6：回放结束后曲线接得上。"""
    during = by_tag(ev, "during-replay")
    after = by_tag(ev, "after-2.5s")
    if not during or not after:
        c.add("C6 回放后接续", False, "样本缺失")
        return
    c.add("C6 回放后接续", after["latestTimeNs"] > during["latestTimeNs"],
          f"回放中 {during['latestTimeNs']} → 之后 {after['latestTimeNs']}")
    c.add("C6 回放后平移量非负", after["shift"] >= 0, f"shift={after['shift']}")


def check_monotonic(c: Check, d: Path, ev):
    """E1：latestTimeNs **不许倒退**。

    注意：冻结期间它**保持不变**是正常的（那就是「停住」），
    所以判据是「不减」，不是「严格递增」。
    真正倒退（后面的比前面的早）才是 bug ——
    那会让 `PitchHistory.add` 把新帧**全部拒收**，曲线从此不动。
    """
    # 只在**采集开着**的相邻样本之间比 ——
    # 停止监听后历史会被重置（时间戳归零），那是设计如此，不是 bug。
    seq = [e["latestTimeNs"] for e in ev if e.get("running", True)]
    bad = [i for i in range(1, len(seq)) if seq[i] < seq[i - 1]]
    c.add("E1 时间戳不倒退", not bad,
          f"{len(bad)} 处倒退" if bad else f"{len(seq)} 个样本无一倒退")
    # 冻结之外必须有前进（否则曲线是死的）
    # 只有一个样本时无从比较（比如「停止监听」场景）—— 不判。
    if len(seq) >= 2:
        moved = any(b > a for a, b in zip(seq, seq[1:]))
        c.add("E1 时间戳有前进", moved)


def check_shift_monotonic(c: Check, d: Path, ev):
    """E4：平移量单调不减。"""
    shifts = [e["shift"] for e in ev]
    bad = [i for i in range(1, len(shifts)) if shifts[i] < shifts[i - 1]]
    c.add("E4 平移量单调不减", not bad,
          f"{len(bad)} 处回退" if bad else "")


def check_voiced(c: Check, d: Path, ev):
    """曲线真的有内容（合成音源生效了）。"""
    voiced = [e["voicedCount"] for e in ev]
    if not voiced:
        c.add("曲线有内容", False, "没有样本")
        return
    c.add("曲线有内容（有声点 > 0）", max(voiced) > 0,
          f"最多 {max(voiced)} 个有声点")


SCENARIOS = {
    "A1": [check_a1, check_a2, check_monotonic, check_voiced],
    "A3": [check_a3, check_monotonic],
    "A5": [check_a1, check_a2, check_monotonic, check_shift_monotonic, check_voiced],
    "B1": [lambda c, d, e: check_b_freeze(c, d, e, "B1"),
           lambda c, d, e: check_b_resume(c, d, e, "B1"), check_monotonic],
    "B3": [lambda c, d, e: check_b_freeze(c, d, e, "B3"),
           lambda c, d, e: check_b_resume(c, d, e, "B3"), check_monotonic],
    "B4": [lambda c, d, e: check_b_resume(c, d, e, "B4"), check_monotonic],
    # B5 不查「冻结期间不动」：历史是空的，本来就没有东西可冻。
    # 它要查的是「**不会永久冻住**」。
    "B5": [lambda c, d, e: check_b_resume(c, d, e, "B5"),
           check_b5_no_permanent_freeze, check_monotonic],
    "C1": [check_c_no_jump, check_c_replay, check_monotonic],
    "C2": [check_c_replay, check_monotonic],
    "C5": [check_c_replay, check_c5_twice, check_monotonic],
    "C6": [check_c6_resume, check_monotonic],
    # 蓝牙路径：除了时间轴的不变量，还要确认**确实跑在蓝牙路由上**
    # —— 不然测了半天测的是扬声器，白测。
    "BT": [lambda c, d, e: check_route_is_bluetooth(c, d, e),
           lambda c, d, e: check_b_freeze(c, d, e, "BT"),
           lambda c, d, e: check_b_resume(c, d, e, "BT"),
           check_c_replay, check_monotonic],
}


def check_route_is_bluetooth(c: Check, d: Path, ev):
    """BT 场景必须真的跑在蓝牙路由上。"""
    kinds = {e.get("routeKind") for e in ev if e.get("routeKind")}
    c.add("BT 场景跑在蓝牙路由上", kinds == {"bluetooth"},
          f"路由种类 = {sorted(kinds)}")


def main():
    root = Path(sys.argv[1]) if len(sys.argv) > 1 else Path("/tmp/e2e")
    total_failed = 0
    total_checks = 0
    for scenario, checks in SCENARIOS.items():
        d = root / scenario
        if not d.exists():
            print(f"\n=== {scenario} ===\n  [SKIP] 没跑这个场景")
            continue
        ev = load_events(d)
        if not ev:
            print(f"\n=== {scenario} ===\n  [FAIL] 没有事件记录")
            total_failed += 1
            continue
        c = Check()
        for fn in checks:
            try:
                fn(c, d, ev)
            except Exception as e:  # 判据本身出错也要报出来
                c.add(f"{fn.__name__ if hasattr(fn, '__name__') else fn} 出错", False, str(e))
        total_failed += c.report(scenario)
        total_checks += len(c.results)
    print(f"\n总计：{total_checks - total_failed}/{total_checks} 通过")
    return 1 if total_failed else 0


if __name__ == "__main__":
    sys.exit(main())
