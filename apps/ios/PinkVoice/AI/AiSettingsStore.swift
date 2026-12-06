import Foundation
import PinkVoiceKit

/// AI 设置的存储（iOS 版）。
///
/// ## 存哪儿
///
/// | 内容 | 位置 | 理由 |
/// |---|---|---|
/// | API Key | **Keychain** | 敏感数据，不能明文放 UserDefaults |
/// | 其他设置 | **UserDefaults** | 普通偏好，系统会自动备份 |
///
/// 和 Android 版对照：
/// - Android：单独一个 `SharedPreferences` 文件（`allowBackup=false`，所以不进云备份）；
/// - iOS：Keychain（`ThisDeviceOnly`，不进备份也不迁移）+ UserDefaults（其余设置）。
///
/// **承诺是一样的**：API Key 不进备份、不上传、App 卸载即消失。
///
/// ## 为什么「哪些 key 要持久化」在共享核心里
///
/// 共享核心的 [AiSettingsStore] 负责「读什么、怎么转成 [AiSettings]」，
/// 这边只负责「怎么存」。
///
/// 这样「新增设置项忘了同步持久化 key」这种漏改能在**单测里**发现 ——
/// 不然只有真机重装才看得出来。
///
/// ## 为什么 API Key 会自动路由到 Keychain
///
/// 共享核心的 [AiPrefs] 是「普通键值」接口，不区分敏感数据。
/// 所以这边的实现**认出 `api_key` 这个 key**，把它转给 Keychain ——
/// 共享核心完全不用知道 API Key 存在哪儿。
///
/// 用 `keychainAccount` 常量而不是字面量，是为了跟核心的
/// `AiSettingsStore.KEY_API_KEY` 对得上。核心那边是 `const val`，
/// Swift 侧能拿到常量值 —— 但这里用同一个字符串更直白。
/// iOS 的 [AiPrefs] 实现。
///
/// **不是 private** —— `AiConversationController` 也要用
/// （它要读同一份设置）。
final class IosPrefs: AiPrefs {

    /// UserDefaults。
    private let defaults = UserDefaults.standard

    /// API Key 在 Keychain 里的名字。
    ///
    /// 必须和共享核心的 `AiSettingsStore.KEY_API_KEY` 一致。
    private let apiKeyAccount = "api_key"

    func getString(key: String) -> String? {
        if key == apiKeyAccount {
            return KeychainStore.getString(account: apiKeyAccount)
        }
        return defaults.string(forKey: key)
    }

    func getBoolean(key: String, default defaultValue: Bool) -> Bool {
        if defaults.object(forKey: key) == nil {
            return defaultValue
        }
        return defaults.bool(forKey: key)
    }

    func edit(block: (AiPrefsEditor) -> Void) {
        let editor = IosEditor(defaults: defaults, apiKeyAccount: apiKeyAccount)
        block(editor)
        editor.commit()
    }
}

/// `AiPrefsEditor` 的 iOS 实现。
private final class IosEditor: AiPrefsEditor {

    /// UserDefaults。
    private let defaults: UserDefaults

    /// API Key 在 Keychain 里的名字。
    private let apiKeyAccount: String

    /// 待写入的字符串（nil = 删掉）。
    private var strings: [String: String?] = [:]

    /// 待写入的布尔值。
    private var booleans: [String: Bool] = [:]

    /// 待删除的 key。
    private var removals: Set<String> = []

    init(defaults: UserDefaults, apiKeyAccount: String) {
        self.defaults = defaults
        self.apiKeyAccount = apiKeyAccount
    }

    func putString(key: String, value: String?) {
        strings[key] = value
    }

    func putBoolean(key: String, value: Bool) {
        booleans[key] = value
    }

    func remove(key: String) {
        removals.insert(key)
    }

    /// 一次性写完。
    ///
    /// UserDefaults 的写入是**异步落盘**的（系统择机写），
    /// 所以这里不用等 —— App 退出会自动 flush。
    func commit() {
        for (key, value) in strings {
            if key == apiKeyAccount {
                _ = KeychainStore.setString(value, account: apiKeyAccount)
                continue
            }
            if let value {
                defaults.set(value, forKey: key)
            } else {
                defaults.removeObject(forKey: key)
            }
        }
        for (key, value) in booleans {
            defaults.set(value, forKey: key)
        }
        for key in removals {
            if key == apiKeyAccount {
                _ = KeychainStore.delete(account: apiKeyAccount)
            } else {
                defaults.removeObject(forKey: key)
            }
        }
    }
}
