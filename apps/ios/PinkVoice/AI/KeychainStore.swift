import Foundation
import Security

/// Keychain 存取。
///
/// ## 为什么 API Key 必须放 Keychain
///
/// iOS 上把敏感数据放 `UserDefaults` 是**明文**的 ——
/// 备份、越狱、截图辅助工具都可能读到。
///
/// Keychain 有几个关键属性：
/// - `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly` ——
///   设备解锁后可用，**且不参与备份、不迁移到新设备**；
/// - 不出现在 iCloud 钥匙串（用户换设备不会同步过去）。
///
/// 对应 Android 那边的承诺（API Key 存在应用私有目录、不参与云备份）——
/// 平台不同，机制不同，**承诺是一样的**。
///
/// ## 为什么要额外加一道「设备自锁」检查
///
/// `AfterFirstUnlock` 的意思是「设备解锁过一次之后，后台也能读」。
/// 对我们来说这够用 —— 但如果用户设置了自动锁定，我们仍然只在
/// App 处于前台时读 Key，不在后台读。
struct KeychainStore {

    /// 服务的名字（同一个 App 里的条目靠它分组）。
    static let service = "com.vera.pinkvoice.ai"

    /// 存一个字符串。
    ///
    /// - Parameters:
    ///   - value: 要存的值（nil = 删掉）
    ///   - account: 条目的名字（比如 "api_key"）
    /// - Returns: 成功返回 true。
    static func setString(_ value: String?, account: String) -> Bool {
        // 先删掉旧的 —— 免得「更新」变成「追加一条」。
        SecItemDelete(baseQuery(account: account) as CFDictionary)

        guard let value, !value.isEmpty else {
            return true
        }

        var query = baseQuery(account: account)
        query[kSecValueData as String] = Data(value.utf8)
        query[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly

        let status = SecItemAdd(query as CFDictionary, nil)
        return status == errSecSuccess
    }

    /// 读一个字符串。
    static func getString(account: String) -> String? {
        var query = baseQuery(account: account)
        query[kSecReturnData as String] = true
        query[kSecMatchLimit as String] = kSecMatchLimitOne

        var result: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        guard status == errSecSuccess,
              let data = result as? Data,
              let text = String(data: data, encoding: .utf8) else {
            return nil
        }
        return text
    }

    /// 删掉一个条目。
    static func delete(account: String) -> Bool {
        let status = SecItemDelete(baseQuery(account: account) as CFDictionary)
        return status == errSecSuccess || status == errSecItemNotFound
    }

    /// 查询的公共部分。
    private static func baseQuery(account: String) -> [String: Any] {
        [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
        ]
    }
}
