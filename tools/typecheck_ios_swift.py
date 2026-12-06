#!/usr/bin/env python3
"""对 iOS 的 Swift 代码做**类型检查**（不链接）。

## 为什么要有这个

iOS 端最危险的一类错误是「**Swift 调 Kotlin 的 API 调错了**」：

- 方法名写错；
- 参数标签写错（Kotlin 的重载在 Swift 侧是不同标签的同名方法）；
- `Int` 与 `Int32` 搞混（Kotlin 的 `Int` 在 Swift 侧是 `Int32`）；
- 两个 framework 都导出同名类型（`KotlinFloatArray`）→ 歧义。

这些**只有真正编译一次**才会暴露。而「真正编译一次」需要完整 Xcode
（链接 framework 要用 `xcodebuild`）。

这个脚本用 `swiftc -typecheck` 做**纯类型检查**：
不需要链接、不需要完整 Xcode，只需要 Kotlin 生成的头文件。

## 它怎么绕过「没有 iOS SDK」

本机的 SDK 是 **macOS** 的（Command Line Tools 里只有 MacOSX.sdk），
所以有两处过不去：

1. **`import UIKit`** —— macOS 没有。
   → 给一个**只声明用到的 API** 的桩模块（`Tools/TypeCheckStubs/UIKit.swift`）。
   桩不进 Xcode 工程。
2. **`AVAudioSession` 在 macOS 上标了 unavailable**。
   → 编译时加 `-Xfrontend -disable-availability-checking`。

还有一类是**真的缺**（macOS 12.1 的 SDK 里没有 iOS 16+ 的 API），
比如 `NavigationStack`、`contentTransition`。
这些列在下面的 `IOS_ONLY` 里 —— 命中就当��是「预期的」，
不算失败，但会**列出来**（让人知道哪些没验到）。

## 工具链从哪来

有完整 Xcode 时什么都不用做（用系统的 `swiftc` + iOS SDK）。

只有 Command Line Tools 时，`swiftc` 可能不可用，或者新 CLT 的 SwiftUI
用宏而插件只在 Xcode 里（见下面 `find_toolchain` 的注释）。
这时候可以下一个独立的 Swift 工具链：

    curl -L -o swift.pkg \
      https://download.swift.org/swift-5.10.1-release/xcode/\
swift-5.10.1-RELEASE/swift-5.10.1-RELEASE-osx.pkg
    mkdir -p /tmp/swift-toolchain
    cd /tmp/swift-toolchain
    xar -xf swift.pkg
    cd swift-5.10.1-RELEASE-osx-package.pkg
    tar -xf Payload

（`xar` 和 `tar` 都在系统里，**不需要 root**。）

## 用法

    python3 tools/typecheck_ios_swift.py

需要先有 Kotlin 生成的头文件：

    ./gradlew :core:audio:linkDebugFrameworkIosSimulatorArm64 \\
              :core:ai:linkDebugFrameworkIosSimulatorArm64

（没有完整 Xcode 时这个任务会失败，但**头文件已经生成好了**。）

找不到 swiftc 就直接跳过（退出码 0）——
CI 的 macos runner 有完整 Xcode，`xcodebuild` 会做真正的检查。
"""

import os
import pathlib
import re
import shutil
import subprocess
import sys

# ---------------------------------------------------------------- iOS 专有 API
#
# 这些在 iOS 16/17 上有，macOS 12.1 的 SDK 里没有 ——
# 所以本地类型检查会报「找不到」，但**在 iOS 上是好的**。
#
# 列出它们，是为了让人知道「哪些没验到」，而不是默默跳过。
# 需要用**桩**替换的文件（真文件用到了 macOS 上不可用的 API）。
#
# 键是真文件的路径片段，值是要用的桩。
STUB_SWAPS = {
    'PinkVoice/Audio/AudioSession.swift': 'AudioSessionStub.swift',
}

IOS_ONLY = [
    'NavigationStack',        # iOS 16+
    'contentTransition',       # iOS 16+
    'numericText',             # iOS 16+
    'scrollContentBackground',  # iOS 16+
    'presentationDetents',     # iOS 16+
    'symbolEffect',            # iOS 17+
    'onChange(of:initial:_:)',  # iOS 17+
]

def declared_names(text: str) -> set[str]:
    """抽出 Swift 源码里「公开 API」的标识符集合（用来核对桩有没有过期）。"""
    names: set[str] = set()
    patterns = [
        # 静态成员：类型层面的 API
        r'^\s*static\s+(?:let|var|func)\s+(\w+)',
        # 方法（顶层或成员方法都行）
        r'^\s*(?:public\s+|internal\s+|private\s+|fileprivate\s+)?func\s+(\w+)\s*\(',
        # 枚举项
        r'^\s*case\s+(\w+)',
        # **顶层**的 let/var（缩进的���局部变量不算 API）
        r'^(?:public\s+|internal\s+)?(?:let|var)\s+(\w+)\s*:',
    ]
    for pat in patterns:
        for m in re.finditer(pat, text, re.M):
            names.add(m.group(1))
    return names


def check_stub_drift(stubs_dir: pathlib.Path, ios_dir: pathlib.Path) -> list[str]:
    """核对桩和真文件的公开 API 是否一致。

    桩是为了本地类型检查临时顶替真文件的 ——
    如果真文件加了 API 而桩没跟上，本地检查就会**骗人**
    （「类型检查通过」但真文件其实用了一个不存在的方法）。

    所以这里比对两边的标识符集合。
    """
    problems: list[str] = []

    # XCTest 桩：测试里用到的每个 XCT* 函数，桩里都得有。
    stub = stubs_dir / 'XCTestStub.swift'
    tests_dir = ios_dir / 'PinkVoiceTests'
    if stub.exists() and tests_dir.exists():
        stub_names = set(re.findall(r'\bfunc\s+(XCT\w+)', stub.read_text(encoding='utf-8')))
        used: set[str] = set()
        for t in tests_dir.rglob('*.swift'):
            # 只看**调用**（XCTAssert… 那种），不看类型名（XCTestCase）
            used |= set(re.findall(r'\b(XCTAssert\w+|XCTFail|XCTUnwrap)', t.read_text(encoding='utf-8')))
        missing = sorted(used - stub_names)
        if missing:
            problems.append(
                f'测试里用到但桩里没有的断言：{", ".join(missing)}\n'
                f'    → 更新 XCTestStub.swift（否则本地类型检查会骗人）'
            )

    for real_rel, stub_name in STUB_SWAPS.items():
        real = ios_dir / real_rel
        stub = stubs_dir / stub_name
        if not real.exists() or not stub.exists():
            continue
        real_names = declared_names(real.read_text(encoding='utf-8'))
        stub_names = declared_names(stub.read_text(encoding='utf-8'))
        missing = sorted(real_names - stub_names)
        if missing:
            problems.append(
                f'{real_rel} 的这些 API 桩里没有：{", ".join(missing)}\n'
                f'    → 更新 {stub.name}（否则本地类型检查会骗人）'
            )
    return problems


# ---------------------------------------------------------------- 工具链定位
#
# ## 编译器必须和 SDK **配对**
#
# 这不是随便找两个就能拼的：
#   - 新编译器 + 旧 SDK → "this SDK is not supported by the compiler"
#   - 旧编译器 + 新 SDK → Swift interface 解析不了（`expected ',' separator`）
#
# 所以这里给几组**候选组合**，逐个**真的试一遍**（编译一个空文件），
# 第一组能用的就用。
#
# 和「别骗自己」那条一致：不问「装了没」，只问「能不能跑」。

PROBE_SOURCE = "import Foundation\nprint(1)\n"


def _probe(swiftc: str, sdk: str, cache: pathlib.Path,
           target: str | None = None) -> bool:
    """试一下这个组合能不能编译一个空文件。"""
    import tempfile

    with tempfile.NamedTemporaryFile('w', suffix='.swift', delete=False) as f:
        f.write(PROBE_SOURCE)
        path = f.name
    cmd = [swiftc, '-typecheck', '-sdk', sdk, path,
           '-module-cache-path', str(cache)]
    if target:
        cmd += ['-target', target]
    try:
        r = subprocess.run(cmd, capture_output=True, text=True, timeout=180)
        return r.returncode == 0
    except (OSError, subprocess.SubprocessError):
        return False
    finally:
        pathlib.Path(path).unlink(missing_ok=True)


def find_toolchain(cache: pathlib.Path) -> tuple[str, str, str | None] | None:
    """找一组能用的 (swiftc, sdk, target)。

    ## 首选：真正的 iOS 模拟器 SDK

    有完整 Xcode 时 `xcrun --sdk iphonesimulator --show-sdk-path` 给的是
    **真的 iOS SDK** —— 这时候：
    - 不用桩（UIKit / AVAudioSession 都是真的）；
    - **不能用** `-disable-availability-checking`。

    ## 为什么「不能用」很重要

    那个开关会连带把 `unavailable` 的诊断一起关掉 ——
    比如 Kotlin data class 的 `init()` 是标了 `unavailable` 的，
    关掉检查之后 `Foo()` 就能通过类型检查，**真编译却会失败**。

    本工具之前就因为这个报过一次假绿。现在有 iOS SDK 就绝不用那个开关。
    """
    # ---- 首选：iOS 模拟器 SDK ----
    try:
        r = subprocess.run(
            ['xcrun', '--sdk', 'iphonesimulator', '--show-sdk-path'],
            capture_output=True, text=True, timeout=60,
        )
        ios_sdk = r.stdout.strip()
    except (OSError, subprocess.SubprocessError):
        ios_sdk = ''

    system_swiftc = shutil.which('swiftc') or '/usr/bin/swiftc'
    if ios_sdk and pathlib.Path(ios_sdk).exists():
        target = 'arm64-apple-ios17.0-simulator'
        if _probe(system_swiftc, ios_sdk, cache, target):
            return system_swiftc, ios_sdk, target

    # ---- 兜底：macOS SDK + 桩 ----
    # xcrun 报的 SDK 最可信（有 Xcode 时就是 iOS SDK）
    sdk_candidates: list[str] = []
    try:
        out = subprocess.run(
            ['xcrun', '--show-sdk-path'],
            capture_output=True, text=True, timeout=60,
        )
        if out.returncode == 0 and out.stdout.strip():
            sdk_candidates.append(out.stdout.strip())
    except (OSError, subprocess.SubprocessError):
        pass

    sdk_root = pathlib.Path('/Library/Developer/CommandLineTools/SDKs')
    if sdk_root.exists():
        # MacOSX.sdk 通常是指向最新 SDK 的软链，放前面
        generic = sdk_root / 'MacOSX.sdk'
        if generic.exists():
            sdk_candidates.append(str(generic))
        # 其余按版本倒序（新的在前）
        for d in sorted(sdk_root.glob('MacOSX*.sdk'), reverse=True):
            s = str(d)
            if s not in sdk_candidates:
                sdk_candidates.append(s)

    swiftc_candidates: list[str] = []
    which = shutil.which('swiftc')
    if which:
        swiftc_candidates.append(which)
    for c in ('/usr/bin/swiftc',
              '/tmp/swift-toolchain/usr/bin/swiftc'):
        if c not in swiftc_candidates and pathlib.Path(c).exists():
            swiftc_candidates.append(c)

    # ## 为什么旧工具链排前面（仅限 macOS SDK 的情况）
    #
    # 新的 Command Line Tools（Swift 6.x）里，SwiftUI 的 `@State` 是**宏**，
    # 而 `SwiftUIMacros` 插件只在**完整 Xcode** 里，CLT 只带
    # `libSwiftMacros` / `libObservationMacros`。
    #
    # 于是用新 CLT + 新 SDK 检查时，所有 `@State` 都会报
    #   "external macro implementation type 'SwiftUIMacros.StateMacro'
    #    could not be found"
    # —— 那不是我们代码的问题，是工具链不全。
    #
    # 而 Swift 5.10 的 SDK 里 `@State` 还是普通属性包装器，
    # 不需要插件，整套 SwiftUI 都能检查。
    #
    # 所以 macOS 的情况下**先用旧的**（覆盖更全），新的作为兜底。
    #
    # （CI 上有完整 Xcode，走的是 iOS SDK 那条路，不受这个影响。）
    old_swiftc = '/tmp/swift-toolchain/usr/bin/swiftc'
    old_sdk = '/Library/Developer/CommandLineTools/SDKs/MacOSX12.1.sdk'
    if pathlib.Path(old_swiftc).exists() and pathlib.Path(old_sdk).exists():
        if _probe(old_swiftc, old_sdk, cache):
            return old_swiftc, old_sdk, None

    for swiftc in swiftc_candidates:
        for sdk in sdk_candidates:
            if _probe(swiftc, sdk, cache):
                return swiftc, sdk, None

    return None


# ---------------------------------------------------------------- 主流程

def main() -> int:
    root = pathlib.Path(__file__).resolve().parent.parent
    ios_dir = root / 'apps' / 'ios'

    cache = root / '.build-cache' / 'swift'
    cache.mkdir(parents=True, exist_ok=True)

    toolchain = find_toolchain(cache)
    if not toolchain:
        print('找不到能用的 (swiftc, SDK) 组合 —— 跳过类型检查')
        print('（CI 的 macos runner 有完整 Xcode，xcodebuild 会做真正的检查）')
        return 0
    swiftc, sdk, target = toolchain

    # 这个 SDK 是 iOS 的还是 macOS 的？
    #
    # - macOS SDK（本地没有 Xcode 时的情况）：UIKit / AVAudioSession 用不了，
    #   要上桩，还要关掉可用性检查；
    # - iOS SDK（CI 有完整 Xcode）：什么都不用改，直接真刀真枪检查。
    is_ios_sdk = 'iPhone' in sdk or 'iOS' in sdk or 'iOSSupport' in sdk
    if target:
        is_ios_sdk = True

    # Kotlin 生成的 framework —— **只有一个**。
    #
    # `PinkVoiceKit` 由 core/ai 产出，但 `export` 了 core/audio，
    # 所以音频核心的 API 也在里面。App 就只链接它。
    #
    # 类型检查要按**同样的一套**来做，否则「检查通过」不代表 App 能链上。
    # （core/audio 自己也有个 PinkVoiceCore.framework，但那是给它单测用的；
    #  App 链两个会让 Kotlin 运行时初始化两次 —— 一启动就 SIGABRT。）
    fw_dir = root / 'core' / 'ai' / 'build' / 'bin' / 'iosSimulatorArm64' / 'debugFramework'
    if not fw_dir.exists():
        print(f'找不到 {fw_dir}')
        print('先跑：')
        print('  ./gradlew :core:ai:linkDebugFrameworkIosSimulatorArm64')
        print('（没有完整 Xcode 时这个任务会失败，但**头文件已经生成好了**）')
        return 2
    fw_dirs = [str(fw_dir)]

    stubs = root / '.build-cache' / 'stubs'
    cache.mkdir(parents=True, exist_ok=True)
    stubs.mkdir(parents=True, exist_ok=True)

    # UIKit 桩（只在 SDK 里没有 UIKit 时才需要）
    stub_module = stubs / 'UIKit.swiftmodule'
    sdk_has_uikit = any(
        (pathlib.Path(sdk) / 'System' / 'iOSSupport').exists()
        or 'iPhone' in sdk
        or 'iOS' in sdk
        for _ in [0]
    )
    # AVAudioApplication 的桩：它在一个**别的文件**里（PinkVoiceModel），
    # 不能整文件替换 —— 所以直接把桩的源文件加进编译单元。
    extra_sources: list[pathlib.Path] = []
    av_stub = ios_dir / 'Tools' / 'TypeCheckStubs' / 'AVAudioApplicationStub.swift'
    if av_stub.exists() and not is_ios_sdk:
        extra_sources.append(av_stub)

    # 桩模块：UIKit（macOS 没有）、XCTest（不在 SDK 里）
    #
    # iOS SDK 下 UIKit 是真的，但 **XCTest 仍然不在 SDK 里**
    # （它在 Xcode 的 Platforms 目录），所以 XCTest 桩两边都要。
    # XCTest 不随 SDK 发布（它在 Xcode 的 Platforms 目录里）——
    # 有 Xcode 时从那里拿**真的** XCTest，没有时用桩。
    platform = pathlib.Path(
        '/Applications/Xcode.app/Contents/Developer/Platforms/iPhoneSimulator.platform'
    )
    xctest_fw = platform / 'Developer/Library/Frameworks'
    # XCTest 是**两半**：
    # - ObjC 部分在 `Developer/Library/Frameworks/XCTest.framework`
    #   （只有 module.modulemap）；
    # - Swift 的断言（`XCTAssert*`）在 Swift overlay 里，位于
    #   `Developer/usr/lib/XCTest.swiftmodule`。
    #
    # 只给前者的话 `import XCTest` 能过，但 `XCTAssertEqual` 找不到 ——
    # 踩过一次。
    xctest_overlay = platform / 'Developer/usr/lib'
    use_real_xctest = (
        is_ios_sdk
        and (xctest_fw / 'XCTest.framework').exists()
        and (xctest_overlay / 'XCTest.swiftmodule').exists()
    )

    stub_modules: list[tuple[str, str]] = []
    if not use_real_xctest:
        stub_modules.append(('XCTest', 'XCTestStub.swift'))
    if not is_ios_sdk:
        stub_modules.append(('UIKit', 'UIKit.swift'))
    # 桩模块是用**某个版本**的 swiftc 编的 ——
    # 编译器版本一变（这台机器上换过三回），旧模块就导不进来：
    #   "module compiled with Swift 5.10.1 cannot be imported by
    #    the Swift 6.4.2 compiler"
    #
    # 所以记一下用哪个工具链编的，变了就全部重编。
    toolchain_stamp = stubs / '.built-with'
    stamp = f'{swiftc}\n'
    try:
        r = subprocess.run([swiftc, '--version'], capture_output=True, text=True, timeout=60)
        stamp += r.stdout + r.stderr
    except (OSError, subprocess.SubprocessError):
        pass

    # 没有记录 = 不知道是谁编的 = 当作过期（宁可重编一次）
    if not toolchain_stamp.exists() or toolchain_stamp.read_text() != stamp:
        for f in stubs.glob('*'):
            f.unlink()
    toolchain_stamp.write_text(stamp)

    for module_name, stub_file in stub_modules:
        mod = stubs / f'{module_name}.swiftmodule'
        stub_src = ios_dir / 'Tools' / 'TypeCheckStubs' / stub_file
        if not stub_src.exists():
            continue
        # 桩改了也要**重建** —— 不然模块缓存里还是旧的，工具就会拿旧桩去检查，骗人。
        if mod.exists() and mod.stat().st_mtime >= stub_src.stat().st_mtime:
            continue
        if mod.exists():
            for f in stubs.glob(f'{module_name}.*'):
                f.unlink()
        cmd = [
            swiftc, '-emit-module', '-module-name', module_name,
            '-sdk', sdk,
            '-emit-module-path', str(mod),
            str(stub_src),
            '-module-cache-path', str(cache),
        ]
        # 桩模块也要编到**同一个 target** ——
        # 不然用 iOS SDK 时它会按 macOS 编，报
        # "unable to load standard library for target ..."
        if target:
            cmd += ['-target', target]
        r = subprocess.run(cmd, capture_output=True, text=True)
        if r.returncode != 0:
            print(f'{module_name} 桩编译失败：')
            print(r.stderr[:2000])
            return 2

    if not is_ios_sdk:
        # 桩有没有过期？
        drift = check_stub_drift(ios_dir / 'Tools' / 'TypeCheckStubs', ios_dir)
        if drift:
            print('桩和真文件的 API 对不上：')
            for d in drift:
                print('  ', d)
            return 1

    # 组装要检查的文件：用桩替换掉用不了 macOS API 的真文件。
    sources: list[pathlib.Path] = []
    stub_dir = ios_dir / 'Tools' / 'TypeCheckStubs'
    for src in sorted((ios_dir / 'PinkVoice').rglob('*.swift')):
        rel = src.relative_to(ios_dir).as_posix()
        stub_name = STUB_SWAPS.get(rel) if not is_ios_sdk else None
        if stub_name:
            stub_src = stub_dir / stub_name
            if not stub_src.exists():
                print(f'找不到桩：{stub_src}')
                return 2
            sources.append(stub_src)
            print(f'用桩替换：{rel} → {stub_name}')
        else:
            sources.append(src)

    # 测试也要检查 —— 它们直接调 Kotlin 的 API，
    # 是最容易调错的地方。
    test_sources = sorted((ios_dir / 'PinkVoiceTests').rglob('*.swift'))
    sources += test_sources
    sources += extra_sources

    if not sources:
        print(f'{ios_dir / "PinkVoice"} 下没有 Swift 源文件')
        return 2

    cmd = [
        swiftc, '-typecheck',
        '-sdk', sdk,
        '-module-cache-path', str(cache),
    ]
    if target:
        cmd += ['-target', target]
    if not is_ios_sdk:
        # **只在没有 iOS SDK 时**才关可用性检查 ——
        # 它会连带关掉 `unavailable` 诊断，那会藏真 bug（踩过）。
        cmd += ['-Xfrontend', '-disable-availability-checking']
    if stub_module.exists():
        cmd += ['-I', str(stubs)]
    if use_real_xctest:
        cmd += ['-F', str(xctest_fw), '-I', str(xctest_overlay)]
    # SwiftUI 的宏插件（`@State` 等）要显式给路径。
    #
    # 不给的话 Swift 会去 `iPhoneOS.platform/.../swift-plugin-server` 拿，
    # 在某些环境里报 "produced malformed response" ——
    # 这台机器上就是这样（连 xcodebuild 也一样）。
    #
    # 显式指到宏插件所在的目录之后就好了。
    plugin_dir = pathlib.Path(
        '/Applications/Xcode.app/Contents/Developer/Platforms/'
        'iPhoneOS.platform/Developer/usr/lib/swift/host/plugins'
    )
    if plugin_dir.exists():
        cmd += ['-plugin-path', str(plugin_dir)]
    cmd += ['-F', fw_dirs[0]]
    if len(fw_dirs) > 1:
        cmd += ['-F', fw_dirs[1]]
    cmd += [str(s) for s in sources]

    print(f'用 {swiftc}（SDK：{sdk}）')
    print(f'检查 {len(sources)} 个 Swift 文件\n')

    r = subprocess.run(cmd, capture_output=True, text=True)
    out = r.stdout + r.stderr

    errors = [
        line for line in out.split('\n')
        if ': error:' in line
    ]
    # 「error: fatalError」是编译器在前面有错时的收尾，不是真错误
    errors = [e for e in errors if 'fatalError' not in e]

    # **退出码也要看** —— 编译器可能因为别的原因失败（找不到模块、
    # 工具链坏了），而那时候 stderr 里可能一行 "error:" 都没有。
    # 只看错误行就会漏掉这种情况，报一个「通过」的假绿。
    if r.returncode != 0 and not errors:
        print('编译器退出码非零，但没匹配到错误行 —— 原样输出：')
        print(out[:4000])
        return 1

    real = []
    skipped = []
    for e in errors:
        if any(api in e for api in IOS_ONLY):
            skipped.append(e)
        else:
            real.append(e)

    if skipped:
        print(f'—— 以下 {len(skipped)} 处是 iOS 专有 API（macOS SDK 里没有），跳过 ——')
        for e in skipped:
            print('  ', e.strip())
        print()

    if real:
        print(f'—— {len(real)} 处真错误 ——')
        for e in real:
            print('  ', e.strip())
        return 1

    print('Swift 侧类型检查通过')
    return 0


if __name__ == '__main__':
    sys.exit(main())
