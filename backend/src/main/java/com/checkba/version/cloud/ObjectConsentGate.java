// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.version.cloud;

import com.checkba.model.entity.AccountBinding;
import com.checkba.repository.AccountBindingRepository;
import com.checkba.service.LangText;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * C54 (D2, CEO 11-30): on the official case server a paid (non-free) large-object upload needs the uploader's AI
 * WorkDeck account to have consented to file cloud backup and to be able to write. Consent lives on the account cloud,
 * so this asks it over loopback ({@code POST /api/internal/object-consent}, {@code X-Internal-Secret}). The cross-
 * instance identity key is {@link AccountBinding#getExternalAccountId()}, the www account the awdk bridge links.
 *
 * <p>Switch: {@code objects.require-account-consent} (on in application-case.yml for the official deployment, off
 * everywhere else, so self-hosted / KW case servers keep accepting with no call at all). With the switch on it fails
 * closed: no secret or base URL configured (logged at startup), the cloud unreachable, or the billing service unable to
 * answer → {@code CONSENT_CHECK_UNAVAILABLE} with a retry message; no consent, no write access or no linked account →
 * {@code CONSENT_REQUIRED}. A yes is cached for about a minute per user, so a many-part upload asks once; a no is
 * never cached, so turning backup on takes effect at once.
 * Free-allowance uploads never come here.
 */
@Component
@Slf4j
public class ObjectConsentGate {
    static final Duration CACHE = Duration.ofSeconds(60);
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String PATH = "/api/internal/object-consent";

    /** A paid upload this server won't take; {@code code} is CONSENT_REQUIRED or CONSENT_CHECK_UNAVAILABLE. */
    public static class ConsentRefused extends RuntimeException {
        private final String code;
        public ConsentRefused(String code, String message) { super(message); this.code = code; }
        public String code() { return code; }
    }

    private record Answer(boolean allowed, long at) {}

    private final boolean required;
    private final String baseUrl;
    private final String secret;
    private final AccountBindingRepository bindings;
    private final ObjectMapper mapper;
    private final Map<Long, Answer> cache = new ConcurrentHashMap<>();
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build();

    public ObjectConsentGate(@Value("${objects.require-account-consent:false}") boolean required,
                             @Value("${objects.consent.cloud-base-url:}") String baseUrl,
                             @Value("${objects.consent.internal.secret:}") String secret,
                             AccountBindingRepository bindings, ObjectMapper mapper) {
        this.required = required;
        this.baseUrl = baseUrl == null ? "" : baseUrl.trim().replaceAll("/+$", "");
        this.secret = secret == null ? "" : secret.trim();
        this.bindings = bindings;
        this.mapper = mapper;
    }

    @PostConstruct
    void reportConfiguration() {
        if (required && (baseUrl.isEmpty() || secret.isEmpty()))
            log.error("配置错误：objects.require-account-consent 已开启，但 objects.consent.cloud-base-url 或 "
                    + "objects.consent.internal.secret（OBJECTS_CONSENT_INTERNAL_SECRET）未配置；超出免费额度的大文件上传将一律被拒");
    }

    /** Throws {@link ConsentRefused} unless this user may store a paid large object here. */
    public void require(long userId) {
        if (!required) return;
        Answer cached = cache.get(userId);
        long now = System.currentTimeMillis();
        if (cached != null && now - cached.at() < CACHE.toMillis()) return; // only "allowed" is cached
        if (baseUrl.isEmpty() || secret.isEmpty()) throw unverified();
        String account = bindings.findByUserId(userId).map(AccountBinding::getExternalAccountId).orElse(null);
        if (account == null || account.isBlank()) throw required();
        JsonNode answer;
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + PATH)).timeout(TIMEOUT)
                    .header("Content-Type", "application/json").header("X-Internal-Secret", secret)
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(Map.of("externalAccountId", account)),
                            StandardCharsets.UTF_8)).build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                log.warn("对象备份同意查询失败: status={}", response.statusCode());
                throw unverified();
            }
            answer = mapper.readTree(response.body());
        } catch (ConsentRefused e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unverified();
        } catch (Exception e) {
            log.warn("对象备份同意查询失败: {}", e.getClass().getSimpleName());
            throw unverified();
        }
        if (answer == null || answer.path("code").asInt(-1) != 0) throw unverified();
        boolean allowed = answer.path("enabled").asBoolean(false) && answer.path("canWrite").asBoolean(false);
        // Only a yes is cached: a lawyer who turns backup on right after a refusal must not wait out the cache.
        if (!allowed) { cache.remove(userId); throw required(); }
        cache.put(userId, new Answer(true, now));
    }

    private static ConsentRefused required() {
        return new ConsentRefused("CONSENT_REQUIRED", LangText.of(
                "超出免费额度的大文件需要先开启文件云端备份，才能放进团队案件库",
                "Large files over the free allowance need cloud file backup turned on before they can go to the Team Case Library"));
    }

    private static ConsentRefused unverified() {
        return new ConsentRefused("CONSENT_CHECK_UNAVAILABLE", LangText.of(
                "暂时无法确认你的文件云端备份状态，请稍后再试",
                "Can't confirm your cloud file backup status right now. Please try again later"));
    }
}
