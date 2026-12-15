# 给 Apple 的回信正文（Guideline 2.1 - Information Needed）

> 提交这一轮前先确认三件事：
> 1. 录屏已经拍好（脚本见 [screen-recording-script.md](screen-recording-script.md)）；
> 2. ASC 的 **App Review Information → Notes** 字段里已经填了下面那段说明
>    （模板在 [../app-store.md](../app-store.md) 的「审核备注」一节）；
> 3. 录屏文件已经附加到回信上（Resolution Center 的回复框有「附加文件」按钮）。
>
> **字数**：ASC 的回信框上限 **4000 字符**（Notes 字段也是 4000）。
> 下面正文共 **3817 字符**（含开场白和落款），放得下；
> 把 `<<<link>>>` 换成录屏链接后约 3860，还余 140。
> 别把代码围栏一起贴进去。

---

## 正文（整段复制到回复框）

```
Hello App Review Team,

Thank you for the information request. Our answers to all seven points are
below; the screen recording is attached.

PinkVoice is a real-time pitch measurement tool (Music / Utilities). The UI is in Simplified Chinese.

1. Screen recording
Attached: <<<link>>> — physical iPhone 15 Pro Max (iOS 26.6), the submitted build (0.2.2, build 13). Starting with launching the app it shows: microphone permission; "Start Monitoring" with the pitch curve reacting to a hummed note; headphones plugged in, live monitoring on (top chip switches from "Speaker" to the headphone name); the settings panel (theme, volume, frequency range, replay window); "Replay" playing back the last 10 seconds with the curve following it; headphones removed, monitoring off. No login, account or paid content.

2. Purpose and target audience
For people practising singing or vocal exercises alone — adult singers, voice students, choir members — who cannot tell if they are sharp or flat. It computes the fundamental frequency (F0) in real time and draws it as a curve on a logarithmic frequency axis, with a cents pointer (±50 cents, green within ±10) and window statistics (average pitch, range P5–P95, average loudness). With headphones it plays the microphone back with a few tens of milliseconds of delay — the user hears how they really sound. The app only measures and displays; it gives no health, medical or voice-therapy advice.

3. Setup and use
No account, login, sample files or configuration. Launch → allow microphone → "Start Monitoring" (a hum is enough) → connect headphones for live monitoring → "Replay" for the last 10/20/30 seconds → Settings (gear, top right) for theme, volume, frequency range, replay window.

4. External services
None. The app does not connect to the network: no server, API, analytics, crash-reporting, advertising or third-party SDK; the binary links no network framework. All analysis runs on-device (AVAudioEngine + YIN). Open source, Apache-2.0: https://github.com/vera-qwang/pinkvoice

5. Regional differences
None. Identical features and content in every country and region.

6. Regulated industry / protected third-party material
Not applicable. Not a medical device; no medical, health or voice-therapy guidance; only acoustic measurement and display. No third-party protected material (no books, fonts, artwork or licensed content); icon and graphics are original to the project.

7. In-App Purchase
None. Free; no in-app purchases, subscriptions, paid content or advertising.

Privacy: microphone audio is captured only after "Start Monitoring", processed in device memory only, never written to disk, uploaded, used for training or anything else. App Privacy declares "Data Not Collected", matching the code.

===== 简体中文 =====

PinkVoice 是实时音高测量工具（音乐 / 工具分类），界面为简体中文。

1. 录屏：附上 <<<link>>>（iPhone 15 Pro Max / iOS 26.6 实体机，build 13）。从启动 App 开始，展示麦克风授权、「开始监听」后曲线随哼鸣变化、插耳机后同步返听（顶部芯片由「扬声器」变耳机名）、设置面板、「▶ 回放」重放最近 10 秒且曲线跟着走、拔耳机后返听关闭。无登录、无付费内容。

2. 用途与目标用户：给独自练声、不知道偏高还是偏低的人用。实时算出基频 F0 画成曲线（对数频率轴），音分指针（±50 cent，±10 内标绿）显示偏差，另有窗口统计（平均音高、音域 P5–P95、平均响度）；插耳机可同步返听（延迟几十毫秒）。目标用户：成年歌者、声乐练习者、合唱团员等独自练声的人。只做测量与显示，不提供健康、医疗或发声训练建议。

3. 使用步骤：无需登录、无需示例文件、无需配置。启动 → 允许麦克风 → 「开始监听」（哼一声即可）→ 插耳机开启返听 → 「▶ 回放」重放最近 10/20/30 秒 → 设置面板（右上齿轮）改主题、返听音量、频率范围、回放窗口。

4. 外部服务：无。App 不联网 —— 没有服务端、API、分析/崩溃上报/广告或任何第三方 SDK；二进制不含网络框架（otool -L 无 CFNetwork / Network.framework）。分析全在设备本地（AVAudioEngine + YIN）。源码 Apache-2.0 开源：https://github.com/vera-qwang/pinkvoice

5. 区域差异：无。所有国家、地区的功能与内容完全一致。

6. 受监管行业 / 第三方版权材料：不适用。非医疗器械，不提供医疗、健康或嗓音治疗建议，只做声学测量与显示；未使用第三方受版权保护材料，图标与图形均为本项目自有。

7. 内购：无。免费，不含内购、订阅、付费内容或广告。

隐私：麦克风音频仅在点「开始监听」后采集，只在设备内存处理，不落盘、不上传、不用于训练或其它用途。App Privacy 选「不收集数据」，与代码行为一致。

The same information is in the Notes field of the App Review Information
section, as requested.

Thank you,
Qi Wang
```

---

## 关于中文版

正文里**中英两版都给上**：App 的界面只有中文，但审核员未必读中文。
英文在前保证任何审核员都读得懂，中文版保证中文审核员看到的是同一份内容、
不用去猜界面上的字。两版内容一一对应。

如果回信框还塞得下而你担心篇幅，可以**只留英文**——那是完整的一份，
中文版是加固，不是必需。

## 提交后

回信不等于重新提交。回到 App 版本页面，把状态重新提交为「等待审核」，
Apple 才会再看一遍。
