"""Print the center of the on-screen node whose text matches argv[1].

Reads the live view tree from `uiautomator dump`, so CI taps land on the
control instead of a hardcoded pixel. Exits 1 when the label is absent, which
lets the caller fall back to fixed coordinates.
"""
import re
import subprocess
import sys

label = sys.argv[1]
xml = subprocess.run(
    ["adb", "exec-out", "uiautomator", "dump", "/dev/tty"],
    capture_output=True,
    text=True,
).stdout
hits = [
    m
    for m in re.findall(r'text="([^"]*)"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml)
    if m[0] == label
]
if not hits:
    sys.exit(1)
_, l, t, r, b = hits[0]
print((int(l) + int(r)) // 2, (int(t) + int(b)) // 2)
