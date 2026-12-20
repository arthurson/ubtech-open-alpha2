#!/usr/bin/env python3
"""
YouTubeMusicController／YouTubeAudioProxy 單元測試執行器（零 JUnit 依賴）。

與 scripts/test-apivalidator.py 一樣：javac 編譯被測類 + Test，跑 main()，非零 exit = 失敗。
分別：這個要真的 org.json（android.jar 的 org.json 全部 throw "Stub!"）以及最小 stub
（app/src/test/stubs：Log／Context／AudioCenter／MainActivity，因為真 AudioCenter 拖住整個硬件 SDK）。

org.json 來源（依次找）：環境變數 ORG_JSON_JAR；/usr/share/java/json-android.jar
（Debian／Ubuntu: apt install libandroid-json-org-java）；/usr/share/java/json.jar。

用法: python scripts/test-youtube-music.py
"""
import importlib.util
import os
import pathlib
import shutil
import subprocess
import sys
import tempfile

ROOT = pathlib.Path(__file__).resolve().parents[1]


def load_apivalidator_helpers():
    spec = importlib.util.spec_from_file_location("tav", ROOT / "scripts" / "test-apivalidator.py")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def find_android_jar() -> pathlib.Path:
    env = os.environ.get("ANDROID_JAR")
    if env and pathlib.Path(env).exists():
        return pathlib.Path(env)
    tav = load_apivalidator_helpers()
    return tav.find_android_jar(tav.find_sdk())


def find_org_json() -> pathlib.Path:
    cands = [os.environ.get("ORG_JSON_JAR", ""), "/usr/share/java/json-android.jar", "/usr/share/java/json.jar"]
    for c in cands:
        if c and pathlib.Path(c).exists():
            return pathlib.Path(c)
    raise SystemExit("搵唔到 org.json jar：設 ORG_JSON_JAR，或 apt install libandroid-json-org-java")


def main() -> int:
    javac = shutil.which("javac")
    java = shutil.which("java")
    if not javac or not java:
        raise SystemExit("搵唔到 javac/java，請裝 JDK 11+ 並加落 PATH")
    android_jar = find_android_jar()
    org_json = find_org_json()
    print(f"android.jar: {android_jar}  org.json: {org_json}")

    src = ROOT / "app" / "src" / "main" / "java" / "com" / "open" / "alpha2"
    test = ROOT / "app" / "src" / "test" / "java" / "com" / "open" / "alpha2" / "YouTubeMusicTest.java"
    singing_test = ROOT / "app" / "src" / "test" / "java" / "com" / "open" / "alpha2" / "SingingTest.java"
    stubs = sorted((ROOT / "app" / "src" / "test" / "stubs").rglob("*.java"))
    assert test.exists() and singing_test.exists() and stubs, "測試檔或 stub 不見了"

    tmp = pathlib.Path(tempfile.mkdtemp(prefix="youtube-music-test-"))
    music_dir = pathlib.Path(tempfile.mkdtemp(prefix="yt-music-dir-"))
    try:
        # YouTubeMusicController → ApiValidator／JsonUtil／IOUtil／HttpServer(＋WebSocketServer／EventBus)／
        # NetLog／BundledCaSsl／Tls12SocketFactory；AudioCenter／MainActivity／Log／Context／TtsCenter 用 stub。
        files = [str(p) for p in stubs] + [str(src / n) for n in (
            "ApiValidator.java", "JsonUtil.java", "IOUtil.java", "HttpServer.java", "WebSocketServer.java",
            "EventBus.java", "NetLog.java", "BundledCaSsl.java", "Tls12SocketFactory.java",
            "YouTubeAudioProxy.java", "YouTubeMusicController.java",
            "SingingPlan.java", "SingingCenter.java")] + [str(test), str(singing_test)]
        # org.json 要在 android.jar 之前，否則會撞到 "Stub!"
        cp = os.pathsep.join([str(org_json), str(android_jar)])
        r = subprocess.run([javac, "-encoding", "UTF-8", "-nowarn", "-proc:none", "-cp", cp, "-d", str(tmp)] + files,
                           capture_output=True, text=True)
        if r.returncode != 0:
            print(r.stdout)
            print(r.stderr)
            raise SystemExit("編譯失敗")
        run_cp = os.pathsep.join([str(tmp), str(org_json), str(android_jar)])
        rc = 0
        for main_class in ("com.open.alpha2.YouTubeMusicTest", "com.open.alpha2.SingingTest"):
            r = subprocess.run([java, f"-Dyt.test.musicdir={music_dir}", "-cp", run_cp, main_class],
                               capture_output=True, text=True)
            print(r.stdout, end="")
            if r.stderr:
                print(r.stderr, end="", file=sys.stderr)
            if r.returncode != 0:
                print("FAIL " + main_class)
                rc = r.returncode
        return rc
    finally:
        shutil.rmtree(tmp, ignore_errors=True)
        shutil.rmtree(music_dir, ignore_errors=True)


if __name__ == "__main__":
    sys.exit(main())
