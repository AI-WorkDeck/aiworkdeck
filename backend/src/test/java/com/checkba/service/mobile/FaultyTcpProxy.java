// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 夹在桌面端与云端桩之间的 TCP 中转，用来造「线断了但两头都没人知道」：{@link #freezeOpenConnections()} 之后，
 * 已有连接的字节一个也不再送到对面、也不关闭；新建的连接照常通。
 *
 * <p>另外两种公司代理只针对门铃那条连接（HTTP/1.1，按请求里的路径认）：{@link #holdDoorbell} 把云端发来的数据攒住不放，
 * {@link #cutDoorbellAfterMs} 到点就切断。其余请求照常通。
 */
final class FaultyTcpProxy implements AutoCloseable {

    private static final class Link {
        final Socket client;
        final Socket upstream;
        volatile boolean frozen;
        volatile boolean doorbell;

        Link(Socket client, Socket upstream) {
            this.client = client;
            this.upstream = upstream;
        }
    }

    private final ServerSocket listener;
    private final int upstreamPort;
    private final List<Link> links = new CopyOnWriteArrayList<>();
    /** 为 true 时新连接也一样不通（接得上、没有任何字节）。 */
    volatile boolean freezeNewConnections;
    volatile boolean holdDoorbell;
    volatile long cutDoorbellAfterMs;

    FaultyTcpProxy(int upstreamPort) throws IOException {
        this.upstreamPort = upstreamPort;
        this.listener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        daemon(this::accept);
    }

    int port() {
        return listener.getLocalPort();
    }

    void freezeOpenConnections() {
        links.forEach(l -> l.frozen = true);
    }

    private void accept() {
        while (!listener.isClosed()) {
            try {
                Socket client = listener.accept();
                Link link = new Link(client, new Socket(InetAddress.getLoopbackAddress(), upstreamPort));
                link.frozen = freezeNewConnections;
                links.add(link);
                daemon(() -> pump(link, link.client, link.upstream, true));
                daemon(() -> pump(link, link.upstream, link.client, false));
            } catch (IOException closed) {
                // 收尾，或桩已关
            }
        }
    }

    private void pump(Link link, Socket from, Socket to, boolean up) {
        byte[] buf = new byte[8192];
        try {
            InputStream in = from.getInputStream();
            OutputStream out = to.getOutputStream();
            for (int n; (n = in.read(buf)) >= 0; ) {
                if (link.frozen) continue;
                if (up && new String(buf, 0, n, StandardCharsets.ISO_8859_1).contains("/api/mobile/desktop/stream")) {
                    link.doorbell = true;
                    if (cutDoorbellAfterMs > 0) daemon(() -> cutLater(link));
                }
                while (!up && link.doorbell && holdDoorbell && !link.client.isClosed()) Thread.sleep(20);
                out.write(buf, 0, n);
                out.flush();
            }
        } catch (IOException | InterruptedException ignored) {
            // 一头断了，下面把另一头也断开
        }
        if (link.frozen) return; // 冻住的线：一头关了，另一头也收不到消息
        quietClose(from);
        quietClose(to);
    }

    private void cutLater(Link link) {
        try {
            Thread.sleep(cutDoorbellAfterMs);
        } catch (InterruptedException e) {
            return;
        }
        quietClose(link.client);
        quietClose(link.upstream);
    }

    @Override
    public void close() throws IOException {
        listener.close();
        for (Link l : links) {
            quietClose(l.client);
            quietClose(l.upstream);
        }
    }

    private static void quietClose(Socket s) {
        try {
            s.close();
        } catch (IOException ignored) {
            // 已关
        }
    }

    private static void daemon(Runnable r) {
        Thread t = new Thread(r, "faulty-tcp-proxy");
        t.setDaemon(true);
        t.start();
    }
}
