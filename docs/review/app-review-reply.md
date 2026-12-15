# 给 Apple 的回信正文（Guideline 2.1 - Information Needed）

> 提交这一轮前先确认两件事：
> 1. 录屏已经拍好（脚本见 [screen-recording-script.md](screen-recording-script.md)）；
> 2. ASC 的 **App Review Information → Notes** 字段里已经填了同一份说明
>    （模板在 [../app-store.md](../app-store.md) 的「审核备注」一节）。
>
> 下面是 ASC 里回复框的正文，**整段复制过去**，把 `<<<录屏链接>>>` 换成
> 你实际的链接或附件说明。

---

Hello App Review Team,

Thank you for the additional information request. Below we answer each of the
seven points, and we have attached a screen recording captured on a physical
device.

**1. Screen recording**

Attached / linked below: <<<录屏链接>>> (iCloud Drive)

The recording was captured on a physical iPhone 15 Pro Max running iOS 26.6,
with the submitted build (0.2.2, build 13). It starts with launching the app
and shows the full user flow: the microphone permission prompt, starting the
monitor and watching the pitch curve react to a hummed note, plugging in
headphones so live monitoring starts (the chip at the top changes from
"Speaker" to the headphone device name), opening the settings panel and
switching the theme and the replay window, and tapping Replay so the last
10 seconds play back with the curve following the replay.

**2. Purpose and target audience**

PinkVoice is a real-time pitch measurement tool for people who practise
singing or vocal exercises on their own and cannot tell whether they are sharp
or flat. It computes the fundamental frequency (F0) of the microphone input
in real time and draws it as a curve on a logarithmic frequency axis, with a
cents pointer (±50 cents, green within ±10) that shows whether the note is
sharp or flat, plus window statistics (average pitch, pitch range P5–P95,
average loudness). With headphones connected it also plays the microphone back
to the ears with a few tens of milliseconds of delay, so the user hears how
they actually sound.

The target audience is adult singers, voice students, choir members, and
anyone who practises vocal exercises alone. The app only measures and
displays; it gives no health, medical or voice-therapy advice.

**3. Setup and accessing the main features**

No account, no login, no sample files and no configuration are required.

- Launch the app → when iOS asks for microphone access, tap OK → the app
  explains what it needs the microphone for → tap "Allow Microphone".
- Tap "Start Monitoring". The curve and the cents pointer start moving as soon
  as you make a sound (a hum is enough).
- Connect headphones: live monitoring switches on automatically; remove them
  and the app falls back to monitor-only.
- Tap "Replay" to play back the last 10/20/30 seconds (the window is
  selectable in Settings). The chart follows the replay.
- Settings (gear icon, top right): appearance (follow system / light / dark),
  monitoring volume, frequency range, replay window.

**4. External services, tools or platforms used**

None. The app does not connect to the network: there is no server, no backend,
no API, no analytics or crash-reporting SDK, no advertising SDK and no
third-party SDK of any kind. The shipped binary links no network framework
(`otool -L` shows neither CFNetwork nor Network.framework). All pitch analysis
runs on-device (AVAudioEngine plus a YIN pitch detector in the shared
Kotlin/Native core). The source is open source under Apache-2.0:
https://github.com/vera-qwang/pinkvoice

**5. Regional differences**

None. The app provides exactly the same features and content in every country
and region: no region-specific content, no localised variants and no regional
feature gating.

**6. Regulated industry or protected third-party material**

Not applicable. The app is not a medical device and offers no medical, health
or voice-therapy guidance; it only measures and displays acoustic properties.
It contains no protected third-party material (no books, fonts, artwork, music
or other licensed content) — the icon and all graphics are original to this
project.

**7. In-App Purchase**

None. The app is free and contains no in-app purchases, no subscriptions, no
paid content and no advertising.

**Privacy**

Microphone audio is captured only after the user taps Start Monitoring, is
processed in device memory only, and is never written to disk, never uploaded,
never used for training and never used for anything else. The App Privacy
section declares "Data Not Collected", which matches the behaviour of the code.
The privacy policy is available at
https://vera-qwang.github.io/pinkvoice/privacy/

The same information has been added to the Notes field of the App Review
Information section, as requested.

Thank you,
Qi Wang

---

## 中文版（可选，一并附上更稳妥）

如果担心审核员不读英文，把下面这段接在英文正文后面 —— 两段内容一致，
不会显得冗长。

```
Hello App Review Team,

感谢你们的补充信息要求。下面逐条回复七点内容，并附上了实体机录屏。

1. 录屏：见附上的录屏（iPhone 15 Pro Max / iOS 26.6 实体机，提交的
   build 13）。从启动 App 开始，依次展示麦克风授权、点「开始监听」后曲线
   随哼鸣实时变化、插上耳机后同步返听（顶部芯片由「扬声器」变成耳机设备名）、
   打开设置面板切换主题与回放窗口、点「▶ 回放」重放最近 10 秒且曲线跟着回放走。

2. 用途与目标用户：PinkVoice 是给独自练声的人用的实时音高测量工具 ——
   他们唱完一句不知道自己偏高还是偏低。App 把麦克风实时算出的基频 F0
   画成曲线，并用音分指针（±50 cent，±10 cent 内标绿）显示偏高还是偏低，
   另有窗口统计（平均音高、音域 P5–P95、平均响度）。插上耳机还能同步返听，
   延迟几十毫秒。目标用户是成年歌者、声乐练习者、合唱团员，以及任何独自
   练声的人。它只做测量与显示，不提供健康、医疗或发声训练方面的建议。

3. 使用步骤：无需登录、无需示例文件、无需任何配置。
   启动 App → 系统询问麦克风权限时选「好」→ App 说明用途 → 点「允许使用麦克风」
   → 点「开始监听」，哼一声或说话，曲线和音分指针立即开始动 →
   插上耳机即自动开启返听（拔掉后自动退回「仅监测」）→ 点「▶ 回放」重放最近
   10/20/30 秒（窗口在设置面板里选）→ 设置面板（右上角齿轮）可改主题、返听音量、
   频率范围、回放窗口。

4. 外部服务 / 工具 / 平台：没有。这个 App 不联网：没有服务端、没有 API、
   没有分析或崩溃上报 SDK、没有广告 SDK、没有任何第三方 SDK。二进制里不含网络
   框架（otool -L 里没有 CFNetwork / Network.framework）。所有音高分析都在设备本地
   完成（AVAudioEngine + 共享核心里的 YIN 算法）。源码 Apache-2.0 开源：
   https://github.com/vera-qwang/pinkvoice

5. 区域差异：没有。所有国家、地区看到的功能与内容完全一致。

6. 受监管行业 / 第三方受版权保护的材料：不适用。本 App 不是医疗器械，不提供医疗、
   健康或嗓音治疗方面的建议，只做声学测量与显示；也没有使用任何第三方受版权
   保护的材料，图标与界面图形都是本项目自己的。

7. 内购：没有。App 免费，不含内购、订阅、付费内容，也没有广告。

隐私：麦克风音频只在你点「开始监听」之后采集，只在设备内存里处理，不落盘、
不上传、不用于训练。App Privacy 里选的是「不收集数据」，与代码行为一致。
隐私政策：https://vera-qwang.github.io/pinkvoice/privacy/

同样的内容已按要求写入 App Review Information 的 Notes 字段。

谢谢
```
