#!/usr/bin/env python3
"""
檢查 web/well-known/openapi.json 同 openapi/ 嘅 yml 內容一致 (parse 之後比)。

yml 冇副本：app/build.gradle 嘅 copySpecAssets 喺 build 時由 openapi/ copy 入 APK。
"""
import json
import pathlib
import sys

import yaml

ROOT = pathlib.Path(__file__).resolve().parents[1]
SRC = ROOT / "openapi" / "open-alpha2-openapi.yml"
DST = ROOT / "app" / "src" / "main" / "assets" / "web" / "well-known" / "openapi.json"


def main() -> int:
    a = yaml.safe_load(SRC.read_text(encoding="utf-8"))
    b = json.loads(DST.read_text(encoding="utf-8"))
    ok = a == b
    print(("OK   " if ok else "DIFF ") + str(DST.relative_to(ROOT)))
    print("PASS" if ok else "FAIL")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
