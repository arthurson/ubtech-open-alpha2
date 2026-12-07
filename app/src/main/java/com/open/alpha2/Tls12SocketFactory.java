package com.open.alpha2;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * 把 {@link javax.net.ssl.SSLSocketFactory} 包一層，連線時只啟用 TLS 1.2／1.3。
 *
 * <p>Android 4.4（API 19）其實支援 TLS 1.2，但預設只會用 TLS 1.0 協商；舊機的
 * 系統 CA store 亦未必有 Google Trust Services 等新根證書。{@link BundledCaSsl}
 * 解決信任錨，這個 class 解決協議版本：兩者一起用，MediaPlayer 後面的
 * HttpsURLConnection 才連得上 googlevideo.com。</p>
 *
 * <p>只影響這個 factory 建立的 socket；不改平台預設，也不放鬆任何憑證驗證。
 * 舊機（連 TLS 1.2 都沒有）會保留 delegate 原本的 protocol 清單，避免 setEnabledProtocols
 * 拋 IllegalArgumentException 令所有播放失敗。</p>
 */
final class Tls12SocketFactory extends SSLSocketFactory {
    private final SSLSocketFactory delegate;

    Tls12SocketFactory(SSLSocketFactory delegate) {
        this.delegate = delegate;
    }

    private Socket enableModernTls(Socket socket) {
        if (socket instanceof SSLSocket) {
            SSLSocket ssl = (SSLSocket) socket;
            try {
                String[] supported = ssl.getSupportedProtocols();
                List<String> modern = new ArrayList<String>();
                if (supported != null) {
                    for (String protocol : supported) {
                        if ("TLSv1.3".equals(protocol) || "TLSv1.2".equals(protocol)) {
                            modern.add(protocol);
                        }
                    }
                }
                if (!modern.isEmpty()) {
                    ssl.setEnabledProtocols(modern.toArray(new String[modern.size()]));
                }
            } catch (Throwable ignored) {
                // 保留 delegate 原本的協議清單：寧願連線失敗時有正常 TLS error，
                // 都不要因為 setEnabledProtocols 拋錯而完全沒有嘗試。
            }
        }
        return socket;
    }

    @Override
    public String[] getDefaultCipherSuites() {
        return delegate.getDefaultCipherSuites();
    }

    @Override
    public String[] getSupportedCipherSuites() {
        return delegate.getSupportedCipherSuites();
    }

    @Override
    public Socket createSocket(Socket s, String host, int port, boolean autoClose) throws IOException {
        return enableModernTls(delegate.createSocket(s, host, port, autoClose));
    }

    @Override
    public Socket createSocket(String host, int port) throws IOException {
        return enableModernTls(delegate.createSocket(host, port));
    }

    @Override
    public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
        return enableModernTls(delegate.createSocket(host, port, localHost, localPort));
    }

    @Override
    public Socket createSocket(InetAddress host, int port) throws IOException {
        return enableModernTls(delegate.createSocket(host, port));
    }

    @Override
    public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort)
            throws IOException {
        return enableModernTls(delegate.createSocket(address, port, localAddress, localPort));
    }
}
