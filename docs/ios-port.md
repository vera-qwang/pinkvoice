# iOS 端口说明

PinkVoice 的 iOS 版与 Android 版**共用同一套分析核心**。
这份文档记录端口过程中的结构、决策与踩坑。

> **文档约定（贯穿本仓库所有文档）**
>
> - **§A 当前实现（以此为准）** —— 参数、行为、结构，可以逐条对着代码核对。
> - **§B 历史与踩坑（保留记录，参数可能已过时）** —— 排查过程、方案取舍、失败尝试。
>
> 改代码时改 §A；踩坑经验留在 §B，**不要删**——那是这个项目最值钱的部分。

---

# §A 当前实现（以此为准）

## 1. 仓库布局

```
voicetools/
├── apps/
│   ├── android/          Gradle 模块 :apps:android —— Android 应用
│   │   ├── src/main/     平台胶水（AudioRecord/AudioTrack）+ Compose UI
│   │   ├── src/ai/       AI 版专属（网络、识别、TTS、AI UI）
│   │   ├── src/offline/  主版专属（AI 页的 stub）
│   │   ├── src/test/     共享单测（JVM）
│   │   └── src/testAi/   AI 版专属单测（JVM）
│   └── ios/              SwiftUI 应用（XcodeGen 工程，非 Gradle 模块）
├── core/
│   ├── audio/            Gradle 模块 :core:audio —— 纯 DSP 核心（KMP）
│   │   └── src/commonMain/kotlin/com/vera/pinkvoice/audio/
│   └── ai/               Gradle 模块 :core:ai —— AI 协议大脑（KMP）
├── docs/  scripts/  tools/  gradle/
```

命名规则：**目录名 = Gradle 模块名 = 包名最后一段**。
`core/audio` ↔ `com.vera.pinkvoice.audio`，`core/ai` ↔ `com.vera.pinkvoice.ai`。

## 2. 模块边界

| 能力 | 归属 | 理由 |
|---|---|---|
| DSP 算法、缓冲区、历史曲线、质量判定 | `core/audio` | 唯一实现，两端共用 |
| 回放/延迟对齐的**状态** | `core/audio` | 逻辑微妙易错，必须共享 + 被单测守住 |
| 回放/延迟对齐的**线程编排** | 各平台自持 | `wait/notify`、`Thread.isAlive` 无 Kotlin/Native 对应物 |
| 采集/播放/设备路由 | 各平台自持 | Android=AudioRecord/AudioTrack，iOS=AVAudioEngine |
| AI 协议/事件解析/提示词/状态归约 | `core/ai` | 避免 Swift 侧重写一遍手写的 JSON/SSE 解析 |
| AI 传输层（WebSocket） | 各平台自持 | Android=Java-WebSocket，iOS=URLSessionWebSocketTask |
| 设置持久化 | 各平台自持 | Android=SharedPreferences，iOS=UserDefaults / Keychain |
| UI | 各平台自持 | Android=Compose，iOS=SwiftUI |

**为什么 `core` 拆成 `audio` + `ai` 两个模块**：Android 主版（offline flavor）
不依赖 `:core:ai`，从而兑现 README 里「AI 的代码、权限和字符串全部在 AI 版里；
主版不编译它们」与「主版零第三方依赖」这两条承诺。

## 3. 为什么 iOS 端不复用 Android 的线程编排

`core/audio` 里被采集线程和 UI 线程共享的那几个类
（`PitchHistory` / `FormantHistory` / `SpectrogramHistory` / `VoiceQualityAnalyzer` /
`PcmRingBuffer` / `AudioMemoryRecorder` / `ReplayAnalysisFeed`）用 `@Synchronized`
和 `synchronized(lock)` 保护。这些在 **commonMain 里是编译错误**：

- `kotlin.jvm.Synchronized` 自 Kotlin 2.1 起在 commonMain **直接报错**；
- `kotlin.synchronized(lock) { }` 只声明在 JVM 的 stdlib 里；
- `kotlin.concurrent` 包里**没有** `Synchronized`（只有 `Volatile` 和 `atomics`）。

而 `wait()` / `notify()`、`Thread.isAlive`、`Executor` 在 Kotlin/Native 上
**没有对应物**。

因此边界是：**状态共享，编排各平台自持**。
回放时间轴（`ReplayTimeline`）、快照缓冲（`ReplayBuffer`）这些**状态**放进
`core/audio`；「起哪个线程、什么时候 join」这类**编排**留在各端。

这些类的并发语义是真机踩坑换来的（回放与采集同时改环形缓冲、采集线程推进到
一半被 UI 线程清零……），所以 Phase 1 的改造只换**同步方式**、不动算法，
每一步都要跑全量单测。

## 4. commonMain 的硬规则

写在 `CONTRIBUTING.md` 里，review 时逐条看：

| 规则 | 原因 |
|---|---|
| 不用 `java.*` / `javax.*` | commonMain 没有 |
| 不用 `kotlin.jvm.Synchronized` / `kotlin.synchronized` | Kotlin 2.1 起在 commonMain 是编译错误 |
| 不用 `kotlin.jvm.Volatile`，用 `kotlin.concurrent.Volatile` | 同上；JVM 上两者是同一个类型别名，行为完全一致 |
| 不用 `java.lang.ThreadLocal` | JVM 专有；`kotlin.native.concurrent.ThreadLocal` 属于 freezing 时代，Kotlin 2.1 起是 error |
| 不用 `String.format` | 只存在于 JVM，且**受 locale 影响**（德语 locale 下 `%.1f` 打逗号小数点） |
| 不用 `java.util.Arrays.sort(a, from, to)` | commonMain 没有区间排序 |
| 不用 `androidx.annotation.*` | AndroidX 不是 common 的 |
| 不用 `android.util.Log` | 平台日志走 `DspLog`（expect/actual） |

## 5. `copyArray`：为什么自己写一份 `System.arraycopy`

见 `core/audio/src/commonMain/kotlin/com/vera/pinkvoice/audio/ArrayCopy.kt`。

一句话：**JVM 上 `copyInto` 内部就是 `System.arraycopy`，但 Kotlin/Native 上
对「区间非法」的处理不同（那边 clamp，JDK 抛异常）**，而本工程有几处**故意
依赖**「长度非法就崩」来暴露并发 bug（`VoiceQualityAnalyzer` 里
`rateFill - consumed` 变负的分支）。换成 clamp 会把「崩溃」变成「静默的错数据」。

所以 `copyArray` 自己实现，语义严格对齐 JDK，两个平台行为一致。

## 6. 数值一致性

`kotlin.math.exp/log/log10/sin/cos/atan2/pow` 在 Kotlin/Native 上落到 **Apple libm**，
在 JVM 上是 `java.lang.Math` —— **非正确舍入，预期 1 ulp 差异**。
而 `PolynomialRoots` / `LpcAnalyzer` 的注释明确要求与旧实现**逐位一致**，
且对 Praat 标定到 F1 1.4 Hz / F2 2.3 Hz。

近奇异 10×10 Toeplitz 求解可能放大该差异。对策（Phase 2）：

1. JVM 侧导出**黄金向量**（固定输入 → LPC 系数/多项式根/YIN τ/共振峰/音高），
   落成仓库内固定文件；
2. iOS 侧 `iosSimulatorArm64Test` 读同一份向量并断言容差；
3. 容差与偏差写进本文件；README 不承诺「逐位相同」，只承诺「在 X 容差内一致」。

## 7. iOS 端的隐私边界（与 Android 不同，必须说清楚）

Android 主版的「**没有 INTERNET 权限**」是**系统级可验证**的承诺。
**iOS 没有这个机制** —— 任何 App 都有网络能力，无法在系统层剥离。

所以 iOS 端只能承诺可审计的等价物：

- 二进制内无广告/统计/追踪 SDK；音频只存在于内存，不落盘；
- 仅在用户主动接通 AI 会话时，才把音频发往**用户自己配置的**百炼端点；
- API Key 存在 Keychain（`kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`），
  比 Android 的「应用私有 prefs」更强。

App Store 审核红线：iOS App **内不得出现引导下载 Android 版**的文案
（3.1.1 / 4.2）。跨平台说明只放仓库 README。

---

# §B 历史与踩坑（保留记录，参数可能已过时）

## 目录重整：为什么从 `app/` 挪到 `apps/android/`

`app/` 是 Gradle 模板生成的名字，在只有一个平台时没问题；一旦有两个平台应用，
`app/` + `iosApp/` 这种搭配既不对称（一个全小写一个驼峰）又冗余（「App」重复）。

改成 `apps/android/` + `apps/ios/` 之后：

- 两个平台应用归在 `apps/` 下，一眼可辨；
- `core/` 单独放共享代码，和「平台应用」这个概念分开；
- 目录名 = 模块名 = 包名最后一段，映射没有例外要记。

代价：Gradle 模块路径从 `:app` 变成 `:apps:android`，仓库内 15 处引用要改
（CI 两个 workflow、`scripts/verify-apk-permissions.sh`、README/CONTRIBUTING/docs）。
**发布产物名 `dist/pinkvoice-<版本>.apk` 不变**，外部用户无感。

## 一次脚本事故：四个文件被截断

改 import 时用脚本批量插入，脚本里算「import 块的最后一行」用的是
**文件里最后一个 import 行** —— 而新 import 是 append 到**文件末尾**的，
于是「import 块」被算成了整个文件，`lines[:first] + block + lines[last+1:]`
把文件内容全冲掉了。

四个文件（Fft / NoiseGate / Spectrogram / PolynomialRoots）当场只剩几行 import。

**教训**：批量改文件时，先 `git show HEAD:<path> > <path>` 备份；
写完立刻 `wc -l` 对一下行数，别等到编译报错才发现。
（本文件的 `git mv` 保留了历史，所以恢复是 `git show` 一条命令的事。）

## `PolynomialRoots` 的 `ThreadLocal` 换成实例字段

原实现是 `object PolynomialRoots` + `private val scratch = object : ThreadLocal<Scratch>()`，
注释写着「求根在采集线程上跑，而单元测试可能并发调用 —— 全局共享的工作区会互相踩」。

`java.lang.ThreadLocal` 是 JVM 专有；Kotlin/Native 那一支的
`kotlin.native.concurrent.ThreadLocal` 属于 freezing 时代的东西
（freezing API 自 Kotlin 2.1 起是 **error**），不能拿来顶替。

改成 `class PolynomialRoots` + 实例字段：

- 生产路径：`LpcAnalyzer` 持有一个实例，而分析器是**单线程**的（采集线程一路用到底），
  工作区天然不会被别人踩；
- 并发路径：每个调用方各建一个实例，互不干扰 —— 和 `ThreadLocal` 想解决的
  是同一件事，只是改用「实例」而不是「线程」划界，语义更直白，也不依赖平台原语。

**零分配的性质不变**：工作区复用，只有第一次（或阶数变大时）才真的分配。
`PolynomialRootsTest.theIterationDoesNotAllocate` 守住这条。

## `FormantSmoother` 的中位数：区间排序在 commonMain 里不存在

原来用 `java.util.Arrays.sort(scratch, 0, n)` —— JVM 专有，而且 commonMain
**没有区间排序**（`FloatArray.sort()` 只能整表排）。

折中：把 `scratch` 里没用到的尾巴 `[n, size)` 填成 `Float.MAX_VALUE`，
整表排序，再取 `scratch[n / 2]`。

**结果完全一致**，前提是有效值全是有限的：`Float.MAX_VALUE` 是最大的有限值，
整表排序后**前 n 个必然就是那 n 个有效值**，而 `scratch[n / 2]` 的下标 < n。

这里顺带收紧了一个守卫：`add()` 的无效判断从 `f1Hz <= 0f` 改成 `!(f1Hz > 0f)`。
原因：`NaN <= 0f` 是 **false** —— 原来 NaN 会被当成有效值混进环形缓冲，
中位数就可能变成 NaN，界面上直接显示「NaN」。改成 `!(x > 0f)` 之后 NaN 被挡住。

这不是「为了移植而改行为」：它修的是一个**显示 NaN** 的真 bug，
而且让两个平台的排序结果不依赖平台的 NaN 排序语义（Native 的排序对 NaN 的
处理不必与 JVM 的 `Arrays.sort` 相同）。

## `Diagnostics` 里藏着的 `android.util.Log`

`VoiceQualityAnalyzer` 依赖 `Diagnostics`，而 `Diagnostics` 用的是 `android.util.Log`。
从 `VoiceQualityAnalyzer` 自己的 import 列表里**看不出**这个依赖 ——
它是间接的，移植时才会炸。

改成 `expect object DspLog { fun d(tag: String, msg: String) }`：
Android 实际实现落 logcat，iOS 实际实现落 `NSLog`。

## `String.format` 的两个问题

一是 **commonMain 里没有**（kotlin-stdlib 的 `StringsJVM.kt` 里才有）。
二是它**受 locale 影响** —— `"%.1f".format(1.23)` 在德语 locale 下打印 `1,23`。
诊断日志是要拿去跟别人对数字的，逗号小数点会让对账的人以为程序算错了。

所以手写了 `formatHz` / `formatFixed`（`core/audio/.../DiagFormat.kt`），
固定用 `'.'` 作小数点，取整语义对齐 Java 的 `%.Nf`（HALF_UP，负数远离零）。

注意：这和 `kotlin.math.roundToInt` **不一样** —— 后者是向 +∞ 取整，
`-0.5.roundToInt()` 得到 0，而 Java 的 `%.0f` 给 -1。频率都是正数，
理论上撞不上，但这份代码是给「对数字」用的，语义还是对齐 Java 比较好。
