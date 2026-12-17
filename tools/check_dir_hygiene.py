#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""本机目录卫生检查（2026-12-17 用户定）。

用户规矩：本机（所有盘）关于「开心果」的东西只允许有 D:\\kaixinguo-pc 这一个文件夹。
（例外：Windows 必须的安装目录/数据目录/桌面快捷方式等白名单。）
任何脚本 / 工具要建东西，必须建在 D:\\kaixinguo-pc 里面；不许在任何盘根或
C:\\Temp 等处另起「开心果」「kaixinguo-xxx」「kxg-xxx」之类的文件夹/文件。

用法：python tools/check_dir_hygiene.py   （退出码 0 = 干净，1 = 有散落）
"""
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ALLOWED = os.path.basename(ROOT)  # kaixinguo-pc
DRIVE = os.path.splitdrive(ROOT)[0] or "D:"
PAT = re.compile(r"kaixinguo|开心果|kxg|hongguo", re.I)

# 扫描的“根”目录（非递归，只看直接子项）
SCAN_DIRS = [DRIVE + os.sep, "C:\\", os.path.join("C:\\", "Temp"), os.path.expanduser("~")]
# 白名单：程序自己的日志 / 桌面交付夹 / 快捷方式（Windows 必须的合法位置）
_HOME = os.path.expanduser("~")
ALLOW = {os.path.normcase(os.path.join(_HOME, n)) for n in (
    "kaixinguo-player-trace.log", "kaixinguo-feed-trace.log",
    os.path.join("Desktop", "开心果apk"), os.path.join("Desktop", "开心果.lnk"),
)}


def main():
    bad = []
    for d in SCAN_DIRS:
        try:
            names = os.listdir(d)
        except OSError:
            continue
        for name in names:
            p = os.path.join(d, name)
            if os.path.normcase(p) == os.path.normcase(ROOT):
                continue
            if os.path.normcase(p) in ALLOW:
                continue
            if PAT.search(name):
                bad.append(p)
    if bad:
        for b in bad:
            print("LOOSE:", b)
        print("FAIL: 有 %d 个开心果相关的东西不在 %s 里（必须收进去或删掉）" % (len(bad), ROOT))
        return 1
    print("OK: 本机目录干净，开心果只有 %s" % ROOT)
    return 0


if __name__ == "__main__":
    sys.exit(main())
