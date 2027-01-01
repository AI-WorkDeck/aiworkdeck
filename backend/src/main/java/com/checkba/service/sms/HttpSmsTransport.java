// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.sms;

import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** {@link SmsTransport} 的生产实现：JDK HttpClient（沿用 HttpAccountTransport 的 HTTP/1.1 立场）。 */
@Component
public class HttpSmsTransport implements SmsTransport {

    static final Duration TIMEOUT = Duration.ofSeconds(10);

    private final HttpClient client = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    @Override
    public Reply postForm(String url, String formBody, String authorization) {
        try {
            HttpResponse<String> response = client.send(request(url, formBody, authorization, TIMEOUT),
                    HttpResponse.BodyHandlers.ofString());
            return new Reply(response.statusCode(), response.body());
        } catch (java.io.IOException e) {
            return new Reply(-1, e.getMessage() == null ? "io error" : e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Reply(-1, "interrupted");
        }
    }

    /** 请求自带的超时只管到响应头，正文卡住时不起作用；这里连正文一起限时。 */
    @Override
    public Reply postForm(String url, String formBody, String authorization, Duration timeout) {
        CompletableFuture<HttpResponse<String>> sent = client.sendAsync(
                request(url, formBody, authorization, timeout), HttpResponse.BodyHandlers.ofString());
        try {
            HttpResponse<String> response = sent.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            return new Reply(response.statusCode(), response.body());
        } catch (TimeoutException e) {
            sent.cancel(true);
            return new Reply(-1, "timed out");
        } catch (ExecutionException e) {
            return new Reply(-1, "io error");
        } catch (InterruptedException e) {
            sent.cancel(true);
            Thread.currentThread().interrupt();
            return new Reply(-1, "interrupted");
        }
    }

    private static HttpRequest request(String url, String formBody, String authorization, Duration timeout) {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(timeout)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(formBody, StandardCharsets.UTF_8));
        if (authorization != null) {
            builder.header("Authorization", authorization);
        }
        return builder.build();
    }
}
