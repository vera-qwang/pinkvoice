import Foundation

/// XCTest 的**桩** —— 只给「本地类型检查」用，不进 App。
///
/// ## 为什么需要
///
/// `XCTest.framework` 不在 macOS SDK 里（它在 Xcode 的 Platforms 目录），
/// 所以本地没法类型检查 iOS 的测试代码。
///
/// 而测试代码恰恰是最容易调错 Kotlin API 的地方
/// —— 它们直接调 `bridge.submit(...)`、`bridge.curvePoints = ...` 这些。
///
/// ## 边界
///
/// - 桩**不**进 Xcode 工程；
/// - 断言的**签名**照抄 XCTest 的（重载关系也要对，
///   否则「参数顺序写反了」这种错误就查不出来）；
/// - 方法体一律 `fatalError` —— 本地不真的跑测试。
///
/// 真正的测试由 CI 的 `xcodebuild test` 跑（macOS runner 有完整 Xcode）。
open class XCTestCase {

    public init() {}

    public func setUp() {}
    public func tearDown() {}
}

/// 相等断言。
///
/// 重载的顺序跟 XCTest 一样：**期望在前**（消息在最后）。
public func XCTAssertEqual<T: Equatable>(_ expression1: T?, _ expression2: T?, _ message: String = "") {
    fatalError("桩：只在类型检查时存在")
}

/// 相等断言（不带可选）。
public func XCTAssertEqual<T: Equatable>(_ expression1: T, _ expression2: T, _ message: String = "") {
    fatalError("桩：只在类型检查时存在")
}

/// 相等断言（带容差）。
///
/// **容差放在最后**（跟 XCTest 一样）——
/// 这正是本项目里最容易搞错的一处：
/// JUnit4 是 `assertEquals(msg, exp, act, delta)`（消息在前），
/// kotlin.test 是 `assertEquals(exp, act, delta, msg)`（消息在后）。
public func XCTAssertEqual<T: FloatingPoint>(
    _ expression1: T,
    _ expression2: T,
    accuracy: T,
    _ message: String = ""
) {
    fatalError("桩：只在类型检查时存在")
}

/// 真值断言。
public func XCTAssertTrue(_ expression: Bool, _ message: String = "") {
    fatalError("桩：只在类型检查时存在")
}

/// 假值断言。
public func XCTAssertFalse(_ expression: Bool, _ message: String = "") {
    fatalError("桩：只在类型检查时存在")
}

/// 大于断言。
public func XCTAssertGreaterThan<T: Comparable>(_ expression1: T, _ expression2: T, _ message: String = "") {
    fatalError("桩：只在类型检查时存在")
}

/// 大于等于断言。
public func XCTAssertGreaterThanOrEqual<T: Comparable>(_ expression1: T, _ expression2: T, _ message: String = "") {
    fatalError("桩：只在类型检查时存在")
}

/// 小于断言。
public func XCTAssertLessThan<T: Comparable>(_ expression1: T, _ expression2: T, _ message: String = "") {
    fatalError("桩：只在类型检查时存在")
}

/// 空断言。
public func XCTAssertNil(_ expression: Any?, _ message: String = "") {
    fatalError("桩：只在类型检查时存在")
}

/// 非空断言。
public func XCTAssertNotNil(_ expression: Any?, _ message: String = "") {
    fatalError("桩：只在类型检查时存在")
}

/// 失败断言。
public func XCTFail(_ message: String = "") {
    fatalError("桩：只在类型检查时存在")
}

/// 解包断言（可选值不为 nil，否则测试失败）。
///
/// 签名照抄 XCTest：表达式是 **`@autoclosure`**（不抛的时候就不会算），
/// 返回值是解包后的非可选值。
public func XCTUnwrap<T>(
    _ expression: @autoclosure () throws -> T?,
    _ message: @autoclosure () -> String = "",
    file: StaticString = #filePath,
    line: UInt = #line
) throws -> T {
    fatalError("桩：只在类型检查时存在")
}
