"""Tiny uiautomator helper.

`ui.py text <view-id>` prints a view's text, `ui.py tap <view-id>` taps it,
`ui.py taptext <text>` taps the first view whose text starts with <text>.
"""
import re
import subprocess
import sys
import xml.etree.ElementTree as ET

PKG = "com.dailywall.app"


def adb(*args):
    return subprocess.run(["adb", "shell", *args], capture_output=True, text=True, timeout=60)


def main():
    cmd, arg = sys.argv[1], sys.argv[2]
    view = arg if ":" in arg else f"{PKG}:id/{arg}"
    if adb("uiautomator", "dump", "/sdcard/ui.xml").returncode != 0:
        sys.exit(2)
    root = ET.fromstring(adb("cat", "/sdcard/ui.xml").stdout)
    for node in root.iter("node"):
        if cmd == "taptext":
            if not node.get("text", "").startswith(arg):
                continue
        elif node.get("resource-id") != view:
            continue
        if cmd == "text":
            print(node.get("text", ""))
        else:
            x1, y1, x2, y2 = map(int, re.findall(r"\d+", node.get("bounds")))
            adb("input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))
        return
    sys.exit(1)


main()
