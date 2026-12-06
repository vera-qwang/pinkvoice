#!/usr/bin/env python3
"""校验 Swift 代码里对 Kotlin API 的调用是否**真的存在**。

## 为什么需要这个

Kotlin/Native 导出的 ObjC 头文件（`PinkVoiceCore.h` / `PinkVoiceAI.h`）
里带着 `swift_name(...)` 注解 —— 那就是 Swift 侧看到的名字。

Swift 调 Kotlin 的 API 时，**方法名、参数标签、枚举大小写**
只要错一个，编译就炸 —— 但**只有真正链接一次才会炸**。

本机没有完整 Xcode（只有 Command Line Tools），
所以「Swift ↔ Kotlin 的互操作」在本地是**验证不了**的：
`swiftc -parse` 只能查语法，查不了「这个方法存不存在」。

这个脚本补上这一块：

1. 解析 Kotlin 生成的头文件，抽出每个类型的 Swift 可见成员
   （方法名、参数标签、属性、枚举项）；
2. 在 Swift 源码里**推断局部变量的类型**（`let x = Foo(...)`、
   `let x: Foo`、函数参数），然后检查 `x.成员` 是不是真的存在；
3. 报告对不上的地方。

## 覆盖不到的（说清楚比假装覆盖更值钱）

- 成员**参数标签**对不对 —— 只查了成员名，没查调用时的标签；
- 泛型、协议一致性；
- SwiftUI / AVFoundation 这些**系统框架**的用法（跟本脚本无关）。

参数标签那一条值得单独说：Kotlin 的重载在 Swift 侧会变成
`foo(a:b:)`、`foo(a:c:)` 这样的不同标签，标签写错编译就报错。
本脚本查不出来 —— 但**链接前的编译**一定查得出来，
所以 CI 的 `xcodebuild build` 那一步是这个的最后一道闸。

## 用法

    python3 tools/check_kotlin_interop.py

默认扫 `apps/ios/`，头文件从 `core/*/build/bin/iosSimulatorArm64/debugFramework`
找（要先跑过 `linkDebugFrameworkIosSimulatorArm64` —— 那个任务即使最后
因为没有 Xcode 失败，**头文件也已经生成好了**）。
"""

import pathlib
import re
import sys

# ---------------------------------------------------------------- 头文件解析

# ObjC 的 @interface **没有花括号** —— 声明体到 @end 结束。
# 前缀每个 framework 不一样（PVC / PVAI / …），所以不写死。
RE_INTERFACE = re.compile(
    r'(?:__attribute__\(\(swift_name\("(?P<swift_name>[^"]+)"\)\)\)\s*)?'
    r'@interface\s+(?P<objc>\w+)\s*(?:<[^>]*>)?\s*(?:\([^)]*\))?\s*'
    r':\s*(?P<parent>[^\n]+)'
)

# 方法：`- (type)foo __attribute__((swift_name("m(a:b:)")))`
RE_METHOD = re.compile(
    r'^[-+]\s*\([^)]*\)\s*(?P<name>[A-Za-z_]\w*)'
    r'.*?swift_name\("(?P<swift>[^"]+)"\)',
    re.M,
)

# 属性：`@property [attrs] TYPE name [__attribute__((swift_name("name")))];`
#
# TYPE 可能是标量（`int32_t`）也可能是指针（`NSString *`），
# 所以不能只匹配带 `*` 的那种。
RE_PROPERTY = re.compile(
    r'@property\s*(?:\([^)]*\))?\s*(?P<decl>[^;]+);'
)
RE_PROP_SWIFT_NAME = re.compile(r'swift_name\("(?P<swift>[^"]+)"\)')
RE_PROP_TRAILING_NAME = re.compile(r'(?P<name>[A-Za-z_]\w*)\s*$')

RE_PROTOCOL = re.compile(
    r'(?:__attribute__\(\(swift_name\("(?P<swift>[^"]+)"\)\)\)\s*)?'
    r'@protocol\s+(?P<objc>\w+)',
)


def parse_header(path: pathlib.Path) -> tuple[dict[str, set[str]], set[str]]:
    """返回 (类型名 → 成员集合, 协议名集合)。"""
    src = path.read_text(encoding='utf-8')
    types: dict[str, set[str]] = {}
    protocols: set[str] = set()
    # 方法名 → 它所有重载的参数标签组合（跨类型合并：
    # Kotlin 的同名方法在不同类型上标签通常一样，合并能少报误报）
    all_overloads: dict[str, set[tuple[str, ...]]] = {}

    for m in RE_PROTOCOL.finditer(src):
        protocols.add(m.group('swift') or m.group('objc'))

    for m in RE_INTERFACE.finditer(src):
        swift_name = m.group('swift_name') or m.group('objc')
        end = src.find('@end', m.end())
        if end == -1:
            end = len(src)
        body = src[m.end():end]

        members: set[str] = set()
        overloads: dict[str, set[tuple[str, ...]]] = {}

        for mm in RE_METHOD.finditer(body):
            swift = mm.group('swift')
            # swift_name("m(a:b:)") → 成员名是 "m"，完整的调用是 "m(a:b:)"
            base = swift.split('(')[0]
            members.add(base)
            members.add(swift)

            # 记下这个重载的参数标签 —— Swift 侧调用时标签必须一模一样。
            if '(' in swift:
                # swift_name("m(a:b:)") 的括号里是**参数标签**，冒号分隔、
                # 末尾多一个冒号：["a", "b"]。
                inside = swift[swift.index('(') + 1:-1]
                label_tuple = tuple(t for t in inside.split(':') if t)
                overloads.setdefault(base, set()).add(label_tuple)

        for pm in RE_PROPERTY.finditer(body):
            decl = pm.group('decl')
            # 属性自己的 swift_name（在属性的最后，紧跟类型和名字）
            #
            # **别叫它 swift_name** —— 那会把外层的「类型名」变量覆盖掉，
            # 导致有属性的类型注册到错误的键下面（踩过一次）。
            swift_m = RE_PROP_SWIFT_NAME.search(decl)
            prop_swift = swift_m.group('swift') if swift_m else None
            if prop_swift:
                decl = decl[:swift_m.start()]
            # 名字是类型后面的最后一个标识符
            name_m = RE_PROP_TRAILING_NAME.search(decl.rstrip())
            if name_m:
                members.add(name_m.group('name'))
            if prop_swift:
                members.add(prop_swift)

        types[swift_name] = members
        for base, labels_set in overloads.items():
            all_overloads.setdefault(base, set()).update(labels_set)

    return types, protocols, all_overloads


# ---------------------------------------------------------------- Swift 扫描

# Swift 里声明的类型（会遮蔽同名的 Kotlin 类型）
RE_SWIFT_DECL = re.compile(
    r'\b(?:class|struct|enum|protocol|extension)\s+([A-Z]\w*)'
)

# `let x = Foo(...)` / `var x = Foo.shared`
RE_DECL_INIT = re.compile(
    r'\b(?:let|var)\s+([a-z_]\w*)\s*(?::\s*([A-Z]\w*))?\s*=\s*([A-Z]\w*)'
    r'(?:\.shared)?\s*\('
)

# `let x: Foo = ...` / `var x: Foo { ... }`（计算属性也要算）
RE_DECL_TYPED = re.compile(
    r'\b(?:let|var)\s+([a-z_]\w*)\s*:\s*([A-Z]\w*)\b'
)

# 函数参数：`func f(x: Foo, y: Bar)`
RE_FUNC_PARAM = re.compile(
    r'func\s+\w+\s*\(([^)]*)\)',
    re.S,
)

# `x.member`
RE_MEMBER = re.compile(r'\b([a-z_]\w*)\.([a-zA-Z_]\w*)')

# `extension KotlinType { ... }` —— Swift 侧给 Kotlin 类型加的成员
#
# 用括号配对来找扩展体（正则的 `[^}]*` 遇到嵌套的函数体就废了）。
RE_EXTENSION_START = re.compile(r'\bextension\s+([A-Z]\w*[\w.]*)\s*\{')
RE_EXT_MEMBER = re.compile(
    r'\b(?:static\s+)?(?:func|var|let)\s+(\w+)'
)

# `Foo.member`（静态成员）
RE_STATIC_MEMBER = re.compile(r'\b([A-Z]\w*)\.([a-zA-Z_]\w*)')


def collect_bindings(
    text: str,
    kotlin_types: set[str],
) -> tuple[dict[str, str], set[str]]:
    """从 Swift 源码里推断「变量名 → Kotlin 类型」。

    返回 (绑定, 明确排除的名字)。

    ## 为什么要「排除」

    同一个名字可能既是 Kotlin 的类型、又是某个局部变量：

    ```swift
    private var session: QwenSession?     // Kotlin 的
    func connect() {
        let session = URLSession(...)     // 局部的，遮住了上面那个
        session.webSocketTask(...)        // 这是 URLSession 的方法
    }
    ```

    只按名字匹配就会把后者当成 Kotlin 的调用 —— 误报。

    所以：**局部变量优先**。
    如果一个名字在某处被绑定成**非** Kotlin 类型，
    就整体排除这个名字 —— 宁可漏查，不可误报
    （误报会让人不再信任这个工具）。
    """
    bindings: dict[str, str] = {}
    excluded: set[str] = set()

    # 1) 局部初始化：`let x = Foo(...)`
    for m in RE_DECL_INIT.finditer(text):
        name, declared, ctor = m.group(1), m.group(2), m.group(3)
        type_name = declared or ctor
        if type_name in kotlin_types:
            bindings[name] = type_name
        else:
            # 明确是别的类型 —— 排除这个名字
            excluded.add(name)

    # 2) 类型标注：`let x: Foo` / `var x: Foo { ... }`
    for m in RE_DECL_TYPED.finditer(text):
        name, type_name = m.group(1), m.group(2)
        if type_name in kotlin_types:
            bindings.setdefault(name, type_name)
        else:
            excluded.add(name)

    # 3) 函数参数
    for m in RE_FUNC_PARAM.finditer(text):
        for param in m.group(1).split(','):
            parts = param.split(':')
            if len(parts) >= 2:
                name = parts[0].strip().split(' ')[0]
                type_name = parts[1].strip()
                if type_name in kotlin_types:
                    bindings.setdefault(name, type_name)
                else:
                    excluded.add(name)

    for name in excluded:
        bindings.pop(name, None)

    return bindings, excluded


def split_call_args(src: str, open_paren: int) -> tuple[list[str], int]:
    """从 open_paren（'(' 的位置）开始，返回 (参数列表, 结束 ')' 的位置)。

    要跳过嵌套的括号、字符串字面量、注释。
    """
    depth = 0
    args: list[str] = []
    cur: list[str] = []
    i = open_paren
    n = len(src)
    while i < n:
        c = src[i]
        if c == '"':
            cur.append(c)
            i += 1
            while i < n:
                if src[i] == '\\':
                    cur.append(src[i:i + 2])
                    i += 2
                    continue
                if src[i] == '"':
                    cur.append('"')
                    i += 1
                    break
                cur.append(src[i])
                i += 1
            continue
        if c == '(':
            depth += 1
            if depth > 1:
                cur.append(c)
            i += 1
            continue
        if c == ')':
            depth -= 1
            if depth == 0:
                args.append(''.join(cur).strip())
                return args, i
            cur.append(c)
            i += 1
            continue
        if c == ',' and depth == 1:
            args.append(''.join(cur).strip())
            cur = []
            i += 1
            continue
        cur.append(c)
        i += 1
    raise ValueError('括号没闭合')


RE_ARG_LABEL = re.compile(r'^\s*([A-Za-z_]\w*)\s*:')


def collect_extensions(text: str, kotlin_types: set[str]) -> dict[str, set[str]]:
    """收集 Swift 里对 Kotlin 类型的扩展成员。

    用括号配对找扩展体 —— 函数体里还有花括号，正则匹配不了。
    """
    out: dict[str, set[str]] = {}
    for m in RE_EXTENSION_START.finditer(text):
        type_name = m.group(1)
        if type_name not in kotlin_types:
            continue
        # 从 '{' 开始配对
        depth = 0
        i = m.end() - 1
        start = i + 1
        while i < len(text):
            if text[i] == '{':
                depth += 1
            elif text[i] == '}':
                depth -= 1
                if depth == 0:
                    break
            i += 1
        body = text[start:i]
        members = set(RE_EXT_MEMBER.findall(body))
        out.setdefault(type_name, set()).update(members)
    return out


def call_labels(text: str, open_paren: int) -> list[str] | None:
    """取一次调用的参数标签（`f(a: 1, b: 2)` → ["a", "b"]）。

    没有参数、或参数里没有标签（比如全 positional）就返回 None ——
    那种情况没法跟 Kotlin 的标签表对照。
    """
    try:
        args, _ = split_call_args(text, open_paren)
    except ValueError:
        return None
    labels: list[str] = []
    for arg in args:
        if not arg:
            continue
        m = RE_ARG_LABEL.match(arg)
        if not m:
            # 有 positional 参数 —— 标签表对不上，跳过
            return None
        labels.append(m.group(1))
    return labels or None


def check(
    swift_sources: list[pathlib.Path],
    kotlin_types: dict[str, set[str]],
    kotlin_overloads: dict[str, set[tuple[str, ...]]] | None = None,
) -> list[str]:
    problems: list[str] = []
    kotlin_type_names = set(kotlin_types)
    kotlin_overloads = kotlin_overloads or {}

    # 先**全局**扫一遍 Swift 里对 Kotlin 类型的扩展 ——
    # 扩展可能写在另一个文件里（比如 KotlinDataClasses.swift 给
    # ChatState 加 initial(...)，而调用点在 AiConversationController.swift）。
    swift_extensions: dict[str, set[str]] = {}
    for p in swift_sources:
        for type_name, members in collect_extensions(
            p.read_text(encoding='utf-8'), kotlin_type_names
        ).items():
            swift_extensions.setdefault(type_name, set()).update(members)

    for p in swift_sources:
        text = p.read_text(encoding='utf-8')
        shadowed = {
            m.group(1) for m in RE_SWIFT_DECL.finditer(text)
        }
        bindings, excluded = collect_bindings(text, kotlin_type_names)


        for lineno, line in enumerate(text.split('\n'), 1):
            stripped = line.strip()
            if stripped.startswith('//') or stripped.startswith('*'):
                continue

            # 静态成员：Type.member
            for m in RE_STATIC_MEMBER.finditer(line):
                type_name, member = m.group(1), m.group(2)
                if type_name not in kotlin_types:
                    continue
                if type_name in shadowed:
                    continue
                # 嵌套类型：Kotlin 的 sealed class 子类在 Swift 侧是
                # `Outer.Inner`，头文件里它是**另一个** @interface
                # （swift_name 是 "Outer.Inner"）。
                if f'{type_name}.{member}' in kotlin_types:
                    continue
                if member in swift_extensions.get(type_name, set()):
                    continue
                members = kotlin_types[type_name]
                if member in members or f'{type_name}.{member}' in members:
                    continue
                problems.append(
                    f'{p}:{lineno}: {type_name}.{member} —— Kotlin 那边没有这个成员'
                )

            # 实例成员：x.member（x 的类型要能推断出来）
            for m in RE_MEMBER.finditer(line):
                var_name, member = m.group(1), m.group(2)
                if var_name in excluded:
                    continue
                type_name = bindings.get(var_name)
                if type_name is None:
                    continue
                members = kotlin_types.get(type_name)
                if not members:
                    continue
                if member in members or f'{type_name}.{member}' in members:
                    # 成员在，但**参数标签**可能不对 ——
                    # Kotlin 的重载在 Swift 侧是不同标签的同名方法，
                    # 标签写错编译就报错。
                    if kotlin_overloads and member in kotlin_overloads:
                        # 找成员名后面的 '(' —— 那是调用点。
                        # （属性访问没有 '('，那就没什么标签可查。）
                        #
                        # 注意：m 是**逐行**匹配的，偏移量是行内的 ——
                        # 所以要在 line 里找，不能在 text 里找。
                        j = m.end()
                        while j < len(line) and line[j] in ' \t':
                            j += 1
                        if j < len(line) and line[j] == '(':
                            labels = call_labels(line, j)
                        else:
                            labels = None
                        if labels is not None:
                            known = kotlin_overloads[member]
                            if labels and tuple(labels) not in known:
                                problems.append(
                                    f'{p}:{lineno}: {var_name}.{member}'
                                    f'({"、".join(labels)}) —— Kotlin 那边没有这个参数组合；'
                                    f'有的是：{ "；".join("(" + ",".join(k) + ")" for k in sorted(known)) }'
                                )
                    continue
                problems.append(
                    f'{p}:{lineno}: {var_name}.{member} '
                    f'（{type_name} 的成员）—— Kotlin 那边没有'
                )

    return problems


def main() -> int:
    root = pathlib.Path(__file__).resolve().parent.parent
    ios_dir = root / 'apps' / 'ios'

    headers: list[pathlib.Path] = []
    for module in ('audio', 'ai'):
        base = (
            root / 'core' / module / 'build' / 'bin' / 'iosSimulatorArm64'
            / 'debugFramework'
        )
        if not base.exists():
            print(
                f'找不到 {base}\n'
                '先跑一次：\n'
                '  ./gradlew :core:audio:linkDebugFrameworkIosSimulatorArm64 '
                ':core:ai:linkDebugFrameworkIosSimulatorArm64\n'
                '（没有完整 Xcode 时这个任务会失败，但**头文件已经生成好了**）'
            )
            return 2
        headers.extend(sorted(base.glob('*.framework/Headers/*.h')))

    if not headers:
        print('没找到 Kotlin 生成的头文件')
        return 2

    kotlin_types: dict[str, set[str]] = {}
    kotlin_overloads: dict[str, set[tuple[str, ...]]] = {}
    for h in headers:
        types, _, overloads = parse_header(h)
        kotlin_types.update(types)
        for base, labels_set in overloads.items():
            kotlin_overloads.setdefault(base, set()).update(labels_set)
        print(f'读入 {h.name}：{len(types)} 个类型')

    swift_sources = sorted(ios_dir.glob('PinkVoice*/**/*.swift'))
    if not swift_sources:
        print(f'{ios_dir} 下没有 Swift 源文件')
        return 2
    print(f'检查 {len(swift_sources)} 个 Swift 文件\n')

    problems = check(swift_sources, kotlin_types, kotlin_overloads)

    if problems:
        for p in problems:
            print(p)
        print(f'\n发现 {len(problems)} 处对不上的 Kotlin API')
        return 1

    print('Swift 侧用到的 Kotlin API 全部存在')
    return 0


if __name__ == '__main__':
    sys.exit(main())
