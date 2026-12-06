#!/usr/bin/env python3
"""
把 JUnit4 的断言改成 kotlin.test 的断言。

**唯一要做的事是参数顺序反过来** —— 这是两个框架最容易踩的坑：

    JUnit4    assertEquals(message, expected, actual)
    kotlin.test assertEquals(expected, actual, message)

    JUnit4    assertTrue(message, condition)
    kotlin.test assertTrue(condition, message)

其余（assertFalse / assertNull / assertNotNull / assertArrayEquals）同理。

用法：python3 tools/convert_junit_to_kotlin_test.py <文件...>
"""

import re
import sys
import pathlib

# 消息在前 → 消息在后的映射：函数名 → (消息位置, 总参数个数)
#   assertEquals: JUnit4 有 3 个 (msg, exp, act) 或 4 个 (msg, exp, act, delta)
#   kotlin.test: 3 个 (exp, act, msg) 或 4 个 (exp, act, delta, msg)
MESSAGE_FIRST = {
    'assertEquals': None,   # 3 或 4 个参数，都要判断
    'assertTrue': 2,
    'assertFalse': 2,
    'assertNull': 2,
    'assertNotNull': 2,
    'assertArrayEquals': 3,
}

CALL_RE = re.compile(r'\b(' + '|'.join(MESSAGE_FIRST) + r')\s*\(')


def split_args(src: str, open_paren: int):
    """从 open_paren（'(' 的位置）开始，返回 (参数列表, 结束 ')' 的位置)。

    正确跳过字符串字面量（含模板里的 ${...}）、字符字面量和注释。
    """
    depth = 0
    args = []
    cur = []
    i = open_paren
    n = len(src)
    while i < n:
        c = src[i]
        if c == '"':
            # 字符串字面量：处理 \" 转义和 ${...} 模板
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
        if c == "'":
            cur.append(c)
            i += 1
            while i < n:
                if src[i] == '\\':
                    cur.append(src[i:i + 2])
                    i += 2
                    continue
                if src[i] == "'":
                    cur.append("'")
                    i += 1
                    break
                cur.append(src[i])
                i += 1
            continue
        if c == '/' and i + 1 < n and src[i + 1] == '/':
            j = src.find('\n', i)
            j = n if j < 0 else j
            cur.append(src[i:j])
            i = j
            continue
        if c == '(' or c == '[' or c == '{':
            depth += 1
            if depth == 1:
                i += 1
                continue
            cur.append(c)
            i += 1
            continue
        if c == ')' or c == ']' or c == '}':
            depth -= 1
            if depth == 0:
                args.append(''.join(cur).strip())
                # Kotlin 允许参数列表末尾带逗号 —— 那会产生一个空参数，
                # 丢掉它，否则「3 个参数」会被误判成「4 个参数」。
                if len(args) > 1 and args[-1] == '':
                    args.pop()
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


def is_string_literal(arg: str) -> bool:
    a = arg.strip()
    return a.startswith('"') and a.endswith('"')


def convert_imports(src: str) -> str:
    """把 JUnit4 的 import 换成 kotlin.test 的。

    - `org.junit.Assert.assertXxx` → `kotlin.test.assertXxx`
    - `org.junit.Test` → `kotlin.test.Test`
    - `org.junit.Before` → `kotlin.test.BeforeTest`
    - `org.junit.After` → `kotlin.test.AfterTest`
    - `org.junit.Ignore` → `kotlin.test.Ignore`

    `assertArrayEquals` 在 kotlin.test 里的名字是 `assertContentEquals`
    （对 `ByteArray` 等类型才有意义 —— kotlin.test 叫它「内容相等」，
    比 JUnit 的「数组相等」更准确：它逐元素比，对基本类型数组等价）。
    """
    # 名字替换表：JUnit4 → kotlin.test
    renames = {
        'assertArrayEquals': 'assertContentEquals',
    }

    out = []
    for line in src.split('\n'):
        stripped = line.strip()
        if stripped.startswith('import org.junit.Assert.'):
            name = stripped[len('import org.junit.Assert.'):]
            new_name = renames.get(name, name)
            out.append(f'import kotlin.test.{new_name}')
            continue
        if stripped == 'import org.junit.Test':
            out.append('import kotlin.test.Test')
            continue
        if stripped == 'import org.junit.Before':
            out.append('import kotlin.test.BeforeTest')
            continue
        if stripped == 'import org.junit.After':
            out.append('import kotlin.test.AfterTest')
            continue
        if stripped == 'import org.junit.Ignore':
            out.append('import kotlin.test.Ignore')
            continue
        out.append(line)
    return '\n'.join(out)


def convert(src: str) -> str:
    src = convert_imports(src)
    out = []
    pos = 0
    while True:
        m = CALL_RE.search(src, pos)
        if not m:
            out.append(src[pos:])
            break
        out.append(src[pos:m.start()])
        fname = m.group(1)
        open_paren = m.end() - 1
        try:
            args, close = split_args(src, open_paren)
        except ValueError:
            out.append(src[m.start():m.end()])
            pos = m.end()
            continue

        new_args = None
        if fname == 'assertEquals':
            if len(args) == 3 and is_string_literal(args[0]):
                new_args = [args[1], args[2], args[0]]
            elif len(args) == 4 and is_string_literal(args[0]):
                new_args = [args[1], args[2], args[3], args[0]]
        else:
            want = MESSAGE_FIRST[fname]
            if len(args) == want and is_string_literal(args[0]):
                new_args = [args[1], args[0]]

        if new_args is None:
            out.append(src[m.start():close + 1])
        else:
            out.append(f'{fname}({", ".join(new_args)})')
        pos = close + 1
    return ''.join(out)


def main():
    if len(sys.argv) < 2:
        print(__doc__)
        return 1
    for path in sys.argv[1:]:
        p = pathlib.Path(path)
        s = p.read_text(encoding='utf-8')
        new = convert(s)
        if new != s:
            p.write_text(new, encoding='utf-8')
            print('converted', path)
        else:
            print('unchanged', path)
    return 0


if __name__ == '__main__':
    sys.exit(main())
