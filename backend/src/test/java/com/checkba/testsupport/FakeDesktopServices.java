// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.testsupport;

import com.checkba.service.pack.LocalServiceStarter;
import com.sun.net.httpserver.HttpServer;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/** The desktop app's on-demand start endpoint (service-ensure.js), answering "running" unless told otherwise. */
public final class FakeDesktopServices implements AutoCloseable {

    private final HttpServer server;
    private final Map<String, String> answers = new ConcurrentHashMap<>();
    /** Service names in the order they were asked for. */
    public final List<String> asked = new CopyOnWriteArrayList<>();
    /** Service names the backend reported a click for. */
    public final List<String> clicked = new CopyOnWriteArrayList<>();
    public final List<String> tokens = new CopyOnWriteArrayList<>();
    public volatile int status = 200;
    public volatile Runnable beforeAnswer = () -> {};

    public FakeDesktopServices() throws java.io.IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ensure", ex -> {
            tokens.add(String.valueOf(ex.getRequestHeaders().getFirst("X-AWD-Service-Ensure-Token")));
            var names = cn.hutool.json.JSONUtil.parseObj(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8))
                    .getJSONArray("names").toList(String.class);
            asked.addAll(names);
            beforeAnswer.run();
            StringBuilder results = new StringBuilder();
            for (String name : names) {
                if (results.length() > 0) results.append(',');
                results.append('"').append(name).append("\":")
                        .append(answers.getOrDefault(name, "{\"ok\":true,\"disabled\":false,\"message\":\"\"}"));
            }
            byte[] body = ("{\"results\":{" + results + "}}").getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(status, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.createContext("/clicked", ex -> {
            tokens.add(String.valueOf(ex.getRequestHeaders().getFirst("X-AWD-Service-Ensure-Token")));
            clicked.addAll(cn.hutool.json.JSONUtil.parseObj(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8))
                    .getJSONArray("names").toList(String.class));
            ex.sendResponseHeaders(status, -1);
            ex.close();
        });
        server.start();
    }

    public void failsToStart(String service, String sentence) {
        answers.put(service, "{\"ok\":false,\"disabled\":false,\"message\":\"" + sentence + "\"}");
    }

    public void notInstalled(String service) {
        answers.put(service, "{\"ok\":false,\"disabled\":true,\"message\":\"\"}");
    }

    public LocalServiceStarter starter() {
        return new LocalServiceStarter("http://127.0.0.1:" + server.getAddress().getPort() + "/ensure", "launch-token");
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
