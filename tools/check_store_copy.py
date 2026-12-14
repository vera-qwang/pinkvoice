#!/usr/bin/env python3
"""校验 App Store 文案：字符数上限 + 禁用字眼。

三个字段各有硬上限（App Store Connect 会直接截断）：
    推广文本 ≤ 170
    描述     ≤ 4000
    关键词   ≤ 100

另外，这个 App 走**音乐 - 工具**分类，文案里不能出现任何
「健康建议」类字眼 —— 既不能承诺疗效，也不能写成医学/康复话术。
下面这张禁用表就是拿来卡这个的。

用法：
  python3 tools/check_store_copy.py docs/app-store-listing.md
"""

import pathlib
import re
import sys

LIMITS = {"promotional": 170, "description": 4000, "keywords": 100}

# ASC 里「推广文本」和「关键词」是**单行**输入框（描述才是多行文本域）。
# 粘进去带换行会被 ASC 拒收，所以这两个字段禁止换行。
SINGLE_LINE = {"promotional", "keywords"}

# 禁用字眼：疗效承诺 / 医学话术 / 健康建议。
# 「训练」「练声」这类中性词不在表里 —— 它们是音乐/学习用语，不是健康用语。
FORBIDDEN = [
    # 疗效承诺
    "治疗", "疗效", "治愈", "康复", "康复训练", "理疗", "疗效显著",
    "改善", "改善音质", "提升", "提高音质", "有效提升", "显著改善",
    "矫正", "纠正嗓音", "修复", "养护", "保健", "保护声带", "保养嗓音",
    "缓解", "减轻", "预防", "根治", "特效", "立刻见效",
    # 医学 / 健康
    "健康", "医疗", "医学", "医生", "医师", "诊所", "医院", "病人",
    "患者", "诊断", "疾病", "失声", "声带小结", "息肉", "咽炎",
    "嗓音疲劳", "嗓音嘶哑", "科学训练", "科学发声", "营养",
    # 心理 / 治疗向
    "心理治疗", "语音治疗", "言语治疗", "心理医生", "心理咨询",
]


def check_field(name, text, limit):
    """数的是「字符数」——中文一字一字符，和 App Store 的计数口径一致。"""
    n = len(text)
    problems = []
    if n > limit:
        problems.append(f"{name}：{n} 字符，超出上限 {limit}（超 {n - limit}）")
    if name in SINGLE_LINE and ("\n" in text.strip("\n") or "\r" in text):
        problems.append(f"{name}：ASC 里这是单行输入框，不能有换行")
    hits = []
    for w in FORBIDDEN:
        if w in text:
            hits.append(w)
    if hits:
        problems.append(f"{name}：出现禁用字眼 {sorted(set(hits))}")
    return n, problems


def main():
    path = pathlib.Path(sys.argv[1]) if len(sys.argv) > 1 \
        else pathlib.Path(__file__).parent.parent / "docs" / "app-store-listing.md"
    text = path.read_text(encoding="utf-8")

    # 从文档里抽出带标记的代码块（field:promotional / :zh / :en 都算）
    blocks = {}
    for m in re.finditer(
        r"<!--\s*field:(promotional|description|keywords)(?::(?:zh|en))?\s*-->\s*```[a-z]*\n(.*?)```",
        text, re.S,
    ):
        key = m.group(1)
        if m.group(0).find(":en") != -1:
            key += ":en"
        blocks.setdefault(key, []).append(m.group(2))

    if not blocks:
        print("文档里没找到标记过的字段块（<!-- field:xxx -->）")
        return 1

    ok = True
    for field, values in blocks.items():
        base = field.split(":")[0]
        limit = LIMITS[base]
        for i, value in enumerate(values):
            n, problems = check_field(base, value, limit)
            label = field if len(values) == 1 else f"{field}[{i}]"
            if problems:
                ok = False
                print(f"✗ {label}  {n}/{limit}")
                for p in problems:
                    print(f"    {p}")
            else:
                print(f"✓ {label}  {n}/{limit}")

    print()
    print("全部通过" if ok else "有问题，见上")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
