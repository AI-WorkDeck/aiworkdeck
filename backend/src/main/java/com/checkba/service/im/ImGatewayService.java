// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.im;

import com.checkba.model.entity.CloudConnection;
import com.checkba.service.account.AccountService;
import com.checkba.version.OfficialCloudService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.Map;

/** Only a fixed IM endpoint is reachable; credentials never cross the plugin boundary. */
@Service
public class ImGatewayService {
    public static final int MAX_JSON_BYTES = 12 * 1024 * 1024;
    /**
     * Replies may carry a client's scanned evidence (default limit 50 MiB, sent as base64). Requests from this desktop
     * stay at {@link #MAX_JSON_BYTES}: staff files are 8 MiB.
     */
    public static final int MAX_REPLY_BYTES = 96 * 1024 * 1024;
    private final boolean localMode;
    private final OfficialCloudService cloud;
    private final AccountService account;
    private final ImService service;
    private final ObjectMapper mapper;
    private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(10)).version(HttpClient.Version.HTTP_1_1).build();

    public ImGatewayService(@Value("${security.local-mode:false}") boolean localMode,
                            OfficialCloudService cloud, AccountService account, ImService service, ObjectMapper mapper) {
        this.localMode = localMode; this.cloud = cloud; this.account = account; this.service = service; this.mapper = mapper;
    }

    public String captureAccountScope() {
        if (!localMode) return "server";
        String scope = account.accountFingerprintOrNull();
        if (scope == null) throw new IllegalArgumentException(com.checkba.service.LangText.branded("请先连接 [[brand]] 账户", "Please connect your [[brand]] account first"));
        return scope;
    }

    public void assertAccountScope(String scope) {
        if (scope == null || !scope.equals(captureAccountScope()))
            throw new IllegalArgumentException(com.checkba.service.LangText.of("账户已变化，本次操作已停止", "Account has changed; this operation was stopped"));
    }

    /**
     * The site has no official case server at all (decided from the site, nothing was dialled; dev-board#2509 B4):
     * the panel's background reads get a quiet empty answer marked {@code cloudStatus: "none"} instead of an error;
     * anything the lawyer asked for explicitly gets the plain "not available on this site" sentence.
     */
    static Object notProvided(String action, com.checkba.version.OfficialCloudService.NotProvided none) {
        Map<String,Object> empty = new java.util.LinkedHashMap<>();
        switch (action) {
            case "self" -> { }
            case "agentScopes" -> empty.put("agents", java.util.List.of());
            case "list" -> empty.put("conversations", java.util.List.of());
            default -> throw new IllegalArgumentException(none.getMessage(), none);
        }
        empty.put("cloudStatus", "none");
        return empty;
    }

    /** Override only for bounded loopback timeout tests. */
    protected Duration bodyDeadline() { return Duration.ofSeconds(30); }

    /** True on the case server, where IM actions run in the caller's own transaction instead of over the network. */
    public boolean sharesTransaction() { return !localMode; }

    public Object execute(Long userId, String action, Map<String,Object> params) {
        return executeWithinScope(userId, captureAccountScope(), action, params);
    }

    public Object executeWithinScope(Long userId, String expectedScope, String action, Map<String,Object> params) {
        if (!ImService.ACTIONS.contains(action)) throw new IllegalArgumentException(com.checkba.service.LangText.of("不支持的沟通操作", "Unsupported IM action"));
        assertAccountScope(expectedScope);
        if (!localMode) {
            if ("agentReply".equals(action)) com.checkba.controller.AuthController.personAsks(userId); // the message center, dev-board#2990
            return service.executeRequest(userId, action, params);
        }
        CloudConnection connection;
        try {
            connection = cloud.connectOfficial(userId);
        } catch (com.checkba.version.OfficialCloudService.NotProvided none) {
            return notProvided(action, none);
        }
        String fingerprint = connection.getAccountFingerprint();
        if (fingerprint == null || !fingerprint.equals(expectedScope) || !fingerprint.equals(account.accountFingerprintOrNull()))
            throw new IllegalArgumentException(com.checkba.service.LangText.of("账户已变化，请重新打开沟通面板", "Account has changed; please reopen the IM panel"));
        try {
            byte[] payload = mapper.writeValueAsBytes(Map.of("action", action, "params", params == null ? Map.of() : params));
            if (payload.length > MAX_JSON_BYTES) throw new IllegalArgumentException(com.checkba.service.LangText.of("请求过大，文件不能超过8MiB", "Request too large; file cannot exceed 8 MiB"));
            HttpRequest request = HttpRequest.newBuilder(URI.create(connection.getServerUrl() + "/api/im/action"))
                    .timeout(Duration.ofSeconds(30)).header("Content-Type", "application/json")
                    .header("X-Session-Id", connection.getDeviceToken()).POST(HttpRequest.BodyPublishers.ofByteArray(payload)).build();
            HttpResponse<java.io.InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            byte[] bytes;
            try (var body = new com.checkba.util.DeadlineInputStream(response.body(), bodyDeadline())) {
                bytes = body.readNBytes(MAX_REPLY_BYTES + 1);
            }
            assertAccountScope(fingerprint);
            if (response.statusCode() == 404) throw new IllegalArgumentException(com.checkba.service.LangText.of("云端尚未开通沟通服务，请稍后再试", "Cloud IM service is not enabled yet; please try again later"));
            if (response.statusCode() == 429) throw rateLimited(response, bytes);
            if (response.statusCode() == 401) throw new IllegalArgumentException(com.checkba.service.LangText.of("云端账户凭据已失效，请重新连接账户", "Cloud account credentials have expired; please reconnect your account"));
            if (response.statusCode() != 200 || bytes.length > MAX_REPLY_BYTES)
                throw new IllegalArgumentException(com.checkba.service.LangText.of("云端沟通服务暂不可用", "Cloud IM service is temporarily unavailable"));
            Map<String,Object> result = mapper.readValue(bytes, new TypeReference<>() {});
            if (!(result.get("code") instanceof Number code) || code.intValue() != 0)
                throw new IllegalArgumentException(result.get("message") instanceof String message ? message : com.checkba.service.LangText.of("沟通操作失败", "IM action failed"));
            return result.get("data");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); throw new IllegalArgumentException(com.checkba.service.LangText.of("沟通请求已取消", "IM request was cancelled"));
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException(com.checkba.service.LangText.of("云端沟通服务暂时无法连接，请稍后重试", "Cloud IM service is temporarily unreachable; please try again later"));
        }
    }

    /** The case server's 429 carries a localized message (「发送太快」) and Retry-After; pass both on to the desktop UI. */
    private com.checkba.exception.RateLimitedException rateLimited(HttpResponse<?> response, byte[] bytes) {
        long retry = response.headers().firstValueAsLong("Retry-After").orElse(30);
        String message = null;
        try {
            Map<String,Object> body = mapper.readValue(bytes, new TypeReference<>() {});
            if (body.get("message") instanceof String text && !text.isBlank()) message = text;
        } catch (java.io.IOException | RuntimeException unreadable) { /* fall back to the standard wording */ }
        return message == null ? new com.checkba.exception.RateLimitedException(retry) : new com.checkba.exception.RateLimitedException(retry, message);
    }
}
