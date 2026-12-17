package com.open.alpha2;

import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

import javax.net.ssl.HttpsURLConnection;

/**
 * 本機 audio proxy：YouTube 的 googlevideo 直連是 HTTPS，但這部舊 Android 的
 * {@link android.media.MediaPlayer} 用系統 TLS stack，遇到新 CA／TLS 1.2 會直接
 * prepare 失敗（AudioCenter 的 radio 路徑就是因為這樣只選 http 電台）。
 *
 * <p>解法：由 app 自己用 {@link BundledCaSsl} + {@link Tls12SocketFactory} 連
 * googlevideo，再在 127.0.0.1 開一個只綁 loopback 的 HTTP server，MediaPlayer
 * 只負責播 {@code http://127.0.0.1:<port>/yt/<token>.m4a}。Range request 會原樣
 * 轉發，所以 seek 照樣工作；音訊 byte 不會經瀏覽器。</p>
 *
 * <p>生命週期：第一次播放時 lazy start，之後重用同一條 accept thread。每次
 * register 一個新 token，舊 token 保留最近 {@link #MAX_ENTRIES} 個，避免換歌
 * 時舊 MediaPlayer 仍有未完成的 range request。</p>
 */
final class YouTubeAudioProxy {
    private static final String TAG = "YouTubeAudioProxy";
    private static final int MAX_ENTRIES = 8;
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS = 20_000;
    private static final int MAX_HEADER_LINE = 8192;
    /** read-ahead：預載最多領先「最近一次 client 讀取位置」多少 byte（長片不要整條下載）。 */
    static final long PREFETCH_AHEAD = 8L * 1024 * 1024;
    /** 同時最多幾條 upstream 預載連線（開頭 pump＋檔尾 probe＋使用者 seek）。 */
    static final int MAX_PUMPS = 4;
    /** 已有 pump 在目標位置前面這個距離內，就當它會追到，不另開新連線。 */
    static final long NEAR_BYTES = 1L << 20;
    /** client 等 cache 追上的無進展上限。 */
    static final long CACHE_WAIT_MS = 25_000L;
    private static final int PUMP_BUF = 32 * 1024;

    /** 上游 URL 過期（401／403／410）時，由 controller 重新 resolve 一條新的。 */
    interface Refresher {
        Upstream refresh(String videoId) throws IOException;
    }

    static final class Upstream {
        final String url;
        final String userAgent;
        final String extension;

        Upstream(String url, String userAgent, String extension) {
            this.url = url;
            this.userAgent = userAgent == null ? "" : userAgent;
            this.extension = extension == null ? "" : extension;
        }
    }

    private static final class ProxyEntry {
        volatile String upstreamUrl;
        volatile String userAgent;
        final String extension;
        final String videoId;
        final Refresher refresher;
        final Object refreshLock = new Object();
        volatile long refreshedAtMs;
        volatile RangeCache cache;
        volatile boolean cacheDisabled;

        ProxyEntry(String upstreamUrl, String userAgent, String extension, String videoId,
                Refresher refresher) {
            this.upstreamUrl = upstreamUrl;
            this.userAgent = userAgent;
            this.extension = extension;
            this.videoId = videoId;
            this.refresher = refresher;
        }

        synchronized RangeCache ensureCache() throws IOException {
            if (cache == null) cache = new RangeCache();
            return cache;
        }

        void stopPumps() {
            RangeCache c = cache;
            if (c != null) c.stopPumps();
        }

        void closeCache() {
            RangeCache c = cache;
            if (c != null) c.close();
        }
    }

    /** 一條 upstream 預載連線的狀態（pos＝已經寫入 cache 的下一個 byte）。 */
    private static final class Pump {
        volatile long pos;
        final int gen;
        volatile boolean retired;

        Pump(int gen, long pos) {
            this.gen = gen;
            this.pos = pos;
        }
    }

    /**
     * 一首歌的 read-ahead cache（暫存檔＋已下載區間）。
     *
     * <p>為何要有：這部機的 MediaPlayer 是 RockFFPlayer（FFmpeg），播 YouTube 的 DASH
     * fragmented m4a（沒有 sidx）時開檔要逐個 fragment 行（約每 160KB 一次），每跳都用
     * {@code Range: bytes=N-} 開新連線再斷線。以前每次斷線都連 upstream 一起 disconnect，下一跳要重新
     * TCP＋TLS handshake（舊機＋弱 WiFi 動輒 0.5–5 秒），7–8 跳就是 6–12 秒。
     * 現在 upstream 用一條連線全速讀落 cache，client 的重開／seek／檔尾 probe 全部本機即時答。</p>
     */
    private static final class RangeCache {
        final File file;
        private final RandomAccessFile raf;
        private final Object ioLock = new Object();
        private final ArrayList<long[]> have = new ArrayList<long[]>();
        private long total = -1;
        private String contentType;
        private boolean failed;
        private String failure;
        private int pumpGen;
        private final ArrayList<Pump> pumps = new ArrayList<Pump>();
        volatile boolean closed;
        volatile long frontier;

        RangeCache() throws IOException {
            file = File.createTempFile("ytproxy-", ".bin");
            raf = new RandomAccessFile(file, "rw");
        }

        synchronized void setTotal(long t, String ct) {
            if (total < 0 && t > 0) total = t;
            if (contentType == null && ct != null && !ct.isEmpty()) contentType = ct;
            notifyAll();
        }

        synchronized long total() {
            return total;
        }

        synchronized String contentType() {
            return contentType == null ? "application/octet-stream" : contentType;
        }

        synchronized boolean isFailed() {
            return failed || closed;
        }

        synchronized void fail(String why) {
            failed = true;
            failure = why;
            notifyAll();
        }

        void write(long off, byte[] b, int len) throws IOException {
            if (closed) throw new IOException("cache closed");
            synchronized (ioLock) {
                raf.seek(off);
                raf.write(b, 0, len);
            }
            synchronized (this) {
                addInterval(off, off + len);
                notifyAll();
            }
        }

        int read(long off, byte[] b, int len) throws IOException {
            if (closed) throw new IOException("cache closed");
            synchronized (ioLock) {
                raf.seek(off);
                return raf.read(b, 0, len);
            }
        }

        /** 要持有 this 鎖。合併重疊／相鄰區間，保持按起點排序。 */
        private void addInterval(long s, long e) {
            long ns = s;
            long ne = e;
            for (int i = have.size() - 1; i >= 0; i--) {
                long[] iv = have.get(i);
                if (iv[1] < ns || iv[0] > ne) continue;
                ns = Math.min(ns, iv[0]);
                ne = Math.max(ne, iv[1]);
                have.remove(i);
            }
            int at = 0;
            while (at < have.size() && have.get(at)[0] < ns) at++;
            have.add(at, new long[] {ns, ne});
        }

        /** pos 已經下載→回傳所屬區間的終點（exclusive），否則 -1。 */
        synchronized long haveEnd(long pos) {
            for (int i = 0; i < have.size(); i++) {
                long[] iv = have.get(i);
                if (iv[0] <= pos && pos < iv[1]) return iv[1];
            }
            return -1;
        }

        /** 由 from 起第一個未下載的 byte；成條檔都有（或超出總長）→ -1。 */
        synchronized long nextGap(long from) {
            long p = from;
            while (true) {
                if (total >= 0 && p >= total) return -1;
                long e = haveEnd(p);
                if (e < 0) return p;
                p = e;
            }
        }

        /** 等 pos 那個 byte 出現。cache 壞了／關了／超時→false。 */
        synchronized boolean waitFor(long pos, long timeoutMs) {
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (haveEnd(pos) < 0) {
                if (failed || closed) return false;
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) return false;
                try {
                    wait(Math.min(left, 500));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return true;
        }

        synchronized boolean pumpAlive(Pump p) {
            return !closed && !failed && !p.retired && p.gen == pumpGen;
        }

        /** 呼叫方要持有 this 鎖。 */
        ArrayList<Pump> pumps() {
            return pumps;
        }

        synchronized Pump registerPump(long pos) {
            Pump p = new Pump(pumpGen, pos);
            pumps.add(p);
            return p;
        }

        synchronized void unregisterPump(Pump p) {
            pumps.remove(p);
            notifyAll();
        }

        /** 換歌／停播：令所有背景預載收工（有 client 要先再叫起）。 */
        synchronized void stopPumps() {
            pumpGen++;
            notifyAll();
        }

        /** 預載領先 client 太遠就停下等（不拆連線，靠 TCP backpressure）。 */
        void throttle(long off, Pump p) {
            synchronized (this) {
                while (pumpAlive(p) && off > frontier + PREFETCH_AHEAD) {
                    try {
                        wait(300);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
        }

        void close() {
            synchronized (this) {
                closed = true;
                notifyAll();
            }
            synchronized (ioLock) {
                try {
                    raf.close();
                } catch (IOException ignored) {
                }
            }
            //noinspection ResultOfMethodCallIgnored
            file.delete();
        }

        synchronized String failure() {
            return failure;
        }
    }

    /** 解析 {@code Content-Range: bytes a-b/total}。回傳 {a, b, total}；total 未知＝-1；解析不到＝null。 */
    static long[] parseContentRange(String header) {
        if (header == null) return null;
        String s = header.trim();
        if (!s.regionMatches(true, 0, "bytes", 0, 5)) return null;
        s = s.substring(5).trim();
        int dash = s.indexOf('-');
        int slash = s.indexOf('/');
        if (dash < 0 || slash < dash) return null;
        try {
            long a = Long.parseLong(s.substring(0, dash).trim());
            long b = Long.parseLong(s.substring(dash + 1, slash).trim());
            String t = s.substring(slash + 1).trim();
            long total = "*".equals(t) ? -1 : Long.parseLong(t);
            return new long[] {a, b, total};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 兩次 refresh 最少相隔幾耐：避免上游持續 403 時每個 Range request 都重新 resolve。 */
    static final long MIN_REFRESH_INTERVAL_MS = 5_000L;
    /** 本機 client 讀 request header 的 timeout：避免連住不說話的 client 永久佔住 worker thread。 */
    static final int CLIENT_HEADER_TIMEOUT_MS = 30_000;

    private final Object lock = new Object();
    private final Map<String, ProxyEntry> entries = new LinkedHashMap<String, ProxyEntry>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, ProxyEntry> eldest) {
            boolean evict = size() > MAX_ENTRIES;
            if (evict) eldest.getValue().closeCache();
            return evict;
        }
    };
    private final SecureRandom random = new SecureRandom();

    private ServerSocket serverSocket;
    private ExecutorService workers;
    private int port;

    /**
     * 登記一條上游 URL，回傳 MediaPlayer 用的 loopback URL。
     *
     * @param extension 例如 ".m4a"／".mp4"／".webm"，只用作 URL 提示，
     *                  真正 Content-Type 由上游 response 決定。
     */
    String register(String upstreamUrl, String userAgent, String extension) throws IOException {
        return register(upstreamUrl, userAgent, extension, null, null);
    }

    /**
     * @param videoId   配合 refresher：上游 URL 過期時用來重新 resolve（可為 null＝不重試）
     * @param refresher 見 {@link Refresher}
     */
    String register(String upstreamUrl, String userAgent, String extension, String videoId,
            Refresher refresher) throws IOException {
        if (upstreamUrl == null || upstreamUrl.isEmpty()) {
            throw new IOException("empty upstream URL");
        }
        ensureStarted();
        String token = newToken();
        synchronized (lock) {
            // 換新歌：舊歌的背景預載即停（省頻寬與 CPU）；舊 token 若還有 request 會按需再起。
            for (ProxyEntry other : entries.values()) other.stopPumps();
            entries.put(token, new ProxyEntry(upstreamUrl, userAgent == null ? "" : userAgent,
                    extension == null ? "" : extension, videoId, refresher));
        }
        return "http://127.0.0.1:" + port + "/yt/" + token + (extension == null ? "" : extension);
    }

    private synchronized void ensureStarted() throws IOException {
        if (serverSocket != null && !serverSocket.isClosed()) return;
        cleanStaleCacheFiles();
        ServerSocket socket = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
        serverSocket = socket;
        port = socket.getLocalPort();
        workers = Executors.newCachedThreadPool(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "YouTubeAudioProxyWorker");
                t.setDaemon(true);
                return t;
            }
        });
        Thread accept = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop(socket);
            }
        }, "YouTubeAudioProxyAccept");
        accept.setDaemon(true);
        accept.start();
        Log.i(TAG, "audio proxy listening on 127.0.0.1:" + port);
    }

    /** 上次 process 死了遺落的暫存 cache。 */
    private static void cleanStaleCacheFiles() {
        try {
            File dir = new File(System.getProperty("java.io.tmpdir", "/tmp"));
            File[] stale = dir.listFiles();
            if (stale == null) return;
            for (File f : stale) {
                String n = f.getName();
                if (n.startsWith("ytproxy-") && n.endsWith(".bin")) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private void acceptLoop(ServerSocket socket) {
        while (!socket.isClosed()) {
            final Socket client;
            try {
                client = socket.accept();
            } catch (IOException e) {
                if (!socket.isClosed()) {
                    // 關咗先令 ensureStarted() 認得要重開（佢只睇 isClosed()）。
                    Log.w(TAG, "accept failed, closing so ensureStarted() rebinds", e);
                    try { socket.close(); } catch (IOException ignored) { }
                }
                break;
            }
            try {
                workers.execute(new Runnable() {
                    @Override
                    public void run() {
                        handleClient(client);
                    }
                });
            } catch (Throwable t) {
                Log.w(TAG, "rejecting proxy client", t);
                closeQuietly(client);
            }
        }
    }

    private void handleClient(Socket client) {
        InputStream in = null;
        OutputStream out = null;
        try {
            client.setSoTimeout(CLIENT_HEADER_TIMEOUT_MS);
            in = new BufferedInputStream(client.getInputStream(), 8192);
            out = new BufferedOutputStream(client.getOutputStream(), 64 * 1024);
            String requestLine = readLine(in);
            if (requestLine == null || requestLine.isEmpty()) return;
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                writeSimple(out, 400, "bad request");
                return;
            }
            String method = parts[0].toUpperCase(Locale.US);
            String path = parts[1];
            Map<String, String> headers = new HashMap<String, String>();
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    headers.put(line.substring(0, colon).trim().toLowerCase(Locale.US),
                            line.substring(colon + 1).trim());
                }
            }
            ProxyEntry entry = lookup(path);
            if (entry == null) {
                writeSimple(out, 404, "unknown stream token");
                return;
            }
            serve(entry, method, headers.get("range"), out);
        } catch (IOException e) {
            // 客戶端（MediaPlayer）seek／換歌時斷線是正常現象，只留 debug log。
            Log.d(TAG, "proxy connection ended: " + e.getMessage());
        } catch (Throwable t) {
            Log.w(TAG, "proxy request failed", t);
            if (out != null) {
                try {
                    writeSimple(out, 502, "proxy error");
                } catch (IOException ignored) {
                }
            }
        } finally {
            closeQuietly(in);
            closeQuietly(out);
            closeQuietly(client);
        }
    }

    private ProxyEntry lookup(String path) {
        if (path == null || !path.startsWith("/yt/")) return null;
        String token = path.substring(4);
        int q = token.indexOf('?');
        if (q >= 0) token = token.substring(0, q);
        int dot = token.indexOf('.');
        if (dot >= 0) token = token.substring(0, dot);
        if (token.isEmpty()) return null;
        synchronized (lock) {
            return entries.get(token);
        }
    }

    private HttpURLConnection openUpstream(ProxyEntry entry, String method, String range)
            throws IOException {
        URL url = new URL(entry.upstreamUrl);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setInstanceFollowRedirects(true);
        conn.setUseCaches(false);
        conn.setRequestMethod("HEAD".equals(method) ? "HEAD" : "GET");
        String ua = entry.userAgent;
        if (ua != null && !ua.isEmpty()) conn.setRequestProperty("User-Agent", ua);
        conn.setRequestProperty("Accept", "*/*");
        if (range != null && !range.isEmpty()) conn.setRequestProperty("Range", range);
        if (conn instanceof HttpsURLConnection) {
            BundledCaSsl.applyWith(conn, BundledCaSsl.tls12Factory());
        }
        return conn;
    }

    /** googlevideo URL 約 6 小時過期；過期的 Range request 會 401／403／410。 */
    static boolean isExpiredStatus(int status) {
        return status == 401 || status == 403 || status == 410;
    }

    /**
     * 重新 resolve 一條上游 URL 寫入 entry。true＝entry 已經有新 URL（自己或者並發的另一個
     * request 刷新了）可以重試；false＝不可以（沒有 refresher／太密／resolve 失敗）。
     */
    private boolean refreshEntry(ProxyEntry entry, String staleUrl) {
        if (entry.refresher == null || entry.videoId == null) return false;
        synchronized (entry.refreshLock) {
            if (!staleUrl.equals(entry.upstreamUrl)) return true; // 另一個 request 已經刷新
            long now = System.currentTimeMillis();
            if (now - entry.refreshedAtMs < MIN_REFRESH_INTERVAL_MS) return false;
            entry.refreshedAtMs = now;
            try {
                Upstream fresh = entry.refresher.refresh(entry.videoId);
                if (fresh == null || fresh.url == null || fresh.url.isEmpty()) return false;
                entry.userAgent = fresh.userAgent;
                entry.upstreamUrl = fresh.url;
                Log.i(TAG, "upstream URL expired, refreshed for " + entry.videoId);
                return true;
            } catch (Throwable t) {
                Log.w(TAG, "upstream refresh failed for " + entry.videoId, t);
                return false;
            }
        }
    }

    /**
     * 入口：cache 已經有（upstream 支援 Range 且總長度已知）就由 cache 答；否則照舊直通 upstream
     * （同時第一條 206 response 會 tee 入 cache，並在 client 斷線後繼續預載）。
     */
    private void serve(ProxyEntry entry, String method, String range, OutputStream out) throws IOException {
        RangeCache c = entry.cache;
        if (c != null && !"HEAD".equals(method) && !c.isFailed() && c.total() > 0) {
            serveCached(entry, c, range, out);
            return;
        }
        proxy(entry, method, range, out);
    }

    /** 由 cache 答一個 Range request；未下載的位置按需開 pump 補。 */
    private void serveCached(ProxyEntry entry, RangeCache c, String range, OutputStream out) throws IOException {
        long total = c.total();
        long s = 0;
        long e = total - 1;
        boolean partial = false;
        if (range != null && range.regionMatches(true, 0, "bytes=", 0, 6) && range.indexOf(',') < 0) {
            String spec = range.substring(6).trim();
            int dash = spec.indexOf('-');
            try {
                if (dash == 0) { // 後綴：bytes=-N
                    long n = Long.parseLong(spec.substring(1).trim());
                    s = Math.max(0, total - n);
                    partial = true;
                } else if (dash > 0) {
                    s = Long.parseLong(spec.substring(0, dash).trim());
                    String tail = spec.substring(dash + 1).trim();
                    e = tail.isEmpty() ? total - 1 : Math.min(Long.parseLong(tail), total - 1);
                    partial = true;
                }
            } catch (NumberFormatException bad) {
                s = 0;
                e = total - 1;
                partial = false;
            }
        }
        if (s >= total || s > e) {
            String head = "HTTP/1.1 416 Range Not Satisfiable\r\n"
                    + "Content-Range: bytes */" + total + "\r\n"
                    + "Content-Length: 0\r\nConnection: close\r\n\r\n";
            out.write(head.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            return;
        }
        StringBuilder head = new StringBuilder(256);
        head.append("HTTP/1.1 ").append(partial ? "206 Partial Content" : "200 OK").append("\r\n");
        head.append("Content-Type: ").append(c.contentType()).append("\r\n");
        head.append("Content-Length: ").append(e - s + 1).append("\r\n");
        if (partial) head.append("Content-Range: bytes ").append(s).append('-').append(e).append('/').append(total).append("\r\n");
        head.append("Accept-Ranges: bytes\r\n");
        head.append("Access-Control-Allow-Origin: *\r\n");
        head.append("Connection: close\r\n\r\n");
        out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
        out.flush();

        Log.d(TAG, "cache serve bytes=" + s + "-" + e + "/" + total);
        byte[] buf = new byte[PUMP_BUF * 2];
        long pos = s;
        while (pos <= e) {
            c.frontier = pos;
            long avail = c.haveEnd(pos);
            if (avail < 0) {
                ensurePump(entry, c, pos);
                if (!c.waitFor(pos, CACHE_WAIT_MS)) {
                    throw new IOException("cache wait failed at " + pos
                            + (c.failure() != null ? ": " + c.failure() : ""));
                }
                continue;
            }
            long stop = Math.min(avail, e + 1);
            while (pos < stop) {
                int len = (int) Math.min(buf.length, stop - pos);
                int r = c.read(pos, buf, len);
                if (r <= 0) throw new IOException("cache read failed at " + pos);
                out.write(buf, 0, r);
                pos += r;
                c.frontier = pos;
            }
            out.flush();
        }
    }

    /** 確保有一條 upstream 預載會追到 pos；有就不另開，沒有就開一條。 */
    private void ensurePump(final ProxyEntry entry, final RangeCache c, final long pos) {
        final Pump p;
        synchronized (c) {
            if (c.haveEnd(pos) >= 0) return;
            for (Pump q : c.pumps()) {
                if (c.pumpAlive(q) && q.pos <= pos && pos - q.pos <= NEAR_BYTES) return;
            }
            if (c.pumps().size() >= MAX_PUMPS) {
                Pump far = null;
                for (Pump q : c.pumps()) {
                    if (far == null || Math.abs(q.pos - pos) > Math.abs(far.pos - pos)) far = q;
                }
                if (far != null) far.retired = true;
            }
            p = c.registerPump(pos);
        }
        ExecutorService ex = workers;
        if (ex == null) {
            c.unregisterPump(p);
            return;
        }
        try {
            ex.execute(new Runnable() {
                @Override
                public void run() {
                    pumpLoop(entry, c, p, pos);
                }
            });
        } catch (Throwable t) {
            c.unregisterPump(p);
            Log.w(TAG, "cannot start prefetch pump", t);
        }
    }

    /** 背景預載：由 startPos 起逐個未下載區間用 Range 讀落 cache，直到整條檔有齊／被停／失敗。 */
    private void pumpLoop(ProxyEntry entry, RangeCache c, Pump pump, long startPos) {
        int fails = 0;
        try {
            long pos = startPos;
            while (c.pumpAlive(pump)) {
                pos = c.nextGap(pos);
                if (pos < 0) break;
                pump.pos = pos;
                try {
                    long reached = fetchRange(entry, c, pump, pos);
                    if (reached > pos) fails = 0; else fails++;
                    pos = reached;
                } catch (IOException e) {
                    if (!c.pumpAlive(pump)) break;
                    fails++;
                    Log.w(TAG, "prefetch failed at " + pos + " (" + fails + "): " + e.getMessage());
                    if (fails >= 3) {
                        c.fail(e.getMessage());
                        break;
                    }
                    try {
                        Thread.sleep(300);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                if (fails >= 3) {
                    c.fail("prefetch made no progress at " + pos);
                    break;
                }
            }
        } finally {
            c.unregisterPump(pump);
        }
    }

    /** 由 pos 起開一條 Range 連線，寫入 cache 直到 EOF／撞到已下載區／被停。回傳到達的位置。 */
    private long fetchRange(ProxyEntry entry, RangeCache c, Pump pump, long pos) throws IOException {
        HttpURLConnection conn = null;
        InputStream in = null;
        boolean complete = false;
        try {
            long t0 = System.currentTimeMillis();
            String usedUrl = entry.upstreamUrl;
            conn = openUpstream(entry, "GET", "bytes=" + pos + "-");
            int status = conn.getResponseCode();
            if (isExpiredStatus(status) && refreshEntry(entry, usedUrl)) {
                conn.disconnect();
                conn = openUpstream(entry, "GET", "bytes=" + pos + "-");
                status = conn.getResponseCode();
            }
            Log.i(TAG, "prefetch range=" + pos + "- -> HTTP " + status + " in "
                    + (System.currentTimeMillis() - t0) + "ms");
            if (status != 206) throw new IOException("upstream HTTP " + status);
            long[] cr = parseContentRange(conn.getHeaderField("Content-Range"));
            if (cr == null || cr[0] != pos || cr[2] <= 0) throw new IOException("bad Content-Range");
            c.setTotal(cr[2], conn.getContentType());
            in = conn.getInputStream();
            byte[] buf = new byte[PUMP_BUF];
            long off = pos;
            long readStart = System.currentTimeMillis();
            long throttledMs = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                c.write(off, buf, n);
                off += n;
                pump.pos = off;
                if (!c.pumpAlive(pump)) break;
                if (c.haveEnd(off) >= 0) break; // 前面已有另一條連線落了
                long th = System.currentTimeMillis();
                c.throttle(off, pump);
                throttledMs += System.currentTimeMillis() - th;
                if (!c.pumpAlive(pump)) break;
            }
            complete = n == -1;
            long busy = Math.max(1, System.currentTimeMillis() - readStart - throttledMs);
            Log.i(TAG, "prefetch done " + pos + ".." + off + " = " + (off - pos) / 1024 + "KB in " + busy
                    + "ms (" + (off - pos) / busy + " KB/s on this connection)");
            return off;
        } finally {
            closeQuietly(in);
            if (conn != null && !complete) conn.disconnect();
        }
    }

    private void proxy(ProxyEntry entry, String method, String range, OutputStream out) throws IOException {
        HttpURLConnection conn = null;
        boolean complete = false; // 整條 response 讀完＝連線可以還給 pool 重用，不要 disconnect
        RangeCache cache = null;
        Pump tap = null;
        try {
            // 不經 NetLog：Range request 可能很多，而且 URL 帶 signed token；
            // panel event log 已經有 youtube-search／youtube-player-* 可追。
            Log.d(TAG, "upstream " + method + (range != null ? " range=" + range : ""));
            String usedUrl = entry.upstreamUrl;
            long t0 = System.currentTimeMillis();
            conn = openUpstream(entry, method, range);
            int status = conn.getResponseCode();
            if (isExpiredStatus(status) && refreshEntry(entry, usedUrl)) {
                conn.disconnect();
                conn = openUpstream(entry, method, range); // 只重試一次
                status = conn.getResponseCode();
            }
            // 計時 log：連線＋TLS＋首個 response header 用了幾耐（定位「播放要等很久」）。
            Log.i(TAG, "upstream " + method + (range != null ? " range=" + range : "")
                    + " -> HTTP " + status + " in " + (System.currentTimeMillis() - t0) + "ms");
            if (status < 200 || status >= 400) {
                String message = "upstream HTTP " + status;
                writeSimple(out, status, message);
                return;
            }

            String contentType = conn.getContentType();
            if (contentType == null || contentType.isEmpty()) {
                contentType = "application/octet-stream";
            }
            int contentLength = conn.getContentLength();
            String contentRange = conn.getHeaderField("Content-Range");
            boolean partial = status == 206;

            // upstream 支援 Range 且總長度已知：開 read-ahead cache，將今次讀到的內容 tee 入去，
            // client 斷線後繼續預載（不 disconnect），之後的 Range request 就由 cache 即時答。
            long teeOff = -1;
            if (!"HEAD".equals(method) && partial && !entry.cacheDisabled) {
                long[] cr = parseContentRange(contentRange);
                if (cr != null && cr[0] >= 0 && cr[2] > 0) {
                    try {
                        cache = entry.ensureCache();
                        cache.setTotal(cr[2], contentType);
                        teeOff = cr[0];
                        tap = cache.registerPump(teeOff);
                    } catch (IOException ce) {
                        Log.w(TAG, "read-ahead cache unavailable, direct relay: " + ce.getMessage());
                        entry.cacheDisabled = true;
                        cache = null;
                        tap = null;
                    }
                }
            }

            StringBuilder head = new StringBuilder(256);
            head.append("HTTP/1.1 ").append(status).append(partial ? " Partial Content" : " OK").append("\r\n");
            head.append("Content-Type: ").append(contentType).append("\r\n");
            if (contentLength >= 0) head.append("Content-Length: ").append(contentLength).append("\r\n");
            if (contentRange != null && !contentRange.isEmpty()) {
                head.append("Content-Range: ").append(contentRange).append("\r\n");
            }
            head.append("Accept-Ranges: bytes\r\n");
            head.append("Access-Control-Allow-Origin: *\r\n");
            head.append("Connection: close\r\n\r\n");
            out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
            out.flush();

            if (!"HEAD".equals(method)) {
                InputStream media = conn.getInputStream();
                try {
                    byte[] buffer = new byte[64 * 1024];
                    int n;
                    boolean clientOk = true;
                    while ((n = media.read(buffer)) != -1) {
                        if (cache != null) {
                            cache.write(teeOff, buffer, n);
                            teeOff += n;
                            tap.pos = teeOff;
                        }
                        if (clientOk) {
                            try {
                                out.write(buffer, 0, n);
                                // 逐 chunk flush：MediaPlayer prepare 只需要開頭一小段，不要等
                                // BufferedOutputStream 儲夠 64KB 先出（慢網絡時會白等）。
                                out.flush();
                                if (cache != null) cache.frontier = teeOff;
                            } catch (IOException ce) {
                                // 沒有 cache＝純轉發，client 走了就收工；有 cache＝繼續讀落 cache（預載）。
                                if (cache == null) throw ce;
                                clientOk = false;
                            }
                        }
                        if (cache != null && !clientOk) {
                            if (!cache.pumpAlive(tap) || cache.haveEnd(teeOff) >= 0) break;
                            cache.throttle(teeOff, tap);
                            if (!cache.pumpAlive(tap)) break;
                        }
                    }
                    if (clientOk) out.flush();
                    complete = n == -1;
                    if (cache != null) {
                        Log.i(TAG, "tee done through " + teeOff / 1024 + "KB in "
                                + (System.currentTimeMillis() - t0) + "ms since request start");
                    }
                } finally {
                    closeQuietly(media);
                }
            } else {
                complete = true;
            }
        } finally {
            if (tap != null) cache.unregisterPump(tap);
            if (conn != null && !complete) conn.disconnect();
        }
    }

    private String newToken() {
        byte[] bytes = new byte[12];
        random.nextBytes(bytes);
        char[] hex = "0123456789abcdef".toCharArray();
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            int v = b & 0xFF;
            sb.append(hex[v >>> 4]).append(hex[v & 0x0F]);
        }
        return sb.toString();
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder(128);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') sb.append((char) (b & 0xFF));
            if (sb.length() > MAX_HEADER_LINE) throw new IOException("header line too long");
        }
        if (b == -1 && sb.length() == 0) return null;
        return sb.toString();
    }

    private static void writeSimple(OutputStream out, int status, String message) throws IOException {
        byte[] body = (message == null ? "" : message).getBytes(StandardCharsets.UTF_8);
        String reason;
        switch (status) {
            case 200: reason = "OK"; break;
            case 206: reason = "Partial Content"; break;
            case 400: reason = "Bad Request"; break;
            case 403: reason = "Forbidden"; break;
            case 404: reason = "Not Found"; break;
            case 416: reason = "Range Not Satisfiable"; break;
            default: reason = "Error"; break;
        }
        String head = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: text/plain; charset=utf-8\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (IOException ignored) {
        }
    }

    private static void closeQuietly(Socket s) {
        if (s == null) return;
        try {
            s.close();
        } catch (IOException ignored) {
        }
    }

    synchronized void shutdown() {
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (IOException ignored) {
        }
        serverSocket = null;
        if (workers != null) {
            workers.shutdownNow();
            workers = null;
        }
        synchronized (lock) {
            for (ProxyEntry e : entries.values()) e.closeCache();
            entries.clear();
        }
    }
}
