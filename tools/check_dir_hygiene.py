#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""D 盘目录卫生检查（2026-12-17 用户定）。

用户规矩：D 盘上关于「开心果」的东西只允许有 D:\\kaixinguo-pc 这一个文件夹。
任何脚本 / 工具要在 D 盘建东西，必须建在它里面；不许在 D:\\ 根上另起
「开心果」「kaixinguo-xxx」「kxg-xxx」之类的文件夹/文件。

用法：python tools/check_dir_hygiene.py   （退出码 0 = 干净，1 = 有散落）
"""
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ALLOWED = os.path.basename(ROOT)  # kaixinguo-pc
DRIVE = os.path.splitdrive(ROOT)[0] or "D:"
BASE = DRIVE + os.sep
PAT = re.compile(r"kaixinguo|开心果|kxg|hongguo", re.I)


def main():
    bad = []
    try:
        names = os.listdir(BASE)
    except OSError as exc:
        print("WARN: 读不了 %s: %s" % (BASE, exc))
        return 0
    for name in names:
        if name.lower() == ALLOWED.lower():
            continue
        if PAT.search(name):
            bad.append(os.path.join(BASE, name))
    if bad:
        for b in bad:
            print("LOOSE:", b)
        print("FAIL: D盘根上有 %d 个开心果相关的东西不在 %s 里（必须收进去或删掉）" % (len(bad), ROOT))
        return 1
    print("OK: D盘根干净，开心果只有 %s" % ROOT)
    return 0


if __name__ == "__main__":
    sys.exit(main())
