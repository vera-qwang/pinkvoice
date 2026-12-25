# AGENTS.md

给在这个仓库里干活的 agent（包括 AI agent）看的操作说明。

先读 [CONTRIBUTING.md](CONTRIBUTING.md)（开发约定）和 [docs/app-store.md](docs/app-store.md)（上架流程），
本文件只记**容易踩坑、且踩了会白跑一遍**的那些。

---

## 这个项目是什么

**PinkVoice** —— 实时音高监测与练声工具。iOS + Android 双端，共享一份 Kotlin Multiplatform 音频核心。

| 位置 | 是什么 |
|---|---|
| `apps/android` | Android App（Compose）。两个 flavor：`offline`（**没有 INTERNET 权限**的主版）+ `ai`（带 AI 对话） |
| `core/audio` | 纯 DSP 核心（YIN 音高检测等）。双端共用，无第三方依赖 |
| `core/ai` | AI 对话协议 / 事件 / 状态归约。**只有 Android 用**，iOS 构建里没有 |
| `apps/ios` | iOS App。SwiftUI + 共享核心。工程由 `project.yml` 经 XcodeGen 生成，`.xcodeproj` **不进仓库** |

Android 主版「不联网、零第三方依赖」这条承诺靠 `core/ai` 不进主版构建兑现 —— 改依赖时别破坏它。

---

## 发版流程

```
git tag vX.Y.Z && git push origin vX.Y.Z
```

这一下推出去会同时触发两条路：

| 标签 | workflow | 产出 |
|---|---|---|
| `v*` | `.github/workflows/release.yml` | GitHub Release + 两个 APK（`pinkvoice-X-<构建号>.apk` / `pinkvoice-ai-X-<构建号>.apk`） |
| `v*` | `.github/workflows/ios.yml` 的 `testflight` job | TestFlight 构建（**只在配了 iOS 签名材料时**才真的上传，见下） |

发布说明放 `docs/releases/<标签>.md`（文件名要**和标签完全一致**，`release.yml` 按这个路径找）。
没有这个文件时会退回自动生成的「Full Changelog」一行 —— 对一个挂着下载按钮的 App 来说太干。

### TestFlight 走哪条路

**当前只能用本机脚本**：

```bash
./scripts/release-testflight.sh --version 1.0.0 --team BVCK897FW3
```

CI 那条路（`ios.yml` 的 `testflight` job）需要 9 个 GitHub Secret，
**现在一个都没配** —— 所以那个 job 只会跳过上传，不会真传。
配 Secret 的脚本是 `scripts/setup-ios-secrets.sh`。

> ⚠️ 本机脚本要读钥匙串里 Xcode 的 Apple ID 凭据。
> 在受限沙箱里跑会报 `App Store Connect access for "XXX" is required` ——
> 那**不是**登录态没了，是沙箱拦了 `com.apple.dt.Xcode.KeychainService` 查询。
> 换个能访问钥匙串的环境重跑即可。

---

## build 号：**每个版本轨道从 1 开始**

> **1.0.0-beta1 踩过这个坑** —— 当时传的是 `1.0.0 (14)`（延续 0.2.2 那条线的号），
> 有点别扭但合法。**从下一个 marketing version 开始，不要再这么干。**

### 规则

`CFBundleVersion`（build 号）**在同一个 `CFBundleShortVersionString` 内递增，跨版本号重开**。

所以：

```
✅  1.0.0 (1)  →  1.0.0 (2)  →  1.0.0 (3)
✅  1.1.0 (1)  →  1.1.0 (2)          ← 新版本号，build 从 1 重开
❌  1.1.0 (2)  →  1.1.0 (1)          ← 同一轨道里不能倒退
```

Apple 的原话：`CFBundleShortVersionString` 只能是**纯数字的点分版本号**，
`1.0.0-beta1` 会被直接拒收（`Invalid CFBundleShortVersionString`）。
**beta 的身份靠 build 号和 TestFlight 里的标注体现，不靠 marketing version。**

### 已经改好了（1.1.0 那次一起做的）

build 号现在是**按版本轨道**走的：

| 位置 | 现在的做法 |
|---|---|
| `apps/ios/project.yml` | `CURRENT_PROJECT_VERSION` 是**当前轨道内**的号；升 marketing version 时手动改成 `"1"` |
| `scripts/release-testflight.sh` | `next_build_number`：轨道记在 `apps/ios/build/.build-track`，同轨道 +1、换版本重置为 1 |
| `.github/workflows/ios.yml` | build 号用 `1.<run_number>`（Apple 允许 1~3 段点分整数），不用全局号 |
| `docs/app-store.md` | 「build 号必须每次不同」那节已改成「每个版本轨道内递增」的口径 |

### 两个必须知道的坑

1. **同一个版本轨道里换号重传，必须先在 ASC 删掉旧的 build。**
   旧 build 14 还在的话，传 build 1 会成功，但接着传 2 就被拒（2 < 14）。
2. **本机脚本和 CI 是两个独立计数器** —— 本机是轨道内的纯数字号，
   CI 是 `1.<run_number>`。**同一条轨道上别混用**：
   CI 传过 `1.35` 之后，本机脚本的下一个号 2 会被拒（2 < 1.35）。
   这条轨道之后要继续用本机传，就用 `--build` 传个更大的号。

### 当前状态

`1.0.1` 轨道到 build 2 结束。**`1.1.0` 轨道从 build 1 开始**。

---

## 其它容易白跑的坑

### 重发同一个标签：APK 文件名必须带构建号

> **这个坑让人白跑了好几轮** —— 用户说「改了代码怎么没效果」，
> 实际上浏览器给他的一直是**第一次那个包**。

GitHub 的 release 附件是 `Cache-Control: immutable`（缓存一年）。
**同一个 tag 下文件名不变 = 同一个 URL = 浏览器直接拿缓存**。

所以 `release.yml` 里附件名带上 versionCode：

```
pinkvoice-1.1.0-26122507.apk
pinkvoice-ai-1.1.0-26122507.apk
```

每次重发都是新 URL，缓存立刻失效，用户也能一眼看出装的是哪一版。

> 顺带：Android 的 versionCode 是**构建时间到小时**（`date +%y%m%d%H`），
> 同一小时内重发会撞号。撞号不影响安装（Android 允许同 versionCode 覆盖），
> 但靠文件名区分更靠谱。

### `project.yml` 是 iOS 工程的唯一真相

`.xcodeproj` 是生成物，不进仓库。改工程配置改 `project.yml`，然后 `cd apps/ios && xcodegen generate`。

> ⚠️ **别在 Xcode 界面里点「Regenerate Project」** —— 重新生成会把你在界面上选的 Team 冲掉，
> 签名就又报「requires a development team」。团队 ID 写在 `project.yml` 的 `DEVELOPMENT_TEAM`。

### 两个 Team ID

这台账号下有 `M3P7T66TGK`（旧/免费团队，只有 Apple Development 证书）和
`BVCK897FW3`（付费团队，有 Apple Distribution）。**用错了只会走开发签名那条路**。
当前用的是 `BVCK897FW3`。查当前是哪个：`security find-identity -v -p codesigning`。

### 归档不签名，签名放到导出那步

Xcode 15 之后 `xcodebuild archive` + 自动签名会判定成**开发用途**，去建要绑设备的描述文件，
于是报 `Your team has no devices...` / `No profiles for 'com.vera.pinkvoice' were found`。
正解是归档加 `CODE_SIGNING_ALLOWED=NO`，签名放到 `-exportArchive` 那步做。
`scripts/release-testflight.sh` 就是这么写的 —— 别改回去。

### 本机构建要绕开不可写的家目录

`~/.gradle` 和 `~/.konan` 在受限环境里可能不可写。Xcode 的 build phase 已经处理了
（`apps/ios/project.yml` 里 `cd "$SRCROOT/../.."` 后设 `KONAN_DATA_DIR` / `GRADLE_USER_HOME`
到仓库内的 `.konan` / `.gradle-home`）。手跑 gradle 时记得也这么设。

### 上架文案有校验脚本

```bash
python3 tools/check_store_copy.py docs/app-store-listing.md
python3 scripts/check-privacy-page.py
```

改文案、改隐私政策页之后跑一遍。文档口径和 README、应用内设置页要一致 ——
不一致会被审核挑出来。

### 审核材料里写死了 build 号

`docs/review/screen-recording-script.md` 和 `docs/app-review-reply.md` 里的「版本」字段
写的是**提交审核的那个 build**。真要提审时记得改。

---

## 提交与 tag

- 提交信息用中文，遵循仓库惯例：`feat(scope): …` / `fix(scope): …` / `chore: …` / `docs(releases): …`
- tag 是**带注释**的，注释就是版本名（`PinkVoice 0.2.2`）
- 打 tag 前先确认发布说明文件 `docs/releases/<标签>.md` 已经提交
