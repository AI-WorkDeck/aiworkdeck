// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** 本机模拟两种公司网络：要密码的代理，以及换掉证书的 HTTPS 检查（dev-board#1918）。 */
public final class CompanyNetwork {

    private CompanyNetwork() {
    }

    /** 对任何请求都回 407（可用 {@link #answer} 换成别的拒绝）的代理；打开期间本 JVM 新建的客户端都走它，{@link #off} 后改为直连。 */
    public static final class PasswordProxy implements AutoCloseable {
        private final ServerSocket listener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        private final ProxySelector before = ProxySelector.getDefault();
        public final AtomicInteger asked = new AtomicInteger();
        public volatile boolean off;
        public volatile String answer = "407 Proxy Authentication Required";

        public PasswordProxy() throws IOException {
            Thread t = new Thread(this::serve, "password-proxy");
            t.setDaemon(true);
            t.start();
            ProxySelector.setDefault(new ProxySelector() {
                @Override
                public List<Proxy> select(URI uri) {
                    return List.of(off ? Proxy.NO_PROXY : new Proxy(Proxy.Type.HTTP,
                            new InetSocketAddress(InetAddress.getLoopbackAddress(), listener.getLocalPort())));
                }

                @Override
                public void connectFailed(URI uri, SocketAddress sa, IOException e) {
                }
            });
        }

        private void serve() {
            while (!listener.isClosed()) {
                try (Socket s = listener.accept();
                     BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.ISO_8859_1))) {
                    for (String line; (line = in.readLine()) != null && !line.isEmpty(); ) {
                        // 只读到头结束
                    }
                    asked.incrementAndGet();
                    s.getOutputStream().write(("HTTP/1.1 " + answer + "\r\n"
                            + "Proxy-Authenticate: Basic realm=\"corp\"\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                            .getBytes(StandardCharsets.ISO_8859_1));
                } catch (IOException closed) {
                    // 收尾
                }
            }
        }

        @Override
        public void close() throws IOException {
            ProxySelector.setDefault(before);
            listener.close();
        }
    }

    /** 用现做的自签证书应答的 HTTPS 服务，等于检查设备换上去的那张本机不认的证书。 */
    public static HttpsServer inspectingServer(Path dir) throws Exception {
        Path store = dir.resolve("inspected.p12");
        Process p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "t", "-keyalg", "RSA", "-dname", "CN=localhost", "-ext", "SAN=dns:localhost",
                "-validity", "2", "-storetype", "PKCS12", "-keystore", store.toString(), "-storepass", "test-only")
                .redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (p.waitFor() != 0) throw new IllegalStateException(out);
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(store)) {
            ks.load(in, "test-only".toCharArray());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, "test-only".toCharArray());
        SSLContext ssl = SSLContext.getInstance("TLS");
        ssl.init(kmf.getKeyManagers(), null, null);
        HttpsServer server = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(ssl));
        server.createContext("/", HttpExchange::close);
        server.start();
        return server;
    }
}
