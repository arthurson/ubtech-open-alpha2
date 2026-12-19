# Third-party components embedded in installer/index.html

| Component | Version | License | Source |
|---|---|---|---|
| scrcpy-server (binary, unmodified) | 3.3.1 (sha256 a0f70b20aa4998fbf658c94118cd6c8dab6abbb0647a3bdab344d70bc1ebcbb8) | Apache-2.0 | https://github.com/Genymobile/scrcpy/releases/tag/v3.3.1 |
| @yume-chan/adb, adb-daemon-webusb, adb-credential-web, adb-scrcpy, scrcpy, scrcpy-decoder-webcodecs, stream-extra (Tango ADB) | see package.json at build time | MIT | https://github.com/yume-chan/ya-webadb |
| fflate | 0.8.x | MIT | https://github.com/101arrowz/fflate |

The scrcpy server is pushed to /data/local/tmp/scrcpy-server.jar on the robot only when "Start mirroring" is pressed.
