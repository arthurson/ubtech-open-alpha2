#!/usr/bin/env python3
"""YouTubeAudioProxy read-ahead cache 測試執行器（只需要 JDK，毋須 android.jar／org.json）。
用法: python scripts/test-youtube-proxy-cache.py"""
import os, pathlib, shutil, subprocess, sys, tempfile

ROOT = pathlib.Path(__file__).resolve().parents[1]

def main() -> int:
    javac, java = shutil.which("javac"), shutil.which("java")
    if not javac or not java:
        raise SystemExit("搵唔到 javac/java，請裝 JDK 11+ 並加落 PATH")
    src = ROOT / "app/src/main/java/com/open/alpha2"
    files = [ROOT / "app/src/test/stubs/android/util/Log.java"] + [src / n for n in (
        "BundledCaSsl.java", "Tls12SocketFactory.java", "YouTubeAudioProxy.java")] + [
        ROOT / "app/src/test/java/com/open/alpha2/YouTubeAudioProxyCacheTest.java"]
    tmp = pathlib.Path(tempfile.mkdtemp(prefix="yt-proxy-cache-test-"))
    try:
        r = subprocess.run([javac, "-encoding", "UTF-8", "-nowarn", "-proc:none", "-d", str(tmp)] + [str(f) for f in files],
                           capture_output=True, text=True)
        if r.returncode != 0:
            print(r.stdout, r.stderr); raise SystemExit("編譯失敗")
        r = subprocess.run([java, "-Djava.io.tmpdir=" + str(tmp), "-cp", str(tmp), "com.open.alpha2.YouTubeAudioProxyCacheTest"],
                           capture_output=True, text=True, timeout=180)
        print(r.stdout, end=""); print(r.stderr, end="", file=sys.stderr)
        return r.returncode
    finally:
        shutil.rmtree(tmp, ignore_errors=True)

if __name__ == "__main__":
    sys.exit(main())
