package com.open.alpha2;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.Socket;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * 小智 OTA／WebSocket 的 TLS 設定。
 *
 * <p>預設嚴格：{@link BundledCaSsl}（系統 CA ∪ 內建 Mozilla CA）＋ hostname 驗證。
 * {@code insecure=true} 只給自架 server（自簽證書）明確開啟，走 {@link XiaozhiTrustAllSsl}。</p>
 */
final class XiaozhiTls {
    private static final int HANDSHAKE_TIMEOUT_MS = 15000;

    private XiaozhiTls() {
    }

    /** HTTP(S) 連線。非 HTTPS（LAN 自架 server）不改動。 */
    static void apply(HttpURLConnection conn, boolean insecure) throws IOException {
        if (!(conn instanceof HttpsURLConnection)) return;
        if (insecure) {
            XiaozhiTrustAllSsl.applyTrustAll(conn);
        } else {
            BundledCaSsl.applyWith(conn, BundledCaSsl.tls12Factory());
        }
    }

    /** 包裝 raw socket（wss）。 */
    static Socket wrap(Socket raw, String host, int port, boolean insecure) throws IOException {
        if (insecure) {
            return XiaozhiTrustAllSsl.getTrustAllSocketFactory().createSocket(raw, host, port, true);
        }
        return wrapVerified(raw, host, port, BundledCaSsl.tls12Factory(),
                HttpsURLConnection.getDefaultHostnameVerifier());
    }

    /**
     * raw SSLSocket 只驗憑證鏈、<b>不驗 hostname</b>，所以握手後要自己驗。
     * factory／verifier 參數化供 JVM 測試注入。
     */
    static Socket wrapVerified(Socket raw, String host, int port, SSLSocketFactory factory,
            HostnameVerifier verifier) throws IOException {
        SSLSocket s = (SSLSocket) factory.createSocket(raw, host, port, true);
        boolean ok = false;
        try {
            int previous = s.getSoTimeout();
            s.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
            s.startHandshake();
            if (!verifier.verify(host, s.getSession())) {
                throw new SSLPeerUnverifiedException("certificate does not match host " + host);
            }
            s.setSoTimeout(previous);
            ok = true;
            return s;
        } finally {
            if (!ok) {
                try {
                    s.close();
                } catch (IOException ignore) {
                }
            }
        }
    }
}
