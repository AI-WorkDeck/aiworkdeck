// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.meeting;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** 真的 OSS SDK 对着本机的假服务：删了哪些、没删成会不会说（dev-board#3032）。 */
class MeetingOssClientImplTest {
    private final List<String> asked = new CopyOnWriteArrayList<>();
    private volatile int answer = 204;
    private HttpServer server;

    @BeforeEach void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        server.createContext("/", exchange -> {
            asked.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());
            exchange.sendResponseHeaders(answer, -1);
            exchange.close();
        });
        server.start();
    }

    @AfterEach void stop() { server.stop(0); }

    private MeetingAsrSettings settings() {
        return new MeetingAsrSettings("id", "secret", "app", "bucket", "http://127.0.0.1:" + server.getAddress().getPort());
    }

    @Test void everyKeyIsDeleted() throws Exception {
        new MeetingOssClientImpl().delete(settings(), List.of("awd-meetings/1/7.mp3", "awd-meetings/1/7.webm"));
        assertEquals(List.of("DELETE /bucket/awd-meetings/1/7.mp3", "DELETE /bucket/awd-meetings/1/7.webm"), asked);
    }

    @Test void aRefusalIsNotSwallowed() {
        answer = 403;
        assertThrows(Exception.class, () -> new MeetingOssClientImpl().delete(settings(), List.of("awd-meetings/1/7.mp3")));
    }
}
