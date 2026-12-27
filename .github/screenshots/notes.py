"""Temporary: prints the pictures as base64 notices, ten for each step."""
import base64
import glob
import os
import sys

SIZE = 60000
parts = []
for path in sorted(glob.glob("shots/*.jpg")):
    data = base64.b64encode(open(path, "rb").read()).decode()
    pieces = [data[i : i + SIZE] for i in range(0, len(data), SIZE)]
    for i, piece in enumerate(pieces):
        parts.append(f"::notice title={os.path.basename(path)} {i} {len(pieces)} {len(piece)}::{piece}")
step = int(sys.argv[1])
print(f"{len(parts)} parts")
for line in parts[step * 10 : step * 10 + 10]:
    print(line)
