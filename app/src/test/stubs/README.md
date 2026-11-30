# JVM 單元測試用嘅 Android／app stub

`scripts/test-youtube-music.py` 編譯 `YouTubeMusicController` 時，用呢度嘅最小 stub 取代
`android.util.Log`、`android.content.Context`、`AudioCenter`、`MainActivity`
（真嘅 `AudioCenter` 拖住整個硬件／Vosk SDK，唔適合喺純 JVM 跑）。
呢個目錄唔喺 gradle 嘅 `src/test/java`，所以唔會影響 APK build。
