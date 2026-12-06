#!/usr/bin/env python3
"""检查 Kotlin 文件里的块注释是否配平。

**为什么要这个脚本**

Kotlin 的块注释是**嵌套**的（`/* /* */ */` 是合法的），
所以一个 KDoc 里如果漏了 `*/`，或者在 KDoc 里面又写了 `/**`，
编译器的报错信息会指向**完全无关的行**（实测报在文件末尾，
说「Unclosed comment」，而真正的问题在文件开头几十行）。

这种错误很难查，所以写个脚本扫一遍：
数一下每个文件里 `/*` 和 `*/` 的配平情况（单行注释不算）。

用法：python3 tools/check_kotlin_comments.py [目录...]
"""

import pathlib
import re
import sys


def check(path: pathlib.Path) -> str | None:
    """返回问题描述，没问题就返回 None。"""
    src = path.read_text(encoding='utf-8')
    # 去掉字符串字面量，免得字符串里的 "/*" 干扰计数。
    stripped = re.sub(r'"(?:\\.|[^"\\])*"', '""', src)
    stripped = re.sub(r"'(?:\\.|[^'\\])*'", "''", stripped)
    stripped = re.sub(r'"""(?:.|\n)*?"""', '""', stripped)

    depth = 0
    line_no = 0
    for line in stripped.split('\n'):
        line_no += 1
        i = 0
        while i < len(line):
            if line.startswith('/*', i):
                depth += 1
                i += 2
                # 单行 /** ... */ 要成对处理。
                end = line.find('*/', i)
                if end != -1:
                    depth -= 1
                    i = end + 2
                else:
                    i += 2
                continue
            if line.startswith('*/', i):
                depth -= 1
                if depth < 0:
                    return f'{path}:{line_no} 多了一个 */'
                i += 2
                continue
            i += 1
    if depth != 0:
        return f'{path} 块注释没有配平（还差 {depth} 个 */）'
    return None


def main() -> int:
    roots = sys.argv[1:] or ['.']
    problems = []
    for root in roots:
        base = pathlib.Path(root)
        files = [base] if base.is_file() else sorted(base.rglob('*.kt'))
        for f in files:
            if '/build/' in str(f) or '/.gradle' in str(f):
                continue
            problem = check(f)
            if problem:
                problems.append(problem)
    for p in problems:
        print(p)
    if problems:
        print(f'\n发现 {len(problems)} 个注释没配平的地方')
        return 1
    print('所有 Kotlin 文件的块注释都配平')
    return 0


if __name__ == '__main__':
    sys.exit(main())
