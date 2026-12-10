#!/usr/bin/env python3
"""CASE lines ka structural JSON compare (key order se farak nahi)."""
import json
import sys


def load(path):
    out = {}
    for line in open(path, encoding="utf-8"):
        line = line.rstrip("\n")
        if not line.startswith("CASE|"):
            continue
        _, tag, val = line.split("|", 2)
        if tag in out:
            print("DUP TAG", tag)
        out[tag] = json.loads(val)
    return out


a = load(sys.argv[1])
b = load(sys.argv[2])
tags = sorted(set(a) | set(b))
bad = 0
for t in tags:
    if t not in a:
        print("MISSING in oracle:", t)
        bad += 1
    elif t not in b:
        print("MISSING in kotlin:", t)
        bad += 1
    elif a[t] != b[t]:
        print("MISMATCH", t)
        print("  oracle:", json.dumps(a[t], ensure_ascii=False))
        print("  kotlin:", json.dumps(b[t], ensure_ascii=False))
        bad += 1
if bad:
    print("%d mismatch / %d cases" % (bad, len(tags)))
    sys.exit(1)
print("ORACLE MATCH — %d cases barabar" % len(tags))
