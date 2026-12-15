# App Store 上架材料

> 这份文档讲的是**怎么把东西传上去**。
> 文案口径与 README、应用内设置页保持一致 —— 不一致会被审核挑出来。
>
> **文案本体在 [app-store-listing.md](app-store-listing.md)** ——
> 推广文本 / 描述 / 关键词（中英各一份）都放那儿，
> 连同创意素材的用法和「为什么这么写」。
>
> 改文案时改 [app-store-listing.md](app-store-listing.md)，
> 改完跑一次校验：

```bash
python3 tools/check_store_copy.py docs/app-store-listing.md
```

---

## 基本信息

| 项 | 值 |
|---|---|
| Bundle ID | `com.vera.pinkvoice` |
| 名称 | PinkVoice |
| 副标题 | 实时音高监测与练声 |
| 主类别 | 音乐（Music） |
| 次类别 | 工具（Utilities） |
| 年龄分级 | 4+ |
| 价格 | 免费（无内购、无广告） |
| 隐私政策 URL（中英同页） | <https://vera-qwang.github.io/pinkvoice/privacy/> |

> **次类别是「工具」，不是「健康健美」。**
> 这个 App 的实际功能是音高测量 + 同步返听，属于音乐工具。
> 挂在健康健美下面，审核会按健康类应用的口径看它，
> 文案里任何涉及发声训练的表述都容易被要求补医疗免责声明。
> 改成「工具」之后，文案只讲测量功能，分类和文案是自洽的。
>
> 连带影响：文案里**不出现**任何健康建议类表述
> （治疗 / 康复 / 改善音质 / 保护声带 / 正确发声方法 …）。
> 具体避开哪些词、替代说法是什么，见
> [app-store-listing.md](app-store-listing.md) 的「为什么这么写」。

---

## 描述

> 全文在 [app-store-listing.md](app-store-listing.md) 的「描述」一节，
> **直接抄那一段**。那里有中英两版，
> 并且已经跑过字符数（≤4000）和禁用字眼检查。

关键词同理，在 [app-store-listing.md](app-store-listing.md) 的「关键词」一节
（≤100 字符。不带二维码、不带"最好的"这类夸大词）。

---

## 隐私标签（App Privacy）

App Store Connect → App 隐私 → 逐项填：

| 数据类型 | 是否收集 | 说明 |
|---|---|---|
| 音频数据 | **否** | 只在内存里分析，不离开设备 |
| 健康与健身 | 否 | — |
| 联系信息 | 否 | 没有账号系统 |
| 标识符 | 否 | 不采集 IDFA / IDFV |
| 使用数据 | 否 | 没有统计 SDK |
| 诊断 | 否 | 没有崩溃上报 SDK |

> 「健康与健身」这一行是 **ASC 隐私标签的固定数据类型清单**，不是我们的文案。
> 那一栏问的是「你有没有收集健康健身类数据」，答案是「否」——
> 和分类、文案都没关系，也不出现在商店页上。不用改，也不用删。

**「否」的依据**：iOS 版**零第三方依赖，而且不含任何网络代码**。
2026-12 起 iOS 版删掉了 AI 对话，连带把共享核心里的网络层
（`core/ai`）从 iOS 构建中去掉了。可以直接验：

```bash
otool -L PinkVoice.app/PinkVoice | grep -c "CFNetwork"      # 0
nm -a PinkVoice.app/PinkVoice.debug.dylib | grep -c "QwenSession"   # 0
```

所以选「不收集数据」是有代码依据的，不是自我声明。

（Android AI 版有可选的 AI 对话，那一版的隐私申报另说 ——
音频发往**用户自己配置的**第三方服务，开发者收不到。）

---

## 审核备注（App Review Information）

> 2026-12-15 被拒过一次：**Guideline 2.1 - Information Needed**。
> 不是代码问题，是 Apple 要一份「说明 + 录屏」的材料没给全。
> 下面这段是按 Apple 那封信的 7 条逐条写的，照抄进 Notes 字段即可。
>
> **中英两份都写上**：App 的界面只有中文，但审核员未必读中文 ——
> 只写中文的话，碰上不读中文的审核员会再拒一次（信息不足）。
> 英文在前、中文在后，内容一一对应。

```
===== English =====

PinkVoice is a real-time pitch measurement tool (Music / Utilities category).
The app's user interface is in Simplified Chinese.

1. Screen recording
A screen recording captured on a physical iPhone 15 Pro Max running iOS 26.6,
using the submitted build (0.2.2, build 13), is attached to this reply.
It begins with launching the app and shows the typical user flow:
microphone permission → tapping "Start Monitoring" and the pitch curve reacting
to a hummed note → plugging in headphones so live monitoring starts
(the chip at the top changes from "Speaker" to the headphone device name) →
opening the settings panel and switching the theme / replay window →
tapping "Replay", which plays back the last 10 seconds with the curve
following the replay → removing the headphones, which turns live monitoring off.
There is no login, no account, and no paid content.

2. Purpose and target audience
PinkVoice is for people who practise singing or vocal exercises on their own
and cannot tell whether they are sharp or flat. It computes the fundamental
frequency (F0) of the microphone input in real time and draws it as a curve on
a logarithmic frequency axis, with a cents pointer (±50 cents, green within
±10) that shows whether the note is sharp or flat. It also shows window
statistics (average pitch, pitch range P5–P95, average loudness). With
headphones connected it plays the microphone back to the ears with a few tens
of milliseconds of delay, so the user hears how they actually sound.
Target audience: adult singers, voice students, choir members, and anyone
who practises vocal exercises alone. The app only measures and displays; it
gives no health, medical or voice-therapy advice.

3. Setup and accessing the main features
No account, no login, no sample files and no configuration are required.
- Launch the app → when iOS asks for microphone access, tap OK → the app
  explains what it needs the microphone for → tap "Allow Microphone".
- Tap "Start Monitoring". The curve and the cents pointer start moving as
  soon as you make a sound (a hum is enough).
- Connect headphones: live monitoring switches on automatically; remove them
  and the app falls back to monitor-only.
- Tap "Replay" to play back the last 10/20/30 seconds (the window is
  selectable in Settings). The chart follows the replay.
- Settings (gear icon, top right): appearance (follow system / light / dark),
  monitoring volume, frequency range, replay window.

4. External services, tools or platforms used
None. The app does not connect to the network: there is no server, no backend,
no API, no analytics or crash-reporting SDK, no advertising SDK and no
third-party SDK of any kind. The shipped binary links no network framework
(`otool -L` shows neither CFNetwork nor Network.framework). All pitch analysis
runs on-device (AVAudioEngine plus a YIN pitch detector in the shared
Kotlin/Native core). The source is open source under Apache-2.0:
https://github.com/vera-qwang/pinkvoice

5. Regional differences
None. The app provides exactly the same features and content in every country
and region: no region-specific content, no localised variants and no regional
feature gating.

6. Regulated industry or protected third-party material
Not applicable. The app is not a medical device and offers no medical, health
or voice-therapy guidance; it only measures and displays acoustic properties.
It contains no protected third-party material (no books, fonts, artwork,
music or other licensed content) — the icon and all graphics are original to
this project.

7. In-App Purchase
None. The app is free and contains no in-app purchases, no subscriptions,
no paid content and no advertising.

Privacy: microphone audio is captured only after you tap Start Monitoring, is
processed in device memory only, and is never written to disk, never uploaded,
never used for training and never used for anything else. The App Privacy
section declares "Data Not Collected", which matches the behaviour of the code.

===== 简体中文 =====

PinkVoice 是一个实时音高测量工具（音乐 / 工具分类），界面为简体中文。

1. 录屏
见本回复附上的录屏（iPhone 15 Pro Max / iOS 26.6 实体机，提交的 build 13）：
从启动 App 开始，依次展示麦克风授权、点「开始监听」后曲线随哼鸣实时变化、
插上耳机后同步返听（顶部芯片由「扬声器」变成耳机设备名）、
打开设置面板切换主题 / 回放窗口、点「▶ 回放」重放最近 10 秒并让曲线跟着回放走、
拔掉耳机后返听自动关闭。全程无需登录，也没有付费内容。

2. 用途与目标用户
给独自练声的人用：他们唱完一句不知道自己偏高还是偏低。
App 把麦克风实时算出的基频 F0 画成曲线（对数频率轴），
并用音分指针（±50 cent，±10 cent 内标绿）显示偏高还是偏低，
另外给出窗口统计（平均音高、音域 P5–P95、平均响度）。
插上耳机还能同步返听自己刚才的声音，延迟几十毫秒。
目标用户是成年歌者、声乐练习者、合唱团员，以及任何独自练声的人。
它只做测量与显示，不提供任何健康、医疗或发声训练建议。

3. 使用步骤（无需登录 / 无需示例文件）
启动 App → 系统询问麦克风权限时选「好」→ App 说明它需要麦克风做什么 →
点「允许使用麦克风」→ 点「开始监听」，哼一声或说话，曲线和音分指针立即开始动 →
插上耳机即自动开启返听（拔掉后自动退回「仅监测」）→
点「▶ 回放」重放最近 10/20/30 秒（窗口在设置面板里选）→
设置面板（右上角齿轮）可改主题、返听音量、频率范围、回放窗口。
没有账号、没有登录、不需要任何配置文件。

4. 使用的外部服务 / 工具 / 平台
没有。这个 App 不联网：没有服务端、没有 API、没有分析或崩溃上报 SDK、
没有广告 SDK、没有任何第三方 SDK。二进制里不含网络框架
（otool -L 里没有 CFNetwork / Network.framework）。
所有音高分析都在设备本地完成（AVAudioEngine + 共享核心里的 YIN 算法）。
源码是 Apache-2.0 开源的：https://github.com/vera-qwang/pinkvoice

5. 区域差异
没有。所有地区、所有国家看到的功能与内容完全一致：
没有按地区区分的内容，没有多语言版本，没有区域性开关。

6. 受监管行业 / 第三方受版权保护的材料
不适用。这个 App 不是医疗器械，不做医疗、健康或嗓音治疗方面的建议，
只做声学测量与显示。也没有使用任何第三方受版权保护的材料
（无书籍、字体、图片、音乐等授权内容）；图标与界面图形都是本项目自己的。

7. 内购
没有。App 免费，不含内购、订阅、付费内容，也没有广告。

隐私：麦克风音频只在你点「开始监听」之后采集，只在设备内存里做实时分析
与返听，不落盘、不上传、不用于训练，也不用于任何其它用途。
App Store 的 App Privacy 里选的是「不收集数据」，这与代码行为一致。
```

> ⚠️ **交的时候两处都要写**：ASC 的 App Review Information → Notes 字段，
> **以及** 给 Apple 的那封回信里（他们明确要求两处都写，方便以后的提交参考）。
>
> 录屏单独上传：回信里附上录屏文件或一个可访问的链接（iCloud Drive 链接也行），
> 并在信里说明它演示了哪几步。
>
> 交完记得把 App 重新提交审核 —— 光回复不算。

---

## 怎么上传到 TestFlight

Apple 那边要先做一次性的准备（只做一遍），之后每次发版都是一条命令。

### 一、Apple 侧的准备（一次性）

#### 1. 注册 App ID

Developer 门户 → Certificates, Identifiers & Profiles → Identifiers → ＋

| 项 | 值 |
|---|---|
| Name | PinkVoice |
| Bundle ID | Explicit → `com.vera.pinkvoice` |

这个 App **不需要任何 Capability** —— 不联网、没有账号系统、不用 iCloud、
不做后台音频。勾多了反而要填一堆表格。

#### 2. 建 App Store Connect 条目

App Store Connect → 我的 App → ＋ → 新 App

| 项 | 值 |
|---|---|
| 名称 | PinkVoice |
| 平台 | iOS |
| 主要语言 | 简体中文 |
| Bundle ID | `com.vera.pinkvoice` |
| SKU | PINKVOICE |
| 用户访问权限 | Full Access（没有内购，选 Full） |

⚠️ **这一步必须在上传之前做完。** 没有 App 记录就上传，会被拒：
`No suitable application record found` —— 传完了再补也行，但第一次传会白跑一趟。

#### 3. 加内部测试员

App Store Connect → 用户和访问 → 内部测试员 → ＋

加自己的 Apple ID。内部测试员最多 100 人，必须在账号列表里**有角色**
（App Manager / Developer / Marketing 任一即可，个人账号默认就有）。

内部测试的构建**不需要 Beta 审核**，传上去处理完就能装。
（外部分发才要过 Beta App Review。）

#### 4. App Store Connect API 密钥（只有脚本上传要）

App Store Connect → 用户和访问 → 集成 → App Store Connect API → 团队密钥 → ＋

| 项 | 值 |
|---|---|
| 名称 | PinkVoice 上传 |
| 角色 | Developer（够用；上传需要 App Manager 或 Developer） |
| 允许访问的 App | 只勾 PinkVoice |

下载 `AuthKey_XXXXXXXXXX.p8`。**这个文件只给一次**，页面关掉就再也下不到了。

> 用 Xcode Organizer 上传的话，这一步可以跳过 —— Organizer 直接用 Apple ID 登录态，
> 不需要 API 密钥。API 密钥是给脚本和 CI 用的。

### 二、命令行发布（推荐，已验证可用）

```bash
./scripts/release-testflight.sh --team BVCK897FW3
```

脚本会依次做：生成工程 → 归档 → 导出 → **用 Xcode 的登录态上传**
（`destination = upload`，所以**不需要 API 密钥**），并把 build 号自动 +1。

只需要：Xcode 登录了 Apple ID、钥匙串里有 **Apple Distribution** 证书、
门户里注册了 `com.vera.pinkvoice` 这个 App ID。

#### 为什么归档那步要「不签名」

这是 Xcode 15 之后最容易踩的坑，也是「上架前必须先注册设备」这个
误解的来源。

用 `xcodebuild archive` + 自动签名归档时，Xcode 判定这是**开发**用途，
于是去建**开发用**描述文件 —— 那类描述文件必须绑定设备，于是：

```
error: Your team has no devices from which to generate a provisioning profile.
error: No profiles for 'com.vera.pinkvoice' were found: Xcode couldn't find
       any iOS App Development provisioning profiles matching 'com.vera.pinkvoice'.
```

手动把 `CODE_SIGN_IDENTITY` 改成 `Apple Distribution` 也不行，会撞上：

```
error: PinkVoice has conflicting provisioning settings. PinkVoice is
       automatically signed for development, but a conflicting code signing
       identity Apple Distribution has been manually specified.
```

**正解**（CI 的标准做法）：**归档不签名，签名放到导出那一步做**。

```bash
xcodebuild archive ... CODE_SIGNING_ALLOWED=NO        # 归档，不碰证书
xcodebuild -exportArchive ... \
    -exportOptionsPlist ExportOptions.plist           # 这里才签分发
    -allowProvisioningUpdates
```

导出时 `method = app-store-connect` + `signingStyle = automatic`，
Xcode 才会去建 **App Store 描述文件** —— 那类**不含设备列表**。
所以**上架本来就不需要注册设备**。

`scripts/release-testflight.sh` 就是这么做的。

#### 顺带的好处

归档阶段一个证书都不动，不会「每跑一次 CI 就多建一张证书」把账号的
证书额度耗光（那会报 `maximum number of certificates`）。

### 三、在 Xcode 界面里发布

比命令行麻烦一点，因为 Xcode 界面里的归档**默认走自动签名的开发路线** ——
和上面同一个坑。两条出路：

**出路 A：注册一台设备**（最省事）

门户 → Devices → ＋，UDID 从 Xcode → Window → Devices and Simulators 里复制
（设备要插着电脑并信任过）。注册完之后，Xcode 就能建开发描述文件，
归档不再报错。

> 注册设备对上架**不是必需**，但这个 App 必须真机才能测麦克风和返听，
> 所以还是值得注册一台。

**出路 B：手动签名**

1. Signing & Capabilities → 取消勾选「Automatically manage signing」
2. Signing Certificate → **Apple Distribution**
3. Provisioning Profile → 没有的话去 Xcode → Settings → Accounts →
   **Manage Profiles** → ＋ → App Store → 选 App ID `com.vera.pinkvoice`
   → 选证书 → 起个名字（比如 `PinkVoice`）→ Create
4. 回到 Signing & Capabilities 选中它

然后照常走：

**第 1 步：打开工程**

```bash
cd apps/ios && xcodegen generate && cd ../..
open apps/ios/PinkVoice.xcodeproj
```

> ⚠️ **别再点「Regenerate Project」**。工程是 `xcodegen` 生成的
> （`.xcodeproj` 在 .gitignore 里），重新生成会把你在界面里选的
> **Team 冲掉**，签名就又报「requires a development team」了。
> 团队 ID 也可以直接写进 `apps/ios/project.yml` 的 `DEVELOPMENT_TEAM`。

**第 2 步：设签名**

左侧工程导航 → 选蓝色的 **PinkVoice** 项目 → **TARGETS** 下选 PinkVoice →
**Signing & Capabilities**：

| 项 | 选什么 |
|---|---|
| Automatically manage signing | 勾上 |
| Team | 你的团队（个人账号就是你的名字） |
| Bundle Identifier | `com.vera.pinkvoice` |
| Signing Certificate | **Apple Distribution**（Xcode 会自动建） |

> 如果 Bundle Identifier 是 `com.vera.PinkVoice`（大小写不对），点右边的
> 「Change...」改过来 —— **必须和门户里注册的完全一致**。

**第 3 步：归档**

菜单 **Product → Archive**（快捷键 ⌘⌥⌘R）。

- 目标设备选 **Any iOS Device (arm64)**，或插着的真机
- 这一步会跑 Gradle 编 Kotlin 共享核心，**要等几分钟**（第一次更久）
- 编完 Xcode 自动打开 **Organizer**

**第 4 步：上传**

Organizer 里选中刚归档的那个 PinkVoice → **Distribute App**：

| 步骤 | 选什么 |
|---|---|
| Distribution | App Store Connect |
| 接下来 | **Upload**（直接传上去，不是 Export） |
| 签名 | Automatically manage signing |
| 再次确认 | Upload |

上传前 Xcode 会校验一遍，通过就开始传（几十秒到几分钟）。

> 如果提示「找不到对应的 App 记录」，说明 App Store Connect 里还没建
> `com.vera.pinkvoice` 这个 App —— 去 ASC → 我的 App → ＋ 建好再回来。

**第 5 步：确认到了 TestFlight**

App Store Connect → 我的 App → PinkVoice → **TestFlight**，
构建列表里出现它就算成功（处理要几分钟）。

#### 脚本的其他用法

**用 altool 传**（CI 那套，需要 API 密钥）：

```bash
./scripts/release-testflight.sh --team XXXXXXXXXX \
    --api-key-id ABC1234567 \
    --api-issuer 69a6de70-xxxx-xxxx-xxxx-xxxxxxxxxxxx \
    --api-key-file ~/Downloads/AuthKey_ABC1234567.p8
```

**只导出不传**（产出 ipa，自己用 Transporter 传）：

```bash
./scripts/release-testflight.sh --skip-upload
```

产出在 `apps/ios/build/ipa/PinkVoice.ipa`。

**要在 Xcode 界面里归档的话，先 bump 一下 build 号**：

```bash
./scripts/release-testflight.sh --bump-only
```

然后再去 Xcode 里 Product → Archive —— 否则 build 号和上次一样，
App Store Connect 会拒收（"The bundle version must be higher"）。

### 四、GitHub Actions 上传（适合重复发版）

1. 在 Apple Developer 门户 / App Store Connect 准备好：
   - **Distribution** 证书（.p12，带私钥）
   - **App Store** 描述文件（.mobileprovision）——
     **类型必须是 App Store**（开发类型要绑设备），
     **名字**要记下来（下面要用）
   - App Store Connect API 密钥（.p8）
2. 跑一次：

   ```bash
   ./scripts/setup-ios-secrets.sh \
       ~/certs/dist.p12 \
       ~/certs/PinkVoice.mobileprovision \
       ~/Downloads/AuthKey_ABC1234567.p8
   ```

   它会输出几段 base64 和几个提醒，按提示贴到
   GitHub 仓库 Settings → Secrets and variables → Actions。

   还有一个要手动填：`IOS_PROVISIONING_PROFILE_NAME` = 门户里那个描述文件的
   **名字**。CI 里没有 Xcode 登录态，**没法自动建描述文件**，
   只能手动准备，名字必须对得上。

3. 打 tag 推送：

   ```bash
   git tag v0.2.3
   git push origin v0.2.3
   ```

   `.github/workflows/ios.yml` 的 `testflight` job 会：
   归档（**不签名**）→ 导出 ipa（**这步才签名**，手动套用导入的证书和描述文件）
   → 上传 TestFlight。

4. 到 App Store Connect → TestFlight 看构建（处理要几分钟）。

> 仓库是**公开**的。Secrets 在 GitHub 那边是加密存的、公开仓库也不会把值
> 打印到日志里，但这套材料能签你的 App、能上架 —— 不想放服务器上的话，
> 走上面第二条路。

### 五、上传之后

1. App Store Connect → 我的 App → PinkVoice → **TestFlight**
   构建处理要几分钟（有时更久）。列表里能看到就说明收到了。
2. **看有没有「Missing Compliance」**
   每个构建都要单独回答「是否使用加密」。`Info.plist` 里已经写了
   `ITSAppUsesNonExemptEncryption = false`（这个 App 确实不用非豁免加密），
   所以正常情况下不会出现这一条。万一出现了，去构建详情里点回答即可。
3. 手机上装 **TestFlight** App → 接受邀请 → 就能看到 PinkVoice。

### 常见报错

| 报错 | 原因 | 怎么解 |
|---|---|---|
| `Your team has no devices from which to generate a provisioning profile` | 归档阶段走了**自动签名的开发路线**（Xcode 15+ 的行为） | 归档加 `CODE_SIGNING_ALLOWED=NO`，签名放到导出那步做 |
| `No profiles for 'com.vera.pinkvoice' were found: ... iOS App Development ...` | 同上的另一个说法 | 同上 |
| `has conflicting provisioning settings ... automatically signed for development, but ... Apple Distribution has been manually specified` | 手动指定了分发证书，但 Xcode 判定是自动签名的开发目标 | 别手动指定证书；走「不签名归档 + 导出时签」 |
| `No Team Found in Archive` | 团队 ID 没传进去 | `--team XXXXXXXXXX`；或写进 `project.yml` 的 `DEVELOPMENT_TEAM` |
| `Signing for PinkVoice requires a development team` | 同上，Xcode 界面里选的 | Signing & Capabilities 里选 Team |
| `No signing certificate "Apple Distribution"` | 钥匙串里没有分发证书 | Xcode → Settings → Accounts → Manage Certificates → ＋ → Apple Distribution |
| `No suitable application record found` | App Store Connect 里没建 App 记录 | 见上面「一、2」 |
| `The bundle version must be higher` | build 号比上次小 | `--build N` 传个更大的；或先 `--bump-only` |
| `Unable to authenticate` / `Invalid Key` | Key ID 或 Issuer ID 写错 | 重新核对 ASC → 集成 页面的两个 ID |
| `maximum number of certificates` | 证书建太多了（每跑一次 CI 建一张） | 归档时不签名，导出时才签 |

> **两个 Team ID 的坑**：这个账号下有 `M3P7T66TGK`（旧/免费团队，只有
> Apple Development 证书）和 `BVCK897FW3`（付费团队，有 Apple Distribution）。
> 用错了就只会走开发签名那条路，然后卡在「没有设备」。
> 查当前用的是哪个：`security find-identity -v -p codesigning`

## 上传前检查清单

- [ ] `Info.plist` 里的 `NSMicrophoneUsageDescription` 文案与本文一致
      （2026-12 已改：iOS 版没有 AI 对话了，那句「除非你主动开启 AI 对话」
      会让审核以为音频会被发到服务器）
- [ ] `Info.plist` 里有 `ITSAppUsesNonExemptEncryption = false`
      （没有这一行，每个构建在 ASC 里都会显示「Missing Compliance」）
- [ ] **`PrivacyInfo.xcprivacy` 已打进包**
      （`apps/ios/PinkVoice/PrivacyInfo.xcprivacy`）。
      App 用 `UserDefaults` 存设置，属于 required reason API；
      缺这份清单 App Store Connect 会报 ITMS-91053（Missing API declaration），
      正式提审会被拦。清单只声明了 `NSPrivacyAccessedAPICategoryUserDefaults`
      （原因 `CA92.1`），没加的类不要乱加。
      验：`find <PinkVoice.app> -name PrivacyInfo.xcprivacy`
- [ ] **build 号必须每次不同**。
      现在 `Info.plist` 用的是 `$(MARKETING_VERSION)` / `$(CURRENT_PROJECT_VERSION)`，
      默认值在 `project.yml`；CI 会用 **tag** 当版本号、**run number** 当 build 号，
      本机脚本会自动 +1。同一个 build 号传第二次会被 App Store Connect 拒收
      （"The bundle version must be higher"）。
- [ ] **App 图标**：`apps/ios/PinkVoice/Assets.xcassets/AppIcon.appiconset/`
      里是 1024×1024。**已解决**：`docs/appstore-assets/AppIcon-1024.png` 是矢量重绘版，
      几何和现在这张完全一致（逐像素量过），只是边缘不糊。
      替换：`cp docs/appstore-assets/AppIcon-1024.png apps/ios/PinkVoice/Assets.xcassets/AppIcon.appiconset/AppIcon-1024.png`
      （图标进了二进制，换完要重新出包上传）
- [ ] **创意素材**：产品页面标题 / 搜索结果素材，
      文件和上传方式见 [app-store-listing.md](app-store-listing.md) 的「创意素材」一节
- [ ] 截图（6.9" 与 6.5" 各一组，至少 3 张）
- [ ] 隐私政策 URL 可访问：**https://vera-qwang.github.io/pinkvoice/privacy/**
      （由仓库里的 `site/` 经 GitHub Pages 发布，内容与 `docs/privacy.md` 一致；
      改了政策先跑 `python3 scripts/check-privacy-page.py`）
- [ ] **App 内不能出现引导下载 Android 版的文案**
      （审核红线 3.1.1 / 4.2；跨平台说明只放在仓库 README 里）
- [ ] 用真机跑一遍：麦克风权限弹窗、开始/停止监听、拔插耳机、回放

---

## Beta 版 App 描述（外部测试用）

内部测试不需要填这个字段。**外部测试**才要：
App Store Connect → TestFlight → 外部测试组 → 「Beta 版 App 描述」
（每个构建的「What to Test」也可以单独写一份）。

### 中文版（直接粘）

```
PinkVoice 是一个练声用的实时音高监测工具。请这样测试：

1. 首次启动会请求麦克风权限，允许后点「开始监听」。
2. 对着手机唱一个长音（比如「啊」），屏幕上会实时画出你的音高曲线，
   下方音分指针显示当前偏高还是偏低；±10 cent 以内会标成绿色（唱准）。
3. 插上耳机后会有同步返听（耳机里能听到自己的声音，有延迟）。
   没插耳机时只做监测、不外放，避免啸叫。
4. 点「▶ 回放」可以重放最近 10/20/30 秒，对比刚才唱得怎么样。
5. 右上角齿轮进入设置页：外观（主题）、返听音量、频率范围（上下限，
   也可以直接在曲线上拖动）、回放窗口时长。
   （iOS 用系统的 .voiceChat 会话模式，降噪和人声增强由系统处理，
   设置页里没有这两个滑块 —— 别按 Android 版写。）

希望重点反馈的：
· 音高读数是否稳定，尤其是低音区（C2–C4）
· 蓝牙耳机的延迟是否明显影响返听跟唱
· 连续监听十几分钟会不会异常发烫、耗电

说明：iOS 版没有 AI 对话功能，也没有账号和任何联网功能。
麦克风音频只在本机内存里流转，不落盘、不上传。
```

### 英文版（备用）

```
PinkVoice is a real-time pitch monitor for vocal practice. How to test it:

1. On first launch the app asks for microphone access. Allow it and tap
   「开始监听」 (Start).
2. Hold a note (e.g. "ah"). The curve draws your pitch in real time, and the
   cents meter below shows whether you are sharp or flat; within ±10 cents
   turns green (in tune).
3. Plug in headphones for synchronous monitoring (you will hear yourself
   with a small delay). Without headphones it only monitors and never plays
   the mic out loud, to avoid feedback.
4. Tap 「▶ 回放」 (Replay) to play back the last 10/20/30 seconds and compare.
5. The gear icon opens settings: appearance (theme), monitor volume, frequency
   range (also draggable directly on the curve), and replay window length.
   (iOS uses the system's .voiceChat session mode, so noise reduction and
   voice enhancement are handled by the OS — there are no such sliders here.)

What we would like feedback on:
· Whether pitch readings stay stable, especially in the low range (C2–C4)
· Whether Bluetooth latency noticeably gets in the way of monitoring
· Whether it heats up or drains the battery over a long session

Note: the iOS version has no AI chat feature, no accounts, and no network
access. Microphone audio stays in memory on the device; it is never written
to disk and never uploaded.
```

### 填的时候别踩的坑

1. **别提「AI 对话」** —— iOS 版没有这个功能（2026-12 删掉了，`core/ai`
   也从 iOS 构建里移除了）。描述里写了、和实际不符，审核会挑出来。
2. **别写「Android 版更好」「去下载 Android 版」** —— 审核红线 3.1.1 / 4.2，
   跨平台说明只能放仓库 README。
3. **别承诺 iOS 没有的功能** —— 比如云同步、账号、导出音频、
   F1/F2 共振峰页（那是 Android 版的第二页）、降噪 / 人声增强滑块。
4. **别写健康建议类表述** —— 分类是「音乐 / 工具」，文案只讲测量功能。
   治疗 / 康复 / 改善音质 / 保护声带 / 正确发声方法这类词一律不写，
   也不加「本 App 不构成医疗建议」之类的免责声明
   —— 提了医疗，反而说明自己像医疗类应用。
   详见 [app-store-listing.md](app-store-listing.md) 的「为什么这么写」。
5. 中文和英文分别填在各自语言的版本里；App 的主要语言是简体中文。

---

## 截图要拍哪几张

1. **主界面**：曲线上有正在唱的轨迹，音分指针偏一点（比全绿更真实）
2. **设置页**：外观 / 频率范围 / 回放窗口（没有「高级」区，别拍到不该有的东西）
3. **设置面板**（齿轮）

不要 P 图。曲线上的读数要和截图里的一致 —— 审核有时会对着看。
