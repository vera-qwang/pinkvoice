#!/usr/bin/env python3
"""检查公开发布的隐私政策页面与仓库内的隐私说明没有跑偏。

上架材料里的「隐私政策 URL」指向 site/ 发布出去的那一页，
而 site/ 里的内容必须和 docs/privacy.md 说的是同一件事。
两份文档各写各的，迟早会出现「网页说不上传、App 说明说上传」这种
被审核一眼看穿的不一致 —— 这个脚本就是用来挡这种事的。

检查项：
  1. site/privacy/index.html（政策页）和 site/index.html（落地页）都在，且非空
  2. 关键承诺在「网页」和「docs/privacy.md」里都出现（中英文各一遍）
  3. 网页里没有别人的邮箱（防止把网上抄来的模板里的联系邮箱带上线）
  4. 网页里没有混进 Android / AI 版的内容（这一页只讲 iOS 版）
  5. 联系方式是仓库 Issues 链接，且页面上不出现邮箱
  6. 网页的「最近更新」日期 == docs/privacy.md 的「最后更新」日期
  7. 上架材料里的隐私政策链接 == 实际发布网址（且不再指向已删掉的 /en/）
  8. 落地页要链得到政策页

用法：
    python3 scripts/check-privacy-page.py

退出码 0 = 全部通过；1 = 有不一致（CI 里会挂）。
"""

from __future__ import annotations

import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SITE = ROOT / "site" / "privacy" / "index.html"
HOME = ROOT / "site" / "index.html"
PRIVACY_MD = ROOT / "docs" / "privacy.md"
APP_STORE_MD = ROOT / "docs" / "app-store.md"

PUBLIC_URL = "https://vera-qwang.github.io/pinkvoice/privacy/"
ISSUES_URL = "https://github.com/vera-qwang/pinkvoice/issues"

# 页面里必须出现的关键承诺 —— 每一条都对应代码里的具体做法。
# 这些承诺必须**同时**出现在网页和 docs/privacy.md 里，
# 否则就是「网页说一套、App 说明说另一套」。
ZH_KEY_PHRASES = [
    "麦克风",
    "内存",
    "不落盘",
    "上传",
    "训练",
    "不收集",
    "开源",
]

EN_KEY_PHRASES = [
    "Microphone audio",
    "device's memory",
    "never written to disk",
    "never uploaded",
    "never used for model training",
    "do not collect",
    "open source",
]

# 公开的这一页**只讲 iOS 版**。出现下面这些词，说明有人把别的版本的内容
# 混进来了 —— 审核会拿它跟 App 的实际行为对，一对不上就是问题。
FORBIDDEN_IN_PAGE = [
    "Android",
    "百炼",
    "Bailian",
    "Ollama",
    "LM Studio",
    "Qwen",
    "AI 版",
    "AI build",
    "AI version",
    "com.vera.pinkvoice.ai",
    "INTERNET",
]

# 这些是网上抄模板时最容易带进来的「别人的痕迹」。
FORBIDDEN_STRINGS = [
    "xuqiang99",
    "dingtalk.com",
    "本软件尊重并保护所有使用服务用户",
]


def read(path: Path) -> str:
    if not path.exists():
        return ""
    return path.read_text(encoding="utf-8")


def strip_html(text: str) -> str:
    """去掉标签，只留可见文本 —— 有些句子被 <strong> 切开了。"""
    text = re.sub(r"<script\b.*?</script>", " ", text, flags=re.S | re.I)
    text = re.sub(r"<style\b.*?</style>", " ", text, flags=re.S | re.I)
    text = re.sub(r"<[^>]+>", "", text)
    return text


def main() -> int:
    errors: list[str] = []

    site = read(SITE)
    home = read(HOME)
    privacy_md = read(PRIVACY_MD)
    app_store_md = read(APP_STORE_MD)

    # 1. 文件存在
    for path, text in ((SITE, site), (HOME, home)):
        if not text.strip():
            errors.append(f"缺少或为空：{path.relative_to(ROOT)}")
    if not privacy_md.strip():
        errors.append(f"缺少或为空：{PRIVACY_MD.relative_to(ROOT)}")
    if errors:
        report(errors)
        return 1

    plain = strip_html(site)

    # 2. 关键承诺（中英在同一页，两边都要有）
    for phrase in ZH_KEY_PHRASES:
        if phrase not in plain:
            errors.append(f"site/index.html 缺少关键承诺：「{phrase}」")
        if phrase not in privacy_md:
            errors.append(f"docs/privacy.md 缺少关键承诺：「{phrase}」")
    for phrase in EN_KEY_PHRASES:
        if phrase not in plain:
            errors.append(f"site/index.html 缺少关键承诺（英文）：「{phrase}」")

    # 3. 别人的痕迹
    for bad in FORBIDDEN_STRINGS:
        if bad in site:
            errors.append(f"site/index.html 含有不该出现的内容：「{bad}」")

    # 4. 这一页只讲 iOS 版
    for bad in FORBIDDEN_IN_PAGE:
        if bad in site:
            errors.append(f"site/index.html 混进了非 iOS 版的内容：「{bad}」")

    # 5. 联系方式：走仓库 Issues，不公开邮箱
    if ISSUES_URL not in site:
        errors.append("site/index.html 里没有仓库 Issues 链接 —— 上架要求能联系到开发者")
    emails = set(re.findall(r"[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}", site))
    if emails:
        errors.append(f"site/index.html 里出现了邮箱地址：{sorted(emails)}（这一版用 Issues 联络）")
    if ISSUES_URL not in privacy_md:
        errors.append("docs/privacy.md 里没有仓库 Issues 链接")

    # 6. 日期一致
    md_date = re.search(r"最后更新[：:]\s*(\d{4}-\d{2}-\d{2})", privacy_md)
    # 页面上日期有两种写法：<time datetime="2026-12-14"> 或正文里的「2026 年 12 月 14 日」
    site_date = re.search(r'datetime="(\d{4}-\d{2}-\d{2})"', site) or re.search(
        r"最近更新[：:]\s*(\d{4})\s*年\s*(\d{1,2})\s*月\s*(\d{1,2})\s*日", site
    )
    if not md_date:
        errors.append("docs/privacy.md 里找不到「最后更新：YYYY-MM-DD」")
    if not site_date:
        errors.append("site/index.html 里找不到「最近更新」日期")
    if md_date and site_date:
        groups = site_date.groups()
        if len(groups) == 3:
            site_day = f"{groups[0]}-{int(groups[1]):02d}-{int(groups[2]):02d}"
        else:
            site_day = groups[0]
        if md_date.group(1) != site_day:
            errors.append(
                f"日期不一致：docs/privacy.md {md_date.group(1)} vs 页面 {site_day}"
            )

    # 7. 上架材料指向的网址
    if PUBLIC_URL not in app_store_md:
        errors.append(f"docs/app-store.md 里没有指向 {PUBLIC_URL} 的隐私政策链接")
    if PUBLIC_URL not in privacy_md:
        errors.append(f"docs/privacy.md 里没有指向 {PUBLIC_URL} 的隐私政策链接")
    if "/pinkvoice/en/" in app_store_md or "/pinkvoice/en/" in privacy_md:
        errors.append("中英已经合并到同一页，材料里还留着已删掉的 /en/ 链接")

    # 8. 落地页要链得到政策页（根目录留给别的页面了）
    if "privacy/" not in home:
        errors.append("site/index.html（落地页）里没有链到隐私政策页")

    report(errors)
    return 1 if errors else 0


def report(errors: list[str]) -> None:
    if errors:
        print("✗ 隐私政策页面检查未通过：")
        for e in errors:
            print(f"  - {e}")
    else:
        print("✓ 隐私政策页面与 docs/privacy.md 一致")


if __name__ == "__main__":
    sys.exit(main())
