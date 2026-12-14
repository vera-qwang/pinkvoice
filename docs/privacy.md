# 隐私说明

> 最后更新：2026-12-14
>
> 适用范围：PinkVoice 的 iOS 版与 Android 版。
>
> **本文与上架用的「隐私政策 URL」的关系**：
> 本文是仓库内的完整版；上架填的 URL 指向
> <https://vera-qwang.github.io/pinkvoice/privacy/>（由 `site/` 目录经 GitHub Pages
> 发布）。**公开的那一页只讲 iOS 版** —— Android 主版和 AI 版的说明留在本文里。
> 两份文档各写各的迟早会跑偏 ——
> `python3 scripts/check-privacy-page.py` 会检查关键承诺、日期、
> 联系方式和链接有没有对不上。
>
> **两个平台的边界不一样**，下面分开写清楚：
>
> | | iOS 版 | Android 主版 | Android AI 版 |
> |---|---|---|---|
> | 联网 | **完全没有** | 没有（系统层面禁止） | 仅在你接通 AI 时 |
> | AI 对话 | **没有这个功能** | 无 | 有 |

这份说明是**承诺**，不是免责声明。承诺里每一条都对应代码里的具体做法，
你可以对着源码核。

---

## 一句话版本

**麦克风的音频只在你主动开启的那段会话里，留在你的设备上。**
不发到我们的服务器，不落盘，不用于训练。

唯一的例外是 **Android AI 版**：你自己填写了百炼（阿里云）的服务地址和
API Key，并且主动接通 AI 对话 —— 这时音频会发往**你自己**配置的那个地址。
我们看不到、也收不到。

**iOS 版没有这个例外** —— 它没有 AI 对话功能，也不含任何网络代码。

---

## 详细说明

### 采集什么

- **麦克风音频**（仅在你点「开始监听」之后）。
  用来实时分析音高，并在耳机里返听。

### 音频去了哪儿

| 场景 | 音频去向 |
|---|---|
| 普通监测（不开 AI） | **只在设备内存里**。分析完就丢。 |
| 返听 | 从麦克风到耳机，**设备内部**走一圈（几十毫秒延迟）。 |
| 回放 | 最近 10/20/30 秒，**只在设备内存里**。App 退出即消失。 |
| AI 对话（你主动接通） | 发往**你填写的**百炼服务地址。**仅 Android AI 版有。** |

### 不做什么

- **不落盘**：没有录音文件、没有临时文件、没有缓存目录里的音频。
  （Android 版的 `AudioRecord` 直接读进内存；iOS 版用 `AVAudioEngine`
  的输入 tap，拿到的是内存里的 PCM。）
- **不用于模型训练**：我们没有服务端，也没有模型。
- **没有统计 / 广告 / 追踪 SDK**：三处都是零第三方依赖
  （Android 主版连 WebSocket 库都没有；**iOS 版连网络代码都没有** ——
  删掉 AI 之后，二进制里不链接 `CFNetwork`，也不链接 `Network.framework`）。
- **没有账号系统**：不收集手机号、邮箱、设备标识符。
- **是开源软件**（Apache-2.0）：源码公开可审查，你可以自己核我们到底收没收集数据。

### AI 对话时的网络行为（仅 Android AI 版）

- 只在你点「接通」之后才发网络请求。
- 音频是**逐帧**发出去的（每 100 ms 一帧），不是录完整段再上传。
- 关掉会话立刻停止发送。
- 你自己填的 API Key 存在**系统钥匙串**（iOS）或**应用私有目录**（Android），
  不进云备份、不跨设备同步。

### iOS 没有「系统级禁止联网」这件事

Android 上「主版不申请 INTERNET 权限」是一个**系统层面**的保证 ——
没那个权限，App 想联网都做不到。

iOS 没有对应的机制（所有 App 都能联网）。所以 iOS 版的隐私边界
一开始只能靠承诺。**2026-12 起不必了**：iOS 版删掉了 AI 对话，
连带把 `core/ai`（网络层、密钥存储）整个从 iOS 构建里去掉了。

现在是**代码层面**的保证，可以自己核：

```bash
# 二进制里没有网络框架依赖
otool -L PinkVoice.app/PinkVoice | grep -c CFNetwork     # 0

# 没有 AI / 密钥相关符号
nm -a PinkVoice.app/PinkVoice.debug.dylib | grep -c "QwenSession\|SecItemAdd"   # 0
```

所以 iOS 版的 App Store 隐私标签是**「不收集数据」**，而且是真的。

---

## 数据删除

| 数据 | 怎么删 |
|---|---|
| 音频 | **没有存储**，不存在可删的东西。 |
| AI 的 API Key | **仅 Android AI 版**：设置页里「清除 API Key」；或者卸载 App。 |
| 设置项 | 卸载 App。 |

---

## 儿童

这个 App 是给练声的人用的，不面向儿童定向投放。
如果你让孩子使用，请自己确保设置里的服务地址和 API Key 是你配置的。

---

## 变更

这份说明改了的话，会跟着 App 的版本一起改，
并在 App Store 的隐私标签里同步更新。

联系入口：仓库 Issues
<https://github.com/vera-qwang/pinkvoice/issues>

---

## 附：网页版是怎么发布的

上架要的「隐私政策 URL」是一个**公开可访问的网页**，不是一个 `.md` 文件。
本项目用 GitHub Pages 托管，页面源文件在 `site/`：

```
site/privacy/index.html → https://vera-qwang.github.io/pinkvoice/privacy/
site/index.html      → https://vera-qwang.github.io/pinkvoice/  （落地页）
```

**中英在同一个页面**（上面先中文、下面再英文）——
App Store Connect 里两个语言版本都填这一个地址就行。

**一次性设置**：GitHub 仓库 → Settings → Pages → Build and deployment →
Source 选 **GitHub Actions**。之后每次改 `site/` 推 main，
`.github/workflows/pages.yml` 会自动重新发布。

> 仓库是**公开**的 —— 公开仓库的 Pages 免费；私有仓库要 GitHub Pro/Team。
> 网址是 `https://<用户名>.github.io/<仓库名>/`，仓库名是 `pinkvoice`。

**改政策的流程**：改 `site/index.html`（和 `site/en/index.html`）→ 同步改本文
→ 跑 `python3 scripts/check-privacy-page.py` → 推 main。
这个脚本会检查关键承诺、日期、联系方式、上架材料里的链接有没有对不上，
防止「网页说一套、App 说明说另一套」这种一眼就被审核看穿的不一致。

**两个小提醒**：

- 页面里**不要**放任何第三方请求（统计脚本、图片外链、字体 CDN）——
  一个宣称不收集数据的 App，它的隐私政策页面自己却在往外发请求，很尴尬。
- 页面链接必须**直接可访问**：不登录、不需要 JS、不跳转到别的域名
  （Apple 和 Google 都会实际去打开它）。
