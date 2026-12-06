#!/usr/bin/env python3
"""用 dulwich 代替 git 命令行（本机的 git 是 xcrun shim，工具链没了）。

用法：

    python3 tools/dulwich_git.py status
    python3 tools/dulwich_git.py log -3
    python3 tools/dulwich_git.py add <path>...
    python3 tools/dulwich_git.py commit -m "消息"
    python3 tools/dulwich_git.py diff --stat

**为什么需要它**

macOS 自带的 `/usr/bin/git` 只是个 shim —— 真正干活的是
`xcrun` 找到的 CLT 里的 git。工具链一旦没了，git 就完全不能用，
但仓库本身（`.git/` 目录）**毫发无损**。

dulwich 是纯 Python 的 git 实现，能直接读写 `.git/`，
所以在这种情况下依然能提交。

**注意**：这只是应急工具。正常的开发环境用真 git。
"""

import pathlib
import sys

from dulwich import porcelain
from dulwich.repo import Repo


def main() -> int:
    if len(sys.argv) < 2:
        print(__doc__)
        return 1

    cmd = sys.argv[1]
    args = sys.argv[2:]
    repo_path = pathlib.Path(__file__).resolve().parent.parent
    repo = Repo(str(repo_path))

    if cmd == 'status':
        status = porcelain.status(repo)
        # dulwich 的 staged 是 {'add': [...], 'delete': [...], 'modify': [...]}，
        # unstaged / untracked 是路径列表。
        for kind in ('add', 'delete', 'modify'):
            for path in sorted(status.staged.get(kind, [])):
                print(f'已暂存[{kind}]  {path.decode() if isinstance(path, bytes) else path}')
        for path in sorted(status.unstaged):
            print(f'已修改  {path.decode() if isinstance(path, bytes) else path}')
        for path in sorted(status.untracked):
            print(f'未跟踪  {path.decode() if isinstance(path, bytes) else path}')
        if not (status.staged or status.unstaged or status.untracked):
            print('工作区干净')
        return 0

    if cmd == 'add':
        paths = args or None
        porcelain.add(repo, paths=paths)
        print('已暂存')
        return 0

    if cmd == 'commit':
        # 支持 `-m "消息"` 和 `-F <文件>`
        #
        # **优先用 -F**：消息里有反引号（Kotlin 的函数名）时，
        # 走 shell 会被当成命令替换，把消息啃掉一块。
        message = ''
        if args and args[0] == '-m':
            message = args[1]
        elif args and args[0] == '-F':
            message = pathlib.Path(args[1]).read_text(encoding='utf-8')
        elif args:
            message = args[0]
        if not message:
            print('需要提交信息：-m "消息" 或 -F <文件>', file=sys.stderr)
            return 1
        author = b'PinkVoice Dev <dev@pinkvoice.local>'
        kwargs = {}
        if '--amend' in args:
            kwargs['amend'] = True
        porcelain.commit(
            repo,
            message=message.encode('utf-8'),
            author=author,
            committer=author,
            **kwargs,
        )
        print('已提交')
        return 0

    if cmd == 'log':
        count = 3
        if args and args[0].lstrip('-').isdigit():
            count = int(args[0].lstrip('-'))
        for entry in list(repo.get_walker())[:count]:
            msg = entry.commit.message.decode('utf-8', 'replace').split('\n')[0]
            print(f'{entry.commit.id.decode()[:7]} {msg}')
        return 0

    if cmd == 'diff':
        status = porcelain.status(repo)
        print('已暂存:')
        for kind in ('add', 'delete', 'modify'):
            for path in sorted(status.staged.get(kind, [])):
                print(f'  [{kind}] {path.decode() if isinstance(path, bytes) else path}')
        print('已修改（未暂存）:')
        for path in sorted(status.unstaged):
            print(f'  {path.decode() if isinstance(path, bytes) else path}')
        print('未跟踪:')
        for path in sorted(status.untracked):
            print(f'  {path.decode() if isinstance(path, bytes) else path}')
        return 0

    print(f'不支持的命令：{cmd}', file=sys.stderr)
    return 1


if __name__ == '__main__':
    sys.exit(main())
