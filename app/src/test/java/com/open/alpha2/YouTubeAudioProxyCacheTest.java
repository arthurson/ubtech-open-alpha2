package com.open.alpha2;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URL;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * YouTubeAudioProxy read-ahead cache 測試（零 JUnit 依賴，main() 風格）：模擬 FFmpeg 逐 fragment 重開 Range 連線、
 * 預載上限、遠距 seek、暫存檔清理。由 scripts/test-youtube-proxy-cache.py 執行。
 */
public final class YouTubeAudioProxyCacheTest {
    static int passed = 0, failed = 0;
    static void check(boolean ok, String name) {
        if (ok) { passed++; System.out.println("  ok   " + name); }
        else { failed++; System.out.println("  FAIL " + name); }
    }

    static byte pat(long i) { return (byte) ((i * 31 + 7) & 0xff); }
    static boolean matches(byte[] b, long off) {
        for (int i = 0; i < b.length; i++) if (b[i] != pat(off + i)) return false;
        return true;
    }

    // ---------------------------------------------------------------- fake googlevideo
    static com.sun.net.httpserver.HttpServer fakeGoogleVideo(final long total, final long latencyMs,
            final AtomicInteger hits, final AtomicInteger open, final long bytesPerSec) throws Exception {
        com.sun.net.httpserver.HttpServer srv =
                com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.setExecutor(Executors.newCachedThreadPool());
        srv.createContext("/media", new com.sun.net.httpserver.HttpHandler() {
            @Override public void handle(com.sun.net.httpserver.HttpExchange ex) throws java.io.IOException {
                hits.incrementAndGet();
                open.incrementAndGet();
                try {
                    try { Thread.sleep(latencyMs); } catch (InterruptedException ignored) {}
                    String range = ex.getRequestHeaders().getFirst("Range");
                    long s = 0, e = total - 1;
                    boolean partial = false;
                    if (range != null && range.startsWith("bytes=")) {
                        String spec = range.substring(6);
                        int d = spec.indexOf('-');
                        s = Long.parseLong(spec.substring(0, d));
                        if (d + 1 < spec.length()) e = Math.min(total - 1, Long.parseLong(spec.substring(d + 1)));
                        partial = true;
                    }
                    ex.getResponseHeaders().add("Content-Type", "audio/mp4");
                    if (partial) ex.getResponseHeaders().add("Content-Range", "bytes " + s + "-" + e + "/" + total);
                    ex.sendResponseHeaders(partial ? 206 : 200, e - s + 1);
                    OutputStream o = ex.getResponseBody();
                    byte[] buf = new byte[16 * 1024];
                    long pos = s;
                    try {
                        while (pos <= e) {
                            int n = (int) Math.min(buf.length, e - pos + 1);
                            for (int i = 0; i < n; i++) buf[i] = pat(pos + i);
                            o.write(buf, 0, n);
                            pos += n;
                            if (bytesPerSec > 0) {
                                try { Thread.sleep(Math.max(1, n * 1000L / bytesPerSec)); } catch (InterruptedException ignored) {}
                            }
                        }
                    } catch (java.io.IOException gone) { /* proxy hung up */ }
                    try { o.close(); } catch (Exception ignored) {}
                } finally { open.decrementAndGet(); ex.close(); }
            }
        });
        srv.start();
        return srv;
    }

    /** 模仿 FFmpeg：讀 n bytes 就斷線（ECONNRESET），回傳讀到嘅內容。 */
    static byte[] readPartial(String url, String range, int max) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(5000);
        c.setReadTimeout(20000);
        if (range != null) c.setRequestProperty("Range", range);
        int code = c.getResponseCode();
        if (code >= 400) return ("HTTP " + code).getBytes("UTF-8");
        InputStream in = c.getInputStream();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while (out.size() < max && (n = in.read(buf, 0, Math.min(buf.length, max - out.size()))) != -1) out.write(buf, 0, n);
        c.disconnect();
        return out.toByteArray();
    }

    static void testFfmpegPattern() throws Exception {
        System.out.println("[ffmpeg-like hop pattern]");
        final long total = 3_300_000L;
        AtomicInteger hits = new AtomicInteger(), open = new AtomicInteger();
        com.sun.net.httpserver.HttpServer up = fakeGoogleVideo(total, 150, hits, open, 0);
        String base = "http://127.0.0.1:" + up.getAddress().getPort() + "/media";
        YouTubeAudioProxy proxy = new YouTubeAudioProxy();
        try {
            String url = proxy.register(base, "UA", ".m4a", null, null);
            long t0 = System.currentTimeMillis();
            boolean ok = true;
            // 同 log 一樣：0-、162847-、324846-、486171-、各讀 ~160KB 就斷；跟住 probe 檔尾，再 2879-
            long[] offs = {0, 162847, 324846, 486171, 647000, 809000, 970000};
            for (long off : offs) {
                byte[] b = readPartial(url, "bytes=" + off + "-", 160_000);
                ok &= b.length == 160_000 && matches(b, off);
            }
            byte[] tail = readPartial(url, "bytes=" + (total - 37_519) + "-", Integer.MAX_VALUE);
            ok &= tail.length == 37_519 && matches(tail, total - 37_519);
            byte[] head = readPartial(url, "bytes=2879-", 4096);
            ok &= head.length == 4096 && matches(head, 2879);
            long ms = System.currentTimeMillis() - t0;
            check(ok, "全部 hop 內容 byte-exact");
            System.out.println("       elapsed=" + ms + "ms, upstream hits=" + hits.get());
            check(hits.get() <= 2, "upstream request 數 <=2（舊行為 = 每跳一次 = 9 次） got " + hits.get());
            check(ms < 1500, "整串 hop 少於 1.5 秒（舊行為 >= 9×150ms 純延遲＋handshake） got " + ms + "ms");

            // 等背景預載完成，再整個檔案由 cache 讀，一次 upstream 都唔應該再打
            Thread.sleep(800);
            int before = hits.get();
            byte[] all = readPartial(url, "bytes=0-", Integer.MAX_VALUE);
            check(all.length == total && matches(all, 0), "整個檔案由 cache 讀出，byte-exact");
            check(hits.get() == before, "cache 完整後唔再打 upstream");

            // 各種 Range 形態
            byte[] sfx = readPartial(url, "bytes=-1000", Integer.MAX_VALUE);
            check(sfx.length == 1000 && matches(sfx, total - 1000), "suffix range bytes=-1000");
            byte[] mid = readPartial(url, "bytes=1000-1999", Integer.MAX_VALUE);
            check(mid.length == 1000 && matches(mid, 1000), "bounded range bytes=1000-1999");
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setRequestProperty("Range", "bytes=" + (total + 10) + "-");
            check(c.getResponseCode() == 416, "越界 range → 416");
            HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
            h.setRequestMethod("HEAD");
            check(h.getResponseCode() == 200 || h.getResponseCode() == 206, "HEAD 有回應");
            java.io.File[] tmps = new java.io.File(System.getProperty("java.io.tmpdir")).listFiles();
            int cnt = 0;
            if (tmps != null) for (java.io.File f : tmps) if (f.getName().startsWith("ytproxy-")) cnt++;
            check(cnt == 1, "有 1 個暫存 cache 檔 (got " + cnt + ")");
        } finally {
            proxy.shutdown();
            up.stop(0);
        }
        java.io.File[] tmps = new java.io.File(System.getProperty("java.io.tmpdir")).listFiles();
        int cnt = 0;
        if (tmps != null) for (java.io.File f : tmps) if (f.getName().startsWith("ytproxy-")) cnt++;
        check(cnt == 0, "shutdown 後暫存檔已刪 (got " + cnt + ")");
    }

    static void testSeekBeyondPrefetch() throws Exception {
        System.out.println("[random seek far ahead / throttle]");
        final long total = 30L * 1024 * 1024; // 30MB > PREFETCH_AHEAD 8MB
        AtomicInteger hits = new AtomicInteger(), open = new AtomicInteger();
        com.sun.net.httpserver.HttpServer up = fakeGoogleVideo(total, 30, hits, open, 0);
        String base = "http://127.0.0.1:" + up.getAddress().getPort() + "/media";
        YouTubeAudioProxy proxy = new YouTubeAudioProxy();
        try {
            String url = proxy.register(base, "UA", ".m4a", null, null);
            byte[] a = readPartial(url, "bytes=0-", 100_000);
            check(a.length == 100_000 && matches(a, 0), "開頭讀取");
            Thread.sleep(1200);
            // 預載應該被 throttle 喺 ~8MB 附近，唔會下載晒 30MB（暫存檔大小反映已寫入）
            long maxLen = 0;
            java.io.File[] tmps = new java.io.File(System.getProperty("java.io.tmpdir")).listFiles();
            if (tmps != null) for (java.io.File f : tmps) if (f.getName().startsWith("ytproxy-")) maxLen = Math.max(maxLen, f.length());
            System.out.println("       cache file size after idle = " + maxLen);
            // frontier 係「已寫入 client socket」嘅位置；loopback socket buffer 可以吸收幾 MB，所以會比 8MB 多少少。
            check(maxLen > 0 && maxLen < 20L * 1024 * 1024, "預載有上限（<20MB of 30MB） got " + maxLen);
            long seekTo = 20L * 1024 * 1024 + 12345;
            long t0 = System.currentTimeMillis();
            byte[] b = readPartial(url, "bytes=" + seekTo + "-", 200_000);
            long ms = System.currentTimeMillis() - t0;
            check(b.length == 200_000 && matches(b, seekTo), "seek 去 20MB 位置，byte-exact");
            check(ms < 3000, "seek 響應 <3s got " + ms + "ms");
        } finally {
            proxy.shutdown();
            up.stop(0);
        }
    }

    /** FFmpeg 由頭行到尾（每 ~160KB 斷線重開），upstream 限速都要全部 byte-exact、而且只開得好少條 upstream 連線。 */
    static void testFullWalkThrottledUpstream() throws Exception {
        System.out.println("[full walk, throttled upstream 600KB/s]");
        final long total = 1_500_000L;
        AtomicInteger hits = new AtomicInteger(), open = new AtomicInteger();
        com.sun.net.httpserver.HttpServer up = fakeGoogleVideo(total, 200, hits, open, 600_000);
        String base = "http://127.0.0.1:" + up.getAddress().getPort() + "/media";
        YouTubeAudioProxy proxy = new YouTubeAudioProxy();
        try {
            String url = proxy.register(base, "UA", ".m4a", null, null);
            boolean ok = true;
            long off = 0;
            while (off < total) {
                int want = (int) Math.min(160_000, total - off);
                byte[] b = readPartial(url, "bytes=" + off + "-", want);
                ok &= b.length == want && matches(b, off);
                off += want;
            }
            check(ok, "全檔逐 hop 讀取 byte-exact");
            check(hits.get() <= 2, "整個 walk 只開 <=2 條 upstream 連線 (got " + hits.get() + ")");
        } finally {
            proxy.shutdown();
            up.stop(0);
        }
    }

    public static void main(String[] args) throws Exception {
        testFfmpegPattern();
        testSeekBeyondPrefetch();
        testFullWalkThrottledUpstream();
        System.out.println("YouTubeAudioProxyCacheTest: " + passed + " passed, " + failed + " failed");
        System.exit(failed == 0 ? 0 : 1);
    }
}
