# 贡献指南

感谢你愿意为 PinkVoice 出力。这个 App 服务的是跨性别女性用户，代码里的每一处改动
都会真实影响到某个人的练声过程，所以我们在工程规范之外，也希望有几句额外的话。

---

## 环境

| 依赖 | 版本 |
|---|---|
| JDK | 17+ |
| Android SDK | compileSdk 36 / buildTools 36.1.0 |
| Gradle | 8.13（用仓库自带的 wrapper） |
| Kotlin | 2.1.20 |

`local.properties` 已被 gitignore（里面是本机的 SDK 路径）。用 Android Studio 打开会自动生成；
命令行环境请自己写：

```properties
sdk.dir=/path/to/android/sdk
```

或者设置环境变量 `ANDROID_HOME`。

### iOS 侧的环境

编 iOS 目标要 Kotlin/Native 工具链（Kotlin Gradle 插件会自动下载，
但**下载位置由 `KONAN_DATA_DIR` 决定**）。容器/CI 里家目录常不可写，
所以推荐把两处缓存都指到仓库内：

```bash
export KONAN_DATA_DIR="$PWD/.konan"
export GRADLE_USER_HOME="$PWD/.gradle-home"
```

`.konan/` 与 `.gradle-home/` 都已在 `.gitignore` 里。

编 iOS 需要 macOS + Xcode。`core/audio` 的 iOS 产物是一个 framework，
由 `apps/ios` 的 Xcode 工程通过 Gradle 集成构建阶段取用，不签进仓库。

## 构建与测试

```bash
# 主版（无网络，Android 8+）
./gradlew :apps:android:assembleOfflineDebug
adb install -r apps/android/build/outputs/apk/offline/debug/android-offline-debug.apk

# AI 版（Android 13+，有 INTERNET）
./gradlew :apps:android:assembleAiDebug
adb install -r apps/android/build/outputs/apk/ai/debug/android-ai-debug.apk

# 单测（不需要设备；两套 flavor 各跑一次）
./gradlew :apps:android:testOfflineDebugUnitTest :apps:android:testAiDebugUnitTest

# 权限/包名/label/minSdk 门禁
./scripts/verify-apk-permissions.sh
```

`apps/android/src/main` 是共用代码；`src/offline` 只有「没有 AI 页」的 stub；
`src/ai` 才是 AI 版的网络/识别/TTS/UI。`src/test` 是共享单测，`src/testAi` 只属于 AI 版。

分析核心已经抽到 `core/audio`（Kotlin Multiplatform，Android 与 iOS 共用）。
还在 `apps/android` 里的，是**平台胶水**（采集/播放/设备路由）和**线程编排**
—— 它们依赖 `wait`/`notify`、`Thread.isAlive` 这些 JVM 专有原语，
Kotlin/Native 上没有对应物，所以各平台自持。

### 单测分两处，界线是「能不能在 iOS 上跑」

| 位置 | 跑在哪 | 里面是什么 |
|---|---|---|
| `core/audio/src/commonTest` | **JVM 和 iOS 都跑** | 纯算法的断言（音高、共振峰、频谱、缓冲、回放状态机…） |
| `apps/android/src/test` | 仅 JVM | 文件 IO、反射（分配计数）、真线程并发、`VoiceEngine` |

`core/audio` 的单测是 `kotlin.test`（不是 JUnit4）——
`kotlin.test` 在两个平台上都能跑，而 JUnit4 的断言**参数顺序和 kotlin.test 相反**
（JUnit 是「消息在前」，kotlin.test 是「消息在后」）。
批量转换的脚本在 `tools/convert_junit_to_kotlin_test.py`。

**改 `core/audio` 的代码，必须同时跑两边的测试**：

```bash
# JVM
./gradlew :core:audio:testDebugUnitTest
# iOS（需要 macOS + Xcode；CI 的 `core` job 已经在跑这个）
./gradlew :core:audio:iosSimulatorArm64Test
```

> **JVM 上编得过不代表 iOS 上编得过。**
> JVM 的 `commonMain` 照样能看见 `java.lang`（`Math`、`System` 是自动导入的），
> 而 Kotlin/Native 看不见 —— 所以 `Math.PI` 在 JVM 上没报错，
> 到 iOS 上才炸。**iOS 的编译检查不能省。**

单测有几百个用例，横跨采集、分析、播放、并发、UI 逻辑和 AI 的纯逻辑
（JSON/SSE/提示词/历史裁剪/错误映射）。**用例数还在长，别在文档里写死数字** ——
以 `:apps:android:testOfflineDebugUnitTest` / `:apps:android:testAiDebugUnitTest` 的实际输出为准。

改动下面这些模块时**请务必跑测试**：

| 模块 | 测的是什么 |
|---|---|
| `YinPitchDetector` | 基频检测：八度误判、梳状滤波毛刺、纯音回归保护 |
| `PitchTracker` | 迟滞跟踪：分级接管（3/6/10 帧）、起音确认、真实录音回归 |
| `LpcAnalyzer` | LPC 共振峰：选根规则、单位圆外的根反射进圆、预加重与窗 |
| `Resampler16kTo11k` / `FirDecimator` | 重采样与抽取：降采样后的频谱与相位 |
| `PcmRingBuffer` / `AudioMemoryRecorder` / `ReplayBuffer` | 并发：环形缓冲读写、快照、回放状态机 |
| `VoiceQualityAnalyzer` / `Spectrogram` | 频谱列与 F1/F2 轨迹的逐帧对齐 |
| `src/ai/net`（`MiniJson` / `Base64Stream`） | 手写的 JSON 解析和 base64 编解码 |
| `src/ai/realtime`（`QwenRealtimeClient` / `QwenEvents`） | 百炼实时语音的 WebSocket 客户端和事件协议 |
| `src/ai/prompt`（`SystemPrompt` / `PitchSummary`） | 提示词安全边界、音高摘要 |
| `src/ai/speech`（`RealtimeAudioSender` / `RealtimeAudioPlayer` / `AudioSinks`） | 音频上行/下行 |
| `src/ai/chat`（`ChatReducer`） | 消息与状态机 |

其中有几条是专门守住真机踩过的坑的（八度误判、梳状滤波毛刺、起音瞬态、
回放结束清半帧的竞态）。

CI 会在每个 push 和 PR 上自动跑一遍单测和编译，绿了再合。

## 提交 PR

1. 从 `main` 切分支，命名随意但能看懂（如 `fix/octave-error`）
2. 改动尽量小而聚焦，一个 PR 做一件事
3. PR 描述里写清楚：**改了什么、为什么、真机上验证过吗**
4. 如果涉及 UI，尽量附上真机截图（模拟器不能拾取麦克风，曲线截图基本是空的）
5. 保持 CI 绿

## 仓库结构

```
apps/android/     Android 应用（Gradle 模块 :apps:android）
apps/ios/         iOS 应用（SwiftUI，XcodeGen 工程）
core/audio/       纯 DSP 核心（Gradle 模块 :core:audio，Kotlin Multiplatform）
core/ai/          AI 协议大脑（Gradle 模块 :core:ai，Kotlin Multiplatform）
```

`core/audio` 与 `core/ai` 是 **Kotlin Multiplatform** 模块：同一份源码编出
Android 库与 iOS framework，**Android 与 iOS 的读数因此必然一致** ——
对这个「用音分指针表练声」的 App 来说，这是硬要求。

模块边界、命名规则、移植期的踩坑见 [`docs/ios-port.md`](docs/ios-port.md)。

三条常见的改动路径：

| 你要改什么 | 动哪里 | 要跑什么 |
|---|---|---|
| 只有 Android 的东西 | `apps/android/` | `:apps:android:testOfflineDebugUnitTest :apps:android:testAiDebugUnitTest` |
| 只有 iOS 的东西 | `apps/ios/` | Xcode 构建 + `core` 的跨平台单测 |
| 算法核心 | `core/audio/` | 同上，且**必须**在 iOS 侧也跑一遍 |

## commonMain 的硬规则（改 `core/` 之前先看这里）

`core/` 的 `commonMain` 要同时编成 JVM 和 Kotlin/Native，所以有些 JVM 专有的东西
**在 commonMain 里是编译错误**，不是「警告」：

| 不要用 | 原因 | 改用 |
|---|---|---|
| `java.*` / `javax.*` | commonMain 没有 | Kotlin 标准库的等价物 |
| `kotlin.jvm.Synchronized` | Kotlin 2.1 起在 commonMain **是 error** | 见下 |
| `kotlin.synchronized(lock) { }` | 只声明在 JVM 的 stdlib 里 | 见下 |
| `kotlin.jvm.Volatile` | 同上 | `kotlin.concurrent.Volatile`（JVM 上是同一个类型别名，行为一致） |
| `java.lang.ThreadLocal` | JVM 专有 | 实例字段（`PolynomialRoots` 就是这么改的） |
| `kotlin.native.concurrent.ThreadLocal` / `freeze()` | freezing API 自 Kotlin 2.1 起是 **error** | 同上 |
| `String.format` | 只存在于 JVM，且受 locale 影响 | `core/audio` 里的 `formatHz` / `formatFixed` |
| `java.util.Arrays.sort(a, from, to)` | commonMain 没有区间排序 | 填尾部 + 整表排序（`FormantSmoother` 里是做法与理由） |
| `System.arraycopy` | JVM 专有 | `copyArray`（语义严格对齐 JDK，见 `ArrayCopy.kt`） |
| `androidx.annotation.*` / `android.util.Log` | AndroidX / Android 专有 | `DspLog`（expect/actual） |
| `java.util.Base64` | JVM 专有 | `kotlin.io.encoding.Base64`（**行为不一样**，见下） |
| `java.util.Locale` + `String.format` | JVM 专有，且 locale 敏感 | `core/audio` 的 `formatFixed` |
| `java.util.UUID` | JVM 专有 | `kotlin.uuid.Uuid`（`toHexString()` 正好是「不带横线的十六进制」） |
| `String.toByteArray()` | JVM 专有 | `String.encodeToByteArray()`（common 版） |
| `java.io.ByteArrayOutputStream` | JVM 专有 | 自己攒 `ArrayList<Byte>` |
| `StringBuilder.delete(0, n)` | JVM 专有 | `StringBuilder(substring(n))` 重建一个 |
| `value::class.java.name` | JVM 专有（`java` 在 Native 上不存在） | `value::class.simpleName` |

`@Synchronized` 怎么办见 `docs/ios-port.md` §3。

**平台胶水不进 `core/`**：采集、播放、设备路由、线程编排，各平台自持
（Android 用 `AudioRecord`/`AudioTrack`，iOS 用 `AVAudioEngine`）。

**Kotlin 的块注释是嵌套的** —— KDoc 里再出现 `/*` 会多开一层，
漏一个 `*/` 的话编译器会报在**完全无关的行**（实测离报错位置 48 行）。

改完 Kotlin 跑一下：

```bash
python3 tools/check_kotlin_comments.py .
```

## iOS 侧（`apps/ios/`）

- **UI 用原生 SwiftUI**，不要为了「跟 Android 长得一样」去引 Compose Multiplatform。
  两端配色、布局的**数值**要对齐（同一个设计规范里的色值），
  但组件实现各写各的。
- **共享核心只通过门面访问**（`PitchAnalyzerBridge` / `ReplayBridge` / `NoiseGateBridge`）。
  Kotlin 的 `FloatArray` 在 Swift 里是 `KotlinFloatArray`、逐个元素读写，
  所以门面上要提供**批量**接口，别让 Swift 一个个 `set(index:value:)`。
- **Kotlin/Native 的命名规矩**（第一次接 iOS 时踩的）：
  `object` → `.shared`；`enum class` → 首字母**小写**的静态属性；
  `sealed interface` → 顶层类；`sealed class` → 嵌套类；
  `data class` 的 `copy()` **默认值没了**（要写全所有参数）。
- **别用尾逗号**（Swift 6.1+ 的语法，Swift 5.x 不认）。
- **跨语言的回调定义成 `fun interface`，不要用函数类型** ——
  Kotlin 的函数类型导出到 Swift 时参数是**装箱**的（`KotlinInt`、`KotlinLong`），
  而接口导出成 ObjC protocol，参数保持基本类型（`int32_t`、`int64_t`）。
  见 `docs/ios-port.md` §B。

### 改完 iOS 代码，跑这三个检查

```bash
# 1. Swift ↔ Kotlin 互操作（成员名、参数标签）
python3 tools/check_kotlin_interop.py

# 2. Swift 类型检查（不需要 Xcode）
python3 tools/typecheck_ios_swift.py

# 3. Kotlin 块注释配平
python3 tools/check_kotlin_comments.py .
```

第 1、3 个在哪都能跑。第 2 个需要 `swiftc` 和 Kotlin 生成的头文件：

```bash
./gradlew :core:audio:linkDebugFrameworkIosSimulatorArm64 \
          :core:ai:linkDebugFrameworkIosSimulatorArm64
```

（没有完整 Xcode 时这个任务**会失败，但头文件已经生成好了** ——
类型检查只需要头文件。）

**为什么要在本地跑这些**：iOS 侧最危险的不是算法错，是
「Swift 调 Kotlin 的 API 调错了」—— 方法名、参数标签、`Int`/`Int32`、
两个 framework 的同名类型。这些**只有真正编译一次**才会暴露，
而完整编译需要 Xcode。静态检查能在没有 Xcode 的机器上抓住大部分。
- 改工程用 `project.yml`（XcodeGen），**不要**手改 `.xcodeproj` ——
  `.xcodeproj` 不进版本库（合并冲突的经典来源）。
- iOS 的音频会话必须用 **`.measurement` 模式**，
  不然系统自动增益会污染音高检测。
- **没接耳机不返听**（扬声器返听会啸叫，而且分析到的也是被污染的声音）。
- iOS **不能**出现引导下载 Android 版的文案（App Store 审核红线 3.1.1 / 4.2）。
  跨平台的说明只放仓库 README。

## 代码约定

- Kotlin 官方风格（`kotlin.code.style=official`），4 空格缩进
- 注释写**为什么**，不写**做了什么**。尤其是算法部分，能写清推导就别只留结论——
  这个项目的代码里到处是"真机实测踩到的坑"，那是它最有价值的部分
- **注释和文档都要对着代码写**。参数、阈值、档位、像素值这类数字，
  改动代码时**连着文档一起改**，否则文档就成了误导源。
  文档里凡是写死的数字，都应该能指到代码里的某一行
- 仓库里的文档统一分成两段：
  **§A 当前实现（以此为准）** 和 **§B 历史与踩坑（保留记录，参数可能已过时）**，
  两段之间有明显的分隔横幅。踩坑记录**不要删**——那是这个项目最值钱的资产，
  只是要挪到 §B 并标注"可能已过时"
- 公共 API 的改动在 PR 描述里单独说明
- 不要引入新的运行时依赖，除非确实必要；这个 App 的一个卖点是**没有音频框架依赖**，
  纯 `AudioRecord`/`AudioTrack` PCM 链路。AI 版的 JSON 是手写的小实现
  （`apps/android/src/ai/net/MiniJson.kt`），不要为了省事引入 Gson/Retrofit
- **唯一的运行时依赖例外**：`org.java-websocket:Java-WebSocket`（Apache-2.0），
  只在 AI 版（`add("aiImplementation", ...)`）。原因：Android 没有向应用层开放
  WebSocket API（`java.net.http.WebSocket` 不在 `android.jar` 里），
  而百炼实时语音只有 WebSocket 入口。它也是阿里云自家 Android Demo 用的同一个库。
  **必须用 flavor 级依赖**，别改成 `implementation` —— 主版 APK 里不能有它。
- **网络代码只能放 `apps/android/src/ai`** 与 `core/ai`；主版不能编译到任何网络类，
  `INTERNET` 权限只能出现在 `apps/android/src/ai/AndroidManifest.xml`。
  `scripts/verify-apk-permissions.sh` 会检查这一点。
  （`core/ai` 里的是**协议**——JSON 解析、事件名、提示词，不含任何传输代码。）
- AI 版密码学/隐私相关的改动（API Key、提示词、对话内容）要特别注意：
  **不要把 Key、对话正文、音频写进日志**；不要把 Key 放进 `savedInstanceState`

## 关于签名

仓库里带了一个 `debug.keystore`（标准 androiddebugkey），只用于 debug 构建，
这样在 CI 和沙箱环境里不需要写 `~/.android`。**发布版请用你自己的签名密钥，不要提交**。

发布用的密钥通过 GitHub Secrets 注入，CI 里优先用正式密钥，
没配就退回仓库内的 debug keystore（保证 workflow 不会失败）：

| Secret | 内容 |
|---|---|
| `PINKVOICE_KEYSTORE_BASE64` | keystore 文件的 base64 编码（`base64 -i release.keystore \| tr -d '\n'`）|
| `PINKVOICE_STORE_PASSWORD` | 密钥库口令 |
| `PINKVOICE_KEY_ALIAS` | 密钥别名 |
| `PINKVOICE_KEY_PASSWORD` | 密钥口令 |

本地构建 release 版时也可以用同样的方式：

```bash
export PINKVOICE_KEYSTORE_PATH=/path/to/release.keystore
export PINKVOICE_KEYSTORE_PASSWORD=...
export PINKVOICE_KEY_ALIAS=pinkvoice
export PINKVOICE_KEY_PASSWORD=...
# 两个 flavor 一起出，或只出其中一个
./gradlew :apps:android:assembleOfflineRelease :apps:android:assembleAiRelease \
  -PversionName=0.1.0 -PversionCode=26111512
```

> keystore 一旦丢失，**已发布的 APK 就再也装不上了**（系统认签名，
> 签名变了只能卸载重装，App 数据会丢）。请备份到密码管理器或安全硬盘，
> 不要只放在一台机器上。

## 发版

iOS 的上架材料（描述、隐私标签、审核备注）在
[`docs/app-store.md`](docs/app-store.md)；签名材料用
`scripts/setup-ios-secrets.sh` 整理成 GitHub Secrets。

CI 的 `Release` workflow 只在**打标签**时触发：

```bash
git tag v0.1.0
git push origin v0.1.0
```

会同时构建并发布两个 APK：

- `pinkvoice-<版本>.apk`（主版，无网络）
- `pinkvoice-ai-<版本>.apk`（AI 版，实时语音对话，有网络）

Release workflow 会跑 `scripts/verify-apk-permissions.sh` 检查两个包。
普通提交不触发——每次提交都构建一遍 Release 纯属浪费额度。

## 关于隐私

**主版**的麦克风音频只在设备内存里流转，**不落盘、不上传**；主版没有 `INTERNET`。
如果你的改动在主版里引入了录音保存、网络请求或任何形式的遥测，PR 会被拒绝——
这个承诺对使用者很重要。

**AI 版**是单独的包名/构建，有 `INTERNET`，但边界是明确的：

- 语音识别和朗读都由**百炼实时语音模型**完成：麦克风音频**持续**发给你
  自己填的那个百炼服务（模型要真的听到你），不写入磁盘，也不发给别的服务；
- 断开会话（切页 / 退后台 / 再点一次麦克风）就停止发送；
- 发给百炼的还有本轮的音高摘要（写在系统提示词里）；
- 会话上下文在百炼服务端，本机不落盘，退出即清空；不接遥测/广告；
- API Key 存应用私有 prefs，AI 版 `allowBackup=false`；不写日志。

改 AI 版时请同时更新 `docs/ai-conversation.md` 和 README 的「两个版本 / 隐私」两节。

> **唯一的例外是 debug 版的诊断导出**：debug 构建会注册一个
> `BuildConfig.APPLICATION_ID + ".DUMP_AUDIO"` 广播（主版
> `com.vera.pinkvoice.DUMP_AUDIO`，AI 版 `com.vera.pinkvoice.ai.DUMP_AUDIO`），
> 把最近 20 秒的分析域音频（11 kHz）写进**应用私有目录** `filesDir/diagnostics`，
> 用来离线对照 Praat。
> 文件别的 App 读不到，但接收器是 exported 的，**同设备任意 App 都能触发导出**
> （已知并接受的残余风险，正式版没有这个接收器）。
> 改动这段逻辑时请守住两条：**只在 debug 版注册**、**只写应用私有目录**。

## 百炼实时语音的几个坑（改这块之前先看这里）

这几条都是**真机实测**出来的，文档上查不到 —— 每条都花过一轮调试。

### 1. live 端点只认 `{"type":"duplex"}`

`session.turn_detection` 在 live 端点上极其严格：

| 配置 | live 的回应 |
|---|---|
| `{"type":"server_vad","threshold":0.5,"prefix_padding_ms":300,"silence_duration_ms":1200}` | `invalid_value` |
| `{"type":"server_vad","silence_duration_ms":1200}` | `invalid_value` |
| `{"type":"server_vad"}` | `invalid_value` |
| `{"type":"duplex"}` | ✅ |

**duplex 会抢用户的话** —— 它把句中换气当成「说完了」。
所以默认走 realtime 家族 + `smart_turn_v2`。

想自己验证：`scripts/probe-bailian-turn-detection.py`
（Key 从环境变量读，别写在命令行上）。

### 2. `turn_detection` 只能在发第一个音频之前改

会话建立之后再发 `session.update`：

- live：`The request parameter is invalid`；
- realtime：`Cannot update 'turn_detection' after session has started processing audio`。

所以 `session.update` **只在 `onOpen` 时发一次**。会话中途要补充上下文
（比如音高摘要），走旁注通道：live 用 `session.commentary.append`，
realtime 用 `conversation.item.create`（`role: system`）。

### 3. 音色名两族不通用

服务端会**拒掉整个 `session.update`**：

```
Unsupported voice: 'yunshu'. Supported voices: longanqian, longanlingxin, …
```

live 用短名（`yunshu`），realtime 用带版本号的（`longanqian_v3.1`）。
见 `ai/settings/Voices.kt`。

### 4. realtime 的用户转写有三个字段

```json
{"type":"conversation.item.input_audio_transcription.delta",
 "text":"那就好，",      // 累计文本，但经常是空的
 "stash":"う你还一",     // 混淆过的，不能显示
 "obfuscation":"…"}
```

唯一可靠的完整文本在 `...transcription.completed` 的 `transcript` 里。
解析层把两族统一成「完整 vs 增量」（`QwenEvent.InputTranscript(text, replace)`）。

### 5. 回声会让服务端把 AI 的话当成用户说的

外放时 AI 的声音被麦克风收回去。**光靠 AEC 和压低增益不够** ——
服务端照样会把它转写出来，模型会顺着回声自己接话。

真正的防线：**AI 说话时完全不上传麦克风**（`inputGain = 0`）。
设置页有「AI 说话时麦克风」开关可关掉这个保护（换插话能力）。

### 6. `session.update` 不能等 `session.updated` 才发

反过来也一样会死锁：**必须先发 `session.update`**，服务端才会回
`session.updated`。等 `session.updated` 再发 = 永远等不到。

### 7. 想让 AI 先开口，两个端点各有一套

「接通后 AI 先打个招呼」不能靠 `session.update`（会话建立后改不了），
只能会话建立后**再补一条上下文 + 触发一次生成**：

| 端点 | 发什么 |
|---|---|
| realtime | `conversation.item.create`（`role=system`）**+** `response.create` |
| live | `session.commentary.append` |

- `role=system` 是关键：发 `role=user` 等于伪造用户说话，模型会以为用户
  已经开口，界面上也会多出一个用户气泡；
- realtime 必须补 `response.create`：`smart_turn_v2` 是「用户说完才回」，
  不显式触发生成，模型会一直等；
- live 的 `session.item.create` 只有 user / assistant 两个角色，
  塞东西进去就等于伪造用户说话，所以只能用旁注通道。

事件名两族不通用，改这块先看 `ai/realtime/QwenClientEvents.kt`
（纯函数，单测守着「realtime 别用 live 的事件名」）。

## 交流

中文或英文都可以。技术问题建议先开 issue 讨论再动手。
