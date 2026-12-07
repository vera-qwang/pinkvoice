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

## 0. 现状：iOS 版没有 AI

> 2026-12-07 起，**iOS 版删掉了 AI 实时语音对话**。

原因和后果：

- iOS 侧的 7 个 AI Swift 文件（Qwen 客户端、设置存储、钥匙串、上行桥……）全部删除；
- `core/ai` **不再有 iOS 目标** —— 它只服务 Android 的 AI flavor；
- iOS 的 framework 由 `core/audio` 直接产出（`PinkVoiceCore`），App 只链接这一个；
- **二进制里不含任何网络代码**：`otool -L` 看不到 CFNetwork / Network.framework，
  符号表里没有 `QwenSession` / `SecItemAdd`。App Store 隐私标签可以填
  「不收集数据」，而且有代码依据。

所以下面凡是提到 AI 的地方，基本都是**历史记录**（§B 那几节），不再是现状。

仍然成立的一条：**一个 App 只能链一个 Kotlin framework**。
现在天然只有一个，但那条规矩别忘 —— 见 §B 里那次 SIGABRT。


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
| **音高分析流水线**（抽取 → YIN → 历史） | `core/audio` | 见 §9：**必须**共用，否则两端读数会漂 |
| ~~AI 会话状态机~~ | ~~`core/ai`~~ | **已移除** |
| 回放/延迟对齐的**状态** | `core/audio` | 逻辑微妙易错，必须共享 + 被单测守住 |
| 回放/延迟对齐的**线程编排** | 各平台自持 | `wait/notify`、`Thread.isAlive` 无 Kotlin/Native 对应物 |
| 采集/播放/设备路由 | 各平台自持 | Android=AudioRecord/AudioTrack，iOS=AVAudioEngine |
| ~~AI 协议/事件解析/提示词/状态归约~~ | ~~`core/ai`~~ | **2026-12 已从 iOS 移除** —— iOS 版不做 AI 对话 |
| ~~AI 传输层（WebSocket）~~ | ~~各平台自持~~ | **已随 AI 一起移除**（iOS 侧） |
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

### 4.1 「JVM 上编得过」不等于「iOS 上编得过」

**这条踩过好几次，值得单列。**

JVM 的 `commonMain` 照样能看见 `java.lang` —— `Math`、`System`、`Thread`
在 JVM 上是**自动导入**的。所以：

```kotlin
Math.PI            // JVM 上没报错，iOS 上：Unresolved reference 'Math'
System.arraycopy   // 同上
```

也就是说，**只跑 JVM 的单测是抓不到这类问题的**。
改 `core/audio` 之后必须至少跑一次 iOS 编译：

```bash
./gradlew :core:audio:compileTestKotlinIosSimulatorArm64
```

CI 的 `core` job（macos runner）会跑完整的
`:core:audio:iosSimulatorArm64Test` —— **真的在 iOS 上执行那些断言**，
不是只编译。

## 5. 单测分几处

| 位置 | 跑在哪 | 里面是什么 |
|---|---|---|
| `core/audio/src/commonTest` | **JVM 和 iOS 都跑** | 纯算法断言（203 个用例 / 34 个测试类） |
| `core/ai/src/commonTest` | **仅 JVM** | AI 协议断言（88 个用例）。`core/ai` 已无 iOS 目标 |
| `apps/android/src/test` | 仅 JVM | 文件 IO、反射（分配计数）、真线程并发、`VoiceEngine` |
| `apps/android/src/testAi` | 仅 JVM（AI flavor） | Android 专属的 UI 映射 |
| `apps/ios/PinkVoiceTests` | 仅 iOS | **互操作层**冒烟测试（不是算法测试） |

> **2026-12-06 更新**：装上 Xcode 27.2 后，iOS 侧已经真的编出来了。
> `xcodebuild build` 在模拟器（Debug）和真机（Release, arm64）两个配置下都成功。

**分界线是「能不能在 iOS 上跑」**：只要断言不依赖 JVM 专有的东西，
就往 `commonTest` 放 —— 这样两端跑的是**同一份**断言。

`apps/ios/PinkVoiceTests` 只测「Swift 能不能正确地用这个 API」
（参数顺序、类型转换），**不重复测算法** ——
算法由 `core/*/src/commonTest` 负责，在 iOS 模拟器上真跑。

`core/audio` 的单测用 `kotlin.test`（不是 JUnit4）。
批量转换的脚本在 `tools/convert_junit_to_kotlin_test.py`。

**JUnit4 和 kotlin.test 的参数顺序是相反的**：

| JUnit4 | kotlin.test |
|---|---|
| `assertEquals(msg, expected, actual)` | `assertEquals(expected, actual, msg)` |
| `assertEquals(msg, expected, actual, delta)` | `assertEquals(expected, actual, delta, msg)` |
| `assertTrue(msg, condition)` | `assertTrue(condition, msg)` |
| `assertArrayEquals(msg, expected, actual)` | `assertContentEquals(expected, actual, msg)` |

转换完**必须核对**：把迁移前后的断言规范化（去掉消息、比较 exp/act/delta）
逐一对照，确认没有断言被改弱或改错位置。

### 5.1 随机数：自己写一个 LCG

`java.util.Random` 在 commonMain 里不存在；`kotlin.random.Random` 虽然跨平台，
但**同一个种子在 JVM 和 Kotlin/Native 上产生不同的序列** ——
那会让「同一份测试」在两个平台上跑出**不同的输入**，测的就不是同一件事了。

所以 `core/audio/src/commonTest/.../TestRandom.kt` 里自己写了一个 LCG
（Numerical Recipes 的参数），结果只取决于种子，**两个平台逐位一致**。

顺带一条原则：测试里**尽量断言性质**（「白噪声不该产生高置信度音高」），
而不是断言某个随机序列下的具体数字 —— 前者换平台、换种子都成立。

## 6. `copyArray`：为什么自己写一份 `System.arraycopy`

见 `core/audio/src/commonMain/kotlin/com/vera/pinkvoice/audio/ArrayCopy.kt`。

一句话：**JVM 上 `copyInto` 内部就是 `System.arraycopy`，但 Kotlin/Native 上
对「区间非法」的处理不同（那边 clamp，JDK 抛异常）**，而本工程有几处**故意
依赖**「长度非法就崩」来暴露并发 bug（`VoiceQualityAnalyzer` 里
`rateFill - consumed` 变负的分支）。换成 clamp 会把「崩溃」变成「静默的错数据」。

所以 `copyArray` 自己实现，语义严格对齐 JDK，两个平台行为一致。

## 7. 数值一致性

`kotlin.math.exp/log/log10/sin/cos/atan2/pow` 在 Kotlin/Native 上落到 **Apple libm**，
在 JVM 上是 `java.lang.Math` —— **非正确舍入，预期 1 ulp 差异**。
而 `PolynomialRoots` / `LpcAnalyzer` 的注释明确要求与旧实现**逐位一致**，
且对 Praat 标定到 F1 1.4 Hz / F2 2.3 Hz。

近奇异 10×10 Toeplitz 求解可能放大该差异。对策（Phase 2）：

1. JVM 侧导出**黄金向量**（固定输入 → LPC 系数/多项式根/YIN τ/共振峰/音高），
   落成仓库内固定文件；
2. iOS 侧 `iosSimulatorArm64Test` 读同一份向量并断言容差；
3. 容差与偏差写进本文件；README 不承诺「逐位相同」，只承诺「在 X 容差内一致」。

### 7.1 黄金向量是怎么做的

| 文件 | 谁写 | 内容 |
|---|---|---|
| `GoldenVectorSpec.kt` | 手写 | **输入规格**（怎么合成信号、什么速率） |
| `GoldenVectorCases.kt` | 手写 | **计算**（生成器与测试共用这一份，避免自证） |
| `GoldenVectorData.kt` | **生成** | 期望值（由 JVM 跑出来） |
| `GoldenVectorTest.kt` | 手写 | 在两个平台上重算，与期望值比对 |
| `GoldenVectorGenerator.kt` | 手写 | 生成器（JVM 专属，在 `androidUnitTest`） |

重新生成：

```bash
./gradlew :core:audio:testDebugUnitTest \
  -PregenerateGolden=true --tests '*GoldenVectorGenerator*' --rerun-tasks
```

> 用 **Gradle 属性**（`-P`）而不是 `-D`：Gradle 的 `-D` 只设到
> **Gradle 自己的 JVM**，测试 JVM 看不到 —— 这一点也踩过。

覆盖的用例（都在 **11 kHz 分析域**，和生产链路一致）：

| 用例 | 测什么 |
|---|---|
| `pitch_220hz` / `pitch_131hz` | YIN 的检出频率 |
| `lpc_vowel_a` | LPC 系数（order=10 → 11 个） |
| `formants_vowel_a` | F1 / F2 / F3 |
| `roots_vowel_a` | 多项式根（频率 + 带宽） |
| `fft_1khz` | FFT 峰值幅度 |
| `spectrum_1khz` | 频谱图上的 dB |
| `resampler_16k_11k` | 16 kHz → 11 kHz 重采样（长度 + RMS） |

### 7.2 容差怎么定的

底层差异是 1 ulp（≈1e-16 相对），但它会经过几层放大：

- LPC 的 10×10 Toeplitz 求解**接近奇异** → 条件数大，误差被放大；
- Durand-Kerner 求根是**迭代**的 → 每轮的 1 ulp 会累积；
- 抛物线插值（YIN 的峰值定位）会放大相邻两点的微小差异。

所以容差不能是 1 ulp，也不能大到失去意义。取值原则：
「**比现有单测紧一个数量级以上，但给得出 1 ulp 的传播留够空间**」。

| 用例 | 容差 | 参照 |
|---|---|---|
| 音高 | 1e-3 Hz（≈0.003 cent） | 现有单测是 30 cent —— 紧 10000 倍 |
| LPC 系数 | 1e-6 | 现有单测是 0.01 |
| 共振峰 | 0.05 Hz | 对 Praat 的标定误差是 1.4 / 2.3 Hz —— 紧 30 倍 |
| 多项式根 | 0.5 Hz | 求根是迭代的，容差必须宽一些 |
| FFT 幅度 | 1e-6 | |
| 频谱 dB | 0.01 dB | |
| 重采样 | 1e-6 | |

**CI 上 macos runner 跑 `iosSimulatorArm64Test` 时，
这些容差就是「两端差多少」的第一手数据。**
如果实测差异比容差小很多，就把容差收紧 —— 收紧的依据是实测，不是猜。

### 7.3 合成元音信号的两个坑

**第一个**：共振器的冲激响应是 `exp(-π·bw·t)·sin(2π·f·t)` ——
带宽 80 Hz 的话衰减时间常数只有 `1/(π·80) ≈ 4 ms`。
直接拿三个衰减正弦相加，几十毫秒后信号就没了；
而 LPC 的分析窗是 50 ms —— 窗里全是静音，`analyze` 会因能量为 0 直接失败，
算出来的系数**全是 0**。

真实的元音是**每 10 ms（基频 100 Hz）重新激励一次**共振器。
所以 `vowelA()` 是「声门脉冲串激励三个共振器」，信号才是持续的。

**第二个**：`LpcAnalyzer.analyze()` 之前必须先调 `prepare(frameSize)` ——
`work` 缓冲初始是空数组，不 prepare 的话**第一次** analyze 一定返回 false。

### 7.4 `Spectrogram.analyze` 的 offset 是窗中心

`analyze(samples, offset, count)` 的窗以 `offset` 为中心，
`offset < fftSize/2` 的话窗放不下，整列返回 `-120`（全黑）。
测频谱时 offset 要给 `fftSize/2`。

## 8. 分析流水线：为什么必须共用，而不是「照着写一遍」

采集（48 kHz）→ FIR 抽取（16 kHz）→ YIN 音高检测 → 音高历史

这条链路上**每一环的参数都会影响结果**：
FIR 的截止频率与抽头数、YIN 的窗口与跳距、历史的平滑方式。
哪怕只差一个参数，读数就不一样。

而这个 App 的价值是「看着自己的音高曲线练」——
用户在两个平台之间切换，「同一个声音，读数应该一样」这个最基本的信任就没了。

所以它是 `core/audio` 的 `PitchPipeline`，两端**同一个对象**：

```kotlin
class PitchPipeline(
    captureRate: Int = 48000,
    analysisRate: Int = 16000,
    val history: PitchHistory = PitchHistory(),
)
```

Android 那边把 `history` 注入进去（界面直接读同一个对象），
iOS 那边通过 `PitchAnalyzerBridge` 访问。

### 门面：`PitchAnalyzerBridge`

Kotlin/Native 导出到 Swift 时，有些类型用起来很别扭：

- `FloatArray` → `KotlinFloatArray`（不是 Swift 的 `[Float]`）；
- `List<T>` → `KotlinMutableList`；
- `data class` 的 `copy()` **默认值没了** —— 13 个参数全得写。

所以包了一层门面，**只暴露 Swift 友好的简单类型**。

## 9. iOS 端的三个「必须不一样」的地方

### 9.1 音频会话：`.measurement` 模式

iOS 默认会做一些「友好」的信号处理：自动增益（AGC）和一些滤波。
它们对**录音**是好事，对**音高分析**是灾难 ——
系统增益会改变信号的幅度包络，而 YIN 靠包络找周期，增益一漂，检出的频率就跟着漂。

`.measurement` 模式是 Apple 文档写明的「不做自动增益调整」的会话模式。

**不做这一步的症状**：iOS 上偶尔偏高半个档位。
看着像算法问题，其实是系统在动手 —— 这种 bug 最难查。

对应 Android 侧显式关掉 `AutomaticGainControl` 和 `NoiseSuppressor`。

### 9.2 返听：没有耳机就不返听

用手机内置扬声器返听，麦克风会拾取自己的监听声，形成**正反馈啸叫**；
而且分析到的也是被延迟污染的声音。

所以**没接耳机就只做监测**。插拔耳机要立刻反映到返听开关上。

### 9.3 延迟：iOS 没有 `AudioTimestamp` 的等价物

Android 版用 `AudioTimestamp` 测采集延迟、用 `AudioTrack.getTimestamp()`
测播放延迟，能自动补偿「视觉对齐」。

iOS 只有 `AVAudioSession.inputLatency` / `outputLatency` 的**估算值**。
蓝牙耳机的延迟尤其大（Android 实测 378–410 ms）。

所以 iOS 版的「视觉对齐 X ms」是**估计值**，界面上要如实标注 ——
不能写成 Android 那个精确数字。

## 10. iOS 端的隐私边界（与 Android 不同，必须说清楚）

Android 主版的「**没有 INTERNET 权限**」是**系统级可验证**的承诺。
**iOS 没有这个机制** —— 任何 App 都有网络能力，无法在系统层剥离。

所以 iOS 端只能承诺可审计的等价物：

- 二进制内无广告/统计/追踪 SDK；音频只存在于内存，不落盘；
- （已不适用）原先的 AI 上行已随 AI 功能一起移除；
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

## 锁模型：为什么是 `DspLock` 而不是「单写者 + 快照发布」

共享核心里有 7 个类采集线程写、UI 线程读，原来靠 `@Synchronized` /
`synchronized(lock)` 保护。这两个都是 **JVM 专有**：

- `kotlin.jvm.Synchronized` 自 Kotlin 2.1 起在 commonMain **直接编译报错**；
- `kotlin.synchronized(lock) { }` 只声明在 JVM 的 stdlib 里；
- `kotlin.concurrent` 包里**没有** `Synchronized`（只有 `Volatile` 和 `atomics`）。

初版方案是「单写者 + 不可变快照发布」（更「Kotlin/Native」）。
最后没走这条路，理由是：

- 那 7 个类的并发语义是**真机踩坑换来的**（回放与采集同时改环形缓冲、
  采集线程推进到一半被 UI 线程清零……），重写它们等于把资产扔了；
- `SpectrogramHistory` 一次快照要拷 ~98 KB，47 Hz 下发布快照不现实；
- `VoiceQualityAnalyzer` 的 30 个 `@Synchronized` 方法体一行都不用动，
  换成 `lock.withLock { }` 之后**行为逐位不变**。

所以引入 `DspLock`（expect/actual）：

| 平台 | 实现 | 为什么 |
|---|---|---|
| Android | `java.util.concurrent.locks.ReentrantLock` | 和 `@Synchronized` 一样**可重入** |
| iOS | `NSRecursiveLock` | `NSLock` **不可重入**，同线程二次加锁会死锁 |

「可重入」不是可有可无的：`SpectrogramHistory.copyNew` 有一对重载，
外层原来也是 `@Synchronized`，靠可重入锁嵌套两次。

## 一个假绿测试：`Thread.holdsLock`

`FlushStreamingRaceTest` 原来用 `Thread.holdsLock(q)` 断言
「`process()` 期间持有分析器的锁」。

换锁之后它必然失败 —— `Thread.holdsLock` 查的是 **JVM monitor**，
而新的 `DspLock` 不持有对象 monitor。断言的是**实现细节**，不是要守的不变量。

改成行为式断言：另一个线程调 `flushStreaming()`，
如果 `process()` 真的持锁，它就**拿不到锁**；没锁则立刻完成。

**然后又踩了一次**：第一版把「有没有完成」的读取放在了 `process()` 返回
**之后** —— 那时锁已经释放，线程随时可能完成，断言就变成随机的。
平时绿、强制重跑就红。改成在 `beforeCompaction` 回调里（锁还握着的时候）采样。

改完连跑三次稳定通过；再把 `flushStreaming` 的锁去掉验证过，测试会红 ——
**不是空过的测试**。

## 一个真 bug：`Diagnostics` 的「SHOW」那行没关

`VoiceQualityAnalyzer.process()` 里有一行 `Diagnostics.log("SHOW f1=...")`，
**没有** `Diagnostics.enabled` 判断 —— 而同一个类里下面那段根列表/频谱的
诊断是有开关的。结果是**每一帧**都打一行（60 行/秒），正式版也一样。

而 `Diagnostics` 自己的文档写着「默认关闭：正常使用不该刷日志」。

对 iOS 更要命：那边是 `NSLog`，每帧一行会把控制台刷爆。
补上开关后，共享核心的 JVM 单测也不再需要
`testOptions { unitTests.isReturnDefaultValues = true }` 来兜住
「Method d in android.util.Log not mocked」。

## Kotlin 的块注释是**嵌套**的

漏一个 `*/` 的话，编译器报的错在**完全无关的行**。

实测：KDoc 结尾漏了 `*/`，编译器报

```
e: .../QwenSessionEvent.kt:75:1 Syntax error: Unclosed comment.
```

而真正的问题在文件开头第 27 行（离报错位置 48 行）。

原因：Kotlin 的块注释可以嵌套（`/* /* */ */` 合法），
所以 KDoc 里如果再出现 `/*`，就会多开一层。

**对策**：`tools/check_kotlin_comments.py` 扫一遍所有 `.kt` 文件。

```
$ python3 tools/check_kotlin_comments.py .
所有 Kotlin 文件的块注释都配平
```

写这个脚本是因为踩了两次同样的坑，每次都要翻半天。

## `java.util.Base64` 和 `kotlin.io.encoding.Base64` 行为不一样

换到共享核心时踩的。

Java 的解码器对「填充位不是零」是**宽容**的：

```
"bG==" → "l"（丢掉最后 4 个冗余位）
```

Kotlin 的是**严格**的：

```
"bG==" → IllegalArgumentException: The pad bits must be zeros
```

原实现靠 Java 的宽容才「能用」：
`flush()` 把剩下的 1–3 个字符补 `=` 再解。

直接换成标准库的后果：**截断的音频尾组会整段丢掉**
（不是丢掉不完整的那半个字节，是连完好的字节一起丢）。

正确做法是自己算清楚能解出几个完整字节：

| 剩几个字符 | 位数 | 完整字节数 |
|---|---|---|
| 1 | 6 | 0 |
| 2 | 12 | 1 |
| 3 | 18 | 2 |

补 `'A'`（值 0，全零位）凑够 4 个字符，
这样严格解码器也满意（填充位是零）。
解完只取前面那几个**完整**字节 —— 凑出来的最后一个字节是假的，必须丢掉。

## Kotlin/Native 的命名规矩（iOS 侧第一次接 AI 时踩的）

| Kotlin | Swift |
|---|---|
| `object Foo` | `Foo.shared` |
| `enum class Foo { BAR }` | `Foo.bar`（**首字母小写**） |
| `sealed interface Foo` | protocol + **顶层**类（`FooBar(x:)`） |
| `sealed class Foo` | **嵌套**类（`Foo.Bar`） |
| `data class` 的 `copy()` | **默认值没了** —— 全部参数必填 |
| `fun edit(block: Editor.() -> Unit)` | `func edit(block: (Editor) -> Void)` |

最后两条最容易踩：
- `copy()` 要写 13 个参数 → 加了个 `updating(...)` 扩展；
- `Editor.() -> Unit`（带接收者）在 Swift 里是**普通闭包**。

## Swift 的尾逗号是 6.1+ 的语法

`f(a, b,)` 在 Swift 6.1 之前是**语法错误**。

本机的 Swift 5.7 不认，写代码时要注意 ——
或者统一写 `f(a, b)`。

## XcodeGen：两个 framework 要两个 build phase

Kotlin 插件的 `embedAndSignAppleFrameworkForXcode` 一次只能处理一个 framework
（`-Pframework=` 指定哪个就处理哪个）。

所以 `core/audio` 和 `core/ai` 要**两个 build phase**、两次 Gradle 调用，
不能在一个脚本里写两行。

顺序有讲究：音频先、AI 后 —— AI 依赖 core/audio（音高摘要要读音高历史）。

签名配置**不要**写进 `project.yml`：
1. 那个文件在版本库里，不能塞 CI 专属的签名设置；
2. XcodeGen 的 `settings` 只能有一块，追加第二块会让 YAML 重复键；
3. 命令行传参最直白：`xcodebuild ... DEVELOPMENT_TEAM=... CODE_SIGN_IDENTITY=...`。

## XcodeGen 的 framework 搜索路径：`xcode-frameworks` 不是 `bin`

`embedAndSignAppleFrameworkForXcode` 把编好的 framework 放在

```
<模块>/build/xcode-frameworks/<CONFIGURATION>/<SDK_NAME>/
```

不是 `build/bin/...`。后者是**另一类**任务的产物：

| 任务 | 产物路径 | 用途 |
|---|---|---|
| `linkDebugFrameworkIosSimulatorArm64` | `build/bin/iosSimulatorArm64/debugFramework` | 手动链接、测试 |
| `embedAndSignAppleFrameworkForXcode` | `build/xcode-frameworks/Debug/iphonesimulator` | Xcode 集成 |

两条路径的**命名规则完全不同**（一个按架构 + 小写配置，一个按 Xcode 的大写
`$(CONFIGURATION)` + `$(SDK_NAME)`）。写错的话症状是链接时「找不到 framework」。

这个路径不是猜的 —— 反编译 Kotlin Gradle 插件的
`AppleXcodeTasksKt.appleFrameworkDir` 确认的：它先 `.dir("xcode-frameworks")`，
再拼配置和 SDK。

## 构建脚本不需要传任何 `-P` 参数

`embedAndSignAppleFrameworkForXcode` 从 **Xcode 注入的环境变量**里读构建设置：

```
CONFIGURATION  SDK_NAME  ARCHS  TARGET_BUILD_DIR  FRAMEWORKS_FOLDER_PATH
EXPANDED_CODE_SIGN_IDENTITY  ENABLE_USER_SCRIPT_SANDBOXING  ACTION  BUILT_PRODUCTS_DIR
```

所以脚本就三件事：判断要不要跳过、`cd` 到仓库根、调 Gradle。

之前我传了一堆 `-PXCODE_CONFIGURATION=...` —— 那些**不是插件的接口**，
纯属虚构。（反编译 `XcodeEnvironment` 类确认的变量名列表。）

## Kotlin 的函数类型在 Swift 里是**装箱**的

这一条很坑，值得单独记。

```kotlin
var onSamples: ((FloatArray, Int) -> Unit)? = null
```

导出到 ObjC：

```objc
@property void (^ _Nullable onSamples)(PVCKotlinFloatArray *, PVCInt *);
```

注意 `PVCInt *` —— 是**装箱**的 `KotlinInt` 类，不是 `int32_t`。
Swift 侧拿到 `KotlinInt`，用一下还得 `.int32Value`。

而 **Kotlin 的接口**导出成 ObjC protocol，方法参数**保持基本类型**：

```objc
@protocol PVCPitchAnalyzerBridgeAnalysisListener
- (void)onSamplesSamples:(PVCKotlinFloatArray *)samples count:(int32_t)count;
@end
```

Swift 侧直接就是 `Int32`。

所以凡是**跨语言要用的回调**，定义成 `fun interface` 而不是函数类型：

```kotlin
fun interface AnalysisListener {
    fun onSamples(samples: FloatArray, count: Int)
}
fun setAnalysisSamplesListener(listener: AnalysisListener?)
```

代价是 Swift 侧要写一个 class 去 conform（ObjC protocol 是 class-bound，
`struct` 不行），但换来的是**没有装箱转换**。

## 在没有 Xcode 的机器上做 iOS 类型检查

这台机器只有 Command Line Tools（后来连它也被清掉了），
没有完整 Xcode。所以「Swift 能不能编译」一直验不了。

绕过的办法：

1. **弄到 swiftc**：从 swift.org 下 macOS 的 `.pkg`（1.1 GB），
   `/usr/bin/xar -xf` 解开（**不需要 root**），里面的
   `usr/bin/swiftc` 可以直接用。
2. **用 macOS SDK 顶替 iOS SDK**：
   - `AVAudioSession` / `AVAudioApplication` 在 macOS 上标了 unavailable，
     `-Xfrontend -disable-availability-checking` 能关掉这类检查；
   - `import UIKit` 在 macOS 上直接没有 —— 给一个**只声明用到的 API** 的桩模块。
3. **XCTest 不在 SDK 里**（在 Xcode 的 Platforms 目录），也要桩。

这套东西做成了 `tools/typecheck_ios_swift.py`。

### 三个「别骗自己」的细节

**第一，先验证 swiftc 真的能跑。**

`/usr/bin/swiftc` 是个 **xcrun shim**。工具链没了的时候 shim 还在，
但一跑就失败。第一版没验，结果工具拿着坏掉的 shim 跑了一遍、
**stderr 里一行 `error:` 都没有**（全是 xcrun 的抱怨），
于是报了「类型检查通过」。

**这就是假绿。** 这个项目已经吃过一次亏（`Thread.holdsLock` 那个测试），
所以现在：跑之前先 `swiftc --version` 确认输出里有 `Swift version`。

**第二，退出码也要看。**

编译器可能因为别的原因失败（找不到模块、工具链坏了），
那时候不一定有 `error:` 行。只看错误行就会漏。

**第三，桩会过期。**

桩是为了顶替真文件临时写的。真文件加了 API 而桩没跟上，
本地检查就会「通过」而真编译会失败 —— 又是假绿。

所以工具做**漂移检查**：比对真文件和桩的公开 API 名字集合，
不一致就报错并指明「更新桩」。

### 编译器遇到第一个错误就停

这一条差点让我误判：Swift 编译器在某个文件报错后会
`error: fatalError` 中止，**后面文件的错误不会报**。

所以「只看到一个错误」不代表只有一个错误 —— 修完还得再跑。

也因此，凡是用了 iOS 16+ API 的地方都包了 `#if os(iOS)`：

```swift
#if os(iOS)
.contentTransition(.numericText())
#endif
```

`#if` 的**假分支不做类型检查**，所以 macOS 上能过、
iOS 上照常检查（CI 的 `xcodebuild build` 会验）。

## 装上 Xcode 之后才发现的三个真问题

前面所有检查都是「没有 Xcode」时做的，靠的是 macOS SDK + 桩。
装上 Xcode 27.2 之后第一次真编译，冒出三个之前**全都漏掉**的问题。

### 1. `commonTest` 里还有 JUnit4

`Pcm16Test` 从 `core/ai` 搬到 `core/audio` 时只改了 package，没换 import：

```kotlin
import org.junit.Assert.assertTrue   // ← JVM 上有 junit 依赖，能编
```

**JVM 上编得过，iOS 上直接 `Unresolved reference`。**

规则：`core/*/src/commonTest` 里出现 `org.junit` 就是 bug。
转换脚本：`tools/convert_junit_to_kotlin_test.py`。

### 2. Kotlin 的默认参数在 Swift 侧不存在

```kotlin
class ReplayBridge(capacityBytes: Int = 48_000 * 2 * 30)
```

Swift 侧只有 `init(capacityBytes:)` —— 写 `ReplayBridge()` 报
`'init()' is unavailable`。

（`data class` 的 `copy()` 也是同一个坑，见上面「命名规矩」那节。）

### 3. 桩会掩盖「忘了 import」

`PinkVoiceModel.swift` 里用了 `AVAudioApplication` 但**没有 `import AVFoundation`**。

macOS 的检查里没发现，因为我把 `AVAudioApplication` 的桩
**直接加进了编译单元** —— 不 import 也能「看见」它。

**这是用桩的代价**：桩让检查能跑起来，但也让「缺 import」这类错误溜过去。

## `-disable-availability-checking` 会把真 bug 一起关掉

这条值得单独记，因为它造成过一次**假绿**。

在没有 iOS SDK 的机器上，为了让 `AVAudioSession`（macOS 上标了
`unavailable`）能通过检查，我加了：

    -Xfrontend -disable-availability-checking

但这个开关**不只**关掉「某个平台上不可用」，它把 `unavailable` 诊断
一起关了 —— 而 Kotlin/Native 生成的头文件里，**默认参数对应的那个
无参构造就是标了 `unavailable` 的**。

于是 `ReplayBridge()` 在「类型检查」里合法，真编译报错。

**现在的做法**：有能力用真 iOS SDK 时，绝不开这个开关；
只有在完全没有 iOS SDK 的机器上才开，并且明确标注「这类错误查不出来」。

## SwiftUI 的宏：`@State` 也是宏了

Xcode 26+ 里 `@State` / `@Observable` 是**宏**，实现在

    <Xcode>/Platforms/iPhoneOS.platform/Developer/usr/lib/swift/host/plugins

不给路径时 Swift 会自己去调 `swift-plugin-server`。本机（Xcode 27.2）
报 `produced malformed response`，`xcodebuild` 直接失败：

```
error: external macro implementation type 'SwiftUIMacros.StateMacro'
could not be found for macro 'State()';
'.../swift-plugin-server' produced malformed response
```

`project.yml` 里加了：

```yaml
OTHER_SWIFT_FLAGS: "$(inherited) -plugin-path $(DEVELOPER_DIR)/Platforms/iPhoneOS.platform/Developer/usr/lib/swift/host/plugins"
```

用 `$(DEVELOPER_DIR)` 而不是写死 `/Applications/Xcode.app` ——
Xcode 装在别处（或者 Xcode-beta）也对。

## XCTest 是**两半**

写类型检查工具时踩的：

| 部分 | 路径 |
|---|---|
| ObjC 部分（只有 `module.modulemap`） | `<平台>/Developer/Library/Frameworks/XCTest.framework` |
| Swift 的断言（`XCTAssert*`） | `<平台>/Developer/usr/lib/XCTest.swiftmodule` |

只给前者的话，`import XCTest` 能过，但 `XCTAssertEqual` 找不到。
两个路径都要给（`-F` 和 `-I`）。

## 真的编出来了

装上 Xcode 之后：

| 检查 | 结果 |
|---|---|
| `linkDebugFrameworkIosSimulatorArm64`（两个模块） | 成功 |
| `xcodebuild build`（Debug / 模拟器） | **BUILD SUCCEEDED** |
| `xcodebuild build`（Release / 真机 arm64） | **BUILD SUCCEEDED** |
| 产物里有 Kotlin 符号 | 438 个类 |

产物：

- 模拟器 Debug：`PinkVoice`（thin launcher）+ `PinkVoice.debug.dylib`（13 MB）
- 真机 Release：`PinkVoice`（4.5 MB 单文件）+ `.dSYM`

（静态 framework 是**链进二进制**的，所以没有 `Frameworks/` 目录 ——
这不是配置错了。）

## 一个 App 只能链一个 Kotlin framework（否则启动就闪退）

这条是**装上模拟器、第一次真机启动**才发现的，前面所有编译检查都看不出来。

症状：App 装上模拟器，点开 —— **860 ms 后 SIGABRT**，还没进 `main`。
崩溃栈不在 SwiftUI，在 Kotlin 运行时：

```
kotlin::internal::RuntimeAssertFailedPanic
invocation function for block in injectToRuntime()
+[KotlinBase load]
dyld_sim::load_images
```

### 原因

Kotlin/Native 的**每个 framework 都自带一份 Kotlin 运行时**。

而这个 App 之前链接了两个静态 framework（`PinkVoiceCore` + `PinkVoiceAI`），
两份运行时都在 `dyld` 加载镜像时跑 `injectToRuntime`，第二次就断言失败。

验证办法：数一数两个二进制里的符号

```bash
nm PinkVoiceCore.framework/PinkVoiceCore | grep -c "KotlinBase\|injectToRuntime"   # 26
nm PinkVoiceAI.framework/PinkVoiceAI   | grep -c "KotlinBase\|injectToRuntime"   # 26
```

各 26 个 —— 确实是两份运行时。

### 修法

一个 App **只链接一个** Kotlin framework，其余模块用 `export(...)` 打进去。

```kotlin
// core/ai/build.gradle.kts
listOf(iosX64(), iosArm64(), iosSimulatorArm64()).forEach {
    it.binaries.framework {
        isStatic = true
        baseName = "PinkVoiceKit"          // 不再叫 PinkVoiceAI
        export(project(":core:audio"))     // 把音频核心的 API 也装进来
    }
}
```

`export` 要求被导出的模块是 **api** 依赖 —— 用 `implementation` 会报
「依赖未指定为 API-dependencies」。

于是 App 只链接 `PinkVoiceKit`，Swift 侧统一 `import PinkVoiceKit`。
（名字不叫 `PinkVoiceAI` 是因为它装的是**两块**的 API，
叫 AI 会让人以为里面没有音频核心。）

### 为什么编译期发现不了

两段程序各自都是对的：两个 framework 都编得出来，App 也能链接成功
（`ld` 会愉快地把两份运行时都塞进去），**只有真的跑起来才会崩**。

所以「能编译」和「能运行」之间还隔着一段 —— 这段只能靠模拟器/真机。

## `xcodebuild` 的成败要看退出码，不是看日志里的 `BUILD`

我第一版验证脚本是：

```bash
xcodebuild build ... | grep -E "BUILD"
```

结果匹配到了 **环境变量导出**里的那一行 `export BUILD_DIR=...`，
于是报了「BUILD SUCCESSFUL」—— 而真实结果是 `BUILD FAILED`（退出码 65）。

现在一律看**退出码** + 匹配 `** BUILD SUCCEEDED **`（带星号的那个才是结论行）。

这和之前 `Thread.holdsLock` 那个假绿是同一类问题：
**验证手段本身也要被验证。**

## Kotlin/Native 工具链：走 Maven Central

Kotlin Gradle 插件默认从 `download.jetbrains.com` 的 CDN 拉工具链，
而那里的重定向链接经常指向已失效的签名地址（404），下载会**卡住**。

`gradle.properties` 里设了：

```properties
kotlin.native.distribution.downloadFromMaven=true
```

走 Maven Central 上的 `org.jetbrains.kotlin:kotlin-native-prebuilt`，稳定得多。

工具链有 1.3 GB，家目录常不可写，所以用 `KONAN_DATA_DIR` 指到仓库内：

```bash
export KONAN_DATA_DIR="$PWD/.konan"
```
