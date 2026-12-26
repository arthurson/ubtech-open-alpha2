#!/usr/bin/env python3
"""Download the two MNN models (pinned revisions) and optionally adb push them.

    python3 scripts/fetch_mnn_models.py [--push]
"""
import hashlib, os, subprocess, sys, urllib.request

COMMON = ["config.json", "llm_config.json", "llm.mnn", "llm.mnn.weight", "tokenizer.mtok"]
MODELS = {
    "MNN-Pocket-0.3B-MNN": ("823b0034d7ffe900b71706ce105a16fcbe41426e", COMMON),
    "Qwen2.5-0.5B-Instruct-MNN": ("7369abfd510674fba129a2e367c4a22873eeeb58",
                                  COMMON + ["embeddings_bf16.bin"]),
}
KNOWN = {
    ("MNN-Pocket-0.3B-MNN", "llm.mnn"):
        "d42a7d9c7152b45b2b6805f9a5ab6dd95c485ad718be88ec723087d4f5d71d7c",
    ("MNN-Pocket-0.3B-MNN", "llm.mnn.weight"):
        "c9e0f2950718c057aeb2c20e5b8dd669cd02477c6c355b46d153256a312a248d",
}

def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()

for name, (rev, files) in MODELS.items():
    out = os.path.join("mnn-models", name)
    os.makedirs(out, exist_ok=True)
    for fn in files:
        path = os.path.join(out, fn)
        if not os.path.isfile(path):
            url = f"https://huggingface.co/taobao-mnn/{name}/resolve/{rev}/{fn}"
            urllib.request.urlretrieve(url, path + ".tmp")
            os.replace(path + ".tmp", path)
        digest = sha256(path)
        print(digest, path)
        if KNOWN.get((name, fn), digest) != digest:
            sys.exit(f"SHA-256 mismatch: {path}")
    if "--push" in sys.argv:
        subprocess.check_call(["adb", "shell", "mkdir", "-p", "/sdcard/MNN"])
        subprocess.check_call(["adb", "push", out, "/sdcard/MNN/"])
