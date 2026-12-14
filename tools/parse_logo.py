#!/usr/bin/env python3
"""纯标准库 PNG 解码 —— 从 docs/logo.png 量出 5 根色带的精确几何。

不依赖 PIL：自己解 PNG（zlib + 逐行反滤波），然后按列扫出每根色带的
外接矩形。用来在 1024 / 3840 等任意尺寸上重绘矢量版图标。
"""

import struct
import sys
import zlib
from collections import Counter


def read_png(path):
    """返回 (width, height, rows)，rows 是 [bytearray(rgb)], 每像素 3 字节 RGB。"""
    data = open(path, "rb").read()
    assert data[:8] == b"\x89PNG\r\n\x1a\n", "不是 PNG"
    pos = 8
    idat = b""
    w = h = bitdepth = colortype = None
    plte = None
    trns = False
    while pos < len(data):
        (length,) = struct.unpack(">I", data[pos:pos + 4])
        ctype = data[pos + 4:pos + 8]
        body = data[pos + 8:pos + 8 + length]
        pos += 12 + length
        if ctype == b"IHDR":
            w, h, bitdepth, colortype = struct.unpack(">IIBB", body[:10])
        elif ctype == b"PLTE":
            plte = body
        elif ctype == b"tRNS":
            trns = True
        elif ctype == b"IDAT":
            idat += body
        elif ctype == b"IEND":
            break

    assert bitdepth == 8, f"只支持 8bit，实际 {bitdepth}"
    assert colortype in (2, 3, 6), f"只支持 RGB/PALETTE/RGBA，实际 {colortype}"
    assert not trns, "带 tRNS 的图先转成不带透明"

    channels = {2: 3, 3: 1, 6: 4}[colortype]
    raw = zlib.decompress(idat)
    stride = w * channels
    out = []
    prev = bytearray(stride)
    pos = 0
    for _ in range(h):
        f = raw[pos]
        pos += 1
        line = bytearray(raw[pos:pos + stride])
        pos += stride
        if f == 1:
            for i in range(channels, stride):
                line[i] = (line[i] + line[i - channels]) & 0xFF
        elif f == 2:
            for i in range(stride):
                line[i] = (line[i] + prev[i]) & 0xFF
        elif f == 3:
            for i in range(stride):
                left = line[i - channels] if i >= channels else 0
                line[i] = (line[i] + ((left + prev[i]) >> 1)) & 0xFF
        elif f == 4:
            for i in range(stride):
                a = line[i - channels] if i >= channels else 0
                b = prev[i]
                c = prev[i - channels] if i >= channels else 0
                p = a + b - c
                pa, pb, pc = abs(p - a), abs(p - b), abs(p - c)
                pr = a if (pa <= pb and pa <= pc) else (b if pb <= pc else c)
                line[i] = (line[i] + pr) & 0xFF
        prev = line
        if colortype == 2:
            out.append(bytes(line))
        elif colortype == 6:
            out.append(bytes(bytearray(
                b for i in range(w) for b in line[i * 4:i * 4 + 3])))
        else:
            row = bytearray()
            for i in range(w):
                idx = line[i]
                row += plte[idx * 3:idx * 3 + 3]
            out.append(bytes(row))
    return w, h, out


def main():
    path = sys.argv[1] if len(sys.argv) > 1 else "docs/logo.png"
    w, h, rows = read_png(path)
    print(f"size: {w}x{h}")

    # 背景色 = 左上角
    bg = tuple(rows[0][0:3])
    print(f"bg: #{bg[0]:02X}{bg[1]:02X}{bg[2]:02X}")

    # 统计非背景像素的颜色
    counts = Counter()
    for y in range(h):
        r = rows[y]
        for x in range(w):
            px = tuple(r[x * 3:x * 3 + 3])
            if px != bg:
                counts[px] += 1
    print("主要颜色:")
    for px, n in counts.most_common(8):
        print(f"  #{px[0]:02X}{px[1]:02X}{px[2]:02X}  x{n}")

    # 按列扫非背景像素，分组成连通的水平段（色带）
    def col_has(y, x):
        return tuple(rows[y][x * 3:x * 3 + 3]) != bg

    occupied = [any(col_has(y, x) for y in range(h)) for x in range(w)]
    runs = []
    start = None
    for x in range(w):
        if occupied[x] and start is None:
            start = x
        elif not occupied[x] and start is not None:
            runs.append((start, x - 1))
            start = None
    if start is not None:
        runs.append((start, w - 1))

    print(f"\n{len(runs)} 根色带 (x0, x1, 宽):")
    for x0, x1 in runs:
        ys = [y for y in range(h) if any(col_has(y, x) for x in range(x0, x1 + 1))]
        # 取该列带的代表色（众数）
        c = Counter()
        for y in ys:
            for x in range(x0, x1 + 1):
                px = tuple(rows[y][x * 3:x * 3 + 3])
                if px != bg:
                    c[px] += 1
        col = c.most_common(1)[0][0]
        print(f"  x {x0:4d}–{x1:4d}  w={x1 - x0 + 1:3d}  "
              f"y {min(ys):4d}–{max(ys):4d}  h={max(ys) - min(ys) + 1:3d}  "
              f"#{col[0]:02X}{col[1]:02X}{col[2]:02X}")


if __name__ == "__main__":
    main()
