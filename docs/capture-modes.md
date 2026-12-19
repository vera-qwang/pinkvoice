# 采集模式：Android 能不能像 iOS 那样走系统语音处理

> 这份文档记的是**真机实测**的结论。
> 方法、数据、以及怎么在别的设备上重测，都写在下面。

## 1. 问题

iOS 用 `AVAudioSession.Mode.voiceChat` —— 系统自动做高通、降噪、AGC、回声消除。
所以 iOS 设置面板里的「降噪」「人声增强」两个滑块被去掉了，理由是「系统已经做了」。

那 Android 能不能照搬：用 `VOICE_COMMUNICATION` 采集源 + 系统的
`NoiseSuppressor` / `AcousticEchoCanceler`，从而**不要自己做**降噪和人声增强？

## 2. 结论（先说结果）

**不能照搬。Android 要维持现状：`VOICE_RECOGNITION` + 关掉系统的 AGC/NS。**

三条理由，都是量出来的：

| 候选 | 实测结果 | 判定 |
|---|---|---|
| `VOICE_COMMUNICATION` + NS | **整段低 26 dB**，手机扬声器自己的声音被消掉 | **不能用** |
| `CAMCORDER` + NS | 高频被压 **7 dB**（共振峰会往上漂） | 不用 |
| `DEFAULT` + NS | 整体被抬 **18 dB**（电平变成相对值） | 不用 |
| `VOICE_RECOGNITION` + NS | 频谱中性（斜率差 0.03 dB/oct），但逐帧读数**抖 3~4 倍** | 可选，默认不用 |

### 2.1 `VOICE_COMMUNICATION` 为什么不能用

它的**回声消除**把手机自己扬声器的声音当成回声消掉了。

实测（同一段声源、同一套几何关系）：

```
频率   VOICE_RECOGNITION   VOICE_COMMUNICATION+NS
 100Hz        0.0 dB              -32.8 dB
 400Hz        0.0 dB              -29.7 dB
1000Hz        0.0 dB              -29.5 dB
3000Hz        0.0 dB              -23.1 dB
```

低频掉得最多 —— 那是真的回声相消，不是均匀衰减。

**对本 App 是致命的**：返听和回放都靠手机扬声器出声。
外放时麦克风会把扬声器的声音录进去，于是：

- 返听几乎听不到自己（麦克风录到的信号里自己的声音被消掉了）；
- 回放听起来是「哑的」；
- 曲线也跟着空。

戴耳机不受影响（麦克风本来就听不到扬声器），
但外放是 App 的正常用法之一，不能为了 AI 对话把它弄坏。

### 2.2 系统降噪本身对「测量」是无害的，但也没好处

挂在现有采集源 `VOICE_RECOGNITION` 上时，系统降噪**不改变频谱形状**：

```
                        自身斜率      相对「无 NS」
满音量 无 NS（基准）      -4.71 dB/oct        —
满音量 有 NS              -4.74 dB/oct   -0.03 dB/oct, +2.4 dB
低电平 无 NS              -2.68 dB/oct        —
低电平 有 NS              -2.81 dB/oct   +1.90 dB/oct, +10.0 dB
```

斜率几乎不变 → 共振峰不会漂。**但**：

- **底噪没降**：只录环境噪声时，系统 NS 反而把 200–1000 Hz 抬了 1~3 dB
  （本机实测：-52.4 dB → -49.5 dB）。这台机器上它基本不做降噪，
  更像是拉平电平的东西。
- **读数会抖**：真人持续发「啊——」时，App 自己的逐帧读数离散度：

  | | F1 中位 | F1 σ | F2 中位 | F2 σ |
  |---|---|---|---|---|
  | 原始 | 370 Hz | **78** | 1532 Hz | **115** |
  | 系统降噪 | 418 Hz | 317 | 1547 Hz | 482 |
  | 通话模式 | 431 Hz | 390 | 1605 Hz | 523 |

  （Praat 独立复核同一批录音，趋势一致：F1 σ 320 / 369 / 477）

  中位数只挪了十几 Hz（可接受），但**逐帧抖动大了 3~4 倍** ——
  界面上 F1/F2 的指针会明显晃。对一个「盯着指针练」的 App，这是要命的。

  成因：降噪是**逐帧自适应**的，增益估计在帧与帧之间浮动 →
  幅度不稳 → LPC 极点跟着抖。

## 3. 现在的做法，以及为什么

Android 保持：

- 采集源 `VOICE_RECOGNITION`（自带 ~80–100 Hz 高通，
  所以没有 iOS 那个「句首闪 G2」的环境工频问题）；
- **关掉**系统的 `AutomaticGainControl` 和 `NoiseSuppressor`；
- 返听/回放用共享核心的 `NoiseGate` + `VoiceEnhancer`（可调滑块）。

关系统的 AGC/NS 的理由写在 `VoiceEngine` 的注释里：

> 分析支路必须关掉 AGC / NS：它们会改写幅度与谐波，直接毁掉 F0 与共振峰。

实测支持这句话：开系统降噪后逐帧读数抖动 3~4 倍。

### 3.1 iOS 那边其实也在跑 App 自己的处理

`apps/ios/PinkVoice/Audio/VoiceProcessingChain.swift` 里，
返听和回放**都**走共享核心的 `NoiseGateBridge` + `VoiceEnhancerBridge`。
iOS 设置面板去掉的只是**滑块**，处理本身还在（参数写死）。

所以 iOS 准确的描述是：

> **系统语音处理（`.voiceChat`）开着 + App 自己的处理也开着**，
> 前者让底噪干净、后者负责响度和清晰度。

Android 是：

> **系统处理关着 + App 自己的处理开着**（参数可调）。

两边都是「App 自己的处理在干活」，区别只在系统处理开不开。

## 4. 设置面板里的「采集」开关

保留了「原始 / 系统降噪」两档（默认「原始」）：

- **原始**：读数最稳。
- **系统降噪**：读数会晃一些。给「更在意底噪」的用户。

不提供「通话模式」—— 见 §2.1。

## 5. 在别的设备上重测

效果**因设备而异**（HAL 和 OEM 的 NS 实现都不一样），
换设备可能结论就变了，所以留了工具。

工具在 **debug 构建**里（release 里没有 —— 它会录麦克风）：

```bash
# 每种配置单独跑一次进程（同一个进程里开第二个 AudioRecord 会录回全零）
adb shell am start -n com.vera.pinkvoice.ai/com.vera.pinkvoice.audio.ProbeActivity --es cfg A
```

| cfg | 采集源 | 系统 NS | 扬声器播放 |
|---|---|---|---|
| `A` | `VOICE_RECOGNITION` | 关 | 满音量 |
| `E` | `VOICE_RECOGNITION` | 开 | 满音量 |
| `P` | `VOICE_RECOGNITION` | 关 | 12%（像真人说话那么轻） |
| `Q` | `VOICE_RECOGNITION` | 开 | 12% |
| `N` | `VOICE_RECOGNITION` | 关 | 不放（只录环境底噪） |
| `O` | `VOICE_RECOGNITION` | 开 | 不放 |
| `D` | `VOICE_COMMUNICATION` | 开 | 满音量 |
| `C` | `CAMCORDER` | 开 | 满音量 |
| `F` | `DEFAULT` | 开 | 满音量 |

录音落在应用私有目录：

```bash
adb shell "run-as com.vera.pinkvoice.ai cat files/probe_A.wav | gzip -c" > A.wav.gz
gunzip -c A.wav.gz > A.wav
```

> ⚠️ **必须用 gzip 传**。直接 `adb exec-out` 传二进制会被截断
> （实测 576044 字节的设备文件只传过来 349490 字节），
> 而截断的 WAV 一样能打开、一样能分析 —— 结论会全是错的。

分析用真 Praat（别用复刻的 LPC）：

```bash
.dsh/skills/praat/scripts/formants.sh A.wav
```

## 6. 踩过的坑

### 6.1 同一个进程里开第二个 `AudioRecord` → 录回全零

实测：同一配置连录两次，第一段正常，第二段是纯静音
（0 个非零样本）。所以每种配置必须**单独跑一次进程**。

一开始没意识到这一点，把「第二段全零」误判成「某种配置录不到声音」，
差点得出完全相反的结论。

### 6.2 用手机自己的扬声器当声源

好处是声源可控（三段听到的是同一个文件）。但手机扬声器 → 麦克风
这条声学路径太失真，Praat 量出来的共振峰 σ 有 244~557 Hz，
比配置之间的差异还大 —— **比不出东西**。

所以最后分成两条线：

- **频谱**用这条路径量（可靠：只要形状，别管绝对值）；
- **共振峰**用真人持续发声量（可靠：绝对值），靠 App 自己的逐帧读数。

### 6.3 手机扬声器 → 麦克风这条路本身

`VOICE_COMMUNICATION` 在这条路上被 AEC 消掉 26 dB ——
这个结论反而是最干净的，因为声源完全可控。

## 7. 相关

- `apps/android/src/main/java/com/vera/pinkvoice/audio/VoiceEngine.kt` —— `CaptureMode`
- `apps/android/src/aiDebug/java/com/vera/pinkvoice/audio/ProbeActivity.kt` —— 测量工具
- `docs/ios-port.md` —— iOS 端的 `.voiceChat` 决策和回退过程
- `docs/design-spec.md` —— 设置面板的结构
