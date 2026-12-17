package com.open.alpha2;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.graphics.YuvImage;
import android.hardware.Camera;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 包裝舊版 android.hardware.Camera API（見 Alpha2OpenSdk 儲存庫中
 * docs/capabilities.md 的「Cameras / vision」）：機器人強制 camera2 進入
 * 舊版模式（camera2.portability.force_api=1），因此在這裡實際可用的是傳
 * 統 Camera API，而不是 android.hardware.camera2。
 *
 * 相機索引「不是」一般的 0=後置／1=前置——機器人文件記載前／後置為 98/99，
 * 但真機測試（韌體 v1.1.7.3.20，logcat_2026-07-27）顯示 98/99 都會立即以
 * 「invalid cameraId」失敗，而在此硬體上實際能開啟的是 0。因此
 * CAMERA_INDEX_CANDIDATES 先嘗試 0/1——否則那兩次必定失敗的嘗試，會在每一
 * 次串流啟動時多花一次 CameraService 往返，在此韌體上毫無好處——並保留
 * 98/99 作為其他韌體版本的退路，萬一在那些版本上文件記載的索引才是真的。
 *
 * 連續的網路攝影機式串流，「不是」單次拍照：相機只開啟「一次」並維持在預
 * 覽模式。每個預覽幀都交給 {@link Camera#setPreviewCallbackWithBuffer}
 * （緩衝佇列變體——普通的 setPreviewCallback() 會為每一幀重新配置新的
 * byte[]，在 30fps 下，光是垃圾回收的消耗就足以自己限制可達到的幀率），
 * 在程序內以 {@link YuvImage#compressToJpeg} 從相機原生的 NV21 轉成 JPEG，
 * 再扇出給每個已訂閱的串流用戶端。不再有每幀一次的
 * takePicture()/stopPreview()/release() 週期——光是那個開／關往返就要花上
 * 數百毫秒，使 30fps 在物理上不可能；capture() 過去在每次呼叫都要付出這
 * 個代價。
 *
 * 所有 Camera 呼叫都在擁有自己 Looper 的專屬背景執行緒上進行：Camera 的
 * 回呼是在開啟它的執行緒上傳遞，而該執行緒必須正在執行 Looper 才能接收它
 * 們。
 */
public class CameraController {
    private static final String TAG = "CameraController";
    private static final int[] CAMERA_INDEX_CANDIDATES = {0, 1, 98, 99};
    private static final int JPEG_QUALITY = 60;
    // 預設預覽 800x600（4:3，sensor 原生比例；人臉追蹤輸入 320x240 對對好除得盡，
    // 不必 crop/squash，見 FaceTrackCenter）。
    private static final int DEFAULT_PREVIEW_WIDTH = 800;
    private static final int DEFAULT_PREVIEW_HEIGHT = 600;
    private volatile int requestedWidth = DEFAULT_PREVIEW_WIDTH;
    private volatile int requestedHeight = DEFAULT_PREVIEW_HEIGHT;
    // 數位變焦 x1-x5（硬件支援時用 Camera.Parameters.setZoom，否則前端 CSS / 軟件裁切）
    private volatile float zoomFactor = 1.0f;
    private volatile long lastZoomChangeMs = 0;
    private volatile long previewStartedAtMs = 0;
    // 透過 addCallbackBuffer() 輪流使用兩個緩衝區，使相機驅動程式可在填充其
    // 中一個的同時，前一個仍在此執行緒上進行 JPEG 編碼。
    private static final int PREVIEW_BUFFER_COUNT = 2;

    /** 一幀 JPEG 加上單調遞增的序號，使停滯的訂閱者無需自備幀佇列，就能分辨
     * 「尚無新幀」（序號相同）與「漏了一些幀」（序號跳號）。 */
    public static final class Frame {
        public final byte[] jpeg;
        public final long seq;

        Frame(byte[] jpeg, long seq) {
            this.jpeg = jpeg;
            this.seq = seq;
        }
    }

    /** 訂閱以接收產生的每一幀 JPEG（在相機執行緒上呼叫——不得阻塞，也不得回呼
     * CameraController）。 */
    public interface FrameListener {
        void onFrame(Frame frame);
    }

    private HandlerThread cameraThread;
    private Handler cameraHandler;
    private volatile Camera camera;
    private volatile int previewWidth = DEFAULT_PREVIEW_WIDTH;
    private volatile int previewHeight = DEFAULT_PREVIEW_HEIGHT;
    private volatile long frameSeq = 0;
    private volatile long lastBufLogMs = 0;
    private volatile boolean textureDrainWarned = false;

    // -- 錄影期間 GL readback（實測：MediaRecorder 一錄影，preview callback 完全停派，
    //    但 MediaRecorder 照樣將真實預覽 render 入 dummyPreviewTexture ~24fps）。
    //    Texture drain listener（camera thread，EGL context 已 current）每 READBACK_EVERY_N
    //    幀抽一次：external texture → FBO → glReadPixels → Bitmap → JPEG → 餵回 listeners，
    //    令錄影期間 MJPEG／追蹤照有（活）幀。見 beginRecorderHandoff。 --
    private volatile boolean recorderHandoffActive = false;
    private boolean rbInitFailed = false;
    private int rbFbo = -1;
    private int rbTex = -1;
    private int rbProgram = -1;
    private int rbPosLoc = -1;
    private int rbTexLoc = -1;
    private int rbSamplerLoc = -1;
    private int rbWidth = 0;
    private int rbHeight = 0;
    private java.nio.ByteBuffer rbPixels;
    private java.nio.FloatBuffer rbQuadBuf;
    private java.nio.FloatBuffer rbTexBuf;
    private Bitmap rbBitmap;
    private final ByteArrayOutputStream rbJpegOut = new ByteArrayOutputStream();
    private int rbFailCount = 0;
    private long rbFrameCounter = 0;
    private static final int READBACK_EVERY_N = 3;
    private static final float[] RB_QUAD = {-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f};
    // 實測（樣本亮度梯度對比）：SurfaceTexture v=0 直接對應畫面底行，不必反轉。
    private static final float[] RB_TEX = {0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f};
    private static final String RB_VS =
            "attribute vec4 aPos;\n"
            + "attribute vec2 aTex;\n"
            + "varying vec2 vTex;\n"
            + "void main() { gl_Position = aPos; vTex = aTex; }\n";
    private static final String RB_FS =
            "#extension GL_OES_EGL_image_external : require\n"
            + "precision mediump float;\n"
            + "varying vec2 vTex;\n"
            + "uniform samplerExternalOES sTex;\n"
            + "void main() { gl_FragColor = texture2D(sTex, vTex); }\n";
    private volatile Frame lastFrame;
    private final Set<FrameListener> listeners = new CopyOnWriteArraySet<>();

    /** Thread.sleep 共用形（UbxPlayer.joinQuietly 與系）：瞇 ms；被 interrupt 就補回
     *  interrupt flag 並回 false。caller 按自己回傳型別收尾（PhotoResult.fail／
     *  return false／照行）。之前各處逐字一樣的 try/catch 收斂到這裡。 */
    private static boolean sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        return true;
    }

    /** getSupported*Sync 三份共用：逐個 index 試開相機（之前三份逐字一樣）。開不到回 null。 */
    private static android.hardware.Camera openFallbackCamera() {
        for (int idx : CAMERA_INDEX_CANDIDATES) {
            try { return android.hardware.Camera.open(idx); } catch (Exception ignored) {}
        }
        return null;
    }

    /** getSupported*Sync 三份共用 finally：放掉臨時開的相機＋開閘（之前三份逐字一樣）。 */
    private static void releaseTmpAndCountDown(android.hardware.Camera tmp, CountDownLatch latch) {
        if (tmp != null) { try { tmp.release(); } catch (Exception ignored) {} }
        latch.countDown();
    }

    /** CountDownLatch.await 共用形（sleepQuietly 與系）：等 timeout；被 interrupt
     *  就補回 interrupt flag 並回 false。注意：timeout 照回 true——舊碼三處都不看
     *  await() 本身回值，僅理 interrupt，這裡保留這個語義。 */
    private static boolean awaitQuietly(CountDownLatch latch, long timeout, TimeUnit unit) {
        try {
            latch.await(timeout, unit);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        return true;
    }
    // FPS 計算：滑動窗口記錄最近幀的時間戳（nanoTime），用於計算實時 FPS
    private final java.util.ArrayDeque<Long> fpsTimestamps = new java.util.ArrayDeque<>();
    private static final int FPS_WINDOW_SIZE = 30;

    /** 實際使用中的預覽解析度（可能與請求的尺寸不同——見
     * closestSupportedPreviewSize()）。相機至少開啟過一次後才有效；在此之前
     * 回傳所請求的預設值。 */
    public int getPreviewWidth() {
        return previewWidth;
    }

    public int getPreviewHeight() {
        return previewHeight;
    }

    /** 設定下次開啟相機時所要請求的解析度。對已在運行的串流無效——請先停止它
     * （stopIfIdle()／已無監聽者，或 shutdown()）再重新連線，新解析度才會生
     * 效，因為 Camera 不支援在串流時變更預覽尺寸。 */
    public void setRequestedResolution(int width, int height) {
        requestedWidth = width;
        requestedHeight = height;
    }

    /** 同步查詢 driver 硬件人臉偵測支援（Camera.Parameters.getMaxNumDetectedFaces，API 14+）。
     *  回值 >0 代表可用 Camera.startFaceDetection() 零 CPU 全預覽速率取臉框
     *  （軟件 FaceDetector 之外另一條路，見 FaceTrackCenter）；0＝不支持，-1＝查不到／超時。 */
    public int getMaxNumDetectedFacesSync(long timeoutMs) {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<Integer> result = new AtomicReference<>();
        startCameraThreadIfNeeded();
        cameraHandler.post(new Runnable() {
            @Override public void run() {
                android.hardware.Camera tmp = null;
                try {
                    if (camera != null) {
                        result.set(camera.getParameters().getMaxNumDetectedFaces());
                    } else {
                        tmp = openFallbackCamera();
                        if (tmp != null) result.set(tmp.getParameters().getMaxNumDetectedFaces());
                        else result.set(-1);
                    }
                } catch (Exception e) { result.set(-1); }
                finally {
                    releaseTmpAndCountDown(tmp, latch);
                }
            }
        });
        awaitQuietly(latch, timeoutMs, TimeUnit.MILLISECONDS);
        Integer v = result.get();
        return v != null ? v : -1;
    }
    /** 取回相機硬件報告的全部支援 preview/picture 尺寸（需在 camera 線程上讀取參數） */
    public java.util.List<android.hardware.Camera.Size> getSupportedPreviewSizesSync(long timeoutMs) {
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicReference<java.util.List<android.hardware.Camera.Size>> result = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicReference<String> err = new java.util.concurrent.atomic.AtomicReference<>();
        startCameraThreadIfNeeded();
        cameraHandler.post(new Runnable() {
            @Override public void run() {
                android.hardware.Camera tmp = null;
                boolean openedHere = false;
                try {
                    if (camera != null) {
                        result.set(camera.getParameters().getSupportedPreviewSizes());
                    } else {
                        tmp = openFallbackCamera();
                        if (tmp == null) { err.set("Camera.open failed for all indices"); }
                        else { result.set(tmp.getParameters().getSupportedPreviewSizes()); }
                    }
                } catch (Exception e) { err.set(e.getMessage()); }
                finally {
                    releaseTmpAndCountDown(tmp, latch);
                }
            }
        });
        awaitQuietly(latch, timeoutMs, TimeUnit.MILLISECONDS);
        if (err.get() != null) return null;
        return result.get();
    }
    public java.util.List<android.hardware.Camera.Size> getSupportedPictureSizesSync(long timeoutMs) {
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicReference<java.util.List<android.hardware.Camera.Size>> result = new java.util.concurrent.atomic.AtomicReference<>();
        startCameraThreadIfNeeded();
        cameraHandler.post(new Runnable() {
            @Override public void run() {
                android.hardware.Camera tmp = null;
                try {
                    if (camera != null) {
                        result.set(camera.getParameters().getSupportedPictureSizes());
                    } else {
                        tmp = openFallbackCamera();
                        if (tmp != null) result.set(tmp.getParameters().getSupportedPictureSizes());
                    }
                } catch (Exception ignored) { result.set(null); }
                finally {
                    releaseTmpAndCountDown(tmp, latch);
                }
            }
        });
        awaitQuietly(latch, timeoutMs, TimeUnit.MILLISECONDS);
        return result.get();
    }
    public java.util.List<int[]> getSupportedPreviewFpsRangesSync(long timeoutMs) {
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicReference<java.util.List<int[]>> result = new java.util.concurrent.atomic.AtomicReference<>();
        startCameraThreadIfNeeded();
        cameraHandler.post(new Runnable() {
            @Override public void run() {
                android.hardware.Camera tmp = null;
                try {
                    if (camera != null) {
                        result.set(camera.getParameters().getSupportedPreviewFpsRange());
                    } else {
                        tmp = openFallbackCamera();
                        if (tmp != null) result.set(tmp.getParameters().getSupportedPreviewFpsRange());
                    }
                } catch (Exception ignored) {}
                finally {
                    releaseTmpAndCountDown(tmp, latch);
                }
            }
        });
        awaitQuietly(latch, timeoutMs, TimeUnit.MILLISECONDS);
        return result.get();
    }

    /** 開啟相機的結果：null 表示成功。 */
    public static final class StartResult {
        public final String error;
        private StartResult(String error) { this.error = error; }
        static StartResult ok() { return new StartResult(null); }
        static StartResult fail(String error) { return new StartResult(error); }
    }

    /**
     * 開啟相機（若尚未開啟）並開始連續預覽。可安全重複呼叫——若相機已在串流則
     * 為空操作。會阻塞呼叫執行緒（不得為主執行緒），直到相機已啟動或失敗。
     */
    public StartResult start(long timeoutMs) {
        if (com.ubtechinc.alpha.hardware.MotionLock.isFull()) return StartResult.fail("low battery power lock"); // 低電量鎖
        if (camera != null) {
            return StartResult.ok();
        }
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<String> error = new AtomicReference<>();

        startCameraThreadIfNeeded();
        cameraHandler.post(new Runnable() {
            @Override
            public void run() {
                if (camera != null) {
                    latch.countDown();
                    return;
                }
                for (int index : CAMERA_INDEX_CANDIDATES) {
                    try {
                        camera = Camera.open(index);
                        Log.i(TAG, "Camera.open(" + index + ") succeeded");
                        break;
                    } catch (RuntimeException e) {
                        Log.w(TAG, "Camera.open(" + index + ") failed: " + e.getMessage());
                    }
                }
                if (camera == null) {
                    error.set("Camera.open() failed for all candidate indices "
                            + java.util.Arrays.toString(CAMERA_INDEX_CANDIDATES));
                    latch.countDown();
                    return;
                }
                try {
                    startPreviewLocked();
                } catch (Exception e) {
                    error.set("Failed to start preview: " + e.getMessage());
                    safeReleaseOnCameraThread();
                    latch.countDown();
                    return;
                }
                latch.countDown();
            }
        });

        try {
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                // 逾時唔代表 open 取消：排咗隊嘅 Runnable 之後仍會開相機＋起預覽，呼叫方已經當失敗唔會再 stop。
                // stopIfIdle() 排喺佢後面（同一條 handler，FIFO），冇 listener 就 release。
                stopIfIdle();
                return StartResult.fail("Timed out opening camera");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            stopIfIdle();
            return StartResult.fail("Interrupted while opening camera");
        }
        String err = error.get();
        return err != null ? StartResult.fail(err) : StartResult.ok();
    }

    /** 必須在相機執行緒上執行；設定預覽尺寸、像素格式、回收使用的回呼緩衝區，
     * 並要求相機回報支援的最高幀率（若未列出任何幀率，則退回驅動程式選擇的預
     * 設值）。 */
    /** 在控制器的整個生命週期內保持存活，使 dummyPreviewTexture 背後的 GL 紋
     * 理在相機可能串流的期間持續有效；於 shutdown() 中拆除。 */
    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;
    private int previewTextureId = -1;
    private SurfaceTexture dummyPreviewTexture;

    /**
     * 建立最小的 1x1 pbuffer 背景 EGL context，純粹是讓 glGenTextures() 有目
     * 前的 GL context 可從中配置真正的紋理名稱。Camera.setPreviewTexture()
     * 需要 SurfaceTexture，但在此硬體的相機 HAL 上，以紋理 id 0（GL 的「未綁
     * 定紋理」佔位值，而非已配置的紋理）建構的 SurfaceTexture 會使
     * cameraDisplayBufferCreate() 以錯誤 -19 失敗——相機能開啟、
     * startPreview() 回報成功，但從未傳遞任何預覽幀，所以串流就這樣卡住。真
     * 正配置出來的紋理 id 即可修好這個問題。
     */
    private void ensurePreviewTextureLocked() throws Exception {
        if (dummyPreviewTexture != null) {
            return;
        }
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
            throw new Exception("eglGetDisplay failed");
        }
        int[] version = new int[2];
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            throw new Exception("eglInitialize failed");
        }
        int[] configAttribs = {
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_NONE
        };
        EGLConfig[] configs = new EGLConfig[1];
        int[] numConfigs = new int[1];
        if (!EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0)
                || numConfigs[0] <= 0) {
            throw new Exception("eglChooseConfig failed");
        }
        int[] contextAttribs = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
        eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT,
                contextAttribs, 0);
        if (eglContext == EGL14.EGL_NO_CONTEXT) {
            throw new Exception("eglCreateContext failed");
        }
        int[] pbufferAttribs = {EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE};
        eglSurface = EGL14.eglCreatePbufferSurface(eglDisplay, configs[0], pbufferAttribs, 0);
        if (eglSurface == EGL14.EGL_NO_SURFACE) {
            throw new Exception("eglCreatePbufferSurface failed");
        }
        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            throw new Exception("eglMakeCurrent failed");
        }

        int[] textures = new int[1];
        GLES20.glGenTextures(1, textures, 0);
        previewTextureId = textures[0];
        if (previewTextureId == 0) {
            throw new Exception("glGenTextures returned 0 (no valid texture allocated)");
        }
        dummyPreviewTexture = new SurfaceTexture(previewTextureId);
        // 取走 frame 才不會塞爆 BufferQueue：updateTexImage 要有 current EGL context，
        // listener 在 camera thread fire，setup 時 make current 那個 context 仍在。
        // 錄影期間 MediaRecorder 將預覽 render 入這個 texture（preview callback 停派），
        // 就靠這裡 readback 出 JPEG 餵回 listeners（見 maybePublishReadbackFrameLocked）。
        dummyPreviewTexture.setOnFrameAvailableListener(
                new SurfaceTexture.OnFrameAvailableListener() {
                    @Override public void onFrameAvailable(SurfaceTexture st) {
                        try {
                            st.updateTexImage();
                            if (recorderHandoffActive) {
                                maybePublishReadbackFrameLocked();
                            }
                        } catch (Throwable t) {
                            if (!textureDrainWarned) {
                                textureDrainWarned = true;
                                Log.w(TAG, "texture drain failed: " + t);
                            }
                        }
                    }
                });
    }

    /** beginRecorderHandoff 後（camera thread）開 readback：確保 GL context current＋pipeline 就緒。 */
    private void armRecorderReadbackLocked() {
        rbFailCount = 0;
        rbFrameCounter = 0;
        try {
            EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext);
        } catch (Throwable ignored) {
        }
        recorderHandoffActive = initReadbackGlLocked();
        if (recorderHandoffActive) {
            Log.d(TAG, "recorder readback armed (" + previewWidth + "x" + previewHeight + ")");
        } else {
            Log.w(TAG, "recorder readback unavailable - 錄影期間預覽唔會有新幀");
        }
    }

    /** 建 GL readback pipeline（FBO＋external texture shader；camera thread 專用）。 */
    private boolean initReadbackGlLocked() {
        if (rbInitFailed) return false;
        if (rbProgram > 0 && rbWidth == previewWidth && rbHeight == previewHeight) {
            return true;
        }
        releaseReadbackGlLocked();
        try {
            int[] tex = new int[1];
            GLES20.glGenTextures(1, tex, 0);
            rbTex = tex[0];
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, rbTex);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, previewWidth,
                    previewHeight, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER,
                    GLES20.GL_NEAREST);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER,
                    GLES20.GL_NEAREST);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S,
                    GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T,
                    GLES20.GL_CLAMP_TO_EDGE);
            int[] fbo = new int[1];
            GLES20.glGenFramebuffers(1, fbo, 0);
            rbFbo = fbo[0];
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, rbFbo);
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                    GLES20.GL_TEXTURE_2D, rbTex, 0);
            int status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER);
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
            if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
                throw new Exception("FBO incomplete: 0x" + Integer.toHexString(status));
            }
            int vs = compileShaderLocked(GLES20.GL_VERTEX_SHADER, RB_VS);
            int fs = compileShaderLocked(GLES20.GL_FRAGMENT_SHADER, RB_FS);
            rbProgram = GLES20.glCreateProgram();
            GLES20.glAttachShader(rbProgram, vs);
            GLES20.glAttachShader(rbProgram, fs);
            GLES20.glLinkProgram(rbProgram);
            int[] linked = new int[1];
            GLES20.glGetProgramiv(rbProgram, GLES20.GL_LINK_STATUS, linked, 0);
            GLES20.glDeleteShader(vs);
            GLES20.glDeleteShader(fs);
            if (linked[0] == 0) {
                throw new Exception("link failed: " + GLES20.glGetProgramInfoLog(rbProgram));
            }
            rbPosLoc = GLES20.glGetAttribLocation(rbProgram, "aPos");
            rbTexLoc = GLES20.glGetAttribLocation(rbProgram, "aTex");
            rbSamplerLoc = GLES20.glGetUniformLocation(rbProgram, "sTex");
            rbQuadBuf = java.nio.ByteBuffer.allocateDirect(RB_QUAD.length * 4)
                    .order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer();
            rbQuadBuf.put(RB_QUAD).position(0);
            rbTexBuf = java.nio.ByteBuffer.allocateDirect(RB_TEX.length * 4)
                    .order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer();
            rbTexBuf.put(RB_TEX).position(0);
            rbPixels = java.nio.ByteBuffer.allocateDirect(previewWidth * previewHeight * 4);
            rbBitmap = Bitmap.createBitmap(previewWidth, previewHeight, Bitmap.Config.ARGB_8888);
            rbWidth = previewWidth;
            rbHeight = previewHeight;
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "readback GL init failed", t);
            releaseReadbackGlLocked();
            rbInitFailed = true;
            return false;
        }
    }

    private static int compileShaderLocked(int type, String src) throws Exception {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, src);
        GLES20.glCompileShader(shader);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) {
            String log = GLES20.glGetShaderInfoLog(shader);
            GLES20.glDeleteShader(shader);
            throw new Exception("shader compile failed: " + log);
        }
        return shader;
    }

    private void releaseReadbackGlLocked() {
        try {
            if (rbFbo != -1) {
                GLES20.glDeleteFramebuffers(1, new int[]{rbFbo}, 0);
            }
            if (rbTex != -1) {
                GLES20.glDeleteTextures(1, new int[]{rbTex}, 0);
            }
            if (rbProgram != -1) {
                GLES20.glDeleteProgram(rbProgram);
            }
        } catch (Throwable ignored) {
        }
        rbFbo = -1;
        rbTex = -1;
        rbProgram = -1;
        rbWidth = 0;
        rbHeight = 0;
        rbPixels = null;
        rbQuadBuf = null;
        rbTexBuf = null;
        rbBitmap = null;
    }

    /** 錄影期間由 SurfaceTexture 抽幀（每 READBACK_EVERY_N 幀一次）→ JPEG → 餵 listeners。 */
    private void maybePublishReadbackFrameLocked() {
        if (rbProgram <= 0 || rbFailCount >= 5) return;
        if ((++rbFrameCounter % READBACK_EVERY_N) != 0) return;
        try {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, rbFbo);
            GLES20.glViewport(0, 0, rbWidth, rbHeight);
            GLES20.glUseProgram(rbProgram);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, previewTextureId);
            GLES20.glUniform1i(rbSamplerLoc, 0);
            GLES20.glEnableVertexAttribArray(rbPosLoc);
            GLES20.glVertexAttribPointer(rbPosLoc, 2, GLES20.GL_FLOAT, false, 0, rbQuadBuf);
            GLES20.glEnableVertexAttribArray(rbTexLoc);
            GLES20.glVertexAttribPointer(rbTexLoc, 2, GLES20.GL_FLOAT, false, 0, rbTexBuf);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            GLES20.glDisableVertexAttribArray(rbPosLoc);
            GLES20.glDisableVertexAttribArray(rbTexLoc);
            rbPixels.position(0);
            GLES20.glReadPixels(0, 0, rbWidth, rbHeight, GLES20.GL_RGBA,
                    GLES20.GL_UNSIGNED_BYTE, rbPixels);
            rbPixels.position(0);
            rbBitmap.copyPixelsFromBuffer(rbPixels);
            rbJpegOut.reset();
            rbBitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, rbJpegOut);
            byte[] jpeg = rbJpegOut.toByteArray();
            if (jpeg.length > 0) {
                Frame frame = new Frame(jpeg, ++frameSeq);
                lastFrame = frame;
                synchronized (CameraController.this) {
                    long now = System.nanoTime();
                    fpsTimestamps.addLast(now);
                    while (fpsTimestamps.size() > FPS_WINDOW_SIZE) {
                        fpsTimestamps.removeFirst();
                    }
                }
                for (FrameListener l : listeners) {
                    try {
                        l.onFrame(frame);
                    } catch (Exception ignored) {
                    }
                }
            }
        } catch (Throwable t) {
            rbFailCount++;
            Log.w(TAG, "readback frame failed (" + rbFailCount + ")", t);
        } finally {
            try {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
            } catch (Throwable ignored) {
            }
        }
    }

    private void releasePreviewTextureLocked() {
        releaseReadbackGlLocked();
        if (dummyPreviewTexture != null) {
            try {
                dummyPreviewTexture.release();
            } catch (Exception ignored) {
            }
            dummyPreviewTexture = null;
        }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT);
            if (eglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, eglSurface);
                eglSurface = EGL14.EGL_NO_SURFACE;
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext);
                eglContext = EGL14.EGL_NO_CONTEXT;
            }
            EGL14.eglTerminate(eglDisplay);
            eglDisplay = EGL14.EGL_NO_DISPLAY;
        }
        previewTextureId = -1;
    }

    private void startPreviewLocked() throws Exception {
        Camera.Parameters params = camera.getParameters();

        Camera.Size bestSize = closestSupportedPreviewSize(params, requestedWidth, requestedHeight);
        if (bestSize != null) {
            params.setPreviewSize(bestSize.width, bestSize.height);
            previewWidth = bestSize.width;
            previewHeight = bestSize.height;
        } else {
            previewWidth = params.getPreviewSize().width;
            previewHeight = params.getPreviewSize().height;
        }

        params.setPreviewFormat(ImageFormat.NV21); // YuvImage.compressToJpeg 需要 NV21／YUY2

        int[] bestFpsRange = highestSupportedFpsRange(params);
        if (bestFpsRange != null) {
            params.setPreviewFpsRange(bestFpsRange[0], bestFpsRange[1]);
        }
        // 對焦模式 — 優先連續圖片對焦，次選自動，避免快門時未對焦
        try {
            List<String> focusModes = params.getSupportedFocusModes();
            if (focusModes != null) {
                if (focusModes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)) {
                    params.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
                } else if (focusModes.contains(Camera.Parameters.FOCUS_MODE_AUTO)) {
                    params.setFocusMode(Camera.Parameters.FOCUS_MODE_AUTO);
                }
            }
        } catch (Throwable ignore) {}
        // 曝光補償歸零，避免過曝（部分 HAL 上次拍照後殘留 +2）
        try {
            int minEc = params.getMinExposureCompensation();
            int maxEc = params.getMaxExposureCompensation();
            if (minEc <= 0 && 0 <= maxEc) {
                try { params.setExposureCompensation(0); } catch (Throwable ignore2) {}
            }
            try {
                List<String> scenes = params.getSupportedSceneModes();
                if (scenes != null && scenes.contains(Camera.Parameters.SCENE_MODE_AUTO)) {
                    params.setSceneMode(Camera.Parameters.SCENE_MODE_AUTO);
                }
            } catch (Throwable ignore2) {}
            try {
                List<String> wbs = params.getSupportedWhiteBalance();
                if (wbs != null && wbs.contains(Camera.Parameters.WHITE_BALANCE_AUTO)) {
                    params.setWhiteBalance(Camera.Parameters.WHITE_BALANCE_AUTO);
                }
            } catch (Throwable ignore2) {}
        } catch (Throwable ignore) {}

        camera.setParameters(params);
        // 若已有 zoom 設定，立即套用硬件變焦（需在 setParameters 之後再取一次新 params）
        if (Math.abs(zoomFactor - 1.0f) > 0.01f) {
            try { applyHardwareZoomLocked(zoomFactor); } catch (Throwable ignore) {}
        }

        Log.i(TAG, "Preview resolution: " + previewWidth + "x" + previewHeight
                + " (requested " + requestedWidth + "x" + requestedHeight + ")"
                + ", fps range: " + (bestFpsRange != null
                        ? (bestFpsRange[0] / 1000.0) + "-" + (bestFpsRange[1] / 1000.0)
                        : "driver default"));

        int bufSize = previewWidth * previewHeight
                * ImageFormat.getBitsPerPixel(ImageFormat.NV21) / 8;
        for (int i = 0; i < PREVIEW_BUFFER_COUNT; i++) {
            camera.addCallbackBuffer(new byte[bufSize]);
        }
        camera.setPreviewCallbackWithBuffer(new Camera.PreviewCallback() {
            @Override
            public void onPreviewFrame(byte[] data, Camera cam) {
                try {
                    byte[] jpeg = nv21ToJpeg(data, previewWidth, previewHeight);
                    Frame frame = new Frame(jpeg, ++frameSeq);
                    lastFrame = frame;
                    // 記錄 FPS 時間戳
                    synchronized (CameraController.this) {
                        long now = System.nanoTime();
                        fpsTimestamps.addLast(now);
                        while (fpsTimestamps.size() > FPS_WINDOW_SIZE) {
                            fpsTimestamps.removeFirst();
                        }
                    }
                    for (FrameListener l : listeners) {
                        try {
                            l.onFrame(frame);
                        } catch (Exception ignored) {
                            // 一個有問題的訂閱者不得阻止幀送達其他訂閱者。
                        }
                    }
                } catch (Exception e) {
                    Log.w(TAG, "Failed to encode preview frame", e);
                } finally {
                    // 將同一個緩衝區交還給驅動程式重複使用——使用
                    // setPreviewCallbackWithBuffer 時為必要（不同於單緩衝區的
                    // setPreviewCallback()，驅動程式「不會」自動回收這些緩衝區）。
                    // try/catch：錄影期間相機已 unlock 給 MediaRecorder（見
                    // beginRecorderHandoff），這裡 fail 都不可以炸了相機 thread；真是
                    // 不收 buffer 的話回調會在 2 格後自然停，只影響預覽不會影響錄影。
                    try {
                        if (camera != null) {
                            camera.addCallbackBuffer(data);
                        }
                    } catch (Throwable t) {
                        // 診斷用：unlock 後回收 buffer 若被拒，log 出來（1 秒最多一次）。
                        long now = android.os.SystemClock.elapsedRealtime();
                        if (now - lastBufLogMs >= 1000) {
                            lastBufLogMs = now;
                            Log.w(TAG, "addCallbackBuffer during handoff failed: " + t);
                        }
                    }
                }
            }
        });

        // 即使從不顯示任何內容，仍需要一個預覽目標——沒有設定的話，startPreview()
        // 完全不會傳遞任何幀。為何這必須由真正的 GL 紋理支撐，而不是
        // SurfaceTexture(0)，見 ensurePreviewTextureLocked()。
        ensurePreviewTextureLocked();
        camera.setPreviewTexture(dummyPreviewTexture);
        camera.startPreview();
        previewStartedAtMs = System.currentTimeMillis();
    }

    private static byte[] nv21ToJpeg(byte[] nv21, int width, int height) {
        YuvImage yuv = new YuvImage(nv21, ImageFormat.NV21, width, height, null);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        yuv.compressToJpeg(new Rect(0, 0, width, height), JPEG_QUALITY, out);
        return out.toByteArray();
    }

    /** preview／picture 共用的最近面積匹配（之前兩份除了讀哪個 list 外逐字一樣）。 */
    private static Camera.Size closestSizeByArea(java.util.List<Camera.Size> sizes,
            int wantWidth, int wantHeight) {
        if (sizes == null || sizes.isEmpty()) {
            return null;
        }
        Camera.Size best = null;
        long bestDiff = Long.MAX_VALUE;
        long wantArea = (long) wantWidth * wantHeight;
        for (Camera.Size s : sizes) {
            long diff = Math.abs((long) s.width * s.height - wantArea);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = s;
            }
        }
        return best;
    }

    /** 挑選與請求的寬／高面積差最小的支援預覽尺寸，因為大多數舊版 Camera HAL
     * 會直接拒絕任意尺寸。若驅動程式完全沒有回報支援尺寸清單則回傳 null。 */
    private static Camera.Size closestSupportedPreviewSize(Camera.Parameters params,
            int wantWidth, int wantHeight) {
        return closestSizeByArea(params.getSupportedPreviewSizes(), wantWidth, wantHeight);
    }

    /** 挑選最大 fps 最高的支援 FPS 範圍（依 Camera.Parameters 的約定，數值單
     * 位為千分之一幀每秒，例如 30000 = 30fps）。若驅動程式沒有回報範圍清單則
     * 回傳 null。 */
    private static int[] highestSupportedFpsRange(Camera.Parameters params) {
        List<int[]> ranges = params.getSupportedPreviewFpsRange();
        if (ranges == null || ranges.isEmpty()) {
            return null;
        }
        int[] best = null;
        for (int[] range : ranges) {
            if (best == null
                    || range[Camera.Parameters.PREVIEW_FPS_MAX_INDEX]
                        > best[Camera.Parameters.PREVIEW_FPS_MAX_INDEX]) {
                best = range;
            }
        }
        return best;
    }

    /** 單次 camera.takePicture() 拍攝的結果（見下方 takePhoto()）。 */
    public static final class PhotoResult {
        public final byte[] jpeg;
        public final String error;
        private PhotoResult(byte[] jpeg, String error) {
            this.jpeg = jpeg;
            this.error = error;
        }
        static PhotoResult ok(byte[] jpeg) { return new PhotoResult(jpeg, null); }
        static PhotoResult fail(String error) { return new PhotoResult(null, error); }
    }

    // 真正單張拍攝：不用 preview frame（沒有經過 HAL 完整單張 AE/AF/降噪 pipeline），
    // 用 Camera1 legacy API camera.takePicture(shutter, raw, jpeg) 拍一次；
    // jpeg callback 的才是 driver 做完 AE/AF 收斂＋完整 ISP pipeline 的相。
    // （要求 start() 已成功；用現有 camera 實例。）
    //
    // Camera1 API 的 takePicture() 會讓 driver 自動 stopPreview() (拍完照不會自動
    // 繼續 preview) - 這個 method 完成之後會重新 startPreview(), 保持
    // camera/snapshot MJPEG streaming 的其他 subscriber 不受影響 (只是拍照時有
    // 一瞬間的 streaming 中斷, 對單一 take_photo call 來說可接受)。
    //
    // 解析度: 沿用 closestSupportedPreviewSize() 一樣的「最接近所求 area」選法, 但
    // 這裡改用 getSupportedPictureSizes() (真正拍攝解析度清單), 不再用
    // getSupportedPreviewSizes() (streaming 用的小解析度清單, 通常選擇範圍小於拍攝
    // 清單很多) - 保留用戶已核實過對的 480x360 request size, 純粹換一個更對的
    // supported-sizes 來源來選。
    public PhotoResult takePhoto(final int wantWidth, final int wantHeight, long timeoutMs) {
        if (camera == null) {
            return PhotoResult.fail("camera not started - call start() first");
        }
        long overallDeadline = System.currentTimeMillis() + timeoutMs;
        // 1) 等 AE/AF 收斂（在呼叫線程 polling，不阻塞 cameraHandler 的預覽回調）
        long readyBudget = Math.min(2200, Math.max(0, overallDeadline - System.currentTimeMillis()));
        boolean ready = waitForPreviewReady(readyBudget);
        if (!ready) Log.w(TAG, "takePhoto: preview not fully ready after " + readyBudget + "ms, proceeding anyway (may be dark/blurry)");
        else Log.i(TAG, "takePhoto: preview ready, elapsed=" + (System.currentTimeMillis() - previewStartedAtMs) + "ms fps=" + String.format(java.util.Locale.US, "%.1f", getFps()));

        // 2) 設定 picture size（投遞到 cameraHandler 並等待）
        final CountDownLatch sizeLatch = new CountDownLatch(1);
        final AtomicReference<String> sizeError = new AtomicReference<>();
        cameraHandler.post(new Runnable() {
            @Override public void run() {
                if (camera == null) { sizeError.set("camera released before setPictureSize"); sizeLatch.countDown(); return; }
                try {
                    Camera.Parameters params = camera.getParameters();
                    Camera.Size bestPictureSize = closestSupportedPictureSize(params, wantWidth, wantHeight);
                    if (bestPictureSize != null) {
                        params.setPictureSize(bestPictureSize.width, bestPictureSize.height);
                        camera.setParameters(params);
                        Log.i(TAG, "takePicture() picture size: " + bestPictureSize.width + "x" + bestPictureSize.height + " (requested " + wantWidth + "x" + wantHeight + ")");
                    } else Log.w(TAG, "takePicture(): driver reported no supported picture sizes, using driver default");
                } catch (Exception e) { sizeError.set("Failed to set picture size: " + e.getMessage()); }
                finally { sizeLatch.countDown(); }
            }
        });
        try {
            long remain = overallDeadline - System.currentTimeMillis();
            if (remain <= 0 || !sizeLatch.await(Math.min(1000, remain), TimeUnit.MILLISECONDS)) {
                return PhotoResult.fail("Timed out setting picture size");
            }
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); return PhotoResult.fail("Interrupted while setting picture size"); }
        if (sizeError.get() != null) return PhotoResult.fail(sizeError.get());

        // 3) 對焦：查詢當前 focusMode，AUTO/MACRO 需觸發一次 autoFocus，連續模式則短暫等待
        final AtomicReference<String> focusModeRef = new AtomicReference<>();
        final CountDownLatch modeLatch = new CountDownLatch(1);
        cameraHandler.post(new Runnable() {
            @Override public void run() {
                try { if (camera != null) focusModeRef.set(camera.getParameters().getFocusMode()); } catch (Throwable ignore) {}
                finally { modeLatch.countDown(); }
            }
        });
        awaitQuietly(modeLatch, 800, TimeUnit.MILLISECONDS);
        String mode = focusModeRef.get();
        boolean needAf = mode == null || Camera.Parameters.FOCUS_MODE_AUTO.equals(mode) || Camera.Parameters.FOCUS_MODE_MACRO.equals(mode);
        if (!needAf) {
            if (!sleepQuietly(180)) return PhotoResult.fail("Interrupted before shutter");
        } else {
            final CountDownLatch afLatch = new CountDownLatch(1);
            cameraHandler.post(new Runnable() {
                @Override public void run() {
                    if (camera == null) { afLatch.countDown(); return; }
                    try {
                        try { camera.cancelAutoFocus(); } catch (Throwable ignore) {}
                        camera.autoFocus(new Camera.AutoFocusCallback() {
                            @Override public void onAutoFocus(boolean success, Camera cam) {
                                Log.i(TAG, "autoFocus callback success=" + success);
                                afLatch.countDown();
                            }
                        });
                    } catch (Throwable t) {
                        Log.w(TAG, "autoFocus throw", t);
                        afLatch.countDown();
                    }
                }
            });
            try {
                long afRemain = overallDeadline - System.currentTimeMillis();
                if (afRemain <= 0) return PhotoResult.fail("Timed out before autoFocus");
                boolean afDone = afLatch.await(Math.min(2200, afRemain), TimeUnit.MILLISECONDS);
                if (!afDone) {
                    Log.w(TAG, "autoFocus timeout, proceeding to shutter anyway");
                    try { cameraHandler.post(new Runnable() { @Override public void run() { try { camera.cancelAutoFocus(); } catch (Throwable ignore) {} } }); } catch (Throwable ignore) {}
                }
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); return PhotoResult.fail("Interrupted during autoFocus"); }
            if (!sleepQuietly(220)) return PhotoResult.fail("Interrupted after autoFocus");
        }
        // 3.5) 鎖 AE/AWB 避免過曝
        lockAeAwbSync(700);
        PhotoResult res = null;
        try {
            res = takePhotoAfterLock(overallDeadline);
            return res;
        } finally {
            // 成功路徑由 onPictureTaken 解鎖；其餘（超時／中斷／takePicture 報錯）以前冇人解鎖，
            // 之後串流嘅曝光／白平衡會一直凍結喺鎖定值。unlock 冪等，遲到嘅 callback 再解一次冇影響。
            if (res == null || res.error != null) {
                try { unlockAeAwbAsync(); } catch (Throwable ignore) { }
            }
        }
    }

    /** takePhoto() 鎖 AE/AWB 之後嘅部分（原樣搬出，令呼叫方可以用 finally 保證失敗時解鎖）。 */
    private PhotoResult takePhotoAfterLock(long overallDeadline) {
        if (!sleepQuietly(180)) return PhotoResult.fail("Interrupted before shutter");

        // 4) 真正 shutter
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<byte[]> resultJpeg = new AtomicReference<>();
        final AtomicReference<String> resultError = new AtomicReference<>();
        cameraHandler.post(new Runnable() {
            @Override public void run() {
                if (camera == null) { resultError.set("camera was released before takePicture() could run"); latch.countDown(); return; }
                try {
                    camera.takePicture(null, null, new Camera.PictureCallback() {
                        @Override public void onPictureTaken(byte[] data, Camera cam) {
                            resultJpeg.set(data);
                            try {
                                if (camera != null) {
                                    camera.startPreview();
                                    previewStartedAtMs = System.currentTimeMillis();
                                }
                            } catch (Exception e) { Log.w(TAG, "Failed to restart preview after takePicture()", e); }
                            finally {
                                try { unlockAeAwbAsync(); } catch (Throwable ignore) {}
                            }
                            latch.countDown();
                        }
                    });
                } catch (Exception e) { resultError.set("camera.takePicture() failed: " + e.getMessage()); latch.countDown(); }
            }
        });
        try {
            long picRemain = overallDeadline - System.currentTimeMillis();
            if (picRemain <= 0) return PhotoResult.fail("Timed out before shutter");
            if (!latch.await(picRemain, TimeUnit.MILLISECONDS)) return PhotoResult.fail("Timed out waiting for takePicture() to complete");
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); return PhotoResult.fail("Interrupted while waiting for takePicture()"); }
        String err = resultError.get();
        if (err != null) return PhotoResult.fail(err);
        byte[] jpeg = resultJpeg.get();
        if (jpeg == null) return PhotoResult.fail("takePicture() completed with no error but no JPEG data");
        return PhotoResult.ok(jpeg);
    }

    /** 與 closestSupportedPreviewSize() 相同的「最接近面積」策略，但針對
     * getSupportedPictureSizes()（真正的單次拍攝尺寸清單），而非
     * getSupportedPreviewSizes()（串流預覽尺寸清單）——為何需要從不同清單挑選，
     * 見 takePhoto() 的 javadoc。 */
    private static Camera.Size closestSupportedPictureSize(Camera.Parameters params,
            int wantWidth, int wantHeight) {
        return closestSizeByArea(params.getSupportedPictureSizes(), wantWidth, wantHeight);
    }

    /** 為之後的每一幀註冊監聽器。「不會」重播 {@link #lastFrame}——想要立即取
     * 得第一幀的呼叫端，應在訂閱前自行讀取 {@link #getLastFrame()}。 */
    public void subscribe(FrameListener listener) {
        listeners.add(listener);
    }

    public void unsubscribe(FrameListener listener) {
        listeners.remove(listener);
    }

    /** 最近產生的一幀；若串流尚未產生任何幀則為 null。 */
    public Frame getLastFrame() {
        return lastFrame;
    }

    public boolean isStreaming() {
        return camera != null;
    }

    /** 計算最近 FPS（基於滑動窗口內幀間隔），無幀或窗口不足回 0 */
    public synchronized double getFps() {
        if (fpsTimestamps.size() < 2) return 0;
        long first = fpsTimestamps.peekFirst();
        long last = fpsTimestamps.peekLast();
        double seconds = (last - first) / 1_000_000_000.0;
        if (seconds <= 0) return 0;
        return (fpsTimestamps.size() - 1) / seconds;
    }

    /**
     * 等待預覽 AE/AF 收斂：要求 startPreview 後至少 1400ms 且已收到 ≥5 幀且 FPS>4，
     * 否則快門捕到的正是曝光/對焦仍在拉動的過渡幀（實測「未 ready 就按 shutter」會過曝）。
     * 此法在 HttpServer 工作線程 polling，不阻塞 cameraHandler，避免卡住預覽回調。
     * @return true 已 ready，false 超時（仍可嘗試影，但畫質可能欠佳）
     */
    public boolean waitForPreviewReady(long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (camera == null) return false;
            long now = System.currentTimeMillis();
            long elapsed = now - previewStartedAtMs;
            long zoomElapsed = now - lastZoomChangeMs;
            boolean zoomSettled = lastZoomChangeMs == 0 || zoomElapsed >= 900;
            int frames;
            double fps;
            synchronized (this) { frames = fpsTimestamps.size(); fps = getFps(); }
            if (elapsed >= 1400 && zoomSettled && lastFrame != null && frames >= 5 && fps > 4.0) return true;
            if (previewStartedAtMs == 0) {
                if (!sleepQuietly(150)) return false;
                continue;
            }
            if (elapsed >= 1800 && zoomSettled) return lastFrame != null;
            if (!zoomSettled) {
                if (!sleepQuietly(150)) return false;
                continue;
            }
            if (!sleepQuietly(120)) return false;
        }
        return lastFrame != null;
    }

    /** 鎖定 AE/AWB（若硬件支援），在 shutter 前穩定曝光，避免 overexposure */
    public boolean lockAeAwbSync(long timeoutMs) {
        if (camera == null || cameraHandler == null) return false;
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<Boolean> ok = new AtomicReference<>(false);
        cameraHandler.post(new Runnable() { @Override public void run() {
            try {
                if (camera == null) return;
                Camera.Parameters p = camera.getParameters();
                boolean changed = false;
                try { if (p.isAutoExposureLockSupported() && !p.getAutoExposureLock()) { p.setAutoExposureLock(true); changed = true; } } catch (Throwable ignore) {}
                try { if (p.isAutoWhiteBalanceLockSupported() && !p.getAutoWhiteBalanceLock()) { p.setAutoWhiteBalanceLock(true); changed = true; } } catch (Throwable ignore) {}
                if (changed) { camera.setParameters(p); Log.i(TAG, "AE/AWB locked"); }
                ok.set(true);
            } catch (Throwable t) { Log.w(TAG, "lockAeAwb failed", t); }
            finally { latch.countDown(); }
        }});
        if (!awaitQuietly(latch, timeoutMs, TimeUnit.MILLISECONDS)) return false;
        return Boolean.TRUE.equals(ok.get());
    }
    public void unlockAeAwbAsync() {
        if (cameraHandler == null) return;
        cameraHandler.post(new Runnable() { @Override public void run() {
            try {
                if (camera == null) return;
                Camera.Parameters p = camera.getParameters();
                boolean changed = false;
                try { if (p.isAutoExposureLockSupported() && p.getAutoExposureLock()) { p.setAutoExposureLock(false); changed = true; } } catch (Throwable ignore) {}
                try { if (p.isAutoWhiteBalanceLockSupported() && p.getAutoWhiteBalanceLock()) { p.setAutoWhiteBalanceLock(false); changed = true; } } catch (Throwable ignore) {}
                if (changed) { camera.setParameters(p); Log.i(TAG, "AE/AWB unlocked"); }
            } catch (Throwable ignore) {}
        }});
    }

    /**
     * 在預覽幀路徑（snapshot）觸發一次自動對焦並等待回調，確保對好焦才取幀。
     * 連續對焦模式下 HAL 已在背景持續對焦，此處僅短暫等待；AUTO 模式則真正走 autoFocus。
     * 呼叫線程為 HttpServer 工作線程，不阻塞 cameraHandler（回調在 handler 線程計時）。
     */
    public boolean triggerAutoFocusAndWait(long timeoutMs) {
        if (camera == null || cameraHandler == null) return false;
        final AtomicReference<String> modeRef = new AtomicReference<>();
        final CountDownLatch modeLatch = new CountDownLatch(1);
        cameraHandler.post(new Runnable() { @Override public void run() { try { if (camera != null) modeRef.set(camera.getParameters().getFocusMode()); } catch (Throwable ignore) {} finally { modeLatch.countDown(); } } });
        if (!awaitQuietly(modeLatch, 600, TimeUnit.MILLISECONDS)) return false;
        String mode = modeRef.get();
        boolean needAf = mode == null || Camera.Parameters.FOCUS_MODE_AUTO.equals(mode) || Camera.Parameters.FOCUS_MODE_MACRO.equals(mode);
        if (!needAf) {
            sleepQuietly(150);
            return true;
        }
        final CountDownLatch afLatch = new CountDownLatch(1);
        cameraHandler.post(new Runnable() {
            @Override public void run() {
                if (camera == null) { afLatch.countDown(); return; }
                try { try { camera.cancelAutoFocus(); } catch (Throwable ignore) {} camera.autoFocus(new Camera.AutoFocusCallback() { @Override public void onAutoFocus(boolean success, Camera cam) { Log.i(TAG, "snapshot AF callback success=" + success); afLatch.countDown(); } }); } catch (Throwable t) { Log.w(TAG, "snapshot autoFocus throw", t); afLatch.countDown(); }
            }
        });
        try {
            boolean done = afLatch.await(Math.min(timeoutMs, 2200), TimeUnit.MILLISECONDS);
            if (!done) Log.w(TAG, "snapshot AF timeout");
            Thread.sleep(180);
            return done;
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
    }

    // ── 縮放（x1-x5）──────────────────────────────────────────
    public float getZoom() { return zoomFactor; }

    public static final class ZoomInfo {
        public final float current;
        public final boolean hardwareSupported;
        public final int maxZoom;
        public final java.util.List<Integer> ratios;
        ZoomInfo(float current, boolean hw, int max, java.util.List<Integer> ratios) {
            this.current = current; this.hardwareSupported = hw; this.maxZoom = max; this.ratios = ratios;
        }
    }

    /** 同步查詢當前變焦能力（需在 camera 線程讀參數，超時回 null） */
    public ZoomInfo getZoomInfoSync(long timeoutMs) {
        if (camera == null) {
            // 未開相機時仍回當前因子與「未知硬件能力」標記
            return new ZoomInfo(zoomFactor, false, 0, null);
        }
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<ZoomInfo> out = new AtomicReference<>();
        startCameraThreadIfNeeded();
        cameraHandler.post(new Runnable() {
            @Override public void run() {
                try {
                    Camera c = camera;
                    if (c == null) { out.set(new ZoomInfo(zoomFactor, false, 0, null)); }
                    else {
                        Camera.Parameters p = c.getParameters();
                        boolean hw = false;
                        try { hw = p.isZoomSupported(); } catch (Throwable ignore) {}
                        int max = 0; java.util.List<Integer> ratios = null;
                        if (hw) {
                            try { max = p.getMaxZoom(); } catch (Throwable ignore) {}
                            try { ratios = p.getZoomRatios(); } catch (Throwable ignore) {}
                        }
                        out.set(new ZoomInfo(zoomFactor, hw, max, ratios));
                    }
                } catch (Exception e) { out.set(new ZoomInfo(zoomFactor, false, 0, null)); }
                finally { latch.countDown(); }
            }
        });
        awaitQuietly(latch, timeoutMs, TimeUnit.MILLISECONDS);
        ZoomInfo v = out.get();
        return v != null ? v : new ZoomInfo(zoomFactor, false, 0, null);
    }

    /** 設定變焦 x1-5（1.0=無變焦）。硬件支援時映射到最接近的 ratio，否則僅記錄供軟件/前端使用 */
    public void setZoom(final float zoom) {
        final float clamped = Math.max(1.0f, Math.min(5.0f, zoom));
        zoomFactor = clamped;
        if (camera == null || cameraHandler == null) return;
        cameraHandler.post(new Runnable() {
            @Override public void run() { applyHardwareZoomLocked(clamped); }
        });
    }

    private void applyHardwareZoomLocked(float zoom) {
        Camera c = camera;
        if (c == null) return;
        try {
            Camera.Parameters p = c.getParameters();
            boolean hw = false;
            try { hw = p.isZoomSupported(); } catch (Throwable ignore) {}
            if (!hw) {
                Log.i(TAG, "setZoom x" + zoom + " — hardware zoom not supported, keeping software/frontend path");
                return;
            }
            int maxZoom = 0; java.util.List<Integer> ratios = null;
            try { maxZoom = p.getMaxZoom(); } catch (Throwable ignore) {}
            try { ratios = p.getZoomRatios(); } catch (Throwable ignore) {}
            int level = 0;
            if (ratios != null && !ratios.isEmpty()) {
                int want = Math.round(zoom * 100);
                int bestIdx = 0; int bestDiff = Integer.MAX_VALUE;
                for (int i = 0; i < ratios.size(); i++) {
                    int diff = Math.abs(ratios.get(i) - want);
                    if (diff < bestDiff) { bestDiff = diff; bestIdx = i; }
                }
                level = bestIdx;
            } else if (maxZoom > 0) {
                level = Math.round((zoom - 1.0f) / 4.0f * maxZoom);
                if (level < 0) level = 0;
                if (level > maxZoom) level = maxZoom;
            }
            p.setZoom(level);
            c.setParameters(p);
            Log.i(TAG, "Hardware zoom applied: x" + zoom + " -> level " + level + "/" + maxZoom + (ratios!=null?" ratios="+ratios.get(Math.min(level, ratios.size()-1)):""));
        } catch (Exception e) {
            Log.w(TAG, "applyHardwareZoom x" + zoom + " failed", e);
        }
    }

    /** 軟件數位變焦：將 JPEG 中心裁切再放大回原尺寸（用於拍照存檔，串流由前端 CSS 處理以免每幀重編碼） */
    public byte[] applySoftwareZoomToJpeg(byte[] jpeg, float zoom) {
        if (jpeg == null || zoom <= 1.01f) return jpeg;
        try {
            Bitmap src = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
            if (src == null) return jpeg;
            int w = src.getWidth(), h = src.getHeight();
            int cropW = Math.max(1, Math.round(w / zoom));
            int cropH = Math.max(1, Math.round(h / zoom));
            int left = (w - cropW) / 2;
            int top = (h - cropH) / 2;
            // 保證偶數對齊，避免部分機型裁切異常
            left &= ~1; top &= ~1; cropW &= ~1; cropH &= ~1;
            if (cropW <= 0 || cropH <= 0) { src.recycle(); return jpeg; }
            Bitmap cropped = Bitmap.createBitmap(src, left, top, cropW, cropH);
            Bitmap scaled = Bitmap.createScaledBitmap(cropped, w, h, true);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            scaled.compress(Bitmap.CompressFormat.JPEG, 85, out);
            byte[] ret = out.toByteArray();
            src.recycle(); if (cropped != src) cropped.recycle(); scaled.recycle();
            Log.i(TAG, "Software zoom x" + zoom + " applied: " + w + "x" + h + " crop " + cropW + "x" + cropH);
            return ret;
        } catch (Throwable t) {
            Log.w(TAG, "Software zoom failed x" + zoom, t);
            return jpeg;
        }
    }

    private void safeReleaseOnCameraThread() {
        if (camera != null) {
            try {
                camera.setPreviewCallbackWithBuffer(null);
            } catch (Exception ignored) {
            }
            try {
                camera.stopPreview();
            } catch (Exception ignored) {
            }
            try {
                camera.release();
            } catch (Exception ignored) {
            }
            camera = null;
            lastFrame = null;
            previewStartedAtMs = 0;
            synchronized (this) {
                fpsTimestamps.clear();
            }
        }
    }

    private synchronized void startCameraThreadIfNeeded() {
        if (cameraThread == null || !cameraThread.isAlive()) {
            cameraThread = new HandlerThread("CameraControllerThread");
            cameraThread.start();
            cameraHandler = new Handler(cameraThread.getLooper());
        }
    }

    /**
     * 停止預覽並釋放相機，使其他程序／應用程式可以使用。只有在沒有剩餘的串流
     * 訂閱者時才會釋放——請從用戶端斷線路徑呼叫，而非依固定排程，這樣關閉一個
     * 瀏覽器分頁時，不會把串流從仍在觀看的另一個分頁底下截斷。
     */
    public void stopIfIdle() {
        if (cameraHandler == null) {
            return;
        }
        cameraHandler.post(new Runnable() {
            @Override
            public void run() {
                if (listeners.isEmpty()) {
                    safeReleaseOnCameraThread();
                }
            }
        });
    }

    /**
     * 無論是否還有串流監聽者都強制關閉相機，並阻塞呼叫執行緒，直到釋放確實完
     * 成——不同於 stopIfIdle()，它只在閒置時才關閉，且無論如何都立即返回。變
     * 更解析度時需要它：既有的 /stream/camera 連線只會在它下一次 out.write()
     * 碰巧遇到 broken pipe 時，才會察覺用戶端已斷線（並自行呼叫 stopIfIdle()），
     * 這沒有保證的時機。讓解析度變更與那件事競爭，正好會產生「新的串流對著仍
     * 開啟的舊相機工作階段開啟，start() 看到 camera != null 而空操作，所要求
     * 的解析度從未生效」這個缺陷。這個方法則為呼叫端（camera/resolution 的
     * HTTP 處理器）提供真正的同步點：等它返回時，相機確實已關閉，因此下一次
     * start() 保證會以新尺寸真正重新開啟它。
     */
    public void forceStopAndWait(long timeoutMs) {
        if (cameraHandler == null) {
            return;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        cameraHandler.post(new Runnable() {
            @Override
            public void run() {
                safeReleaseOnCameraThread();
                latch.countDown();
            }
        });
        awaitQuietly(latch, timeoutMs, TimeUnit.MILLISECONDS);
    }

    /** beginRecorderHandoff 交出的相機＋紋理（VideoCenter 配 MediaRecorder 用）。 */
    public static final class RecorderHandoff {
        public final android.hardware.Camera camera;
        public final SurfaceTexture previewTexture;
        public final int width;
        public final int height;
        RecorderHandoff(android.hardware.Camera camera, SurfaceTexture previewTexture,
                int width, int height) {
            this.camera = camera;
            this.previewTexture = previewTexture;
            this.width = width;
            this.height = height;
        }
    }

    /**
     * 錄影交接（上半）：相機線程上 unlock，交出 Camera＋SurfaceTexture 給 VideoCenter
     * 配 MediaRecorder。回 null＝失敗（相機未開／unlock 炸）。
     * 預覽不會斷：preview callback 保留著（本機 HAL 一錄影就停派，addCallbackBuffer
     * 有 try/catch 保底），錄影期間由 texture drain listener 做 GL readback 出 JPEG
     * 餵回 listeners（見 armRecorderReadbackLocked）；停錄後（endRecorderHandoff）
     * 自動回回正常 callback 路徑。
     * 交接期間 takePhoto／resolution 等調用方要自己擋（見 VideoCenter／CameraApi 守衛）；
     * stopIfIdle 誤放靠 VideoCenter 掛住個 dummy listener 頂住（見 VideoCenter）。
     */
    public RecorderHandoff beginRecorderHandoff(long timeoutMs) {
        startCameraThreadIfNeeded();
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<RecorderHandoff> out = new AtomicReference<>();
        cameraHandler.post(new Runnable() {
            @Override public void run() {
                try {
                    if (camera == null) return;
                    camera.unlock();
                    Log.d(TAG, "recorder handoff: camera unlocked");
                    armRecorderReadbackLocked();
                    out.set(new RecorderHandoff(camera, dummyPreviewTexture,
                            previewWidth, previewHeight));
                } catch (Throwable t) {
                    Log.w(TAG, "beginRecorderHandoff failed", t);
                } finally {
                    latch.countDown();
                }
            }
        });
        awaitQuietly(latch, timeoutMs, TimeUnit.MILLISECONDS);
        return out.get();
    }

    /**
     * 錄影交接（下半）：lock＋停預覽＋重行 startPreviewLocked（掛返回調＋緩衝）。
     * 還原失敗即直接放了部相機（回 false；下次 start() 重開，錄影本身已完不受影響）。
     */
    public boolean endRecorderHandoff(long timeoutMs) {
        if (cameraHandler == null) return false;
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<Boolean> ok = new AtomicReference<>(false);
        cameraHandler.post(new Runnable() {
            @Override public void run() {
                try {
                    recorderHandoffActive = false;
                    if (camera == null) return;
                    try {
                        camera.lock();
                    } catch (Throwable t) {
                        try {
                            camera.reconnect();
                        } catch (Throwable t2) {
                            safeReleaseOnCameraThread();
                            return;
                        }
                    }
                    try {
                        camera.stopPreview();
                    } catch (Throwable ignore) {
                    }
                    try {
                        startPreviewLocked();
                        ok.set(true);
                    } catch (Throwable t) {
                        Log.w(TAG, "endRecorderHandoff re-preview failed", t);
                        safeReleaseOnCameraThread();
                    }
                } finally {
                    latch.countDown();
                }
            }
        });
        awaitQuietly(latch, timeoutMs, TimeUnit.MILLISECONDS);
        return Boolean.TRUE.equals(ok.get());
    }

    public void shutdown() {
        if (cameraHandler != null) {
            cameraHandler.post(new Runnable() {
                @Override
                public void run() {
                    safeReleaseOnCameraThread();
                    releasePreviewTextureLocked();
                }
            });
        }
        HandlerThread t;
        synchronized (this) { // startCameraThreadIfNeeded() 是 synchronized，這裡與鎖讀才不會見到半改的值
            t = cameraThread;
        }
        if (t != null) {
            t.quitSafely();
        }
    }
}

