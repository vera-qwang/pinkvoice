# 录屏英文解说（配音稿 + 界面对照表）

> 录屏是给 Apple 审核员看的，**而 App 的界面全是中文**。
> 只录不说的，碰上不读中文的审核员就等于没录。
> 所以这一份是**边操作边念的解说词**。
>
> 配套：[screen-recording-script.md](screen-recording-script.md)（拍摄步骤）

---

## 怎么用这份文件

两种用法，二选一：

| 用法 | 怎么做 | 适合 |
|---|---|---|
| **A. 配音** | 照着「配音稿」念，手机用控制中心的屏幕录制**连声音一起录** | 推荐。审核员不用看字幕也能懂 |
| **B. 不配音** | 照着「画面提示」念给自己听，同时把「界面对照表」打印/放在旁边 | 怕口音、或者不方便出声 |

**核心规则：每提到一个界面上的中文按钮，先念中文原文，再念英文意思。**
审核员看得到「开始监听」，听到 "Start Monitoring" —— 两边对上了，他立刻知道这个按钮是干什么的。

---

## 配音稿（照着念，约 3 分钟）

> `[ ]` 里是**动作提示**，不念出来。其余就是要念的台词。

### 0:00 开场

```
[ ] 手机在桌面上，点开 App

Hello App Review Team. This is PinkVoice, a real-time pitch monitoring app
for iPhone. I am recording on a physical iPhone 15 Pro Max, and this is the
exact build that was submitted for review.
```

### 0:15 启动与权限

```
[ ] App 打开，出现「需要麦克风权限」说明页

The app has just launched. It asks for microphone access, because it analyses
the pitch of the microphone input. The user interface is in Chinese, and I
will translate the labels as we go.

[ ] 点「允许使用麦克风」

This button says "允许使用麦克风" — that is "Allow Microphone". I tap it, and
the system permission dialog appears. I allow it.

[ ] 系统弹窗点「好」

And the microphone audio never leaves the device — it is analysed in memory
only.
```

### 0:40 主界面与开始监听

```
[ ] 回到主界面，点底部「开始监听」

We are now on the main screen. The big blue button at the bottom says
"开始监听", which means "Start Monitoring". I tap it.

[ ] 对着手机哼一个长音（保持 2~3 秒）

Now I will hum a note. Look at the large letter in the middle of the top
card — that is the name of the note, currently D3. Next to it is the
frequency in hertz, and the number underneath is the deviation in cents:
green means within ten cents of the target pitch, so in this moment I am in
tune.
```

### 1:10 曲线与统计

```
[ ] 继续哼，让曲线动起来

The large curve below is the pitch history, drawn in real time. The horizontal
axis is frequency in hertz. The pink band at the top is the higher, typically
female vocal range, and the blue band below is the lower, typically male
range — they are only frequency references, not a judgement about the person.

[ ] 手指在曲线上左右滑一下（可选，展示可拖动）

The curve can be dragged to pan, and pinched to zoom.

Under the curve you can see the average pitch, the average loudness and the
peak level. The numbers at the bottom left, "80 到 270 Hz", are the visible
frequency range, and the number at the bottom right is the window length in
seconds.
```

### 1:50 插耳机 · 返听

```
[ ] 插上耳机（录音里要能听清返听的声音）

Now let me plug in my headphones.

[ ] 顶部芯片从「扬声器」变成耳机名

The chip at the top right now shows the name of my headphones instead of
"扬声器", which means "speaker". With headphones connected, the app plays the
microphone back to the ears with a delay of a few tens of milliseconds — that
is how you actually sound. You can hear that monitoring in this recording.
```

### 2:20 拔耳机

```
[ ] 拔掉耳机

Now I remove the headphones. Live monitoring switches off automatically, so the
app never plays the microphone out loud through the speaker — that would
create feedback.
```

### 2:35 设置面板

```
[ ] 点右上角齿轮

Now the settings panel. The gear icon at the top right opens it.

[ ] 依次指向各个分区

There are four sections: "外观" — appearance, which is follow system, light
or dark; "返听" — monitoring, with the volume slider; "频率范围" — the
frequency range; and "回放" — the replay window, ten, twenty or thirty
seconds.

[ ] 点「深色」切换成深色

If I switch the theme to dark, the whole interface changes.

[ ] 点「完成」关闭
```

### 3:00 回放

```
[ ] 点「▶ 回放」

Back on the main screen. This button says "回放", which means "Replay".
It plays back the last ten seconds of what I just sang.

[ ] 看着曲线走

And notice: the graph follows the replay instead of the live microphone, so
what you see is exactly what you hear.
```

### 3:20 收尾

```
[ ] 回到主界面静止

That is the whole app. It measures the pitch of your voice and plays back
what you just sang.

Everything runs on the device: there is no account, no internet connection,
no advertising and no in-app purchase. The source code is open source under
Apache 2.0.

Thank you.
```

---

## 界面中文对照表

审核员看到的字，你念出来时用这张表。左边是屏幕上会出现的原文，右边是你念的。

### 主界面

| 屏幕上的字 | 你念 | 说明 |
|---|---|---|
| 开始监听 | Start Monitoring | 底部大按钮 |
| 停止监听 | Stop Monitoring | 运行中时变成这个 |
| ▶ 回放 | Replay | 右侧小按钮 |
| ■ 停止 | Stop | 回放中时变成这个 |
| 扬声器 | Speaker | 顶部芯片，无耳机时 |
| 有线 / 蓝牙 | Wired / Bluetooth | 顶部芯片 |
| 未知 | Unknown | 认不出的设备 |
| 女声 / 中性 / 男声 | Female / Neutral / Male range | 曲线上的色带（只是频率参考） |
| 平均音高 | Average pitch | 读数卡第三格 |
| 平均响度 | Average loudness | |
| 峰值 | Peak | |
| 静音 | Silent | 没声音时的大字 |
| 未检出音高 | No pitch detected | |
| N 秒 | N seconds | 曲线右下角的窗口长度 |
| 对齐 ≈ N ms | Alignment ≈ N ms | 延迟估计值 |
| PinkVoice | PinkVoice | 品牌名，不用念 |

### 权限页

| 屏幕上的字 | 你念 |
|---|---|
| 需要麦克风权限 | Microphone access needed |
| 允许使用麦克风 | Allow Microphone |
| 麦克风权限被拒绝了 | Microphone access was denied |
| 去系统设置 | Open Settings |

### 设置面板

| 屏幕上的字 | 你念 |
|---|---|
| 设置 | Settings |
| 外观 | Appearance |
| 主题 | Theme |
| 跟随系统 | Follow system |
| 浅色 / 深色 | Light / Dark |
| 返听 | Monitoring |
| 音量 | Volume |
| 频率范围 | Frequency range |
| 下限 / 上限 | Lower / Upper limit |
| 回放 | Replay |
| 窗口 | Window |
| 10 秒 / 20 秒 / 30 秒 | 10 / 20 / 30 seconds |
| 完成 | Done |

---

## 注意事项（念的时候守住这四条）

1. **只说测量，不说疗效。** 说什么都是 "measures"、"shows"、"plays back"，
   不要出现 "improves"、"trains"、"fixes"、"therapy"、"healthy"。
   这个 App 是按音乐工具类别报的，说成健康工具会引来医疗免责声明的要求。
2. **别提别的平台。** 不提 Android、不提「另有 APK 版」——
   跨平台引导在审核里是红线（Guideline 3.1.1 / 4.2）。
3. **别夸大。** 不说 "accurate"、"professional"、"precise"，
   只描述你看到的：读数、曲线、延迟「几十毫秒」。
4. **慢一点。** 念完一个中文标签再动下一个，让审核员来得及对上画面。

## 另外

- 念稿里 3:20 结束，**总时长约 3 分半**——在 2~4 分钟的要求内。
- 录屏里**要能听清返听的声音**（插耳机那 20 秒），
  那是这个 App 最核心的价值，审核员光看屏幕听不到就体会不到。
- 实在不想配音，就用 **B 用法**：把上面的「界面对照表」打印出来贴在手机旁边，
  照着做；虽然没声音，但审核员能看到画面上真实的英文数字（Hz、cent、Hz 范围），
  至少知道这是个测量工具。
