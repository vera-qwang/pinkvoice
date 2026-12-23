# iPhone 真机调试指南

> 面向这个仓库（Kotlin Multiplatform 共享核心 + SwiftUI 外壳）。
> 模拟器能跑 ≠ 真机能跑 —— 这个 App 是**音频 App**，
> 电平、路由、延迟、返听在真机上完全是另一回事，这篇就是把那部分补上。

---

## 0. 现在这台 Mac 的状态

已经有的：

| 项 | 状态 |
|---|---|
| Xcode | 27.2（27B52），完整版 |
| XcodeGen | 2.49.0 |
| 签名团队 | 付费团队 **BVCK897FW3**（Qi Wang） |
| 钥匙串证书 | `Apple Development`（指纹 `1D2D9581…`，OU 是 BVCK897FW3）、`Apple Distribution: Qi Wang (BVCK897FW3)` |
| 开发描述文件 | `iOS Team Provisioning Profile: com.vera.pinkvoice`（**带设备 UDID**，一年有效） |
| 真机构建 | `Debug-iphoneos` / arm64 **已验证通过**（含 Kotlin/Native 静态 framework） |

工程侧已经配好：`apps/ios/project.yml` 里 `DEVELOPMENT_TEAM: "BVCK897FW3"`、
`CODE_SIGN_STYLE: Automatic`。

## ⚠️ 一个重要结论：自动签名**不需要** Xcode 账号登录态

2026-12-13 实测（本机 Xcode 的 Apple ID 凭据是坏的，账号列表为空）：

```
xcodebuild ... -allowProvisioningUpdates
→ error: No Accounts: Add a new account in Accounts settings.
```

**但构建和安装照样成功了** —— 因为本机已经有「带设备列表的开发描述文件」和
「配对的开发证书」，`xcodebuild` 只是去本地找这两样，不需要联网问账号。

所以真机调试的**前置条件**只有一条：

> **在 Xcode 里对真机跑过一次 ⌘R**（这一步需要 Apple ID，用来注册设备 +
> 生成描述文件 + 签证书）。跑完之后，命令行永久可用，账号坏了也不影响。

这也是为什么下面的流程里，第一步是「让 Xcode 干一次」。

## 1. 让 Mac 认识这台 iPhone

### 1.1 有线（最稳）

1. 用**数据线**连上 Mac（有些充电线只有电源针脚，认不出来）；
2. 手机弹出「信任此电脑？」→ 点信任 → 输锁屏密码；
3. 手机弹出「要允许此设备访问你的资料吗」之类的不用管。

### 1.2 开「开发者模式」（iOS 16+ 必做）

手机：**设置 → 隐私与安全性 → 开发者模式** → 打开 → 按提示**重启手机** → 重启后再开一次确认。

没开开发者模式的现象是：Xcode 能看见设备，但装不上 / 一启动就被杀。

### 1.3 确认 Mac 看见了

```bash
xcrun devicectl list devices
```

看到的行里 **Reality** 一列要是 `physical`（模拟器是 `simulated`）：

```
Name            Hostname   Identifier                              State       Model        Reality
你的 iPhone      ...        00008110-000...                         connected   iPhone15,2   physical
```

拿不到？按顺序排：

- 手机没解锁 → 解锁再试；
- 线是充电线 → 换根数据线；
- 没点「信任此电脑」→ 拔了重插，手机上会再弹一次；
- 之前信任过别的 Mac → 设置 → 通用 → 传输或还原 iPhone → 抹掉所有内容与设置（会清掉信任关系，慎用）。

### 1.4 无线调试（可选，省得一直插线）

手机和 Mac 连**同一个 Wi-Fi**，手机：设置 → 开发者 → 无线调试 → 打开。

```bash
xcrun devicectl list devices                    # 找到它的 UDID
xcrun devicectl manage pair --device <UDID>     # 配对
```

配对成功后拔线也能用。无线比有线慢一点（安装、传日志），但调 UI 时很舒服。

---

## 2. 签名：真机调试最容易卡住的一步

### 2.1 两个团队，别选错

| 团队 ID | 类型 | 能干什么 |
|---|---|---|
| `M3P7T66TGK` | **免费**个人团队 | 开发证书 **7 天**有效期、设备数很少、App ID 要手动建。`project.yml` 里的注释明确说了：没有设备列表，生成不了描述文件 |
| `BVCK897FW3` | **付费** Apple Developer Program | 开发证书 **1 年**、100 台设备、App ID 自动。**真机调试用这个**（工程里已经配好） |

### 2.2 路线 A：让 Xcode 干（第一次建议走这条）

1. Xcode → Settings → Accounts，确认有 **Qi Wang (BVCK897FW3)**；
2. 重新生成工程（`project.yml` 才是源，`pbxproj` 是生成物）：

   ```bash
   cd apps/ios && xcodegen generate && open PinkVoice.xcodeproj
   ```

3. 选中 **PinkVoice** target → **Signing & Capabilities** →
   勾上 **Automatically manage signing**，Team 选 **Qi Wang (BVCK897FW3)**；
4. Xcode 顶部运行目标从模拟器换成**你的 iPhone**，按 ⌘R。

第一次 ⌘R 时 Xcode 会联网做三件事：注册设备 → 生成开发描述文件 → 签名安装。
**这一步成功之后，命令行那条路就顺了**（描述文件已经在了）。

### 2.3 路线 B：命令行（一条龙）

```bash
./scripts/run-on-device.sh
```

脚本带了 `-allowProvisioningUpdates`，效果和 Xcode GUI 一样（自动注册 + 自动生成描述文件），
外加安装和带日志启动。

### 2.4 报错对照表

| 报错 | 原因 | 怎么办 |
|---|---|---|
| `No Accounts: Add a new account in Accounts settings.` | Xcode 账号凭据失效（本机就是这样），**但只在本机没有开发描述文件时才致命** | 先在 Xcode 里对真机 ⌘R 一次（生成描述文件），之后命令行就不需要账号了 |
| `Your team has no devices from which to generate a provisioning profile` | 设备还没注册 | 用 GUI 路线先跑一次 ⌘R，或确认手机已被 Mac 识别 |
| `No profiles for 'com.vera.pinkvoice' were found` | 本机没有**开发**描述文件 | 先在 Xcode 里对真机 ⌘R 一次；脚本的 `-allowProvisioningUpdates` 只在账号可用时才救得了这步 |
| `Signing for PinkVoice requires a development team` | 团队没设 | `project.yml` 里 `DEVELOPMENT_TEAM` 已是 BVCK897FW3；命令行可用 `--team XXXXXXXXXX` 覆盖 |
| `Failed to install or launch the app on the device` + `Developer Mode disabled` | 没开开发者模式 | 回 §1.2 |
| `The device is locked` | 手机锁屏了 | 解锁 |
| `bundle identifier of the app is not registered` | App ID 没建 | Xcode 会自动建；也可以门户里手建 `com.vera.pinkvoice` |

---

## 3. 三种调试方式

### 方式 A：Xcode GUI（日常主力）

断点、单步、变量、内存图、View Debugger 全都有 —— 想调 SwiftUI 界面就用这个。

```
xcodegen generate   # 改了 project.yml 才需要
open apps/ios/PinkVoice.xcodeproj
# 顶部：scheme = PinkVoice，设备 = 你的 iPhone，⌘R
```

改完 Swift 代码按 ⌘R 会自动重装（增量编译，几秒）。

**注意**：这个工程的 Kotlin 共享核心是在**构建阶段**里用 Gradle 编的
（`embedAndSignAppleFrameworkForXcode`），所以：

- 第一次切到真机会**重新编一遍 Kotlin/Native**（arm64 设备产物），要一两分钟；
- 改 Kotlin 代码后要重新触发构建阶段才会生效（Xcode 里 ⌘R 就会跑）；
- 想跳过一次 Gradle 构建，Xcode 会设 `OVERRIDE_KOTLIN_BUILD_IDE_SUPPORTED=YES`，
  脚本/命令行下这个变量不存在 → 每次都会真的跑 Gradle（这是故意的）。

### 方式 B：命令行一条龙（免开 Xcode）

```bash
./scripts/run-on-device.sh                 # 构建 → 安装 → 启动（带 stdout/stderr）
./scripts/run-on-device.sh --build-only    # 只编
./scripts/run-on-device.sh --no-launch     # 只装
./scripts/run-on-device.sh --screenshot build/shot.png
./scripts/run-on-device.sh --clean         # 先清产物
./scripts/run-on-device.sh --udid 00008110-000...   # 手机连了好几台时指定
```

### 方式 C：手动逐步（要精细控制时）

```bash
# 1. 编真机包
cd apps/ios
xcodebuild build \
  -project PinkVoice.xcodeproj \
  -scheme PinkVoice \
  -configuration Debug \
  -destination 'id=<UDID>' \
  -derivedDataPath build/derived-device \
  -allowProvisioningUpdates

# 2. 装
xcrun devicectl device install app \
  --device <UDID> \
  build/derived-device/Build/Products/Debug-iphoneos/PinkVoice.app

# 3. 启动，并接管 stdout/stderr（Ctrl-C 结束 App）
xcrun devicectl device process launch \
  --device <UDID> --console --terminate-existing \
  com.vera.pinkvoice

# 4.（可选）启动后停在入口，等 lldb 接管
xcrun devicectl device process launch --device <UDID> --start-stopped com.vera.pinkvoice
# 然后在 Xcode 里 Debug → Attach to Process by PID or Name → 选 PinkVoice

# 5.（可选）截图
xcrun devicectl device capture screenshot --device <UDID> --destination build/shot.png
```

### 常用命令速查

| 目的 | 命令 |
|---|---|
| 列设备 | `xcrun devicectl list devices` |
| 设备详情（UDID、开发者模式、系统版本） | `xcrun devicectl device info details --device <UDID>` |
| 无线配对 / 解除 | `xcrun devicectl manage pair --device <UDID>` / `unpair` |
| 安装 / 卸载 | `devicectl device install app` / `device uninstall app --bundle-id com.vera.pinkvoice` |
| 启动（带日志） | `devicectl device process launch --console` |
| 截图 | `devicectl device capture screenshot --destination x.png` |
| 重启手机 | `xcrun devicectl device reboot --device <UDID>` |

---

## 4. 真机上和模拟器不一样的地方（本项目专属）

模拟器上一切正常，不代表真机正常。下面这些**只有真机才暴露**：

| 方面 | 模拟器 | 真机 | 备注 |
|---|---|---|---|
| 麦克风 | 拿 Mac 的麦克风 | 手机自己的麦克风，**实测约 −45 dBFS** | 差 20~30 dB 很正常，别以为麦克风坏了 |
| 采集采样率 | 恒 48 kHz | 插 AirPods 会被系统切到 **HFP 24 kHz** | `CaptureConverter` 统一转回 48 kHz，读数才和 Android 对得上 |
| 输出延迟 | 系统给的数字 | **iOS 没有实测值** | `AudioSession.estimatedLatencyMs` 只是估计，蓝牙链路上尤其不准 |
| 蓝牙 | 假装有 | 真蓝牙（HFP 链路），延迟 300~400 ms | 曲线会比耳朵里明显滞后，这是物理限制不是 bug |
| 返听 | 随便返听 | **没耳机一律不返听**（扬声器 → 啸叫） | 顶部显示「仅监测」 |
| 麦克风权限 | 不弹框 | 首次启动弹框 | 不授权就完全没有读数 |
| 音频会话被打断 | 基本不发生 | 来电、控制中心、闹钟、Siri 会打断 | 这条最容易漏测（见 §5） |
| 屏幕常亮 / 低电量模式 | 无 | 有 | 练音时手机锁屏 → 监听断掉 |
| CPU / 发热 | Mac 性能 | 手机 SoC | 长时间监听会不会掉帧、发热 |

### 关于日志

iOS 端**目前没有任何日志输出**（整个 `apps/ios/PinkVoice` 里没有 `print` / `os_log`），
所以 `devicectl --console` 起来之后是**静默的** —— 这是正常的，不是装错了。

想看内部状态，两个办法：

- **断点 + 变量**：Xcode GUI 里打断点，最直接；
- **加日志**：在 Swift 里 `print(...)` 就能从 `--console` 看到
  （`NSLog` 也能进 Console.app，但 `print` 更简单）。

Android 那边有 `VoiceEngine` 的诊断日志（见 `docs/technical-notes.md` §10），
iOS 端目前没有对等物 —— 需要的话可以照着加一份
（`pitch raw=… stable=… clarity=… rms=…` 那几行）。

---

## 5. 真机验证清单

跑一遍，确认这些都对（对应 `docs/technical-notes.md` §10）：

1. **返听**：戴耳机，点「开始监听」，说话应该立刻听到自己（30–80 ms）。
2. **音高**：持续发一个元音（a / i / u），曲线应是一条水平线，读数区显示音名 + cents。
3. **音域带**：判定边界 165 / 185 Hz；背景渐变从 160 到 190 Hz，下方蓝色 = 男声区、中间蓝 → 粉渐变、上方粉色 = 女声区；渐变带里没有「中性」文字。
4. **丢样计数**：设置面板里的诊断区已删，看 logcat 里引擎每 2 秒打的
   `latency … dropped=0` 为正常。
5. **蓝牙对齐**：戴蓝牙耳机放长音，唱一串音阶，曲线和耳朵里的起伏应当自动同步。
6. **打断测试**（真机独有）：监听中按一下锁屏键 / 拉下控制中心 / 打个电话，
   回来后 App 应该能恢复正常监听，而不是卡死或一直「仅监测」。
7. **拔耳机**：监听中拔掉耳机，顶部应切成「仅监测」且**停止返听**。

---

## 6. 常见问题

**Q：装上了但一打开就闪退？**
A：99% 是「开发者模式」没开，或者描述文件里没这台设备。
先看 `xcrun devicectl device info details --device <UDID>` 里
开发者模式的状态；再看 Xcode Organizer 里的崩溃日志。

**Q：`xcodebuild` 报找不到 `PinkVoiceCore.framework`？**
A：Kotlin 那一层没编出来。工程的构建阶段会调 Gradle 跑
`embedAndSignAppleFrameworkForXcode`；如果是手动跑 `xcodebuild`，
检查 `core/audio/build/xcode-frameworks/<配置>/iphoneos/` 下有没有产物。

**Q：Gradle 那一步特别慢 / 报 `Kotlin/Native` 编译错误？**
A：Kotlin/Native 的缓存都在仓库里（`.konan` / `.gradle-home`），别删。
第一次编真机 arm64 要几分钟，之后是增量的。

**Q：能不能用 TestFlight 的包来「调试」？**
A：能测功能，但**不能断点、不能看日志**（Release 包）。要调试就用
`./scripts/run-on-device.sh`（Debug 构建，带 `get-task-allow`，可以挂 lldb）。

**Q：免费团队（7 天证书）行不行？**
A：能，但证书 7 天一换、描述文件要自己管、设备数很少 —— 折腾。
工程已经指向付费团队 BVCK897FW3，直接用。

---

## 相关文件

- `apps/ios/project.yml` —— 工程定义（团队 ID、bundle id、deployment target 都在这）
- `scripts/run-on-device.sh` —— 一键真机调试脚本
- `scripts/release-testflight.sh` —— 发 TestFlight（**不是**调试用的）
- `docs/technical-notes.md` —— 真机踩坑与验证清单
- `docs/ios-port.md` —— iOS 版实现细节
