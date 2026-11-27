package com.open.alpha2;

import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

import javax.net.ssl.HttpsURLConnection;

/**
 * 本機 audio proxy：YouTube 的 googlevideo 直連係 HTTPS，但這部舊 Android 的
 * {@link android.media.MediaPlayer} 用系統 TLS stack，遇到新 CA／TLS 1.2 會直接
 * prepare 失敗（AudioCenter 的 radio 路徑就係因為咁只揀 http 電台）。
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

    private static final class ProxyEntry {
        final String upstreamUrl;
        final String userAgent;
        final String extension;

        ProxyEntry(String upstreamUrl, String userAgent, String extension) {
            this.upstreamUrl = upstreamUrl;
            this.userAgent = userAgent;
            this.extension = extension;
        }
    }

    private final Object lock = new Object();
    private final Map<String, ProxyEntry> entries = new LinkedHashMap<String, ProxyEntry>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, ProxyEntry> eldest) {
            return size() > MAX_ENTRIES;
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
        if (upstreamUrl == null || upstreamUrl.isEmpty()) {
            throw new IOException("empty upstream URL");
        }
        ensureStarted();
        String token = newToken();
        synchronized (lock) {
            entries.put(token, new ProxyEntry(upstreamUrl, userAgent == null ? "" : userAgent,
                    extension == null ? "" : extension));
        }
        return "http://127.0.0.1:" + port + "/yt/" + token + (extension == null ? "" : extension);
    }

    private synchronized void ensureStarted() throws IOException {
        if (serverSocket != null && !serverSocket.isClosed()) return;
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

    private void acceptLoop(ServerSocket socket) {
        while (!socket.isClosed()) {
            final Socket client;
            try {
                client = socket.accept();
            } catch (IOException e) {
                if (!socket.isClosed()) Log.w(TAG, "accept failed", e);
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
            proxy(entry, method, headers.get("range"), out);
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

    private void proxy(ProxyEntry entry, String method, String range, OutputStream out) throws IOException {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(entry.upstreamUrl);
            // 不經 NetLog：Range request 可能好多，而且 URL 帶 signed token；
            // panel event log 已經有 youtube-search／youtube-player-* 可追。
            Log.d(TAG, "upstream " + method + (range != null ? " range=" + range : ""));
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setInstanceFollowRedirects(true);
            conn.setUseCaches(false);
            conn.setRequestMethod("HEAD".equals(method) ? "HEAD" : "GET");
            if (!entry.userAgent.isEmpty()) conn.setRequestProperty("User-Agent", entry.userAgent);
            conn.setRequestProperty("Accept", "*/*");
            if (range != null && !range.isEmpty()) conn.setRequestProperty("Range", range);
            if (conn instanceof HttpsURLConnection) {
                BundledCaSsl.applyWith(conn, new Tls12SocketFactory(BundledCaSsl.socketFactory()));
            }

            int status = conn.getResponseCode();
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
                byte[] buffer = new byte[64 * 1024];
                int n;
                while ((n = media.read(buffer)) != -1) {
                    out.write(buffer, 0, n);
                }
                out.flush();
            }
        } finally {
            if (conn != null) conn.disconnect();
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
            entries.clear();
        }
    }
}
