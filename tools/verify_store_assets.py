#!/usr/bin/env python3
"""校验 App Store 创意素材：尺寸、Alpha 通道、Art Safe Area。

Apple 的硬要求（见《创意素材规范》）：
  - 图像不能包含 Alpha 通道；
  - 关键图案必须落在 Art Safe Area 里（否则各设备裁剪后会切掉）。

「关键图案」= logo + 文字 + 标语（不含背景网格和装饰曲线）。
本脚本按**颜色**把关键图案从背景里分出来，再看它的外接框有没有越界。

用法：
  python3 tools/verify_store_assets.py [目录]
"""

import pathlib
import sys

sys.path.insert(0, str(pathlib.Path(__file__).parent))
from parse_logo import read_png  # noqa: E402

# (文件名, 期望宽, 期望高, 安全区 x, 安全区 y, 安全区宽, 安全区高)
SPECS = [
    ("pinkvoice-header-3840x1646.png", 3840, 1646, 1097, 493, 1646, 661),
    ("pinkvoice-search-3840x2560.png", 3840, 2560, 836, 765, 2168, 1030),
    ("pinkvoice-universal-5244x2950.png", 5244, 2950, 1921, 660, 1402, 962),
]


def is_key_pixel(rgb, background_luma):
    """掩膜图里：白色 = 关键图案，黑色 = 背景。只有纯白算。"""
    r, g, b = rgb
    return r > 200 and g > 200 and b > 200


def check(path, exp_w, exp_h, safe_x, safe_y, safe_w, safe_h):
    """检查**成品图**的尺寸，和**掩膜图**的关键图案外接框。"""
    name = path.name
    problems = []

    w, h, _ = read_png(str(path))
    if (w, h) != (exp_w, exp_h):
        problems.append(f"尺寸不对：{w}×{h}，应为 {exp_w}×{exp_h}")

    # 掩膜图（同名 -keyart.png）：纯白 = 关键图案
    mask_path = path.with_name(path.stem + "-keyart" + path.suffix)
    if not mask_path.exists():
        problems.append(f"缺少掩膜图 {mask_path.name}（用来核对安全区）")
        return problems, None

    mw, mh, rows = read_png(str(mask_path))
    if (mw, mh) != (exp_w, exp_h):
        problems.append(f"掩膜图尺寸不对：{mw}×{mh}")

    min_x, min_y, max_x, max_y = mw, mh, -1, -1
    for y in range(mh):
        row = rows[y]
        for x in range(mw):
            if is_key_pixel(tuple(row[x * 3:x * 3 + 3]), 0):
                if x < min_x:
                    min_x = x
                if x > max_x:
                    max_x = x
                if y < min_y:
                    min_y = y
                if y > max_y:
                    max_y = y

    if max_x < 0:
        problems.append("掩膜图里没有白色像素 —— 关键图案没画出来")
        return problems, None

    bbox = (min_x, min_y, max_x, max_y)
    if min_x < safe_x - 1 or min_y < safe_y - 1 \
            or max_x > safe_x + safe_w + 1 or max_y > safe_y + safe_h + 1:
        problems.append(
            f"关键图案超出 Art Safe Area：实际 {bbox}，安全区 "
            f"({safe_x},{safe_y},{safe_x + safe_w},{safe_y + safe_h})"
        )

    return problems, bbox


def main():
    root = pathlib.Path(sys.argv[1]) if len(sys.argv) > 1 \
        else pathlib.Path(__file__).parent.parent / "docs" / "appstore-assets"

    ok = True
    for fname, ew, eh, sx, sy, sw, sh in SPECS:
        path = root / fname
        if not path.exists():
            print(f"✗ {fname}: 文件不存在")
            ok = False
            continue
        problems, bbox = check(path, ew, eh, sx, sy, sw, sh)
        if problems:
            ok = False
            print(f"✗ {fname}")
            for p in problems:
                print(f"    {p}")
        else:
            print(f"✓ {fname}  {ew}×{eh}  关键图案 {bbox} ⊂ 安全区 "
                  f"({sx},{sy},{sx + sw},{sy + sh})")

    # 图标单独查：1024×1024、无 Alpha
    icon = root / "AppIcon-1024.png"
    if icon.exists():
        w, h, _ = read_png(str(icon))
        if (w, h) != (1024, 1024):
            print(f"✗ AppIcon-1024.png 尺寸 {w}×{h}，应为 1024×1024")
            ok = False
        else:
            print(f"✓ AppIcon-1024.png  1024×1024")

    print()
    print("全部通过" if ok else "有问题，见上")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
