# App Store 上架文案（可直接粘贴）

> 这份是**填 App Store Connect 时直接抄的**。
> 字段顺序跟 ASC 页面一致：推广文本 → 描述 → 关键词。
>
> 字符数用 `tools/check_store_copy.py` 卡过（推广文本 ≤170、描述 ≤4000、关键词 ≤100），
> 禁用字眼也由同一个脚本检查。
>
> **口径前提**：这个 App 走**音乐 - 工具**分类（主类别「音乐」、次类别「工具」），
> 所以文案是**工具口径** —— 只说它测什么、怎么用、不碰任何健康建议类表述。
> 具体怎么措辞的、哪些词是刻意避开的，见下面「为什么这么写」。

---

## 类别

| 项 | 值 |
|---|---|
| 主类别 | 音乐（Music） |
| 次类别 | 工具（Utilities） |

> ⚠️ 原来是「音乐 + 健康健美」。**已改成「音乐 + 工具」**——
> 这个 App 的实际功能是音高测量与返听，属于音乐工具；
> 挂在健康健美下面，审核会按「健康类应用」的口径看它，
> 而文案里任何涉及发声训练的表述都容易被要求补医疗免责声明。
> 改成工具分类之后，文案只讲测量功能，方向和分类是自洽的。

---

## 推广文本

> ASC → 版本信息 → 推广文本。显示在描述最上面，**不用提审就能改**，
> 适合放活动信息、限时说明、版本重点。

<!-- field:promotional -->
```
实时音高监测工具：唱一声，屏幕上就画出你的音高曲线，音分指针告诉你偏高还是偏低。接上耳机同步返听，最近 30 秒随时回放对比。麦克风音频只在设备内存里流转，不落盘、不上传。
```

---

## 描述

<!-- field:description -->
```
PinkVoice 是一个实时音高监测工具 —— 对着麦克风唱，屏幕上立刻画出你的音高曲线。

■ 主要功能
· 实时音高曲线：对数频率轴 + 半音辅助线，音名与频率逐格标注
· 音分指针表：±50 cent 刻度，±10 cent 以内标成绿色，一眼看出偏高还是偏低
· 参考区色带：男声 / 女声两个常见音域按 E3 分界显示，方便对照常用音区（只是频率参考）
· 同步返听：接上耳机边唱边听；没接耳机时只做监测、不外放，避免啸叫
· 内存回放：最近 10 / 20 / 30 秒随时回放，回放时曲线跟着回放走
· 频率范围可调：在曲线上直接上下拖动平移，双指捏合缩放
· 窗口统计：平均音高、音域、平均响度、响度范围、环境响度
· 深浅色主题：跟随系统 / 浅色 / 深色

■ 怎么用
1. 允许麦克风权限，点「开始监听」
2. 唱一个长音（比如「啊」），看着曲线和音分指针调整
3. 插上耳机后返听自动开启，可以边听边唱
4. 点「▶ 回放」重放刚才那几秒，对比前后差别

■ 隐私
麦克风音频只在设备内存里流转：不落盘、不上传、不用于分析以外的用途。
这个 App 完全不联网：没有服务器、没有账号、没有广告、没有内购，收集不到任何数据。

■ 说明
音高分析用 YIN 算法。读数反映的是测量结果，不是对声音好坏的评价。
参考区色带只是频率位置的参考，不是对人的判定。
```

---

## 关键词

> 逗号分隔，**不要空格**。已经出现在 App 名称和副标题里的词不要再写
> （名称、副标题、关键词字段是一起被索引的，重复就是浪费 100 字符的额度）。

<!-- field:keywords -->
```
音准,调音器,音域,唱歌,唱K,声乐,vocal,pitch,tuner,音叉,频率,返听
```

**可选追加**（如果你希望 App 也被跨性别声音训练相关的人搜到）：

```
……,trans
```

> 「trans」是英文关键词，不是中文文案里的健康字眼，加不加都不会触发健康类表述。
> 但它确实会把一部分搜索流量带向「发声训练」语境。
> 要不要加，取决于你想让商店页主要被哪类人看到 —— 加了会让文案与
> 分类的关系变弱（一个音乐工具挂着一个身份标签），不加则搜索面窄一些。
> **默认没加**，先按工具定位跑。

---

## 英文版（可选）

> ASC 里每个字段都能按语言各填一份。想上英文区就填这版。

<!-- field:promotional:en -->
```
Real-time pitch monitoring: sing and watch the pitch curve draw itself. A cents needle shows if you're sharp or flat. Headphones give live monitoring, replay takes.
```

<!-- field:description:en -->
```
PinkVoice is a real-time pitch monitoring tool — sing into the microphone and your pitch curve is drawn on screen as you go.

■ Main features
· Real-time pitch curve: logarithmic frequency axis with semitone guide lines, note names and frequencies marked on every grid line
· Cents meter: a ±50 cent scale, green within ±10 cent, so you can see at a glance whether you're sharp or flat
· Reference bands: two common vocal ranges split at E3, handy for keeping track of where you usually sit (frequency reference only)
· Live monitoring: hear yourself back through headphones while singing; without headphones it only monitors and never plays the mic out loud, so there's no feedback
· In-memory replay: replay the last 10 / 20 / 30 seconds at any time — the chart follows the replay
· Adjustable frequency range: drag up and down on the curve to pan, pinch to zoom
· Window statistics: average pitch, range, average loudness, loudness range, ambient loudness
· Light and dark themes: follow the system, or pick light or dark

■ How to use it
1. Allow microphone access, then tap Start
2. Hold a note (an "ah" works well) and adjust while watching the curve and the cents meter
3. Plug in headphones to enable live monitoring — sing and listen at the same time
4. Tap ▶ Replay to hear the last few seconds again and compare

■ Privacy
Microphone audio stays in memory on your device: it is never written to disk, never uploaded, and never used for anything beyond the analysis.
This app never connects to the network — no server, no accounts, no ads, no in-app purchases, and no data collected.

■ Notes
Pitch detection uses the YIN algorithm. The readings are measurements, not a judgement of how good your voice is.
The reference bands mark frequency positions only — they are not a judgement about the person.
```

<!-- field:keywords:en -->
```
pitch,tuner,vocal pitch,intonation,singing,voice training,vocal range,mic,audio,monitor
```

---

## 为什么这么写

### 1. 避开健康建议类表述

这是这个任务里最要紧的一条。文案里**没有**出现、也不会出现：

| 类型 | 例子 | 为什么避开 |
|---|---|---|
| 疗效承诺 | 治疗、康复、改善音质、提升音准、矫正、修复声带 | App 只做测量，不做任何承诺；写了就是虚假宣传 |
| 医学话术 | 医疗、医生、诊断、疾病、嗓音疲劳、发音障碍 | App 不是医疗器械，也不做任何诊断 |
| 健康建议 | 保护声带、正确发声方法、热身建议、每日练习分钟数 | 属于「建议」，一旦写了，审核会要求医疗免责声明 |
| 身份判定 | 你是男声还是女声、适合跨性别者、变声 | App 只显示频率位置，不给人下判断 |

替代做法是**只写测量事实**：读数是多少、怎么用、数据去哪了。

对应到具体几处：

- 「唱声带/发声训练」类说法一律不出现 → 换成「唱歌」「练声」这种纯音乐说法。
- 参考区色带在 App 里就写着「女声 / 男声」，但描述里补一句
  「只是频率参考」「不是对人的判定」—— 明确它是音高表，不是身份标签。
- 「音准」这个词保留：它是音乐术语（唱得准不准），不是健康术语。

### 2. 和分类对齐

挂在「音乐 - 工具」下，描述通篇讲的是**测量**（音高、音分、频率、响度）、
**工具**（曲线、指针表、返听、回放、缩放），
而不是**效果**（嗓音会变好、唱歌会进步）。分类和文案讲的是同一件事，审核不会有疑问。

### 3. 和 iOS 实际功能逐条对得上

审核会对着 App 核文案。以下都是**只有 iOS 版真有的**：

| 描述里写的 | iOS 版实现 |
|---|---|
| 实时音高曲线、半音辅助线 | `PitchCurveView` ✓ |
| 音分指针表 ±50 / ±10 绿色 | `CentsGauge` ✓ |
| 参考区色带、E3 分界 | `PitchCurveView` + `VoiceBands` ✓ |
| 同步返听、无耳机不外放 | `MonitorPlayer` + `AudioSession` ✓ |
| 内存回放 10/20/30 秒 | `ReplayPlayer` ✓ |
| 频率范围可拖动 / 捏合缩放 | `VoiceScreen` 手势 ✓ |
| 窗口统计五项 | 读数卡一行五格 ✓ |
| 深浅色主题 | 设置「外观」✓ |
| 完全不联网、无账号、无广告、无内购 | iOS 版零第三方依赖 ✓ |

**故意没写的**（iOS 版没有，写了会被挑出来）：

- ❌ **F1/F2 共振峰页** —— 那是 Android 版的第二页，iOS v1 只有 F0 一页
  （见 `apps/ios/PinkVoice/UI/VoiceScreen.swift` 顶部注释）。
- ❌ **AI 语音对话** —— 2026-12 从 iOS 版删掉了，`core/ai` 也从 iOS 构建移除。
- ❌ **降噪 / 人声增强滑块** —— iOS 用 `.voiceChat` 会话模式，系统已经做了，
  设置页里这两个滑块已移除（见 `SettingsSheet.swift` 注释）。
- ❌ **「高级」诊断区** —— iOS 也删了。
- ❌ **Android 版的存在** —— 审核红线 3.1.1 / 4.2，跨平台说明只放仓库 README。

### 4. 关键词的取舍

- 不写「实时 / 监测 / 练声」—— 副标题「实时音高监测与练声」里已经有了，
  名称 + 副标题 + 关键词是一起索引的，重复白占额度。
- 加了「音叉」「调音器」：这俩是音乐工具分类里的高频搜索词，
  而且确实是这类工具在音乐圈里的通用叫法。
- 加了「唱K」：中文用户找音准工具的常用说法。
- 加了「返听」：这是 App 里的原词（和界面一致），搜的人少但很准。
- 英文关键词同理：`pitch` / `tuner` / `intonation` 是这个品类真正的搜索词。

---

## 创意素材

产品页面信息 → 创意素材。已经生成好了，在 `docs/appstore-assets/`：

| 文件 | 版位 | 尺寸 | 格式 |
|---|---|---|---|
| `pinkvoice-header-3840x1646.png` | 产品页面标题 | 3840 × 1646（21:9） | PNG，无 Alpha |
| `pinkvoice-search-3840x2560.png` | 搜索结果 | 3840 × 2560（3:2） | PNG，无 Alpha |
| `pinkvoice-universal-5244x2950.png` | 通用素材（标题 / 搜索结果通用） | 5244 × 2950（16:9） | PNG，无 Alpha |
| `AppIcon-1024.png` | App 图标 | 1024 × 1024 | PNG，无 Alpha |

还有三张 `*-keyart.png`：只画关键图案（纯白 + 纯黑底），
**不是用来上传的**，是给校验脚本测 Art Safe Area 用的。

### 两版策略

- **标题素材 / 搜索结果素材分开传**（上面的 header + search）→ 每个版位各自最优构图。
- **传通用素材**（5244 × 2950）→ 一张图同时用在两个位置，ASC 里选「通用素材」。

ASC 那个上传框里写的「支持 5244 × 2950px 和 3840 × 1646px」——
就是**通用素材**和**产品页面标题**这两个尺寸。

### 硬要求（Apple 的）

1. **不能有 Alpha 通道** —— 这几张都是 3 通道 PNG（实测 `hasAlpha: no`）。
2. **关键图案必须落在 Art Safe Area 里**，否则各设备裁剪后会切掉 logo。

| 版位 | Art Safe Area |
|---|---|
| 产品页面标题 | 1646 × 661 @ (1097, 493) |
| 搜索结果 | 最大 2168 × 1030 @ (836, 765) |
| 通用素材 | 1402 × 962 @ (1921, 660) |

自动校验：

```bash
python3 tools/verify_store_assets.py
```

### 重新生成

```bash
# 渲染（Swift + CoreGraphics，无第三方依赖）
CLANG_MODULE_CACHE_PATH=.build-cache/swift \
  swiftc -O -o .build-cache/render-store-assets tools/render_store_assets.swift
./.build-cache/render-store-assets

# 校验
python3 tools/verify_store_assets.py
```

素材文案也统一走**工具口径**：「实时音高曲线 · 音分指针 · 同步返听」——
只讲测量功能，不含任何健康类字眼。

### 关于图标

`docs/appstore-assets/AppIcon-1024.png` 是**矢量重绘**的 1024 版，
几何和现在的 `AppIcon.appiconset/AppIcon-1024.png` **完全一致**
（同样 5 根胶囊柱、同样的位置和配色，逐像素量过），
只是边缘不糊 —— 现在那张是从 512 放大来的，上架后大图标上会看出软。

替换方法：

```bash
cp docs/appstore-assets/AppIcon-1024.png \
   apps/ios/PinkVoice/Assets.xcassets/AppIcon.appiconset/AppIcon-1024.png
```

> 换了图标要重新出包上传（图标进了二进制）。
> 换了之后老用户看到的是新图标，属于正常更新。

---

## 自检清单

- [ ] 类别改成 **音乐 / 工具**
- [ ] 推广文本、描述、关键词三段都填上（字符数脚本已过）
- [ ] 描述里**没有** F1/F2 共振峰页、AI 对话、降噪 / 人声增强滑块、「高级」区
- [ ] 描述里**没有**任何 Android 版引导
- [ ] 隐私标签仍全选「不收集」（见 `docs/app-store.md`）
- [ ] 创意素材传了（通用素材一张，或标题 + 搜索两张）
- [ ] 截图按 `docs/app-store.md` 末尾那节拍（6.9" 与 6.5" 各 3 张以上）
- [ ] 审核备注用的是「不联网、不收集、无账号无广告无内购」那条
- [ ] 用真机跑一遍：麦克风权限、开始 / 停止监听、插拔耳机、回放
