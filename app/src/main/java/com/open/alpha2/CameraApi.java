package com.open.alpha2;

import android.content.Context;
import android.content.Intent;
import android.util.Log;

import java.nio.charset.StandardCharsets;

import java.util.Map;

/**
 * 相機拍照層：單幀快照／存檔／資訊（串流走 /stream/camera，不在這裡），
 * 以及 /sdcard/DCIM/Alpha2 相簿（jpg／mp4）的列表、讀取、刪除同串流播放。
 * 硬件經傳入的同一個 CameraController；存檔廣播經 Context；
 * 快門聲經 RingtoneCenter。
 */
public final class CameraApi {
    private final Context appContext;
    private final CameraController cameraController;
    private final RingtoneCenter ringtoneCenter;
    private volatile FaceTrackCenter faceTrackCenter;
    private volatile ColorTrackCenter colorTrackCenter;
    private volatile ObjectTrackCenter objectTrackCenter;
    /** 三個追蹤 start 共用：「停另外兩邊＋start 自己」要原子，免兩個客戶端（網頁／手柄）同時 start 兩邊齊行。 */
    private final Object trackLock = new Object();
    private volatile VideoCenter videoCenter;

    /** GamepadCenter 追蹤 toggle 共用：讀真態（不經自記 flag，兩邊互斥都對）。 */
    public boolean isFaceTrackRunning() {
        try {
            return faceTrackCenter != null && faceTrackCenter.isRunning();
        } catch (Throwable t) {
            return false;
        }
    }

    /** GamepadCenter 追蹤 toggle 共用：讀真態。 */
    public boolean isColorTrackRunning() {
        try {
            return colorTrackCenter != null && colorTrackCenter.isRunning();
        } catch (Throwable t) {
            return false;
        }
    }

    /** 讀真態（互斥／前端同步用）。 */
    public boolean isObjectTrackRunning() {
        try {
            return objectTrackCenter != null && objectTrackCenter.isRunning();
        } catch (Throwable t) {
            return false;
        }
    }

    public CameraApi(Context context, CameraController cameraController, RingtoneCenter ringtoneCenter) {
        this.appContext = context.getApplicationContext();
        this.cameraController = cameraController;
        this.ringtoneCenter = ringtoneCenter;
    }

    /** MainActivity 接線用：注入人臉追蹤中心（未注入時 face/track/* 回清晰錯誤）。 */
    public void setFaceTrackCenter(FaceTrackCenter center) {
        this.faceTrackCenter = center;
    }

    private HttpServer.ApiResponse faceOrError() {
        if (faceTrackCenter == null) {
            return HttpServer.ApiResponse.error("face track not initialised");
        }
        return null;
    }

    /** MainActivity 接線用：注入顏色追蹤中心（未注入時 color/track/* 回清晰錯誤）。 */
    public void setColorTrackCenter(ColorTrackCenter center) {
        this.colorTrackCenter = center;
    }

    private HttpServer.ApiResponse colorOrError() {
        if (colorTrackCenter == null) {
            return HttpServer.ApiResponse.error("color track not initialised");
        }
        return null;
    }

    // -- 純 Java 顏色追蹤（見 ColorTrackCenter）：薄 delegate，不在這裡加 logic --
    // 互斥：與人臉追蹤爭同一對頭舵機（19/20），start 一邊即停另一邊。
    public HttpServer.ApiResponse colorTrackStart(Map<String, String> query) {
        synchronized (trackLock) {
            return colorTrackStartLocked(query);
        }
    }

    private HttpServer.ApiResponse colorTrackStartLocked(Map<String, String> query) {
        HttpServer.ApiResponse err = colorOrError();
        if (err != null) return err;
        try {
            if (faceTrackCenter != null && faceTrackCenter.isRunning()) faceTrackCenter.stop();
            if (objectTrackCenter != null && objectTrackCenter.isRunning()) objectTrackCenter.stop();
        } catch (Throwable ignored) {}
        return colorTrackCenter.start(query);
    }

    public HttpServer.ApiResponse colorTrackStop() {
        HttpServer.ApiResponse err = colorOrError();
        if (err != null) return err;
        HttpServer.ApiResponse r = colorTrackCenter.stop();
        // 追蹤 start 會開相機（cameraController.start），但 center.stop() 只取消訂閱，
        // 不會放開相機；CameraController.onPreviewFrame 又是逐幀無條件 JPEG 壓縮，
        // 所以要在這裡 stopIfIdle()：沒有其他串流訂閱者才真正放開，避免 stop 後還不停壓縮。
        cameraController.stopIfIdle();
        return r;
    }

    public HttpServer.ApiResponse colorTrackStatus() {
        HttpServer.ApiResponse err = colorOrError();
        if (err != null) return err;
        return colorTrackCenter.status();
    }

    public HttpServer.ApiResponse colorTrackConfig(Map<String, String> query) {
        HttpServer.ApiResponse err = colorOrError();
        if (err != null) return err;
        return colorTrackCenter.config(query);
    }

    /** MainActivity 接線用：注入物件追蹤中心（未注入時 object/track/* 回清晰錯誤）。 */
    public void setObjectTrackCenter(ObjectTrackCenter center) {
        this.objectTrackCenter = center;
    }

    private HttpServer.ApiResponse objectOrError() {
        if (objectTrackCenter == null) {
            return HttpServer.ApiResponse.error("object track not initialised");
        }
        return null;
    }

    // -- 純 Java 物件追蹤（見 ObjectTrackCenter）：薄 delegate，不在這裡加 logic --
    // 互斥：與人臉／顏色追蹤爭同一對頭舵機（19/20），start 一邊即停另外兩邊。
    public HttpServer.ApiResponse objectTrackStart(Map<String, String> query) {
        synchronized (trackLock) {
            return objectTrackStartLocked(query);
        }
    }

    private HttpServer.ApiResponse objectTrackStartLocked(Map<String, String> query) {
        HttpServer.ApiResponse err = objectOrError();
        if (err != null) return err;
        try {
            if (faceTrackCenter != null && faceTrackCenter.isRunning()) faceTrackCenter.stop();
            if (colorTrackCenter != null && colorTrackCenter.isRunning()) colorTrackCenter.stop();
        } catch (Throwable ignored) {}
        return objectTrackCenter.start(query);
    }

    public HttpServer.ApiResponse objectTrackStop() {
        HttpServer.ApiResponse err = objectOrError();
        if (err != null) return err;
        HttpServer.ApiResponse r = objectTrackCenter.stop();
        // 追蹤 start 會開相機（cameraController.start），但 center.stop() 只取消訂閱，
        // 不會放開相機；CameraController.onPreviewFrame 又是逐幀無條件 JPEG 壓縮，
        // 所以要在這裡 stopIfIdle()：沒有其他串流訂閱者才真正放開，避免 stop 後還不停壓縮。
        cameraController.stopIfIdle();
        return r;
    }

    public HttpServer.ApiResponse objectTrackStatus() {
        HttpServer.ApiResponse err = objectOrError();
        if (err != null) return err;
        return objectTrackCenter.status();
    }

    public HttpServer.ApiResponse objectTrackConfig(Map<String, String> query) {
        HttpServer.ApiResponse err = objectOrError();
        if (err != null) return err;
        return objectTrackCenter.config(query);
    }

    /** MainActivity 接線用：注入錄影中心（未注入時 camera/video/* 回清晰錯誤）。 */
    public void setVideoCenter(VideoCenter center) {
        this.videoCenter = center;
    }

    private HttpServer.ApiResponse videoOrError() {
        if (videoCenter == null) {
            return HttpServer.ApiResponse.error("video not initialised");
        }
        return null;
    }

    // -- 機端錄影 mp4（見 VideoCenter）：薄 delegate，不在這裡加 logic --
    public HttpServer.ApiResponse videoStart(Map<String, String> query) {
        HttpServer.ApiResponse err = videoOrError();
        if (err != null) return err;
        return videoCenter.start(query);
    }

    public HttpServer.ApiResponse videoStop() {
        HttpServer.ApiResponse err = videoOrError();
        if (err != null) return err;
        return videoCenter.stop();
    }

    public HttpServer.ApiResponse videoStatus() {
        HttpServer.ApiResponse err = videoOrError();
        if (err != null) return err;
        return videoCenter.status();
    }

    /** 錄影守衛共用：正在錄即真（拍照／改解像度調用方要先擋，否則打斷編碼器）。 */
    public boolean isVideoRecording() {
        try {
            return videoCenter != null && videoCenter.isRecording();
        } catch (Throwable t) {
            return false;
        }
    }

    /** 調用方是否 main thread（mapping 物理按鈕是，HTTP worker 不是）。 */
    private static boolean onMainThread() {
        try {
            return android.os.Looper.myLooper() == android.os.Looper.getMainLooper();
        } catch (Throwable t) {
            return false;
        }
    }

    /** GamepadCenter 映射共用：錄影單鍵 toggle（正在錄即停，閒置即錄）。
     *  main thread 經物理按鈕入：放背景做（prepare／stop 會 block，ANR 死，見 traces），
     *  回 true＝已接受。HTTP worker 照行同步版（回值照實）。 */
    public boolean toggleVideoRecording() {
        if (onMainThread()) {
            new Thread(new Runnable() {
                @Override public void run() {
                    toggleVideoRecordingSync();
                }
            }, "CameraVideoToggle").start();
            return videoCenter != null;
        }
        return toggleVideoRecordingSync();
    }

    private boolean toggleVideoRecordingSync() {
        try {
            if (videoCenter == null) return false;
            HttpServer.ApiResponse resp = videoCenter.isRecording()
                    ? videoCenter.stop()
                    : videoCenter.start(new java.util.HashMap<String, String>());
            return resp != null && resp.status == 200
                    && resp.body != null && resp.body.contains("\"ok\":true");
        } catch (Throwable t) {
            return false;
        }
    }

    // -- Android 內置人臉追蹤（見 FaceTrackCenter）：薄 delegate，不在這裡加 logic --
    // 互斥：與顏色追蹤爭同一對頭舵機（19/20），start 一邊即停另一邊。
    public HttpServer.ApiResponse faceTrackStart(Map<String, String> query) {
        synchronized (trackLock) {
            return faceTrackStartLocked(query);
        }
    }

    private HttpServer.ApiResponse faceTrackStartLocked(Map<String, String> query) {
        HttpServer.ApiResponse err = faceOrError();
        if (err != null) return err;
        try {
            if (colorTrackCenter != null && colorTrackCenter.isRunning()) colorTrackCenter.stop();
            if (objectTrackCenter != null && objectTrackCenter.isRunning()) objectTrackCenter.stop();
        } catch (Throwable ignored) {}
        return faceTrackCenter.start(query);
    }

    public HttpServer.ApiResponse faceTrackStop() {
        HttpServer.ApiResponse err = faceOrError();
        if (err != null) return err;
        HttpServer.ApiResponse r = faceTrackCenter.stop();
        // 追蹤 start 會開相機（cameraController.start），但 center.stop() 只取消訂閱，
        // 不會放開相機；CameraController.onPreviewFrame 又是逐幀無條件 JPEG 壓縮，
        // 所以要在這裡 stopIfIdle()：沒有其他串流訂閱者才真正放開，避免 stop 後還不停壓縮。
        cameraController.stopIfIdle();
        return r;
    }

    public HttpServer.ApiResponse faceTrackStatus() {
        HttpServer.ApiResponse err = faceOrError();
        if (err != null) return err;
        return faceTrackCenter.status();
    }

    public HttpServer.ApiResponse faceTrackConfig(Map<String, String> query) {
        HttpServer.ApiResponse err = faceOrError();
        if (err != null) return err;
        return faceTrackCenter.config(query);
    }

    public HttpServer.ApiResponse faceTrackProbe() {
        HttpServer.ApiResponse err = faceOrError();
        if (err != null) return err;
        return faceTrackCenter.probe();
    }

    /** 輪詢 CameraController.getLastFrame()，直到出現比「尚無」更新的一幀，供
     * 單次拍攝的 camera/snapshot 端點使用。 */
    private static CameraController.Frame waitForFrame(CameraController controller, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            CameraController.Frame frame = controller.getLastFrame();
            if (frame != null) {
                return frame;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return controller.getLastFrame();
    }

    /** snapshot 系三 endpoint 共用起手式：start 相機，失敗即回現成 error response。
     *  成功回 null。 */
    private HttpServer.ApiResponse startCameraOrError() {
        CameraController.StartResult started = cameraController.start(8000);
        if (started.error != null) {
            return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"" + MainActivity.jsonSafe(started.error) + "\"}");
        }
        return null;
    }

    /** snapshot／snapshotSave 共用：等 AE/AF 收斂＋對焦＋鎖 AE 才取幀（之前兩份逐字一樣；
     *  takePhotoSave 不用——takePicture 內部自己行 AF/AE）。 */
    private void settleCameraForSnapshot() {
        // 等 AE/AF 收斂 + 對焦 + 鎖 AE 才取幀，避免「未 ready 就按 shutter」糊/暗/過曝
        cameraController.waitForPreviewReady(2500);
        cameraController.triggerAutoFocusAndWait(2200);
        cameraController.lockAeAwbSync(700);
        try { Thread.sleep(150); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    /** 軟件變焦 fallback（硬件不支援時拍照裁切放大；之前三份邏輯一樣，僅變量名不同）。 */
    private byte[] maybeSoftwareZoom(byte[] jpeg) {
        float z = cameraController.getZoom();
        if (z > 1.01f) {
            CameraController.ZoomInfo zi = cameraController.getZoomInfoSync(800);
            if (zi != null && !zi.hardwareSupported) {
                return cameraController.applySoftwareZoomToJpeg(jpeg, z);
            }
        }
        return jpeg;
    }

    // -- 相機：標準 Android 舊版 Camera API，不受 SDK 限制（前後鏡頭索引的特
    // 殊情況見 CameraController）。即時影像透過 GET /stream/camera 以 MJPEG
    // 提供（見 handleStream()），而非經由此 JSON api/ 路徑——持續的 multipart
    // 回應不符合單一 JSON 主體的 ApiResponse 結構。此單張快照端點只會啟動相
    // 機（若尚未在串流），並回傳最近一幀預覽影像，供只想取得一張靜態圖片而不
    // 開啟串流的呼叫端使用。-----------------------
    public HttpServer.ApiResponse snapshot() {
        if (isVideoRecording()) {
            return HttpServer.ApiResponse.ok(
                    "{\"ok\":false,\"error\":\"recording in progress, stop video first\"}");
        }
        HttpServer.ApiResponse startErr = startCameraOrError();
        if (startErr != null) return startErr;
        settleCameraForSnapshot();
        CameraController.Frame frame = waitForFrame(cameraController, 3000);
        cameraController.unlockAeAwbAsync();
        if (frame == null) {
            return HttpServer.ApiResponse.ok(
                    "{\"ok\":false,\"error\":\"timed out waiting for a preview frame\"}");
        }
        byte[] jpeg = maybeSoftwareZoom(frame.jpeg);
        String b64 = android.util.Base64.encodeToString(jpeg, android.util.Base64.NO_WRAP);
        return HttpServer.ApiResponse.ok("{\"ok\":true,\"jpegBase64\":\"" + b64 + "\"}");
    }

    public HttpServer.ApiResponse snapshotSave(Map<String, String> query) {
        if (isVideoRecording()) {
            return HttpServer.ApiResponse.ok(
                    "{\"ok\":false,\"error\":\"recording in progress, stop video first\"}");
        }
        // 齊 9 檔影相並存入 Android：可選 w/h，未提供則用當前 preview 解像度；存至 /sdcard/DCIM/Alpha2
        // 有給就要跟 spec 範圍驗。
        Integer wOpt = ApiValidator.optionalIntegerRange(query, "w", 1, 4208);
        Integer hOpt = ApiValidator.optionalIntegerRange(query, "h", 1, 3120);
        int reqW = 0, reqH = 0;
        boolean hasSize = wOpt != null && hOpt != null;
        if (hasSize) {
            reqW = wOpt.intValue();
            reqH = hOpt.intValue();
        }
        int prevW = cameraController.getPreviewWidth();
        int prevH = cameraController.getPreviewHeight();
        if (hasSize) {
            cameraController.setRequestedResolution(reqW, reqH);
            cameraController.forceStopAndWait(3000);
        }
        HttpServer.ApiResponse startErr = startCameraOrError();
        if (startErr != null) return startErr;
        settleCameraForSnapshot();
        CameraController.Frame frame = waitForFrame(cameraController, 3000);
        cameraController.unlockAeAwbAsync();
        if (frame == null) {
            return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"timed out waiting for frame\"}");
        }
        byte[] jpegToSave = maybeSoftwareZoom(frame.jpeg);
        try {
            java.io.File dir = new java.io.File("/sdcard/DCIM/Alpha2");
            if (!dir.exists()) dir.mkdirs();
            String ts = new java.text.SimpleDateFormat("yyyyMMdd_HHmmss_SSS", java.util.Locale.US).format(new java.util.Date());
            String name = "alpha2_" + jpegToSave.length + "_" + cameraController.getPreviewWidth() + "x" + cameraController.getPreviewHeight() + "_" + ts + ".jpg";
            // 若有指定尺寸，用指定尺寸命名更直觀
            if (hasSize) name = "alpha2_" + reqW + "x" + reqH + "_" + ts + ".jpg";
            java.io.File outFile = new java.io.File(dir, name);
            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(outFile)) { fos.write(jpegToSave); }
            // 同時觸發媒體掃描，讓相簿即時可見
            try { appContext.sendBroadcast(new Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE, android.net.Uri.fromFile(outFile))); } catch (Exception ignored) {}
            // 恢復之前解像度（若有切換）
            if (hasSize && (prevW != reqW || prevH != reqH)) {
                cameraController.setRequestedResolution(prevW, prevH);
                cameraController.forceStopAndWait(2000);
                // 不自動重開，讓前端按需再開，避免長時間佔用
            }
            String b64 = android.util.Base64.encodeToString(jpegToSave, android.util.Base64.NO_WRAP);
            return HttpServer.ApiResponse.ok("{\"ok\":true,\"path\":\"" + MainActivity.jsonSafe(outFile.getAbsolutePath()) + "\",\"jpegBase64\":\"" + b64 + "\",\"width\":" + cameraController.getPreviewWidth() + ",\"height\":" + cameraController.getPreviewHeight() + "}");
        } catch (Exception e) {
            return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"" + MainActivity.jsonSafe(e.getMessage()) + "\"}");
        }
    }

    public HttpServer.ApiResponse takePhotoSave(Map<String, String> query) {
        if (isVideoRecording()) {
            return HttpServer.ApiResponse.ok(
                    "{\"ok\":false,\"error\":\"recording in progress, stop video first\"}");
        }
        // 真正單張拍攝（picture 尺寸，經 Camera.takePicture 完整 ISP），存入 Android
        // 若未指定，用最大 picture 尺寸 (見 openapi default w=4208 h=3120)。
        // base64=false：只存檔不回傳大圖 base64（網頁影相後唔再 preview，省頻寬／記憶體）。
        int reqW = ApiValidator.optionalIntRange(query, "w", 1, 4208, 4208);
        int reqH = ApiValidator.optionalIntRange(query, "h", 1, 3120, 3120);
        boolean includeBase64 = ApiValidator.optionalBoolean(query, "base64", true);
        HttpServer.ApiResponse startErr = startCameraOrError();
        if (startErr != null) return startErr;
        CameraController.PhotoResult photo = cameraController.takePhoto(reqW, reqH, 8000);
        if (photo.error != null) {
            return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"" + MainActivity.jsonSafe(photo.error) + "\"}");
        }
        // 軟件變焦 fallback（硬件不支援時，拍照裁切放大）
        byte[] outJpeg = maybeSoftwareZoom(photo.jpeg);
        try {
            java.io.File dir = new java.io.File("/sdcard/DCIM/Alpha2");
            if (!dir.exists()) dir.mkdirs();
            String ts = new java.text.SimpleDateFormat("yyyyMMdd_HHmmss_SSS", java.util.Locale.US).format(new java.util.Date());
            String name = "alpha2_pic_" + reqW + "x" + reqH + "_" + ts + ".jpg";
            java.io.File outFile = new java.io.File(dir, name);
            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(outFile)) { fos.write(outJpeg); }
            try { appContext.sendBroadcast(new Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE, android.net.Uri.fromFile(outFile))); } catch (Exception ignored) {}
            StringBuilder json = new StringBuilder();
            json.append("{\"ok\":true,\"path\":\"").append(MainActivity.jsonSafe(outFile.getAbsolutePath()))
                    .append("\",\"width\":").append(reqW)
                    .append(",\"height\":").append(reqH)
                    .append(",\"bytes\":").append(outJpeg.length);
            if (includeBase64) {
                String b64 = android.util.Base64.encodeToString(outJpeg, android.util.Base64.NO_WRAP);
                json.append(",\"jpegBase64\":\"").append(b64).append('"');
            }
            json.append('}');
            return HttpServer.ApiResponse.ok(json.toString());
        } catch (Exception e) {
            return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"" + MainActivity.jsonSafe(e.getMessage()) + "\"}");
        }
    }

    // ---------------- 相簿：列出／讀取／刪除 /sdcard/DCIM/Alpha2 嘅相片／影片 ----------------
    // 網頁「相機」tab 嘅相簿 card 用。只處理該資料夾「直接底下」嘅 .jpg／.mp4；檔名一律拿去同
    // 資料夾清單逐個比對（同 audio/local_music/delete 一樣），唔會把 name 拼進路徑，所以不可能路徑穿越。
    private static final String ALBUM_DIR = "/sdcard/DCIM/Alpha2";
    private static final int ALBUM_PAGE_MAX = 200;
    private static final int ALBUM_THUMB_MAX_PX = 240;

    private static boolean isAlbumVideoName(String name) {
        return name != null && name.toLowerCase(java.util.Locale.US).endsWith(".mp4");
    }

    private static boolean isAlbumMediaName(String name) {
        if (name == null) return false;
        String n = name.toLowerCase(java.util.Locale.US);
        return n.endsWith(".jpg") || n.endsWith(".mp4");
    }

    private static java.io.File[] listAlbumFiles() {
        java.io.File dir = new java.io.File(ALBUM_DIR);
        java.io.File[] files = dir.listFiles(new java.io.FileFilter() {
            @Override public boolean accept(java.io.File f) {
                return f.isFile() && isAlbumMediaName(f.getName());
            }
        });
        if (files == null) return new java.io.File[0];
        // 新→舊；時間相同就按檔名倒序，令分頁穩定
        java.util.Arrays.sort(files, new java.util.Comparator<java.io.File>() {
            @Override public int compare(java.io.File a, java.io.File b) {
                long la = a.lastModified(), lb = b.lastModified();
                if (la != lb) return lb < la ? -1 : 1;
                return b.getName().compareTo(a.getName());
            }
        });
        return files;
    }

    private static java.io.File findAlbumFile(String name) {
        for (java.io.File f : listAlbumFiles()) {
            if (f.getName().equals(name)) return f;
        }
        return null;
    }

    /** 相簿排序：newest／oldest 按修改時間（同時間按檔名），name 按檔名（不分大細楷），size 大→細。 */
    private static void sortAlbumFiles(java.util.List<java.io.File> list, String sort) {
        java.util.Comparator<java.io.File> cmp;
        if ("oldest".equals(sort)) {
            cmp = new java.util.Comparator<java.io.File>() {
                @Override public int compare(java.io.File a, java.io.File b) {
                    long la = a.lastModified(), lb = b.lastModified();
                    if (la != lb) return la < lb ? -1 : 1;
                    return a.getName().compareTo(b.getName());
                }
            };
        } else if ("name".equals(sort)) {
            cmp = new java.util.Comparator<java.io.File>() {
                @Override public int compare(java.io.File a, java.io.File b) {
                    int c = a.getName().compareToIgnoreCase(b.getName());
                    return c != 0 ? c : a.getName().compareTo(b.getName());
                }
            };
        } else if ("size".equals(sort)) {
            cmp = new java.util.Comparator<java.io.File>() {
                @Override public int compare(java.io.File a, java.io.File b) {
                    long sa = a.length(), sb = b.length();
                    if (sa != sb) return sb < sa ? -1 : 1;
                    return a.getName().compareTo(b.getName());
                }
            };
        } else {
            return; // newest：listAlbumFiles() 已經係新→舊
        }
        java.util.Collections.sort(list, cmp);
    }

    public HttpServer.ApiResponse photos(Map<String, String> query) {
        int limit = ApiValidator.optionalIntRange(query, "limit", 1, ALBUM_PAGE_MAX, 24);
        int offset = ApiValidator.optionalIntRange(query, "offset", 0, Integer.MAX_VALUE, 0);
        String kind = ApiValidator.optionalEnum(query, "kind", new String[]{"all", "photo", "video"}, "all");
        String sort = ApiValidator.optionalEnum(query, "sort",
                new String[]{"newest", "oldest", "name", "size"}, "newest");
        java.io.File[] all = listAlbumFiles();
        int photoCount = 0, videoCount = 0;
        java.util.List<java.io.File> sel = new java.util.ArrayList<java.io.File>(all.length);
        for (java.io.File f : all) {
            boolean video = isAlbumVideoName(f.getName());
            if (video) videoCount++; else photoCount++;
            if ("all".equals(kind) || ("video".equals(kind) == video)) sel.add(f);
        }
        sortAlbumFiles(sel, sort);
        StringBuilder sb = new StringBuilder();
        sb.append("{\"ok\":true,\"total\":").append(sel.size())
          .append(",\"totalAll\":").append(all.length)
          .append(",\"photoCount\":").append(photoCount)
          .append(",\"videoCount\":").append(videoCount)
          .append(",\"kind\":\"").append(kind).append('"')
          .append(",\"sort\":\"").append(sort).append('"')
          .append(",\"offset\":").append(offset)
          .append(",\"photos\":[");
        int end = (int) Math.min((long) sel.size(), (long) offset + limit);
        boolean first = true;
        for (int i = offset; i < end; i++) {
            java.io.File f = sel.get(i);
            if (!first) sb.append(',');
            first = false;
            sb.append("{\"name\":\"").append(MainActivity.jsonSafe(f.getName()))
              .append("\",\"kind\":\"").append(isAlbumVideoName(f.getName()) ? "video" : "photo")
              .append("\",\"size\":").append(f.length())
              .append(",\"mtime\":").append(f.lastModified()).append('}');
        }
        sb.append("]}");
        return HttpServer.ApiResponse.ok(sb.toString());
    }

    public HttpServer.ApiResponse photo(Map<String, String> query) {
        String name = ApiValidator.require(query, "name");
        boolean thumb = ApiValidator.optionalBoolean(query, "thumb", false);
        java.io.File f = findAlbumFile(name);
        if (f == null) {
            return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"file not found\"}");
        }
        if (isAlbumVideoName(f.getName())) {
            // 影片只開放縮圖（抽一格畫面）；原檔播放／下載行 /stream/album。
            if (!thumb) {
                return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"not a photo; use /stream/album for video\"}");
            }
            return videoThumb(f);
        }
        try {
            byte[] jpeg;
            if (thumb) {
                // 4208x3120 全幅解碼會爆 Android 5 嘅記憶體：先用 inSampleSize 縮細先解碼
                android.graphics.BitmapFactory.Options bounds = new android.graphics.BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                android.graphics.BitmapFactory.decodeFile(f.getAbsolutePath(), bounds);
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                    return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"not a valid jpeg\"}");
                }
                int sample = 1;
                while ((bounds.outWidth / (sample * 2)) >= ALBUM_THUMB_MAX_PX
                        && (bounds.outHeight / (sample * 2)) >= ALBUM_THUMB_MAX_PX) sample *= 2;
                android.graphics.BitmapFactory.Options opts = new android.graphics.BitmapFactory.Options();
                opts.inSampleSize = sample;
                android.graphics.Bitmap bmp = android.graphics.BitmapFactory.decodeFile(f.getAbsolutePath(), opts);
                if (bmp == null) {
                    return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"decode failed\"}");
                }
                try {
                    int bw = bmp.getWidth(), bh = bmp.getHeight();
                    int longSide = Math.max(bw, bh);
                    android.graphics.Bitmap out = bmp;
                    if (longSide > ALBUM_THUMB_MAX_PX) {
                        float k = (float) ALBUM_THUMB_MAX_PX / longSide;
                        out = android.graphics.Bitmap.createScaledBitmap(bmp,
                                Math.max(1, Math.round(bw * k)), Math.max(1, Math.round(bh * k)), true);
                    }
                    java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                    out.compress(android.graphics.Bitmap.CompressFormat.JPEG, 70, bos);
                    jpeg = bos.toByteArray();
                    if (out != bmp) out.recycle();
                } finally {
                    bmp.recycle();
                }
            } else {
                jpeg = new byte[(int) f.length()];
                java.io.FileInputStream fis = new java.io.FileInputStream(f);
                try {
                    int off = 0;
                    while (off < jpeg.length) {
                        int n = fis.read(jpeg, off, jpeg.length - off);
                        if (n < 0) break;
                        off += n;
                    }
                    if (off != jpeg.length) {
                        return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"short read\"}");
                    }
                } finally {
                    try { fis.close(); } catch (Exception ignored) {}
                }
            }
            String b64 = android.util.Base64.encodeToString(jpeg, android.util.Base64.NO_WRAP);
            return HttpServer.ApiResponse.ok("{\"ok\":true,\"name\":\"" + MainActivity.jsonSafe(f.getName())
                    + "\",\"size\":" + f.length() + ",\"mtime\":" + f.lastModified()
                    + ",\"thumb\":" + thumb + ",\"jpegBase64\":\"" + b64 + "\"}");
        } catch (OutOfMemoryError oom) {
            return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"out of memory\"}");
        } catch (Exception e) {
            return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"" + MainActivity.jsonSafe(String.valueOf(e.getMessage())) + "\"}");
        }
    }

    /**
     * 影片縮圖：MediaMetadataRetriever 抽一格（片長 &gt;1.5s 取第 1 秒，避開開頭黑畫面；
     * 否則取第 0 格），縮到長邊 {@link #ALBUM_THUMB_MAX_PX} 再 JPEG 70。API 22 冇
     * getScaledFrameAtTime，所以要先拎成幀再縮，用完即 recycle／release。
     * 回應格式同相片縮圖一樣（jpegBase64），另帶 kind／durationMs（毫秒，攞唔到＝0）。
     */
    private HttpServer.ApiResponse videoThumb(java.io.File f) {
        android.media.MediaMetadataRetriever mmr = new android.media.MediaMetadataRetriever();
        android.graphics.Bitmap frame = null;
        try {
            mmr.setDataSource(f.getAbsolutePath());
            long durMs = 0L;
            try {
                String d = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION);
                if (d != null) durMs = Long.parseLong(d.trim());
            } catch (NumberFormatException ignored) {}
            long atUs = durMs > 1500L ? 1000000L : 0L;
            frame = mmr.getFrameAtTime(atUs, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            if (frame == null && atUs != 0L) {
                frame = mmr.getFrameAtTime(0L, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            }
            if (frame == null) {
                return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"no video frame\"}");
            }
            int bw = frame.getWidth(), bh = frame.getHeight();
            int longSide = Math.max(bw, bh);
            android.graphics.Bitmap out = frame;
            if (longSide > ALBUM_THUMB_MAX_PX) {
                float k = (float) ALBUM_THUMB_MAX_PX / longSide;
                out = android.graphics.Bitmap.createScaledBitmap(frame,
                        Math.max(1, Math.round(bw * k)), Math.max(1, Math.round(bh * k)), true);
            }
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            out.compress(android.graphics.Bitmap.CompressFormat.JPEG, 70, bos);
            if (out != frame) out.recycle();
            String b64 = android.util.Base64.encodeToString(bos.toByteArray(), android.util.Base64.NO_WRAP);
            return HttpServer.ApiResponse.ok("{\"ok\":true,\"name\":\"" + MainActivity.jsonSafe(f.getName())
                    + "\",\"kind\":\"video\",\"size\":" + f.length() + ",\"mtime\":" + f.lastModified()
                    + ",\"durationMs\":" + durMs
                    + ",\"thumb\":true,\"jpegBase64\":\"" + b64 + "\"}");
        } catch (OutOfMemoryError oom) {
            return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"out of memory\"}");
        } catch (RuntimeException e) {
            // setDataSource／getFrameAtTime 遇到壞檔、未寫完嘅 mp4 會拋 RuntimeException
            return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"video thumbnail failed: "
                    + MainActivity.jsonSafe(String.valueOf(e.getMessage())) + "\"}");
        } finally {
            if (frame != null) frame.recycle();
            try { mmr.release(); } catch (Exception ignored) {}
        }
    }

    public HttpServer.ApiResponse photoDelete(Map<String, String> query) {
        String name = ApiValidator.require(query, "name");
        java.io.File f = findAlbumFile(name);
        if (f == null) {
            return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"file not found\"}");
        }
        if (!f.delete()) {
            return HttpServer.ApiResponse.ok("{\"ok\":false,\"error\":\"delete failed\"}");
        }
        // 通知媒體庫移除，系統相簿先唔會留低死縮圖
        try { appContext.sendBroadcast(new Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE, android.net.Uri.fromFile(f))); } catch (Exception ignored) {}
        return HttpServer.ApiResponse.ok("{\"ok\":true,\"deleted\":\"" + MainActivity.jsonSafe(name) + "\"}");
    }

    /** 相簿檔案串流（瀏覽器 &lt;video&gt;／下載用）：支援 HTTP Range，先可以 seek。
     *  只會串流 listAlbumFiles() 揀到嘅 .jpg／.mp4；name 不會拼進路徑（防路徑穿越）。
     *  由 MainActivity.handleStream 的 /stream/album 路由呼叫（已過 PanelAuth）。 */
    public void handleAlbumStream(java.net.Socket socket, Map<String, String> query,
            Map<String, String> headers) throws java.io.IOException {
        java.io.OutputStream out = socket.getOutputStream();
        String name = query != null ? query.get("name") : null;
        if (name == null || name.isEmpty()) {
            writeAlbumStreamError(out, 400, "Bad Request", "missing name");
            return;
        }
        java.io.File f = findAlbumFile(name);
        if (f == null || !f.isFile()) {
            writeAlbumStreamError(out, 404, "Not Found", "file not found");
            return;
        }
        long total = f.length();
        long start = 0;
        long end = total > 0 ? total - 1 : 0;
        boolean partial = false;
        String range = headers != null ? headers.get("range") : null;
        if (range != null && range.startsWith("bytes=")) {
            // 只處理單一 range（video 正常只會送一個）；多個 range 取第一個。
            String spec = range.substring(6).trim();
            int comma = spec.indexOf(',');
            if (comma >= 0) spec = spec.substring(0, comma);
            int dash = spec.indexOf('-');
            if (dash >= 0) {
                String first = spec.substring(0, dash).trim();
                String last = spec.substring(dash + 1).trim();
                try {
                    if (first.isEmpty()) {
                        long suffix = Long.parseLong(last);
                        if (suffix > 0) {
                            start = Math.max(0, total - suffix);
                            end = total - 1;
                            partial = true;
                        }
                    } else {
                        start = Long.parseLong(first);
                        end = last.isEmpty() ? total - 1 : Long.parseLong(last);
                        if (start < 0) start = 0;
                        if (end >= total) end = total - 1;
                        partial = true;
                    }
                } catch (NumberFormatException e) {
                    // 格式唔啱就當冇 Range，回完整檔案。
                    start = 0;
                    end = total > 0 ? total - 1 : 0;
                    partial = false;
                }
                if (partial && (start >= total || start > end)) {
                    byte[] msg = "{\"ok\":false,\"error\":\"range not satisfiable\"}".getBytes(StandardCharsets.UTF_8);
                    out.write(("HTTP/1.1 416 Range Not Satisfiable\r\n"
                            + "Content-Type: application/json; charset=utf-8\r\n"
                            + "Content-Range: bytes */" + total + "\r\n"
                            + "Content-Length: " + msg.length + "\r\n"
                            + "Access-Control-Allow-Origin: *\r\n"
                            + "Connection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                    out.write(msg);
                    out.flush();
                    return;
                }
            }
        }
        long length = total <= 0 ? 0 : end - start + 1;
        String contentType = isAlbumVideoName(f.getName()) ? "video/mp4" : "image/jpeg";
        StringBuilder head = new StringBuilder();
        head.append(partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
        head.append("Content-Type: ").append(contentType).append("\r\n");
        head.append("Content-Length: ").append(length).append("\r\n");
        head.append("Accept-Ranges: bytes\r\n");
        if (partial) {
            head.append("Content-Range: bytes ").append(start).append('-').append(end)
                    .append('/').append(total).append("\r\n");
        }
        head.append("Access-Control-Allow-Origin: *\r\n");
        head.append("Cache-Control: no-store, no-cache, must-revalidate, max-age=0\r\n");
        head.append("Connection: close\r\n\r\n");
        out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
        java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r");
        try {
            raf.seek(start);
            byte[] buf = new byte[64 * 1024];
            long remaining = length;
            while (remaining > 0) {
                int n = raf.read(buf, 0, (int) Math.min(buf.length, remaining));
                if (n < 0) break;
                out.write(buf, 0, n);
                remaining -= n;
            }
            out.flush();
        } finally {
            try { raf.close(); } catch (java.io.IOException ignored) {}
        }
    }

    /** 一個 zip 最多幾多個檔（request line 上限 8192 字元，names 以 "/" 相連）。 */
    private static final int ALBUM_ZIP_MAX = 100;

    /**
     * 相簿批量下載（多選）：把 {@code names}（以 "/" 分隔，檔名本身不可能含 "/"）打成一個 zip 即時串流。
     * jpg／mp4 已壓縮，所以用 NO_COMPRESSION（唔食 CPU、唔會暫存成個檔，串流到邊寫到邊）。
     * 同其他相簿入口一樣：先列一次資料夾再逐個比對檔名，唔會把 name 拼進路徑（防路徑穿越）；
     * 揀唔到嘅名（例如剛好被刪）靜靜跳過，全部揀唔到先回 404。無 Content-Length（串流中），
     * 靠 Connection: close 收尾。由 MainActivity.handleStream 的 /stream/album_zip 路由呼叫（已過 PanelAuth）。
     */
    public void handleAlbumZip(java.net.Socket socket, Map<String, String> query) throws java.io.IOException {
        java.io.OutputStream out = socket.getOutputStream();
        String names = query != null ? query.get("names") : null;
        if (names == null || names.isEmpty()) {
            writeAlbumStreamError(out, 400, "Bad Request", "missing names");
            return;
        }
        String[] parts = names.split("/");
        if (parts.length > ALBUM_ZIP_MAX) {
            writeAlbumStreamError(out, 400, "Bad Request", "too many names (max " + ALBUM_ZIP_MAX + ")");
            return;
        }
        java.util.Map<String, java.io.File> byName = new java.util.HashMap<String, java.io.File>();
        for (java.io.File f : listAlbumFiles()) byName.put(f.getName(), f);
        java.util.List<java.io.File> picked = new java.util.ArrayList<java.io.File>();
        java.util.Set<String> seen = new java.util.HashSet<String>();
        for (String p : parts) {
            String n = p.trim();
            if (n.isEmpty()) continue;
            java.io.File f = byName.get(n);
            if (f != null && seen.add(n)) picked.add(f);
        }
        if (picked.isEmpty()) {
            writeAlbumStreamError(out, 404, "Not Found", "file not found");
            return;
        }
        String stamp = new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
                .format(new java.util.Date());
        StringBuilder head = new StringBuilder();
        head.append("HTTP/1.1 200 OK\r\n");
        head.append("Content-Type: application/zip\r\n");
        head.append("Content-Disposition: attachment; filename=\"alpha2-album-").append(stamp).append(".zip\"\r\n");
        head.append("Access-Control-Allow-Origin: *\r\n");
        head.append("Cache-Control: no-store, no-cache, must-revalidate, max-age=0\r\n");
        head.append("Connection: close\r\n\r\n");
        out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
        java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(
                new java.io.BufferedOutputStream(out, 64 * 1024));
        zos.setLevel(java.util.zip.Deflater.NO_COMPRESSION);
        byte[] buf = new byte[64 * 1024];
        for (java.io.File f : picked) {
            java.io.FileInputStream in;
            try {
                in = new java.io.FileInputStream(f);
            } catch (java.io.FileNotFoundException gone) {
                continue; // 串流期間被刪：跳過
            }
            try {
                java.util.zip.ZipEntry e = new java.util.zip.ZipEntry(f.getName());
                e.setTime(f.lastModified());
                zos.putNextEntry(e);
                int n;
                while ((n = in.read(buf)) > 0) zos.write(buf, 0, n);
                zos.closeEntry();
            } finally {
                try { in.close(); } catch (java.io.IOException ignored) {}
            }
        }
        zos.finish();
        zos.flush();
    }

    private static void writeAlbumStreamError(java.io.OutputStream out, int status, String statusText,
            String error) throws java.io.IOException {
        byte[] msg = ("{\"ok\":false,\"error\":\"" + MainActivity.jsonSafe(error) + "\"}")
                .getBytes(StandardCharsets.UTF_8);
        out.write(("HTTP/1.1 " + status + " " + statusText + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + msg.length + "\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
        out.write(msg);
        out.flush();
    }

    // 播放機器人自身喇叭發出的「Sirrah」快門提示音（見
    // RingtoneCenter.playShutterCue() 的 javadoc）——由瀏覽器在相機／快照成功
    // 後立即呼叫，而不是在瀏覽器內合成點擊音效。
    public HttpServer.ApiResponse shutterSound() {
        ringtoneCenter.playShutterCue();
        return HttpServer.ApiResponse.okTrue();
    }

    public HttpServer.ApiResponse info() {
        return HttpServer.ApiResponse.ok("{\"ok\":true,"
                + "\"previewWidth\":" + cameraController.getPreviewWidth() + ","
                + "\"previewHeight\":" + cameraController.getPreviewHeight() + "}");
    }

    public HttpServer.ApiResponse fps() {
        double fps = cameraController.getFps();
        String fpsStr = String.format(java.util.Locale.US, "%.1f", fps);
        return HttpServer.ApiResponse.ok("{\"ok\":true,\"fps\":" + fpsStr + ",\"streaming\":" + cameraController.isStreaming() + "}");
    }

    // 數位變焦 x1-x5（硬件支援時映射到最接近 ratio，否則前端 CSS / 軟件裁切）
    public HttpServer.ApiResponse zoom(Map<String, String> query) {
        // 支援兩種用法：無參數=查詢，帶 zoom=設定並回當前狀態
        String zoomStr = query != null ? query.get("zoom") : null;
        if (zoomStr != null && !zoomStr.isEmpty()) {
            float z;
            try { z = Float.parseFloat(zoomStr.trim()); } catch (Exception e) { throw new IllegalArgumentException("parameter 'zoom' must be a number 1.0-5.0, got: " + zoomStr); }
            if (z < 1.0f || z > 5.0f) throw new IllegalArgumentException("parameter 'zoom' must be between 1.0 and 5.0, got: " + z);
            cameraController.setZoom(z);
            // 稍等硬件生效（最多 200ms）
            try { Thread.sleep(120); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
        }
        CameraController.ZoomInfo info = cameraController.getZoomInfoSync(1500);
        StringBuilder sb = new StringBuilder("{\"ok\":true,");
        sb.append("\"zoom\":").append(String.format(java.util.Locale.US, "%.1f", info.current)).append(",");
        sb.append("\"hardwareSupported\":").append(info.hardwareSupported).append(",");
        sb.append("\"maxZoom\":").append(info.maxZoom).append(",");
        sb.append("\"ratios\":[");
        if (info.ratios != null) {
            for (int i = 0; i < info.ratios.size(); i++) {
                if (i > 0) sb.append(",");
                sb.append(info.ratios.get(i));
            }
        }
        sb.append("]}");
        return HttpServer.ApiResponse.ok(sb.toString());
    }

    public HttpServer.ApiResponse supportedSizes() {
        java.util.List<android.hardware.Camera.Size> preview = cameraController.getSupportedPreviewSizesSync(4000);
        java.util.List<android.hardware.Camera.Size> picture = cameraController.getSupportedPictureSizesSync(4000);
        java.util.List<int[]> fpsRanges = cameraController.getSupportedPreviewFpsRangesSync(4000);
        StringBuilder sb = new StringBuilder("{\"ok\":true,\"preview\":[");
        if (preview != null) {
            boolean first = true;
            for (android.hardware.Camera.Size s : preview) {
                if (!first) sb.append(",");
                first = false;
                sb.append("\"").append(s.width).append("x").append(s.height).append("\"");
            }
        }
        sb.append("],\"picture\":[");
        if (picture != null) {
            boolean first = true;
            for (android.hardware.Camera.Size s : picture) {
                if (!first) sb.append(",");
                first = false;
                sb.append("\"").append(s.width).append("x").append(s.height).append("\"");
            }
        }
        sb.append("],\"fpsRanges\":[");
        if (fpsRanges != null) {
            boolean first = true;
            for (int[] r : fpsRanges) {
                if (!first) sb.append(",");
                first = false;
                sb.append("\"").append(r[0]/1000.0).append("-").append(r[1]/1000.0).append("\"");
            }
        }
        sb.append("],\"current\":\"").append(cameraController.getPreviewWidth()).append("x").append(cameraController.getPreviewHeight()).append("\"}");
        return HttpServer.ApiResponse.ok(sb.toString());
    }

    public HttpServer.ApiResponse resolution(Map<String, String> query) {
        if (isVideoRecording()) {
            return HttpServer.ApiResponse.ok(
                    "{\"ok\":false,\"error\":\"recording in progress, stop video first\"}");
        }
        // 跟 spec（w 1-4208，h 1-3120）顯式驗。
        int w = ApiValidator.requireIntRange(query, "w", 1, 4208);
        int h = ApiValidator.requireIntRange(query, "h", 1, 3120);
        cameraController.setRequestedResolution(w, h);
        // 在回應之前阻塞，直到相機確實已釋放——為何單靠 stopIfIdle() 在此不夠，見
        // forceStopAndWait() 的 javadoc（它不保證時機，只保證一旦閒置就「會」關
        // 閉）。
        cameraController.forceStopAndWait(3000);
        return HttpServer.ApiResponse.ok("{\"ok\":true,\"requestedWidth\":" + w
                + ",\"requestedHeight\":" + h + "}");
    }

    // -- 相機串流（透過「/stream/camera」的 MJPEG）-------------------------------

    private static final String MJPEG_BOUNDARY = "alpha2testpanelframe";
    /**
     * 將即時相機畫面以「multipart/x-mixed-replace」MJPEG 提供——每個瀏覽器的
     * 普通 &lt;img src="..."&gt; 本來就知道如何把這種格式呈現為類似影片的即
     * 時畫面，用戶端完全不需要 JS，這也是為何它是 stream/ 的 HTTP 路由而不是
     * WebSocket：&lt;img&gt; 標籤無法使用 WebSocket，但可以直接指向一個永遠
     * 不會結束回應的 URL。
     *
     * 在 HttpServer 工作執行緒上執行，並在用戶端保持連線期間一直阻塞，與
     * WebSocketServer.Connection.readLoop() 對「/ws」的做法相同——兩者都依賴
     * 執行緒池的「每連線一個快取執行緒」模型，而不需要 NIO。
     */
    public void handleCameraStream(java.net.Socket socket) throws java.io.IOException {
        CameraController.StartResult started = cameraController.start(8000);
        java.io.OutputStream out = socket.getOutputStream();
        if (started.error != null) {
            byte[] msg = ("Camera unavailable: " + started.error).getBytes(StandardCharsets.UTF_8);
            out.write(("HTTP/1.1 503 Service Unavailable\r\nContent-Length: " + msg.length
                    + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            out.write(msg);
            out.flush();
            return;
        }


        // 使用 BlockingQueue，而非直接從 onFrame() 寫出：onFrame() 在
        // CameraController 自己的相機執行緒上執行，必須立即返回（它同時也要把同
        // 一幀分送給所有其他已連線的串流用戶端）——不得因這條連線的 socket 寫入而
        // 阻塞，因為在緩慢／卡住的用戶端上，寫入可能停滯任意久。容量 1 加上「丟
        // 棄最舊者」的 offer，使這個 socket 的寫入執行緒始終處理最新的一幀，而不
        // 是在網路跟不上 30fps 時累積積壓。
        final java.util.concurrent.ArrayBlockingQueue<CameraController.Frame> queue =
                new java.util.concurrent.ArrayBlockingQueue<>(1);
        CameraController.FrameListener listener = new CameraController.FrameListener() {
            @Override
            public void onFrame(CameraController.Frame frame) {
                queue.poll(); // 若有等待中的過期幀，將其丟棄
                queue.offer(frame);
            }
        };
        cameraController.subscribe(listener);
        Log.d("CameraApi", "MJPEG connect, recording="
                + (videoCenter != null && videoCenter.isRecording()));
        int framesWritten = 0;
        try {
            // header 要喺 try 內寫：寫失敗（瀏覽器快速切換／中止連線）都要行 finally 的 cleanup，
            // 否則相機／麥克風（＋綠燈、喚醒詞被停）會一直開住。
            out.write(("HTTP/1.1 200 OK\r\n"
                    + "Content-Type: multipart/x-mixed-replace; boundary=" + MJPEG_BOUNDARY + "\r\n"
                    + "Cache-Control: no-store, no-cache, must-revalidate, max-age=0\r\n"
                    + "Access-Control-Allow-Origin: *\r\n"
                    + "Connection: close\r\n"
                    + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            while (true) {
                CameraController.Frame frame;
                try {
                    frame = queue.poll(10, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                if (frame == null) {
                    // 10 秒內沒有任何幀——相機很可能已死；就此停止，而不是讓連線（及執行緒池
                    // 執行緒）帶著凍結的畫面永遠開著。
                    break;
                }
                out.write(("--" + MJPEG_BOUNDARY + "\r\n"
                        + "Content-Type: image/jpeg\r\n"
                        + "Content-Length: " + frame.jpeg.length + "\r\n"
                        + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
                out.write(frame.jpeg);
                out.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
                out.flush(); // 每個部分都必須即時送達用戶端，不可累積成批
                framesWritten++;
            }
        } finally {
            Log.d("CameraApi", "MJPEG disconnect after frames=" + framesWritten);
            cameraController.unsubscribe(listener);
            // 只有在其他所有串流用戶端（若有）也都已斷線時，才會真正釋放相機——見
            // CameraController.stopIfIdle() 的 javadoc。
            cameraController.stopIfIdle();
        }
    }

}
