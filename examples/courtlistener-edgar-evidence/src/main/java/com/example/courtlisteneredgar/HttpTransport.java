// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.example.courtlisteneredgar;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/**
 * HTTP 出口抽象：Provider 只依赖本接口，单测注入夹具实现即可离线跑通，
 * 不让 CI 依赖真实网络（#1934 验收标准 3）。
 */
public interface HttpTransport {

    /** 一次响应：status 为 HTTP 状态码；传输层失败时实现抛 RuntimeException。 */
    record Response(int status, String body) {
    }

    Response get(String url, Map<String, String> headers);

    Response postJson(String url, String jsonBody, Map<String, String> headers);

    /** 基于 JDK HttpClient 的默认实现：连接 4s、读 8s，始终在宿主单次调用 10s 超时内返回或失败。 */
    final class Jdk implements HttpTransport {
        private final HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(4))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();

        @Override
        public Response get(String url, Map<String, String> headers) {
            return send(HttpRequest.newBuilder(URI.create(url)).GET(), headers);
        }

        @Override
        public Response postJson(String url, String jsonBody, Map<String, String> headers) {
            return send(HttpRequest.newBuilder(URI.create(url))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody)), headers);
        }

        private Response send(HttpRequest.Builder builder, Map<String, String> headers) {
            headers.forEach(builder::header);
            builder.timeout(Duration.ofSeconds(8));
            try {
                HttpResponse<String> res = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
                return new Response(res.statusCode(), res.body() == null ? "" : res.body());
            } catch (IOException e) {
                throw new IllegalStateException("HTTP request failed: " + e.getMessage(), e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("HTTP request interrupted", e);
            }
        }
    }
}
