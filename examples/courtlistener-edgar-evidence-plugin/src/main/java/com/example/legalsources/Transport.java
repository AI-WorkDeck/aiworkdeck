// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.example.legalsources;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * The only network seam. Production uses the JDK client; tests replay recorded fixtures,
 * so the unit tests never touch the network.
 */
public interface Transport {

    record Response(int status, String body) {
    }

    Response send(HttpRequest request) throws IOException, InterruptedException;

    /** JDK client with short timeouts: the host gives each evidence call 10 seconds. */
    static Transport jdk() {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(4))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        return request -> {
            HttpResponse<String> r = client.send(request, HttpResponse.BodyHandlers.ofString());
            return new Response(r.statusCode(), r.body());
        };
    }
}
