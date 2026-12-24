<div align="center">
  <img src="docs/logo.png" width="176" alt="PinkVoice 图标">

  <h1>PinkVoice</h1>
  <p><b>边唱边看自己的音高曲线，同时在耳机里听到自己的声音。</b></p>
  <p>跨性别声音训练用的实时音高（F0）监测 + 同步返听 App</p>
  <p><sub>Android 8.0+（主版 / AI 实时语音对话版，单独 APK） · iOS 17+（无 AI 对话）</sub></p>

  <p>
    <a href="https://github.com/vera-qwang/pinkvoice/actions/workflows/build.yml"><img alt="CI" src="https://github.com/vera-qwang/pinkvoice/actions/workflows/build.yml/badge.svg"></a>
    <a href="LICENSE"><img alt="License" src="https://img.shields.io/badge/license-Apache--2.0-blue.svg"></a>
    <img alt="Android" src="https://img.shields.io/badge/Android-8.0%2B-3DDC84.svg">
    <img alt="Kotlin" src="https://img.shields.io/badge/Kotlin-2.1.20-purple.svg">
  </p>
</div>

---

> **文档约定（贯穿本仓库所有文档）**
>
> - **§A 当前实现（以此为准）** —— 参数、行为、结构，可以逐条对着代码核对。
> - **§B 历史与踩坑（保留记录，参数可能已过时）** —— 排查过程、方案取舍、失败尝试。
>
> 改代码时改 §A；踩坑经验留在 §B，**不要删**——那是这个项目最值钱的部分。
> 两段之间的横幅就是分界：**§A 是当前事实，§B 是过程记录**。

# §A 当前实现（以此为准）

## 特性

| 特性 | 说明 |
|---|---|
| 实时 F0 曲线 | 对数频率轴，半音辅助线，标注男声 / 中性 / 女声参考音域带 |
| 频谱 + 共振峰 | 实时频谱图上叠 F1 / F2 / F3 轨迹 —— 点落在谱的**峰**上，这个读数才可信 |
| 底部导航 | F0 / F1/F2 两个页面（AI 版也一样 —— 语音对话直接放在 F0 页里） |
| 音分指针表 | ±50 cent 偏差一眼可见，绿色为唱准区 |
| 窗口统计 | 平均音高（音名 + 频率，曲线上有参考线）、音域（P5–P95，音阶 + 频率）、平均响度、响度范围与环境响度 |
| 同步返听 | 与分析并行，延迟 30–80 ms |
| 延迟自动测量 | `AudioTimestamp` 测采集与输出延迟，视觉自动对齐（蓝牙那 390 ms 也算进去了） |
| 内存回放 | 回放最近 10 / 20 / 30 秒。**只在内存里**，不落盘；回放时图形跟着回放走 |
| 频率范围可调 | 在曲线上上下滑动平移、双指捏合缩放，想看哪段频率看哪段 |
| 点格子听钢琴声 | 点曲线格子里的任意位置（取最近的半音；点 F#3 那一格就是 F#3），立刻用**真钢琴采样**播那个音 —— 听着参考音唱，音准一下就有数了。那一格会亮一下再淡出（像钢琴键被按下），播放期间曲线自动冻结，免得 App 把自己放出来的钢琴声当成你的声音 |
| 返听降噪 | 噪声门 + 高通，压掉返听里的环境底噪，不影响音高分析 |
| 人声增强 | 自动把返听里的人声提到舒服的音量（实测 +8 dB），再补一点清晰度；同样不影响音高分析 |
| 无耳机自动降级 | 没接耳机时自动关闭返听，只做音高监测 |
| 外观 | 浅色 / 深色 / 跟随系统，随时切换 |
| 主版无网络权限 | 音频只在设备内存里流转（正式版），不落盘、不上传 |
| AI 实时语音对话（AI 版） | 独立 APK：说话 → 百炼实时语音模型直接用声音回你，可随时插话打断；模型直接听到你的音色，也会参考本轮音高。需要自备百炼业务空间和 API Key |
| 边练边聊（AI 版） | F0 监测页的控制条上直接接通 AI —— **一边说话一边看自己的音高曲线**。**纯语音**：没有气泡、没有字幕、不留文字记录，页面上只留一行连接状态；AI 说话时曲线自动冻结，免得外放的回声污染你的音高轨迹 |
| 无广告 | 不接广告 SDK，无横幅 / 插屏 / 开屏，不做任何行为定向 |
| 无账号无内购 | 装了直接用，不需要注册，也没有付费墙 |

<div align="center">
  <img src="docs/screenshots/light-theme-main.png" width="270" alt="F0 实时音高曲线">
  <img src="docs/screenshots/formants.png" width="270" alt="频谱图上叠加 F1/F2 轨迹">
  <img src="docs/screenshots/dark-theme.png" width="270" alt="深色主题">
</div>

<p align="center"><sub>F0 曲线 · 频谱 + F1/F2 · 浅色 / 深色 / 跟随系统三档外观</sub></p>

<div align="center">
  <img src="docs/screenshots/settings.png" width="300" alt="设置面板">
</div>

<p align="center"><sub>延迟测量与自动对齐 · 蓝牙设备自动识别 · 回放窗口档位 · 实时插拔耳机</sub></p>

## 两个版本

| | 主版 | AI 版 |
|---|---|---|
| 文件名 | `pinkvoice-<版本>.apk` | `pinkvoice-ai-<版本>.apk` |
| 包名 | `com.vera.pinkvoice` | `com.vera.pinkvoice.ai` |
| 系统要求 | Android 8.0+（API 26） | Android 8.0+（API 26） |
| 网络 | **没有 `INTERNET` 权限** | 有 `INTERNET`；只在你接通会话时联网 |
| AI 语音对话 | 无 | 有：实时双工语音——模型直接听到你的声音并用声音回答，可随时插话；回复会参考本轮音高 |
| 数据边界 | 音频只在内存 | 麦克风音频**持续**发给你配置的百炼服务（模型要听到你）；不写入磁盘；对话只在本次会话内保留 |

两个 APK **可以同时安装**，数据互不相通。只想做音高/共振峰训练、或者希望设备根本不联网的人，用主版；想练日常对话的人，用 AI 版。

## 下载

**[⬇ 下载 APK](https://github.com/vera-qwang/pinkvoice/releases/latest)**

去 [Releases](https://github.com/vera-qwang/pinkvoice/releases) 页面下载最新的
`pinkvoice-<版本>.apk`（主版）或 `pinkvoice-ai-<版本>.apk`（AI 版）。
也可以直接点上面的按钮。

- 两个版本都需要 Android 8.0（API 26）及以上（`apps/android/build.gradle.kts` 里两个 flavor 的 `minSdk`）
- 首次安装要在系统里允许「安装未知来源应用」
- 正式版用项目自己的密钥签名（`CN=PinkVoice`），**升级时请用同一个来源的 APK**——
  换了签名系统就不让覆盖安装，只能卸载重装（App 数据会丢）
- AI 版需要你自备**阿里云百炼**的实时语音服务：业务空间 ID + API Key
  （[百炼控制台](https://bailian.console.aliyun.com/)申请）；
  默认用 `qwen-audio-3.1-realtime-flash`（按 token 计费，更便宜，
  而且能正确判断「你说完了」）；`qwen-audio-3.1-live` 按**接通秒数**计费
  （0.00333 元/秒）但只支持双工模式，容易抢话

自己构建的话，[Actions](https://github.com/vera-qwang/pinkvoice/actions) 里
每次提交的 APK 也作为 artifact 保留着。

## 快速开始

```bash
git clone https://github.com/vera-qwang/pinkvoice.git
cd pinkvoice

# 主版（无网络）
./gradlew :apps:android:assembleOfflineDebug
adb install -r apps/android/build/outputs/apk/offline/debug/android-offline-debug.apk

# AI 版（Android 13+）
./gradlew :apps:android:assembleAiDebug
adb install -r apps/android/build/outputs/apk/ai/debug/android-ai-debug.apk

# 两套单测
./gradlew :apps:android:testOfflineDebugUnitTest :apps:android:testAiDebugUnitTest

# 共享核心的跨平台单测（JVM + iOS 模拟器）
./gradlew :core:audio:testDebugUnitTest :core:ai:testDebugUnitTest
```

需要 JDK 17+ 与 Android SDK（compileSdk 36）。`local.properties` 已被 gitignore
（里面是本机的 SDK 路径），用 Android Studio 打开会自动生成；
命令行环境请自行写入 `sdk.dir=/path/to/android/sdk` 或设置 `ANDROID_HOME`。

### iOS 版怎么构建

需要 **完整 Xcode**（不只是 Command Line Tools —— 链接 framework 要用 `xcodebuild`）、
XcodeGen，以及 JDK 17（Kotlin/Native 那部分要 Gradle 跑）。

```bash
brew install xcodegen

# 生成 Xcode 工程（工程定义是文本，不提交 pbxproj —— 避免合并冲突）
cd apps/ios && xcodegen generate && cd ../..

# 用 Xcode 打开
open apps/ios/PinkVoice.xcodeproj
```

Xcode 的构建阶段会自动调 Gradle 把 Kotlin 共享核心编成 framework
（**一个** build phase，产出 `PinkVoiceCore`）。

命令行构建：

```bash
cd apps/ios
xcodebuild build \
  -project PinkVoice.xcodeproj \
  -scheme PinkVoice \
  -destination 'platform=iOS Simulator,name=iPhone 18 Pro' \
  CODE_SIGNING_ALLOWED=NO
```

装好后授予麦克风权限，点「开始监听」即可（接了耳机就同时返听）。

（iOS 版没有 AI 对话，所以没有需要填 Key 的步骤。）

**真机调试**（用实体 iPhone，不是模拟器）：

```bash
./scripts/run-on-device.sh    # 构建 → 签名安装 → 带日志启动
```

首次使用需要：数据线连上手机并「信任此电脑」、开「开发者模式」、
Xcode 里登录 Apple ID（注册设备和生成描述文件 Xcode 会自动做）。
完整步骤和常见报错见 [`docs/ios-device-debug.md`](docs/ios-device-debug.md)。

### 发到 TestFlight

完整流程见 [`docs/app-store.md`](docs/app-store.md)（含 App Store Connect 要填什么、
常见报错怎么解）。三步：

```bash
# 一次性：Xcode → Settings → Accounts 登录 Apple ID
#          Developer 门户注册 App ID com.vera.pinkvoice
#          App Store Connect 建 App 记录 + 加内部测试员
# 之后每次发版一条命令（build 号自动 +1）：
./scripts/release-testflight.sh --team XXXXXXXXXX \
    --api-key-id ABC1234567 \
    --api-issuer 69a6de70-xxxx-xxxx-xxxx-xxxxxxxxxxxx \
    --api-key-file ~/Downloads/AuthKey_ABC1234567.p8
```

> 团队 ID 不是机密，可以直接写进 `apps/ios/project.yml` 的 `DEVELOPMENT_TEAM`。

## 使用指南

**1. 戴耳机。** 没接耳机时 App 会自动关闭返听、只做音高监测（顶部显示「仅监测」）。
原因很直接：手机扬声器会把麦克风的声音再播回来，形成啸叫，而且分析到的
也是被延迟污染的声音。接上耳机或蓝牙耳机后自动恢复返听。

**2. 看音分指针表。** 中心是 0（唱准），绿色区间 ±10 cent，黄色到 25 cent，
再往外是红的。指针比数字有用——数字只说差多少，指针说该往哪调。

**3. 蓝牙耳机不用再手动校准了。** 曲线会自动补偿输出延迟，
让它和耳朵听到的同步 —— 不需要在设置里做任何操作。
蓝牙耳机那段延迟（实测约 390 ms）系统测得到，已经自动算进去了。
有线和 USB-C 耳机同样不需要手动操作。

**4. 对照音域色带。** 判定按 **165 Hz / 185 Hz** 分成三段：下面是**蓝色 = 男声区**，
中间是**蓝 → 近白 → 粉渐变**（背景实际铺到 160–190 Hz），上面是**粉色 = 女声区**。
同一个人唱同一个音，应该稳定落在同一条色带里。

**5. 调频率范围。** 默认看的是 90–300 Hz（男声区 + 中性区 + 女声区）。
在曲线上**上下滑动**平移（内容跟着手指走：往上滑看低处，往下滑看高处），
**双指捏合**缩放。右下角显示当前范围，点一下复位。

**6. 听回放。** 监听中，控制条上会出现「▶ 回放」按钮，点一下就播刚才录的那段：

- 长度在设置面板里选：**10 / 20 / 30 秒**（`AnalysisTiming.WINDOW_OPTIONS`）；
- 音频**只存在内存里**，App 一关就没了 —— 不落盘、不上传；
- 回放时**曲线、频谱图和读数会跟着回放走**，听到的就是当时那一段；
- 回放期间实时返听暂停，播完自动恢复。

**7. 降噪（可选）。** 设置面板里有「降噪」滑块，压掉返听里的环境底噪
（空调、远处说话、风扇）。**只影响耳朵里听到的**——曲线和读数仍然是
真实的声音，所以降噪不会让轻声唱的音高丢失。嫌吵就往右拖，
环境本来就安静就关着。

**8. 人声增强（默认开着）。** 设置面板里有「人声增强」滑块。
手机麦克风采到的电平本来就低（真机实测约 -45 dBFS），
所以返听里常常是「嗯…？听不见」。这个开关会自动把人声提到舒服的音量
（实测 **+8 dB**），再补一点清晰度（3 kHz 附近），
峰值大的时候用软限幅压住，不会破音。

同样**只影响耳朵里听到的** —— 曲线和读数仍然是真实的声音，
基频也一个赫兹都不动（这可是练音准的 App）。
嫌太冲就往左拖，拖到 0 就是原来的声音。

**9. 换外观。** 设置面板顶部可切「跟随系统 / 浅色 / 深色」，立即生效。

**10. 点格子听钢琴声（对着唱）。**

在 F0 页**点曲线上那个音所在的格子**（或者左边的自然音音名），
会立刻用钢琴采样播出最近半音的音。
听着参考音唱，是练音准最直接的办法 —— 光看音分指针，耳朵没有参照。

- 音域是 **E1–C6 的全部半音**（57 个键）；左轴只标自然音，但升号
  （F#3、C#4…）点它那一格也能播；
- 按下去以后，**那一整条格子会亮一下再淡出** —— 像钢琴键被按下又弹起，
  手指移开也还能看清刚才响的是哪个音；
- 播放期间**曲线自动冻结** —— 否则 App 会把自己放出来的钢琴声
  当成你的声音（钢琴的基频弱、泛音比基频响，检测器还可能报出高八度的音）；
  弹完曲线自动恢复，中间留一段干净的断口；
- 采样来自 CC0 的 [Meta Piano](https://github.com/) 采样包，
  经 `tools/build_piano_assets.py` 转码进包（Android 用 Ogg Vorbis，
  iOS 用 AAC）—— 细节见[技术文档](docs/technical-notes.md#钢琴参考音资源是怎么做出来的)。

**11. 用 AI 练日常对话（仅 Android AI 版；iOS 版没有这个功能）。**

在 **F0 页**点控制条上的**麦克风图标**就能接通，没有单独的「对话」页。

这是**纯语音**的：没有气泡、没有字幕、不留文字记录 —— 页面上只有按钮下方那一行字
（空闲时显示「AI对话」，接通后是 连接中… / 通话中 / AI 在说话…）。

想配置或改参数：**右上角齿轮 → 设置面板最下面的「AI 对话设置」**（点一下就地展开，改完收起就行）。

这样设计是因为语音对话要**边练边说**：一边说一边看自己的音高曲线，
切到别的页面反而把这件事拆开了。

AI 说话时**曲线自动冻结** —— 外放时 AI 的声音会被麦克风收回去，
那段回声画到曲线上会跟你的声音混在一起，冻住就干净了。
AI 说完曲线自动恢复，中间留一段干净的断口。

第一次用先去「AI 设置」填百炼配置：

- 需要**业务空间 ID**和**API Key**（在[百炼控制台](https://bailian.console.aliyun.com/)
  申请；实时语音走业务空间专属域名，所以 ID 必填）；
- 模型默认 `qwen-audio-3.1-realtime-flash`（按 token 计费，
  交互模式默认「智能轮次」——模型靠语义判断你说完没有，**不会抢你话**）；
  也能换成 `qwen-audio-3.1-live`（按接通秒数 0.00333 元/秒计费，
  但它只支持双工模式，会抢话）；
  音色是下拉选择，跟着模型自动换（两族的音色名不通用）；
- 点大麦克风**接通会话**，然后像平常一样说话就行 —— **不用再点一次结束**：
  模型直接听到你的声音，也直接用声音回答你；
- 接通后 **AI 会先打个招呼**（问你想聊点什么），不用等你先开口；
  不想它先说话可以在「AI 设置 → 对话 → AI 先开口」里关掉；
- 「AI 说话时麦克风」默认**暂停上传**：外放时 AI 的声音会被麦克风收回去，
  服务端会把它当成你说的话（模型会顺着回声自己接话，界面上也会串台）。
  戴耳机时可以在设置里改成「继续上传」，那样它说话时你也能插话；
- 顶部会显示实时音高和本轮的音高摘要（音名 / Hz / cents / 范围 / 参考区）；
- AI 会**主动找话题**（电影、音乐、今天遇到的事……），不会等你开口；
- 它也会**描述你听到的声音**：音色明暗、气息感、咬字、尾音怎么收，
  偶尔给一句整体听感（偏女性 / 偏中性 / 偏男性）——
  那是**听感描述，不是评分**，不会说「你还不够女性化」或给你一个目标音高；
  频率由 App 控制（不是每轮都说），设置里可以完全关掉「音高参考」；
- 不想说话时可以用「键盘」按钮打字；
- **麦克风音频会持续发给你填的百炼服务**（模型要真的听到你），不写入磁盘、
  不发到别处；断开会话就停止发送；
- **不保留文字记录**（纯语音）；会话上下文在百炼服务端，退出即断；
- AI 可能出错，不构成医疗、心理或语音治疗建议。

## 隐私

完整的隐私说明见 [`docs/privacy.md`](docs/privacy.md)（iOS 与 Android 同一份承诺）。
上线后对外公开的那一页（隐私政策 URL，**只讲 iOS 版**）：
<https://vera-qwang.github.io/pinkvoice/privacy/>

分两个版本说。**主版**保持原来的强承诺；**AI 版**是单独构建的 APK，边界不同，但同样可审计。

### 主版（`com.vera.pinkvoice`）

麦克风音频**只在设备内存里流转**（正式版）：返听走环形缓冲，分析走 16 kHz 降采样缓冲，
**不落盘、不上传**。debug 版的诊断例外见本节末尾。

- 除 `RECORD_AUDIO` 外不申请任何**运行时**权限
  （清单里只有它；`androidx.core` 会自动注入一条签名级的
  `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`——那是库内部用来标记
  「未导出」广播接收器的，不给用户任何能力，也不会出现在系统的权限列表里）
- **没有 `INTERNET` 权限**——App 在系统层面就不可能联网
- 所有分析都在本机完成
- **没有广告**：不接广告 SDK，不展示横幅/插屏/开屏，不做任何行为定向
- **没有内购、没有订阅、没有账号**——装了就是装了，不需要注册，也不会有付费墙

这些是主版的承诺，你可以直接打开 `apps/android/src/main/AndroidManifest.xml` 核实每一条。
把源码摊开，是让"不收集数据"这件事可被验证，而不只是可被相信。

### AI 版（`com.vera.pinkvoice.ai`）

AI 版是**另一个包名的独立 APK**，可以和主版并存；它需要联网才能和 AI 对话。
它**不改变主版的「没有 INTERNET」**。

- 有 `INTERNET` 权限；只有在你接通会话时才联网
- 语音识别和朗读都由**百炼实时语音模型**完成：麦克风音频**持续**发给你填的
  那个百炼服务，模型回的语音再直接播放
- 本 App **不把练习音频写入磁盘**，也不发给除你配置的服务以外的任何地方
- 发给百炼的还有：**本轮的音高摘要**（音名/Hz/cents/范围/参考区，写在系统提示里）
  和**固定的问候提示**（「用户还没说话，先打个招呼」——不含任何用户内容）
- 会话上下文由**百炼服务端**维护，本机不保存历史
- API Key 存在**应用私有目录**；AI 版 `allowBackup=false`，不会被云备份带走；
  Key 和对话内容不写日志
- 对话**不落盘**，退出 App 即清空；没有遥测、没有广告
- 费用由百炼按用量收取（`live` 按秒、双工更流畅；`realtime-flash` 按 token 更便宜）；
  AI 可能出错，不构成医疗、心理或语音治疗建议
- 网络/权限边界在 `apps/android/src/ai/AndroidManifest.xml` 与 `apps/android/src/ai/` 里，可以逐行核对；
  也可以直接对 APK 跑 `aapt dump permissions` 看主版没有 `INTERNET`、AI 版有

> **debug 版的诊断例外**：debug 构建会注册一个诊断广播接收器
> （action 是 `BuildConfig.APPLICATION_ID + ".DUMP_AUDIO"`，见 `MainActivity.kt`；
> 主版是 `com.vera.pinkvoice.DUMP_AUDIO`，AI 版是 `com.vera.pinkvoice.ai.DUMP_AUDIO`），
> 用来把最近 20 秒的音频导出成 WAV，方便离线对照分析
> （导出的是分析域的 11 kHz 信号，和共振峰分析看到的是同一份数据）。
> **正式版没有这个接收器**（`Diagnostics.enabled` 同理，只在 debug 版打开），
> 所以"不落盘"对正式版成立。两个版本的 debug 包都有这个接收器。
>
> debug 包有两个**已知并接受的残余风险**，写在这里免得误以为 debug 包也绝对安全：
>
> 1. **文件写在应用私有目录**（`/data/data/<包名>/files/diagnostics`），
>    别的 App 读不到（root 除外）。早先写的是 `getExternalFilesDir()`——
>    那是 `/sdcard/Android/data/<包名>/files`，在 Android 10 及以下
>    别的 App 拿存储权限就能读，已经改掉了。
> 2. **接收器是 exported 的**：同设备上的任意 App 都能**触发**这次导出。
>    想用 signature 级权限挡住，就得要求发送方持有该权限，
>    而那样 `adb shell am broadcast` 也会被挡掉（shell 用户拿不到 signature 权限），
>    调试流程直接断掉。权衡下来是**保留导出、文件只落内部目录**——
>    最坏情况也只是「让本 App 把音频写进自己的私有目录」，文件本身别人读不到。
>
> debug 包取文件（私有目录 `adb pull` 不了）：
> `adb exec-out run-as com.vera.pinkvoice cat <路径> > 本地文件`（主版）
> 或 `adb exec-out run-as com.vera.pinkvoice.ai cat <路径> > 本地文件`（AI 版）；
> 绝对路径在 logcat 的 `DUMP` 那行里。

## 已知限制

| 限制 | 说明 |
|---|---|
| 蓝牙延迟 ~390 ms | 物理限制，消不掉。Note 20 Ultra + Galaxy Buds Pro 实测输出延迟 378–410 ms。用有线或 USB-C 耳机练实时音准效果最好 |
| 没接耳机时没有返听 | 手机扬声器会形成正反馈啸叫，所以没接耳机时直接不返听 |
| 元音身份判定不给 | /啊/ 和 /哦/ 的区别主要在圆唇（影响 F3 和频谱倾斜），不在 F1/F2 上。只靠 F1/F2 分不出这两个 —— 这是共振峰的天花板。频谱图能看到圆唇造成的差异，但要靠看 F3，不是自动判定 |
| 息屏会停止 | 需要前台服务才能后台继续（计划中） |
| 回放只保留最近 30 秒 | 内存录音缓冲上限 30 秒（48 kHz 单声道 PCM16 ≈ 2.9 MB），且只回放设置里选的那一段 |
| AI 版需要自备百炼账号 | 需要业务空间 ID + API Key，没有内置账号/额度；默认 `realtime-flash` 按 token 计费，`live` 按秒计费（0.00333 元/秒）。Key 存在应用私有目录，root 设备仍可能读到 |
| AI 版会把麦克风音频发给百炼 | 这是「模型直接听到你」的前提，无法两全。不写入磁盘，也不发给别的服务；断开会话就停 |
| AI 版对话不保存 | 会话上下文在百炼服务端；本机只留当前屏幕上的气泡，退出即清空 |
| 双工时可能听不清自己 | 全双工要靠回声消除：App 会开系统的 `AcousticEchoCanceler`，但外放时效果有限，**戴耳机最稳** |
| AI 只拿到音高摘要和你的声音 | AI 不评「像不像女生」、不给医疗/语音治疗建议，回复可能出错 |

## 参与贡献

- [贡献指南](CONTRIBUTING.md) —— 环境、构建、PR 流程、代码约定
- [技术细节与真机踩坑](docs/technical-notes.md) —— 实现说明、问题记录、算法参数
- [设计规范](docs/design-spec.md) —— 配色、排版、布局、组件、图标
- [共振峰分析](docs/vowel-training.md) —— LPC / 频谱图的技术依据
- [AI 实时语音对话](docs/ai-conversation.md) —— AI 版的架构、百炼实时协议、提示词与隐私边界

功能想法、bug 报告、真机数据都欢迎提。

### 路线图

已完成：实时 F0 曲线、音名/cents 读数、音分指针表、电平表、男/中性/女声参考区色带、
同步返听、延迟测量与**自动**对齐补偿、蓝牙设备识别、无耳机时自动关闭返听、
频率范围滑动缩放、返听降噪、AGC/NS 关闭以保证分析精度、八度误判修正、
**内存回放（10 / 20 / 30 秒）+ 回放时图形跟着回放走**、
**AI 实时语音对话（独立 AI 版）**。

AI 版的下一步：

1. **更完整的音高/语调/嗓音质量反馈**（和主版的 F0 目标、语调、嗓音质量一起做）；
2. **对话历史持久化**（默认关闭，可手动清空）；
3. **临时 API Key**（百炼建议移动端不要硬编码长期 Key，改由服务端签发临时 Key）；
4. **API Key 的 Keystore 加密**（首版是应用私有 prefs + 关闭备份）；
5. **会话内的音色复刻 / 声音参考**（百炼已有音色复刻接口）。

主版按价值排序的下一步：

1. **F0 目标区间 + 语调 + 嗓音质量** —— 共振峰这块已经准了
   （和参照工具逐帧对齐，中位误差 F1 1.4 Hz / F2 2.3 Hz），
   但只做共振峰不够：四项要能一起看
2. **颤音检测**：f0 曲线的 4–7 Hz 周期与幅度（cents）；
3. **音域测试**：跟随长音测最高/最低音，评估换声点；
4. **实时音高校正播放**（Auto-Tune）：需要做 formant correction；
5. **前台服务 + 息屏继续测量**。

### iOS 版

iOS 版用**原生 SwiftUI** 写 UI，但**分析核心与 Android 共用同一份实现**
（`core/audio`，Kotlin Multiplatform）。

共用不是「省事」，是**产品前提**：

- **分析核心**：两端的读数必须一致，否则「用音分指针表练声」这个前提就塌了。
  抽取、YIN 检测、音高历史全在共享的 `PitchPipeline` 里 ——
  这条链路上每个参数都会影响结果，抄一份必然漂。
只有**采集/播放**是各平台自持的：

| | Android | iOS |
|---|---|---|
| 采集 | `AudioRecord` | `AVAudioEngine` |
| 播放 | `AudioTrack` | `AVAudioPlayerNode` |

> **iOS 版没有 AI 对话。** 2026-12 起 iOS 侧删掉了这个功能，
> `core/ai` 也不再编进 iOS —— 二进制里不含任何网络代码。
> 想做 AI 对话用 Android 的 AI 版。

首版范围：F0 曲线、音分指针表、读数与统计、同步返听（含蓝牙自动启停）、
内存回放、频率范围缩放、降噪、三档外观、设置面板。
**不做**共振峰页、元音训练页和 AI 对话。

三个平台差异**必须不一样**的地方（细节见 [`docs/ios-port.md`](docs/ios-port.md)）：

1. 音频会话用 **`.measurement` 模式** —— 不做这一步，系统增益会污染音高检测，
   症状是「偶尔偏高半个档位」，看着像算法问题；
2. **没接耳机就不返听** —— 扬声器返听会啸叫，而且分析到的也是被延迟污染的声音；
3. **延迟对齐是估计值** —— iOS 没有 `AudioTimestamp` 的等价物，
   界面上的「对齐 X ms」不能写成 Android 那个精确数字；
4. **采集速率由音频路由决定** —— 插上 AirPods 走蓝牙 HFP 链路时，
   iOS 给的是 24 kHz（不是 48 kHz）。采集层有一层转换，
   统一成 48 kHz 再分析，所以读数和 Android 对得上。
   （早先的版本是「不是 48 kHz 就不让开」—— 插上 AirPods 整个 App 就用不了。）

隐私边界（见 [`docs/privacy.md`](docs/privacy.md)）：iOS 版**不联网** ——
没有 AI 对话，也没有任何网络代码，`otool -L` 里看不到 CFNetwork。
App Store 隐私标签可以填「不收集数据」，而且有代码依据。

上架材料（描述、隐私标签、审核备注、截图清单）见
[`docs/app-store.md`](docs/app-store.md)。

### 仓库结构

```
apps/android/     Android 应用（Compose UI + 平台音频胶水）
apps/ios/         iOS 应用（SwiftUI）
core/audio/       纯 DSP 核心（Kotlin Multiplatform，Android 与 iOS 共用）
core/ai/          AI 协议大脑（Kotlin Multiplatform，Android 与 iOS 共用）
```

### 为什么开源

这个 App 服务的是一群长期缺少工具支持的人。把它开源，意味着：

- 任何人都能**审计**它到底有没有偷偷录音、上传数据——而不只是相信一句承诺；
- 社区可以自己加功能（FTM 方向的音域训练、颤音检测、共振峰分析……）；
- 不用担心某家公司把它买走，或者停止维护。

开源也让"没有广告"这件事**永久成立**：只要主版里不接广告 SDK、
不申请 `INTERNET` 权限，就永远不会有第三方代码把你的音频
（或者任何别的数据）发出去。装机量再大也不会有人有动机去加它——
因为一加，它就不再是这个项目了。

AI 版是一个**单独的构建**，它确实需要联网，所以网络边界也被摊开写清楚了：
`apps/android/src/ai/AndroidManifest.xml` 才有 `INTERNET`，`apps/android/src/ai/` 才有网络代码，
主版不会编译它们。你可以选择用哪个版本，也可以两个都装。

## 许可

代码采用 [Apache License 2.0](LICENSE)。

图标、配色等视觉资产同样以 Apache-2.0 释出。

### 第三方软件

**Praat**（GPL 许可）被用作共振峰分析的**行为参照** ——
本项目的分析口径是逐帧对着它量的 —— 同一段音频、逐帧、按样本位置对齐，
真人录音上 F1 中位误差 **1.4 Hz**、F2 **2.3 Hz**、F3 **3.6 Hz**，
中位偏差都在 0.5 Hz 以内。

它的**代码没有**进入本仓库：GPL 代码不能进 Apache-2.0 项目。
本项目用的是自己写的实现（自相关法 + Yule-Walker 正规方程），
用数值对照证明两者输出一致。细节见
[技术文档](docs/vowel-training.md#4-与参照工具的一致性)。

**Java-WebSocket**（Apache-2.0）只用在 **AI 版**，负责连百炼的实时语音端点
（Android 没有向应用层开放 WebSocket API，而实时语音只有 WebSocket 入口）。
它是阿里云自家 Android Demo 用的同一个库，纯 Java、无 native 库。
关键点：它是 **flavor 级依赖**（`aiImplementation`），**主版 APK 里没有它** ——
主版「零第三方运行时依赖」的承诺不受影响。

---

# ═══════════════════════════════════════════════════════

# §B 历史与踩坑（保留记录，参数可能已过时）

> **§A 是当前事实，§B 是过程记录。**
> 这一节里的数字和结论是**当时**的观测值，后来可能已经被修正取代。
> 想知道"现在到底是什么"，回 §A 或直接读代码。

## 蓝牙延迟是怎么测出来的

一开始文档写的是「蓝牙 A2DP 额外延迟 100–300 ms」，是拍脑袋估的。

真机实测（Note 20 Ultra + Galaxy Buds Pro）：**输出延迟 378–410 ms**，
自动对齐补偿到 **365 ms**。比原先估的大一个量级，文档已按实测值修正。

结论没变：蓝牙下"听到的声音"会明显滞后于"看到的曲线"，这是蓝牙的物理限制，
不是 App 的 bug。

## 为什么手动对齐补偿滑块被删掉了

以前蓝牙那段延迟测不准（`AudioTimestamp` 只反映 HAL 层），
所以留了一个手动滑块让用户自己拖。

真机测出来系统其实**测得到**蓝牙延迟（378–410 ms），
自动对齐已经把它算进去，手动补偿反而让用户多拖一截、感知不明显。
于是滑块整个删掉，现在是**全自动**对齐。

旧的真机日志留着（一次完整的插拔循环）：

```
18:54:36  start rate=48000 ... trackBuf=0    monitor=off   ← 无耳机
18:57:44  start rate=48000 ... trackBuf=7696 monitor=on    ← 插上耳机
18:58:07  monitoring disabled at runtime                 ← 拔掉耳机
```

## 为什么没接耳机就完全不返听

曾经的方案是"检测到内置扬声器 → 顶部显示 ⚠ 芯片 + 返听音量限幅到 35%"。

后来改成**直接不返听**：顶部芯片显示「仅监测」、音量滑块置灰、
主按钮文案变成「开始监听」，引擎侧**根本不创建 AudioTrack**
（`trackBuf=0 monitor=off`，不启动 `voice-monitor` 线程）。

理由：限幅只是止损——35% 音量下用户还是能听到自己的声音被延迟播回，
而**曲线分析的根本不是人声**。既然分析结果已经不可信，
不如干脆关掉返听，只做音高监测。

引擎侧的日志长这样：

```
start rate=48000 analysis=16000 recBuf=4096 trackBuf=0 monitor=off
```

> 曾试过开启系统 AEC（`AcousticEchoCanceler` + `VOICE_COMMUNICATION` 源）：
> 啸叫确实能消掉，但输出延迟从 ~40 ms 涨到 ~330 ms（通话通路的缓冲固有代价），
> 对练声来说得不偿失，已移除。

## 为什么回放是"纯回放"而不是"叠加曲线对比"

最初的设想是"录一段，播放时叠加实时曲线做对比"。
实现下来变成**纯粹的回放**（不叠加曲线）——
叠加的话得同时画两条轨迹，信息量反而不如"单独听一遍"清楚。

回放期间还踩过两个真机才暴露的坑：

- 回放期间采集线程还在写环形缓冲，而没人读它 → 缓冲写满 →
  把用户可见的"丢样"计数刷到 60 万字节。
  现在回放期间不写环形缓冲，计数全程为 0。
- 回放分支 `continue` 跳过了 `publishQuality()` → 读数一直是「—」。
  另外录音存的是**降噪后**的信号，而分析用的是原始信号，
  两条路径看到的不是一个东西。现在录音存原始信号，降噪挪到播放时做。

## 为什么图标底边不齐平

图标最初是 5 根**底部齐平**的柱子。改成了底边错落
（commit `51298e4`「feat(logo): 图标底边错落」）：

| 柱子 | 顶 | 底 | 高度 |
|---|---|---|---|
| 1（蓝） | 50 | 64 | 14 |
| 2（蓝） | 40 | 70 | 30 |
| 3（粉） | 34 | 76 | 42 |
| 4（粉） | 46 | 66 | 20 |
| 5（粉） | 42 | 70 | 28 |

（108 画布坐标。彩色与单色两个矢量文件同步改了。）

## 曾经做过、后来删掉的功能

| 功能 | 为什么删 | 详见 |
|---|---|---|
| 目标区 | 锚在人口平均值上，用户每个元音都够不到。界面显示一个够不到的目标，比不显示更糟 | `docs/vowel-training.md` §10.1 |
| 元音识别 | 人口参照的分类器会系统性判错（用户实测的「啊」被判成「鹅」）。显示一个错的标签比不显示更糟 | `docs/vowel-training.md` §10.2 |
| 稳态度 / 音色轴 | 同上，属于"够不到的目标"那一类 | `docs/vowel-training.md` §10 |
| 外放限幅返听 | 分析的根本不是人声，限幅救不了 | 本文「为什么没接耳机就完全不返听」 |
| 手动对齐补偿滑块 | 系统测得到蓝牙延迟，自动对齐已经算进去 | 本文「为什么手动对齐补偿滑块被删掉了」 |

分析口径本身**全部保留** —— 删掉的只是界面上那些够不到、或者会判错的东西。

---

## 联系

- 问题与建议：<https://github.com/vera-qwang/pinkvoice/issues>
- 隐私政策：<https://vera-qwang.github.io/pinkvoice/privacy/>
