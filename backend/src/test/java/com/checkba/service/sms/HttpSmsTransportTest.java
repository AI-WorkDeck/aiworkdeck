// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.sms;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

class HttpSmsTransportTest {

    /** 本机假服务器：收下连接，写出给定内容后不再动，也不关连接。 */
    private static SmsTransport.Reply post(String answer, Duration timeout) throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread peer = new Thread(() -> {
                try (Socket s = server.accept()) {
                    s.getOutputStream().write(answer.getBytes(StandardCharsets.US_ASCII));
                    s.getOutputStream().flush();
                    Thread.sleep(10_000);
                } catch (Exception ignored) {
                    // 测试结束
                }
            });
            peer.setDaemon(true);
            peer.start();
            try {
                return assertTimeoutPreemptively(Duration.ofSeconds(4), () -> new HttpSmsTransport()
                        .postForm("http://127.0.0.1:" + server.getLocalPort() + "/", "a=b", null, timeout));
            } finally {
                peer.interrupt();
            }
        }
    }

    @Test
    @DisplayName("限时的请求：没有回应、或只回了头正文卡住，都到点按失败返回")
    void timeoutCoversHeadersAndBody() throws Exception {
        for (String answer : new String[]{"", "HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\n{"}) {
            assertEquals(-1, post(answer, Duration.ofMillis(500)).status());
        }
    }

    @Test
    @DisplayName("限时的请求：正常回应照样拿到状态与正文")
    void normalReply() throws Exception {
        SmsTransport.Reply reply = post("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok", Duration.ofSeconds(3));
        assertEquals(200, reply.status());
        assertEquals("ok", reply.body());
    }
}
