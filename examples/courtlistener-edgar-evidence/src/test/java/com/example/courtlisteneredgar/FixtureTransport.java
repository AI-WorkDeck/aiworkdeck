// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.example.courtlisteneredgar;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 离线夹具传输层：按 URL 特征返回 src/test/resources/fixtures 下录制/合成的响应，
 * 让全部单测不依赖真实网络（验收标准 3）。同时统计调用次数，验证"无 token 不发请求"等行为。
 */
final class FixtureTransport implements HttpTransport {

    final AtomicInteger calls = new AtomicInteger();
    volatile String lastUrl;
    volatile Map<String, String> lastHeaders = Map.of();
    private final int status;

    FixtureTransport() {
        this(200);
    }

    FixtureTransport(int status) {
        this.status = status;
    }

    static String fixture(String name) {
        try (var in = FixtureTransport.class.getResourceAsStream("/fixtures/" + name)) {
            if (in == null) {
                throw new IllegalStateException("missing fixture " + name);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public Response get(String url, Map<String, String> headers) {
        return respond(url, headers);
    }

    @Override
    public Response postJson(String url, String jsonBody, Map<String, String> headers) {
        return respond(url, headers);
    }

    private Response respond(String url, Map<String, String> headers) {
        calls.incrementAndGet();
        lastUrl = url;
        lastHeaders = headers;
        if (status != 200) {
            return new Response(status, "");
        }
        if (url.contains("citation-lookup")) {
            return new Response(200, fixture("courtlistener-citation-lookup.json"));
        }
        if (url.contains("efts.sec.gov")) {
            return new Response(200, fixture("edgar-search.json"));
        }
        return new Response(200, fixture("courtlistener-search.json"));
    }
}
