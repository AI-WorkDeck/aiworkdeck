// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.example.legalsources;

import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;

/** Replays a recorded fixture instead of calling the network, and records every request. */
final class FixtureTransport implements Transport {

    static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-01T00:00:00Z"), ZoneOffset.UTC);
    static final UnaryOperator<String> NO_ENV = name -> null;

    final List<HttpRequest> requests = new ArrayList<>();
    private final int status;
    private final String body;
    private final IOException failure;

    private FixtureTransport(int status, String body, IOException failure) {
        this.status = status;
        this.body = body;
        this.failure = failure;
    }

    static FixtureTransport of(String fixture) {
        return new FixtureTransport(200, read(fixture), null);
    }

    static FixtureTransport status(int status, String body) {
        return new FixtureTransport(status, body, null);
    }

    static FixtureTransport failing() {
        return new FixtureTransport(0, null, new IOException("connection refused (fixture)"));
    }

    static String read(String fixture) {
        try (InputStream in = FixtureTransport.class.getResourceAsStream("/fixtures/" + fixture)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException | NullPointerException e) {
            throw new IllegalStateException("missing fixture " + fixture, e);
        }
    }

    @Override
    public Response send(HttpRequest request) throws IOException {
        requests.add(request);
        if (failure != null) {
            throw failure;
        }
        return new Response(status, body);
    }

    String header(String name) {
        return requests.get(requests.size() - 1).headers().firstValue(name).orElse(null);
    }
}
