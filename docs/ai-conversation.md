# AI 实时语音对话（AI 版）

> **文档约定（贯穿本仓库所有文档）**
>
> - **§A 当前实现（以此为准）** —— 参数、行为、结构，可以逐条对着代码核对。
> - **§B 历史与踩坑（保留记录，参数可能已过时）** —— 排查过程、方案取舍、失败尝试。
>
> 改代码时改 §A；踩坑经验留在 §B，**不要删**——那是这个项目最值钱的部分。
> 两段之间的横幅就是分界：**§A 是当前事实，§B 是过程记录**。

# §A 当前实现（以此为准）

## 1. 两个构建

| | 主版 | AI 版 |
|---|---|---|
| flavor | `offline` | `ai` |
| 包名 | `com.vera.pinkvoice` | `com.vera.pinkvoice.ai` |
| minSdk | 26 | 26 |
| `INTERNET` | **没有** | 有 |
| 第三方运行时依赖 | **零** | 一个：Java-WebSocket（Apache-2.0） |

AI 版的代码全部在 `apps/android/src/ai/`，主版**不编译**它们；两边靠
`rememberAiTabs(engine)` 这个接缝连起来（`src/offline` 返回空列表，
`src/ai` 返回 AI 对话入口）。

Java-WebSocket 用的是 **flavor 级依赖**（`add("aiImplementation", ...)`），
所以它只进 AI 版 APK，主版仍然是零第三方依赖。

## 2. 数据流

```
麦克风 ──► VoiceEngine 采集 48 kHz
              │
              ├─► 抽取到 16 kHz 分析域 ──► 音高分析（F0 / 共振峰）
              │                            │
              │                            └─► 音高摘要 ──┐
              │                                              │
              └─► analysisTap ──► 16 kHz PCM ──┐             │
                                                 │             │
                                          RealtimeAudioSender  │
                                                 │             │
                                    session.input_audio.append │
                                                 │             │
                                                 ▼             ▼
                                    ┌──────────────────────────────┐
                                    │  百炼实时语音（WebSocket）      │
                                    │  wss://…/api-ws/v1/live        │
                                    └──────────────────────────────┘
                                                 │             │
                       session.output_audio.delta │             │ session.update
                       （24 kHz PCM）              │             │ （系统提示 + 音高摘要）
                                                 ▼             │
                                    RealtimeAudioPlayer ──► 扬声器/耳机
```

**一条音频通路，两边共用**：模型听到的和你在 F0 页看到的是同一份 16 kHz 数据。

## 3. 连上百炼（`ai/realtime/QwenRealtimeClient.kt`）

### 3.1 地址与鉴权

```
# 默认（realtime 家族，能判断「你说完了」）
wss://{业务空间ID}.{地域}.maas.aliyuncs.com/api-ws/v1/realtime?model=qwen-audio-3.1-realtime-flash

# live 家族（只有 duplex，会抢话）
wss://{业务空间ID}.{地域}.maas.aliyuncs.com/api-ws/v1/live?model=qwen-audio-3.1-live
```

- 地域：华北2（北京）`cn-beijing.maas.aliyuncs.com` /
  新加坡 `ap-southeast-1.maas.aliyuncs.com`；
- 握手头：`Authorization: Bearer <API Key>`；
- `live` 入口走 `/api-ws/v1/live`，`realtime` 家族走 `/api-ws/v1/realtime`
  —— 由入口模型名里有没有 `live` 自动判断（见 `QwenRealtimeClient.Flavor`）。

设置页可以填「自定义接入地址」覆盖自动拼的地址（走网关 / 本地调试时用）。
⚠️ `ws://`（非 `wss://`）时 API Key 是明文过网的，只在本地调试用。

### 3.2 为什么需要 WebSocket 客户端库

Android **没有**向应用层开放 WebSocket API：`java.net.http.WebSocket`
在 API 34 / 36 的 `android.jar` 里都查不到这个类。而百炼的实时语音
**只有 WebSocket 入口**（HTTP 的 `multimodal-generation` 走不了实时双工）。

所以 AI 版引入了 [Java-WebSocket](https://github.com/TooTallNate/Java-WebSocket)
（Apache-2.0，纯 Java、无 native 库）——**阿里云自家 Android Demo 用的同一个库**。
扫描过它的字节码：只依赖 `javax.net.ssl`，在 Android 上没有兼容性问题。

### 3.3 客户端事件

| 事件 | 端点 | 说明 |
|---|---|---|
| `session.update` | 两个都认 | 配置会话。live 入口必须带 `session.model` 和 `session.delegation.type=client`（`session.model` 由入口模型推出来，见 §6.2） |
| `session.input_audio.append` | 两个都认 | 上行一帧音频：base64 的 **16 kHz / 16 bit / 单声道 PCM** |
| `session.item.create` | live | 发一条文字（键盘兜底）。role 只有 user / assistant |
| `session.commentary.append` | live | 往会话里补一条「上下文」（音高摘要、开场问候）。纯文本时不需要 `delegation_id` |
| `conversation.item.create` | realtime | 同上，但用 `role=system` 送（live 那个事件 realtime 不认，实测回「Unsupported or unknown event type」） |
| `response.create` | realtime | **显式触发**一次生成（`smart_turn_v2` 只在用户说完后才回） |
| `session.close` | 两个都认 | 结束会话，服务端回 `session.closed` |

`session.update` 里用的字段：

```json
{
  "type": "session.update",
  "event_id": "evt_…",
  "session": {
    "model": "qwen-audio-4.0-realtime-preview",
    "modalities": ["text", "audio"],
    "voice": "yunshu",
    "instructions": "…",
    "input_audio_format": "pcm",
    "output_audio_format": "pcm",
    "turn_detection": { "type": "duplex" },
    "delegation": { "type": "client" }
  }
}
```

`turn_detection.type` 三选一（设置页可切）：

| 值 | 行为 | 哪些端点支持 |
|---|---|---|
| `smart_turn_v2` | **语义轮次**：模型靠上下文判断你说完没有 | realtime 家族 |
| `server_vad` | 服务端语音活动检测：你说完静音一会儿，它接话 | realtime 家族（live 不支持） |
| `duplex` | 双工：随时可以插话打断 AI | 两个都支持 |
| 不传（`null`） | 手动模式 | 两个都支持 |

### 3.3.1 ⚠️ live 端点只认 `duplex`（实测）

在真机上逐档试下来，live 端点对 `turn_detection` 的参数**极其严格**：

| 发出去的配置 | live 的回应 |
|---|---|
| `{"type":"server_vad","threshold":0.5,"prefix_padding_ms":300,"silence_duration_ms":1200}` | `invalid_value` |
| `{"type":"server_vad","silence_duration_ms":1200}` | `invalid_value` |
| `{"type":"server_vad"}` | `invalid_value` |
| `{"type":"duplex"}` | ✅ |

也就是说 **live 端点没有「等你说完」这个选项**。而 duplex 的语义是
「模型自己判断轮次」—— 它会把你的句中换气当成「说完了」，
于是抢在你话没说完时开口。这不是 App 的 bug，是端点能力限制。

**结论：默认用 realtime 家族 + `smart_turn_v2`**（按 token 计费，还比
live 按秒计费便宜）。live 只作为备选留在设置页。

`smart_turn_v2` 融合声学感知和语义理解判断轮次边界，句中的停顿和
「嗯、啊」骗不了它。

### 3.3.2 音色名两族不通用

服务端会直接拒掉整个 `session.update`：

```
Unsupported voice: 'yunshu'. Supported voices: longanqian, longanlingxin, …
```

| 端点 | 音色名 | 例子 |
|---|---|---|
| live | 短名 | `yunshu`（云舒）、`xiaoman`（小满）、`wanfeng`（晚风） |
| realtime | 带版本号 | `longanqian_v3.1`（龙安浅）、`guyunshu_v3.1`（古云舒） |

设置页的音色是**下拉选择**，跟着入口模型自动换（见 `ai/settings/Voices.kt`）。
从 live 换到 realtime 时，App 会把旧的音色换成新端点的默认值 ——
否则会直接连不上。

### 3.4 服务端事件

| 事件 | 用途 |
|---|---|
| `session.created` / `session.updated` | 会话建立 / 配置生效（收到后者才能发音频） |
| `session.input_transcript.delta` | **用户**说的内容的实时转写（live：增量） |
| `session.output_transcript.delta` | **AI**说的内容的实时字幕 |
| `session.output_audio.delta` | AI 的语音分片：base64 的 **24 kHz / 16 bit / 单声道 PCM**（没有 WAV 头） |
| `session.usage.updated` | 本次会话的计费秒数（`live` 按秒计费） |
| `session.closed` / `error` | 结束 / 出错 |

`realtime` 家族的事件名不一样（`input_audio_buffer.append`、
`response.audio.delta`、`conversation.item.input_audio_transcription.delta`），
两种都支持，解析集中在 `ai/realtime/QwenEvents.kt`（纯函数，可单测）。

### 3.4.1 ⚠️ realtime 的用户转写有三个字段（实测）

`conversation.item.input_audio_transcription.delta` 的真实结构是：

```json
{
  "type": "conversation.item.input_audio_transcription.delta",
  "text": "那就好，",           // 累计的干净文本，但**经常是空的**
  "stash": "う你还一",          // 被混淆过的版本 —— 不能直接显示
  "obfuscation": "PEfDefVAJR3nqE"
}
```

- `text`：累计文本，但服务端经常先给空；
- `stash`：混淆过的（首个字符被替换），**不能显示**；
- 真正可靠的完整文本在
  `conversation.item.input_audio_transcription.completed` 的 `transcript` 里。

所以解析层把两族的语义**统一**成「完整文本 vs 增量」
（`QwenEvent.InputTranscript(text, replace)`）：

| 端点 | 事件 | replace |
|---|---|---|
| live | `session.input_transcript.delta` | false（增量） |
| live | `session.input_transcript.done` | true |
| realtime | `conversation.item.input_audio_transcription.delta` | true（累计） |
| realtime | `conversation.item.input_audio_transcription.completed` | true |

**realtime 的完整转写比 AI 的回复晚一两秒才到**。所以用户那条气泡要
**插在未完成的 AI 气泡前面**，否则看起来像 AI 在自问自答
（见 `ChatReducer` 里 `AddUserMessage` 的插入位置逻辑）。

## 4. 音频上下行

### 4.1 上行（`ai/speech/RealtimeAudioSender.kt`）

- 直接复用 `VoiceEngine` 的分析域（16 kHz 单声道），**不另开麦克风**；
- `analysisTap` 回调跑在**采集线程**上，不能被网络阻塞：
  回调只做「转 PCM16 + 入队」，单独的发送线程从队列取帧发出去；
- 队列满就丢这一帧 —— 宁可丢音频，也不能卡住采集线程（`droppedFrames` 有计数）；
- **帧长 100 ms**（1600 个 16 kHz 样本）：采集线程每个分析块只有 ~21 ms，
  直接一块一块发就是**每秒 47 条** WebSocket 帧，而百炼官方示例是 100 ms 一帧。
  服务端的下行输出节奏很可能跟上行提交粒度绑定 —— 碎片式输入最容易被
  服务端按自己的节奏重新切分（实测下行会出现固定 ~480 ms 的空档）。
  所以发送线程里先攒够 100 ms 再发，上行降到每秒 10 条。

### 4.2 下行（`ai/speech/RealtimeAudioPlayer.kt` + `AudioSinks.kt`）

- `AudioTrack` 的 `MODE_STREAM`：收到的字节直接写进去，**边生成边出声**；
- `write()` 在缓冲满时阻塞 —— 网络慢下来自然减速，不丢音频也不撑爆内存；
- 播完靠 playback marker（`setNotificationMarkerPosition`）判断。

**WebSocket 的接收线程不能被播放阻塞。** `AudioTrack.write()` 是阻塞的
（缓冲满时等，实测能等 300 ms 以上）。直接在接收线程里写，接收线程就被卡住，
后面 arriving 的音频消息只能排队 —— 听感上就是「一顿一顿」。

所以接收线程只负责「把音频块塞进队列」，播放由**独立的线程**做
（`RealtimeAudioPlayer`）。队列还能吸收服务端的突发。

**停止播放时不能打断正在进行的写入。** 阻塞中的 `write()` 遇到
`release()` 会返回 `ERROR_INVALID_OPERATION`，正在播的那一大块
（实测 16 KB ≈ 340 ms ≈ 一两个音节）就被整段丢掉。所以：

- 写入期间持有 `writeLock`；
- 释放动作放到后台线程，它要先拿到 `writeLock` 等写入自己结束。

**`play()` 挪到第一块数据写进去之后** —— 在空缓冲上 play，每轮开头
必然先播一段静音。

**音频焦点整个会话持有一次**，不要每轮 abandon/request（中间那个空档里
别的 App 就能出声）。而且用 `GAIN_TRANSIENT` 而不是 `GAIN_TRANSIENT_MAY_DUCK`
（后者是「临时插一句」的语义）。**瞬时**丢焦点（导航播报、来电提示音）
不切播放 —— 切了就把 AI 的话从中间砍断；只有永久丢失才停。

### 4.3 回声：三个层次

外放时 AI 的声音会被麦克风收回去。这个回声有三层后果，
一层比一层严重，所以要**三层都堵**：

| 层 | 后果 | 处理 |
|---|---|---|
| 1. 模型自听 | 它以为你在插话，不停打断自己 → 「响应断断续续」 | 上行增益压低 + AEC |
| 2. 服务端把回声转写成用户的话 | **模型以为那是你说的**，会顺着回声自己接话 | AI 说话时暂停上行 |
| 3. 界面串台 | 你的蓝色气泡里混进 AI 的话 | 第 2 层堵住了就不会发生 |

**第 2 层最要命**：不是显示错，而是模型那边真的收到了「你说的话」。

所以 AI 说话时**默认完全不上传麦克风**（`RealtimeAudioSender.inputGain = 0`）。
设置页有「AI 说话时麦克风」开关：

- **暂停上传**（默认）：服务端绝对收不到回声。代价是 AI 说话时你插话它听不见。
- **继续上传**：压到 0.05（-26 dB）继续传，你能插话打断它。
  外放时回声可能漏过去 —— 戴耳机就完全没问题。

### 4.4 AEC

`VoiceEngine` 里有 `echoCancellationEnabled` 开关，对应系统的
`android.media.audiofx.AcousticEchoCanceler`（API 23+）。

**只在「继续上传」时才开**。原因有两条：

1. AEC 会轻微改动信号，而 F0 / 共振峰测量要的是原始信号 ——
   这是主版一直守着的原则（所以 AGC / NS 是一直关着的）。
   默认「暂停上传」时回声根本到不了服务端，没必要为了它牺牲测量精度。
2. AEC 对「数字播放 → 麦克风」这种回声效果有限，兜底而已。

主版从头到尾不开 AEC，AI 版只有选了「继续上传」才开。

### 4.5 音高测量窗口要截断

AI 说话时麦克风里混着 AI 的声音。音高摘要**只取用户说话那一段** ——
窗口右边界卡在「AI 开口那一刻」（`aiSpeechStartNs`），
否则 AI 的音高会被当成用户的音高算进摘要里。

## 5. 对话状态与提示词

### 5.1 状态机：轮次模型（`ai/chat/ChatState.kt`）

**核心原则：顺序由「轮次」决定，不由「事件到达时刻」决定。**

realtime 端点的**用户完整转写比 AI 的回复晚一到两秒**才到
（`conversation.item.input_audio_transcription.completed` 在回复结束之后才发）。
如果气泡的位置靠事件到达顺序决定，用户那句话就必然排在 AI 的回复后面；
而且**没法事后修** —— 等完整文本到的时候消息列表已经变过了，
任何「插入位置」都是过期的。

所以：

| 结构 | 作用 |
|---|---|
| `ChatState.turns` | 对话的真相，一轮 = 用户一句 + AI 一句 |
| `ChatState.messages` | 从轮次**派生**的渲染列表（本地欢迎语 + 各轮的气泡） |
| `ChatTurn.id` | 轮次 id。服务端的事件靠它配对回正确的轮次 |

事件：

| 事件 | 含义 |
|---|---|
| `BeginTurn(turnId, itemId)` | 开新一轮。`itemId` 是服务端的 `item_id` |
| `UserPartial(turnId, text)` | 用户这一轮说的内容（部分的） |
| `UserFinal(turnId, text)` | 用户这一轮的**最终**文本 —— **只改内容，不动位置** |
| `AssistantDelta(turnId, text)` | AI 这一轮说的内容（增量） |
| `AssistantDone(turnId)` | AI 这一轮说完了 |

**迟到的文本晚两秒也没关系**，因为位置由轮次决定。

轮次和事件的配对：

| 服务端事件 | 配对方式 |
|---|---|
| `conversation.item.input_audio_transcription.delta` / `.completed` | 按 `item_id` 分桶（同一段话的多个 delta 共用一个 id） |
| `response.created` | 记下 `response_id` → 绑定到当前轮 |
| `response.audio_transcript.delta` | 往当前轮追加 |

**「按 item_id 分桶」很重要**：上一段话的完整转写可能晚两三秒才到
（用户可能已经开口说下一段了），共用一个缓冲区会被后一段冲掉。

### 5.1.1 旧实现踩过的坑（别再犯）

- **别用「插入位置」表示气泡顺序**。`AddUserMessage(text, at = index)` 这种
  API 在「文本晚到」的前提下必然出错 —— 下标在记账之后就会过期。
- **`at = -1` 会被 `coerceIn(0, size)` 静默夹成 0** —— 用户气泡会跳到
  列表最上面（欢迎语都被挤到中间）。任何索引类 API 都不该静默兜底。
- **别用「最后一条消息」当身份**。`AddDelta`/`CompleteReply` 靠
  「最后一条是不是未完成的 assistant」来决定追加还是新建 —— 用户气泡
  一旦插在中间，一条回复会被劈成两条气泡，或两条回复粘成一条。
  轮次模型里这些判断都消失了。

```
Idle ──点麦克风──► Connecting ──session.updated──► Live
  ▲                   │                              │
  └─────点麦克风/切页/退后台/断线─────────────────────┘
```

`ChatState` 的关键字段：

| 字段 | 含义 |
|---|---|
| `messages` | 屏幕上的气泡（用户说的 + AI 说的） |
| `inputTranscript` | 用户**正在说**的内容（实时转写，还在变） |
| `aiSpeaking` | AI 正在出声 |
| `usageSeconds` | 本次会话已计费秒数 |
| `pitch` | 上一轮的音高摘要 |

消息是怎么成对出现的：

1. `session.input_transcript.delta` 累积到 `inputTranscript`；
2. AI 一开口（`output_transcript.delta`），把累积的用户文字**落成一条用户消息**；
3. AI 的字幕走 `AddDelta` 增量进助手消息；
4. 用户开始下一轮说话时，上一条助手消息 `CompleteReply` 收尾。

会话上下文由**百炼服务端**维护，本机不保存历史、不重发历史。

### 5.2 提示词（`ai/prompt/SystemPrompt.kt`）

`session.instructions`，**会话建立时发一次**。它是一个**产品决策**，不只是技术参数：

- 明确「你正在和用户实时语音通话，你能直接听到他的声音」；
- **要主动找话题**：不只被动回答；没东西接时主动抛一个**具体**的新话题
  （从他说过的用词、今天练了什么、声音相关的小知识里来），一次只抛一个；
- **要给声音反馈**：用具体的感官词描述音高高低、音色明暗、气息感、共鸣位置、
  咬字、语速、句尾；
- **允许给整体听感**（偏女性 / 偏中性 / 偏男性），但：
  - 那是**听感描述**，不是结论、不是评级，更不是「过没过」；
  - 不说「你还不够女性化」，不给必须达到的音高线；
  - 提到女性化程度时要把音高、音色、共鸣、说话习惯一起说，
    不让音高单独承担这个判断；
  - 只在**有新的东西可说**时提，不重复上一轮的判断；
  - 用户说「不想评价这个」就立刻停；
- 不鼓励挤压 / 强行提高音高，提醒以舒适可持续为准；
- 不给医疗 / 激素 / 手术建议；遇到危机先表达关心再建议求助。

**评价频率由 App 侧控制**：每 `VOICE_COMMENT_INTERVAL`（6）轮才允许模型
主动给一次整体听感评价（`shouldCommentVoice()`）。只靠提示词不够 ——
模型很容易每轮都点评，聊天就变成打分。

### 5.2.1 音高摘要怎么送进去

会话建立之后**服务端不接受再改 `session.instructions`**（实测回
「The request parameter is invalid」，realtime 上则是
「Cannot update 'turn_detection' after session has started processing audio」）。
所以音高摘要走「往对话里补一条上下文」的通道，两个端点各有一条：

| 端点 | 通道 | 说明 |
|---|---|---|
| live | `session.commentary.append` | 文档里专门给「补充上下文」用的，不会打断模型说话 |
| realtime | `conversation.item.create`（`role: system`） | live 那个事件 realtime 不认（实测回「Unsupported or unknown event type」） |

时机：AI 说完、这一轮静默 1.2 秒后（`scheduleTurnEnd()`），
这时会话空闲，不会打断说话。**每轮只发一次** ——
AI 的字幕和音频是分片来的，不加限制一轮会发好几次。

发这条时如果服务端回错误，App 会**静默忽略**（3 秒时间窗）——
音高参考只是个增强，不该让整个对话弹错误条。

### 5.3 音高摘要（`ai/prompt/PitchSummary.kt`）

本地测出来的这一轮音高：平均 / 最低 / 最高 Hz、音名、cents、范围、
参考区（与曲线色带同源：165 Hz 以下男声、165–185 Hz 中性、185 Hz 及以上女声）。
只写进系统提示，**不单独发接口**。

### 5.4 AI 先开口（开场问候）

接通会话后 AI 会**先说一句话**（打个招呼，问问今天想聊点什么），
不用等用户先开口。设置页「对话 → AI 先开口」可以关掉（默认开）。

**为什么默认开**：刚点下麦克风就一片安静，很容易以为没接通；
一句招呼顺便也把「可以说话了」说清楚了。

#### 5.4.1 时机

`onSessionReady` 之后、**开始上传音频之前**：

```
session.updated ──► SetPhase(Live) ──► 发问候 ──► 开始上传音频
```

顺序有讲究：先发问候，等模型开始说话时麦克风还没在传，
用户被问候吸引过去的那一下不会被算进「AI 说话时」的回声窗口。

#### 5.4.2 两个端点分别怎么发

送的是一条**元指令**（`SystemPrompt.buildGreetingInstruction()`）——
「用户刚打开对话，还没有说话。请先自然地打个招呼，问他今天想聊点什么。
不要提音高数据（他还没开口，没有任何数据），也不要假装听到了他说话。」

文案是「对模型说的指令」，不是伪装成用户说的话 ——
模型读到的是「请打个招呼」，它就真的会打招呼，**不会把指令原样念出来**
（真机实测：说出来的��「嗨，今天想聊点什么呀？」）。

| 端点 | 发的事件 | 说明 |
|---|---|---|
| realtime | `conversation.item.create`（**`role=user`**）**+** `response.create` | 前者把「用户还没说话」放进对话上下文；后者**显式触发**一次生成 —— `smart_turn_v2` 是「用户说完才回」，不发 `response.create` 就没人让它开口 |
| live | `session.commentary.append` | live 的 `session.item.create` 只有 user / assistant 两个角色，塞进去就等于伪造用户说的话；旁注是它唯一的「补充上下文」通道 |

**为什么 realtime 的问候用的是 `role=user`**（实测踩出来的）：

先用 `role=system` 试，服务端回：

```
Cannot create response: conversation has no messages or no user message.
```

—— **这个端点要求对话里至少有一条 user 消息**才会生成回复，system 消息不算。
所以这条元指令只能用 user 角色送出去。

**但界面上不会多出用户气泡**：App 不解析 `conversation.item.created`，
真正的用户发言只来自音频通道
（`conversation.item.input_audio_transcription.*`），这条文字消息走的是另一条路。

官方文档的依据：realtime 的 `conversation.item.create` 就是「手动向对话上下文插入一条
对话项（注入历史上下文、补充文本信息）」，其 `role` 可以是 system / user / assistant，
并且「发送 `conversation.item.create` 之后，用 `response.create` 触发另一次推理」。

事件名两族**不通用**，所以构造逻辑按 `Flavor` 分开（`ai/realtime/QwenClientEvents.kt`，
纯函数，可单测）。

#### 5.4.3 提示词也要配合

`session.instructions` **只能在会话建立时发一次**（之后服务端不再接受修改，
实测回「The request parameter is invalid」），所以「用户还没说话就先打招呼」
这条规则写在**初次**的提示词里（`SystemPrompt.build()` 的【开口时机】段），
而 `buildGreetingInstruction()` 是「现在、立刻、说第一句」的触发器。两者缺一不可。

#### 5.4.4 真机验证情况

- **realtime：已验证。** `conversation.item.create`（`role=user`）+ `response.create`
  能正常触发开口，模型说的是「嗨，今天想聊点什么呀？」，
  没有把元指令念出来，也没有在界面上多出用户气泡。
- **live：还没验证。** live 的旁注本来就是「回传任务结果」的通道，
  模型有可能把内容**照着念出来**（听到的是元指令本身）。
  真机跑一次就知道要不要改写措辞。

### 5.5 监测页（F0 页）上的 AI 对话

**为什么放在监测页**：一边说话一边看自己的音高曲线，训练才有意义。
所以 F0 页的控制条上多了一个「AI 对话」按钮（只有 AI 版有，主版没有）。

**没有单独的「对话」标签页了** —— 语音对话是**边练边说**的事，
切到别的页面反而把「看着自己的曲线说话」这件事拆开了。

| 需求 | 做法 |
|---|---|
| 开关对话 | 控制条上的麦克风图标按钮，接通变方块 |
| 连接状态 | 按钮下面一行小字：AI对话（空闲时的按钮名）/ 连接中… / 通话中 / AI 在说话… |
| **不显示对话内容** | **纯语音**：没有气泡、没有字幕、**不留文字记录**。状态里只有会话阶段、AI 有没有在说话、音高摘要、错误和提示 |
| AI 设置 | **右上角齿轮 → 设置面板最下面的「AI 对话设置」**（点一下就地展开）。所有设置都在同一个地方才找得到 |
| 错误 / 提示 | 显示在控制条下方（红字 / 灰字）。以前在对话页的错误条里，现在那个页面没了，错误必须出现在**用得着的地方** |
| **AI 说话时暂停曲线** | 见下 |

#### 5.5.1 AI 说话时为什么暂停 F0 曲线

外放时 AI 说话的声音会被麦克风收回去。那段回声会同时污染两样东西：
- 服务端听到自己的声音 → 模型不停打断自己；
- **本地的 F0 曲线** → 曲线上出现 AI 的音高轨迹，跟用户自己的声音混在一起。

所以 AI 说话期间把**音高分析**停掉（`VoiceEngine.analysisSuspended`）：

- 麦克风**照常采集** —— AI 还要靠它上传音频（`analysisTap` 不受影响）；
- 只是不往 `PitchHistory` 里写；
- 曲线的横轴右端是 `history.latestTimeNs`（**不是墙上时钟**），
  不写数据它就不动 → **画面冻在 AI 开口的那一刻**，不是「滚出一段空白」；
- AI 说完恢复分析，曲线继续，中间那段是干净的断口。

检测器本身照跑（只是不写 history），所以恢复时没有滞后。

#### 5.5.2 为什么没有气泡了

用户要的是**边练边看曲线**，不是聊天窗口。所以文字记录整个去掉：

- `ChatState` 里没有消息列表，只剩会话阶段、`aiSpeaking`、音高摘要、
  错误和提示；
- 服务端的转写**不显示也不处理** —— 模型听的是**音频**，不是那段文字；
- 以前那套「轮次 + 气泡」模型（处理「完整转写晚于 AI 回复到达」导致的
  顺序问题）随之消失：没有气泡要排，那个复杂度就不必要了。

#### 5.5.3 flavor 无关的抽象

监测页的控件栏在 `src/main`，但 AI 的东西全在 `src/ai`。所以中间加了一层：

```
src/main/ui/AiEntry.kt     AiUiState（状态文字）+ AiEntry（状态流 / 开关 / 设置页）
src/offline/.../AiTabs.kt  rememberAiEntry() → null
src/ai/.../AiTabs.kt       rememberAiEntry() → 真的实现
```

主版因此**一行 AI 代码都没有** —— 监测页上也不会多出那个 AI 按钮。

## 6. UI

### 6.0 设置面板里的 AI 入口（`ui/SettingsSheet.kt`）

设置面板在 `src/main`，不能引用 `src/ai` 里的东西，所以走 flavor 无关的
抽象 [AiEntry]（`src/main/ui/AiEntry.kt`）：

```
AiEntry.settingsHeader  → 面板最下面的「AI 对话设置 › 展开」标题行（AI 版有，主版是 null）
AiEntry.settingsContent → 展开后显示的 AI 设置内容
```

入口放在**面板最下面**（在「回放」之后），而且**默认折叠** ——
AI 设置的内容很长，铺开的话面板会长到三四屏，
把「外观」「返听」这些天天要改的东西挤到屏幕外面去。

点一下就地展开（不是另一个页面），改完收起就行。
展开状态记在**根页面**，关掉面板再打开还保持展开。

**点它就地展开** —— AI 设置是这个面板里的一个**折叠分组**，
内容直接铺在标题行下面。收起/展开都在同一个面板里，没有别的页面。

> 以前 AI 设置是另一页盖在内容区上，从设置面板点进去得先关掉面板、
> 再开一页，出来又要切回来。现在是同一块面板里的一层。

### 6.1 监测页上的 AI 区（`ui/PinkVoiceApp.kt` 的 ControlBar）

AI 版才有，主版整个不出现：

- **麦克风图标按钮**：没连就连，连着就断（接通后变成方块）；
- **一行状态文字**：AI对话（空闲时的按钮名）/ 连接中… / 通话中 / AI 在说话…；
- **错误 / 提示**：显示在控制条下方（红字 / 灰字）。

设置入口不在这里 —— 在设置面板里（右上角齿轮 → 「AI 对话设置」）。

没有气泡、没有字幕、没有键盘兜底 —— **纯语音**。
接通到 AI 开口之间有 1–2 秒空白，状态文字会先显示「连接中…」。

### 6.2 AI 设置内容（`ui/AiSettingsPage.kt`）

设置面板里那个**折叠分组**的展开部分（不是另一个页面 ——
就地铺开，滚动由外层面板在管），分组：

1. **百炼接入**：业务空间 ID、地域、API Key、连接地址预览、自定义地址；
2. **模型**：模型（下拉，只两个验证过的选项）、音色（下拉，跟着模型自动换）；
3. **交互**：交互模式（智能轮次 / 说完再接话 / 双工 / 手动）、
   「等多久算你说完了」（只在「说完再接话」下出现）、
   「AI 说话时麦克风」（暂停上传 / 继续上传）；
4. **测试连接 + 保存**；
5. **对话**：AI 先开口（默认开）、音高参考、对话语言、清空对话；
6. **隐私**：音频会持续发给你填的百炼服务、Key 存哪里、对话不落盘、免责声明。

「测试连接」会**真的建立一次实时会话**（走和正式会话完全一样的路径），
收到 `session.updated` 才算通，10 秒超时。

#### 6.2.1 为什么只有一个模型输入框

以前有**两个**：「服务入口模型」（URL 里的 `?model=`）和
「前台语音模型」（`session.update` 里的 `session.model`）。

但这两个端点家族的行为不一样：

| 端点 | 模型名在哪 | `session.update` 发不发 `model` |
|---|---|---|
| **realtime**（默认） | URL 的 `?model=` | **不发** —— 填什么都是白填 |
| **live** | URL 的 `?model=` | 发，而且**必须是** `qwen-audio-4.0-realtime-preview`（另一个模型家族） |

所以前台语音模型现在**由入口模型推出来**（`AiSettings.frontModel`），
界面上只让用户挑入口模型 —— 而且是**下拉**不是手打：
模型名打错一个字母服务端就拒，报错还看不出是名字打错了。

留两个输入框还有个更糟的坑：把入口模型切成 live 时前台模型**不会跟着变**，
于是给 live 端点发了个它不认的模型名。

#### 6.2.2 未保存的编辑为什么不会丢

AI 设置是折叠分组 —— 展开/收起会让内容离开组合，草稿要是留在内容里就丢了。

所以字段的当前值放在 [AiSettingsDraft] 里，**不放在内容里**：
草稿由 `rememberAiEntry` 那一层创建，跟着 App 的生命周期走，
收起再展开多少次，没保存的编辑都还在；只有点了「保存」才对齐到存下去的值。

**不能用 `rememberSaveable`** —— 那会把 API Key 写进 `savedInstanceState`，
而 Key 不该进系统保存的状态。

### 6.3 权限与生命周期

- 麦克风权限三态：已授权 / 需要申请 / 永久拒绝（给「去系统设置」）；
- 切页或退后台 → **断开会话**（实时会话一直挂着会一直计费）；
- 切页时也停掉回放，避免麦克风录回自己的声音。

## 7. 设置与隐私

| 项 | 做法 |
|---|---|
| API Key | 存应用私有 prefs；AI 版 `allowBackup=false`，不会被云备份带走；不写日志 |
| 麦克风音频 | **持续**发给你填的百炼服务（模型要听到你）；不写入磁盘；断开会话即停 |
| 音高摘要 | 只写进系统提示词 / 旁注，不落盘 |
| 对话历史 | 在百炼服务端；本机只留当前气泡，退出即清空 |
| 遥测 / 广告 | 无 |

**这和主版的承诺不同**：主版是「音频只在设备内存里流转，不落盘、不上传」；
AI 版必须联网、必须把音频发出去，否则模型听不到你。README 和设置页都写清楚了。

## 8. 失败模式速查

| 现象 | 原因 | 处理 |
|---|---|---|
| 连接失败 | 业务空间 ID / 地域 / Key 不对 | 设置页「测试连接」会给出服务端原文 |
| 401 | Key 无效或不是该业务空间的 | 换 Key，注意要对应地域 |
| 模型不存在 | 入口模型名写错，或该业务空间没开通 | 确认模型 ID 和开通状态 |
| 连上但没声音 | 前台语音模型不对（live 端点要用 `qwen-audio-4.0-realtime-preview`） | 不用管 —— 现在它由入口模型自动推出来了 |
| AI 自言自语 | 回声（外放）漏到服务端了 | 戴耳机；或把「AI 说话时麦克风」设成「暂停上传」 |
| AI 说话说到一半断掉 | 播放被中途停掉（本地 VAD 把回声当成用户开口） | 已修：本地 VAD 不再停播放器，打断交给服务端 |
| AI 说话一顿一顿 | 下行音频块之间有固定空档 | 已修：上行改 100 ms 帧、播放移到独立线程 |
| 用户气泡排在 AI 回复后面 | 完整转写晚到，靠「插入位置」补位置已经过期 | 已修：改成轮次模型，顺序由轮次决定 |
| AI 一声不吭 | `play()` 的时机错了：缓冲填满 → 写入返回 0 → 音频全丢 | 已修：先开播再写 |
| 接通后 AI 不说话 | 端点要求对话里有 user 消息才肯生成 | 已修：问候用 `role=user` 送元指令（界面不显示成用户气泡） |
| 用户气泡里混进 AI 的话 | 同上：服务端把回声转写成了用户的话 | 同上 |
| AI 抢在你话没说完时开口 | 用了 live 端点（只支持 duplex） | 换成 `qwen-audio-3.1-realtime-flash` + 「智能轮次」 |
| 连接被拒 `Unsupported voice` | 音色名和端点不匹配 | 设置页重新选一次音色 |
| 上行没声音 | 麦克风没权限 / 被别的 App 占用 | 状态栏会提示 |
| 计费秒数一直涨 | 会话没断开 | 切页或退后台会自动断开 |
| 接通后 AI 不说话 | 「AI 先开口」被关了；或端点是 live（旁注不一定会触发开口） | 设置页「对话 → AI 先开口」打开；live 端点见 §5.4.4 |
| realtime 端点报「no user message」 | 问候用 `role=system` 发的 —— 端点要求有 user 消息 | 已改用 `role=user`，见 §5.4.2 |

## 9. 验证

- 单测：`./gradlew :apps:android:testAiDebugUnitTest`
  （事件解析、端点拼接、提示词、状态机、base64、Pcm16 等纯逻辑）
- 权限门禁：`./scripts/verify-apk-permissions.sh`
- 真机：填好百炼配置 → 测试连接 → 点麦克风 → 说话 → 听 AI 回话 →
  插话打断 → 切页断开 → 检查计费秒数。
- 真机（开场问候）：接通后 AI 应该**先开口**（不是等你先说话）；
  界面上不应出现用户气泡；关掉设置里的「AI 先开口」后应恢复成「等用户先说话」。

---

# ═══════════════════════════════════════════════════════

# §B 历史与踩坑（保留记录，参数可能已过时）

## 为什么 AI 版是独立构建，而不是在主版里加个开关

主版的卖点是「没有 `INTERNET` 权限」。加了开关就得加权限，
承诺就废了。所以做成两个 flavor：主版永远不编译 AI 的代码，
连 `INTERNET` 权限声明都只存在于 `apps/android/src/ai/AndroidManifest.xml`。

## 为什么从「OpenAI 兼容 + 系统识别器」改成「百炼实时语音」

最初的方案是三段式：系统 `SpeechRecognizer` 转文字 → OpenAI 兼容对话 →
系统 TTS 朗读。实现到一半发现两个硬伤：

1. **有些设备根本没有语音识别服务。**
   实测一台国行 Note 20 Ultra：`pm query-services -a android.speech.RecognitionService`
   返回「No services found」，连 Bixby 也不注册标准的 `RecognitionService`。
   系统识别器这条路在很多国产 ROM 上根本走不通。
2. **系统的 ASR/TTS 不是「你的」服务**：能不能联网、用什么音色、
   支不支持中文，全看 OEM。行为不可控，也没法保证音色质量。

换成百炼实时语音之后：识别和朗读都由**用户自己的服务**完成，
所有设备行为一致；而且模型**直接听到声音**，能评价音色 ——
这比给它一个 F0 数字生动得多。

## 为什么 AI 版不再需要 Android 13（API 33）

早先的方案要把已有的 16 kHz 采集流通过 `EXTRA_AUDIO_SOURCE`
（API 33 才有的）注入系统识别器，为的是「只占用一次麦克风、保留实时音高」。
现在语音直接送给百炼，麦克风由我们自己持有，**不再需要 API 33**，
ai flavor 的 `minSdk` 调回了 26（和主版一样）。

## 为什么不引 DashScope 的官方 Android SDK

百炼确实有官方 Android SDK（`DashQwenAudioChatActivity` 那套），
但：它是 **zip 下载的 AAR + native .so**，不是 Maven 坐标，要 vendor 进仓库；
它对应的是 `realtime` 入口（不是 `live`）；而且全双工需要的 AEC
在「Lite」版里没有。

所以选了折中：**自己按官方事件协议实现**，只用一个小而成熟的
WebSocket 库（阿里云 Demo 同款）。协议细节在 §A.3，参数都能对着文档核对。

## 为什么不能识别器和 VoiceEngine 各开一路麦克风

Android 的 `SpeechRecognizer` 默认在**另一个进程**里开麦克风；那个进程被
系统当作后台，和前台 App 的 `AudioRecord` 并发时会被静音
（Chromium 在 Android 13 上也踩过这个坑）。同时开两路还会抢麦克风，
实时音高会断掉。

现在没有这个问题了：麦克风只有一路（`VoiceEngine`），
音频通过 WebSocket 直接送到百炼。

## 为什么系统提示词写得这么保守

PinkVoice 的用户在做声音训练，也是容易焦虑的人群。
提示词里刻意避免「像不像女生」「pass 不 pass」这类评判，
不把某个音高当目标，不鼓励挤压 / 硬撑，也不给医疗建议。
遇到自伤 / 危机话题：先表达关心，建议联系当地紧急服务或信任的人。

## 为什么有 `setup_completed`

默认的地址 / 模型只是**预填**，不等于用户已经配置好。
没有这个标记的话，第一次进 AI 页会直接显示聊天页（但没有 Key），
用户点麦克风才吃到 401。首次进入必须先看到设置页和隐私说明。

## 为什么对话不持久化

会话说的是自己的声音和情绪，落盘就等于留下了敏感数据。
而且百炼服务端本来就维护会话上下文，本机没必要再存一份。
退出即清空是刻意的选择。

## 为什么实时会话切页就断开

`live` 是**按接通秒数**计费的（0.00333 元/秒），挂着的会话会一直计费。
切页 / 退后台自动断开，既省钱也省心。
