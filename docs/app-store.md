# App Store 上架材料

> 这份文档是**填 App Store Connect 时直接抄的**。
> 文案口径与 README、应用内设置页保持一致 —— 不一致会被审核挑出来。

---

## 基本信息

| 项 | 值 |
|---|---|
| Bundle ID | `com.vera.pinkvoice` |
| 名称 | PinkVoice |
| 副标题 | 实时音高监测与练声 |
| 主类别 | 音乐（Music） |
| 次类别 | 健康健美（Health & Fitness） |
| 年龄分级 | 4+ |
| 价格 | 免费（无内购、无广告） |

---

## 描述

```
PinkVoice 是一个用来练声的实时音高监测工具。

对着屏幕唱，曲线上立刻画出你的音高；音分指针表告诉你现在是偏高还是偏低。
接了耳机就能同步返听，随时把刚才那几秒回放一遍对比。

它不评分、不排名、不打分卡。练声需要的是看见自己的变化，而不是被评判。

■ 主要功能
· 实时音高曲线（对数频率轴，半音辅助线）
· 音分指针表（±50 cent，±10 内为「唱准」）
· 男女声参考区色带（以 E3 分界，是参考范围，不是身份判定）
· 同步返听（接耳机时自动开启；没接耳机时只做监测，避免啸叫）
· 最近 10/20/30 秒的内存回放
· 频率范围可调、可拖动
· 深浅色主题

■ 隐私

麦克风音频只在设备内存里流转，不落盘、不上传、不用于任何分析以外的用途。
这个 App **不联网**：没有服务器，也没有账号系统，收集不到任何数据。
更多见：<隐私政策链接>

■ 说明

音高分析用的是 YIN 算法。读数反映的是测量结果，不是对声音好坏的评价。
```

---

## 关键词

```
音高,练声,音准,调音,音域,vocal,pitch,唱歌,声乐,trans
```

（100 字符以内。不带二维码、不带"最好的"这类夸大词。）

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

```
麦克风用途：实时分析音高并做同步返听。音频只在内存中处理，不落盘、不上传。

这个 App 不联网：没有 AI 对话、没有账号、没有服务端。
二进制里不含任何网络代码（`otool -L` 里没有 CFNetwork / Network.framework）。

App 内不含任何广告、内购、账号系统或统计 SDK。
```

---

## 怎么上传

两条路，**推荐第一条**。

### A. GitHub Actions（推荐）

1. 在 Apple Developer 门户 / App Store Connect 准备好：
   - **Distribution** 证书（.p12，带私钥）
   - **App Store** 描述文件（.mobileprovision）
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

3. 打 tag 推送：

   ```bash
   git tag v0.2.2
   git push origin v0.2.2
   ```

   `.github/workflows/ios.yml` 的 `testflight` job 会：
   归档 → 导出 ipa → 上传 TestFlight。

4. 到 App Store Connect → TestFlight 看构建（处理要几分钟）。

### B. 本地（有 Xcode 时）

```bash
cd apps/ios
xcodegen generate

# 归档（.xcarchive 里是 .app，还没有 .ipa）
xcodebuild archive \
  -project PinkVoice.xcodeproj -scheme PinkVoice \
  -configuration Release -destination 'generic/platform=iOS' \
  -archivePath build/PinkVoice.xcarchive \
  -allowProvisioningUpdates

# 导出 .ipa（这一步不能省）
xcodebuild -exportArchive \
  -archivePath build/PinkVoice.xcarchive \
  -exportOptionsPlist ExportOptions.plist \
  -exportPath build/ipa \
  -allowProvisioningUpdates

# 上传。注意 --apiKey 收的是 **Key ID**，不是文件路径
mkdir -p ~/private_keys
cp ~/Downloads/AuthKey_ABC1234567.p8 ~/private_keys/
xcrun altool --upload-app -f build/ipa/PinkVoice.ipa -t ios \
  --apiKey ABC1234567 \
  --apiIssuer 69a6de70-xxxx-xxxx-xxxx-xxxxxxxxxxxx \
  --verbose
```

## 上传前检查清单

- [ ] `Info.plist` 里的 `NSMicrophoneUsageDescription` 文案与本文一致
- [ ] **build 号必须每次不同**。
      现在 `Info.plist` 用的是 `$(MARKETING_VERSION)` / `$(CURRENT_PROJECT_VERSION)`，
      默认值在 `project.yml`；CI 会用 **tag** 当版本号、**run number** 当 build 号。
      同一个 build 号传第二次会被 App Store Connect 拒收
      （"The bundle version must be higher"）。
- [ ] **App 图标**：`apps/ios/PinkVoice/Assets.xcassets/AppIcon.appiconset/`
      里是 1024×1024。**注意**：现在这张是从 `docs/logo.png`（512×512）
      放大来的，会略软。如果有 1024 的原始图，替换掉更清楚。
- [ ] 截图（6.9" 与 6.5" 各一组，至少 3 张）
- [ ] 隐私政策 URL 可访问（用仓库里的 `docs/privacy.md` 发布成一页）
- [ ] **App 内不能出现引导下载 Android 版的文案**
      （审核红线 3.1.1 / 4.2；跨平台说明只放在仓库 README 里）
- [ ] 用真机跑一遍：麦克风权限弹窗、开始/停止监听、拔插耳机、回放

---

## 截图要拍哪几张

1. **主界面**：曲线上有正在唱的轨迹，音分指针偏一点（比全绿更真实）
2. **设置页**：外观 / 频率范围 / 视觉对齐（估计值）那一段
3. **设置面板**（齿轮）

不要 P 图。曲线上的读数要和截图里的一致 —— 审核有时会对着看。
