// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.model.entity.CloudConnection;
import com.checkba.service.LangText;
import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountService;
import com.checkba.service.mobile.MobileRelayClientService;
import com.checkba.version.OfficialCloudService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 桌面端替用户向云端回答「云端功能用 AI」的单独同意（dev-board#2650）。手机采集整理在插件云，会话助理与客户问答助手在案件库，
 * 两台服务器各有自己的库，所以一次回答两边都要记。本机那份同意（机器级）不算数，也不受这里影响。
 *
 * <p>「不」必须当场算数：哪边没连上就先在本机记着，{@link #status} 每次先补发，补上之前一律按「不」。
 */
@Service
@Slf4j
public class CloudAiConsentService {

    /** 后面接账户指纹，一个账户一条：有值 = 这个人说了「不」而还没有两台都记上。 */
    static final String KEY_PENDING_NO = "ai.cloudConsent.pendingNo.";

    private final MobileRelayClientService relay;
    private final OfficialCloudService official;
    private final AccountService account;
    private final SystemSettingService settings;
    private final ObjectMapper mapper;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();

    public CloudAiConsentService(MobileRelayClientService relay, OfficialCloudService official, AccountService account,
                                 SystemSettingService settings, ObjectMapper mapper) {
        this.relay = relay;
        this.official = official;
        this.account = account;
        this.settings = settings;
        this.mapper = mapper;
    }

    /**
     * @param state  "ask" 要出问题 / "blocked" 说过不，功能停着 / "ok" 照常（见 {@link ChatModelFactory#cloudConsentState}）
     * @param answer "yes" 两边都同意 / "no" 有一边说过不 / "" 还没有回答
     */
    public record Status(String state, String answer) {}

    // synchronized：查的时候可能要转发一个「不」，不能盖掉同时给出的新回答
    public synchronized Status status(Long userId) {
        String connected = account.accountFingerprintOrNull();
        if (connected == null || connected.isBlank()) return new Status("ok", "");   // 没连账户：没有可问的，云端功能自己会要求登录
        String who = who();
        if (!settings.get(KEY_PENDING_NO + who, "").isBlank()) return refuse(userId, who);
        List<JsonNode> replies = each(userId, "GET", who);
        return noIsMissing(replies) ? refuse(userId, who) : combine(replies);
    }

    /** 记下「不」并尽量送到；送不到也从此按「不」。 */
    private Status refuse(Long userId, String who) {
        try {
            return answer(userId, false, who);
        } catch (RuntimeException notDelivered) {
            if (!who.equals(account.accountFingerprintOrNull())) throw accountChanged();   // 不拿上一个人的「不」答后一个人
            return new Status("blocked", "no");
        }
    }

    /** 手机只连插件云、插件里的撤回也只到一台：一边最新的回答是「不」而另一边不知道，由这里转过去。「同意」从不代转。 */
    static boolean noIsMissing(List<JsonNode> replies) {
        for (JsonNode no : replies) for (JsonNode other : replies) {
            if (no.path("applies").asBoolean() && other.path("applies").asBoolean() && "no".equals(no.path("answer").asText())
                    && !"no".equals(other.path("answer").asText()) && answeredAt(no).isAfter(answeredAt(other))) return true;
        }
        return false;
    }

    private static Instant answeredAt(JsonNode reply) {
        try {
            return Instant.parse(reply.path("answeredAt").asText());
        } catch (java.time.format.DateTimeParseException none) {
            return Instant.EPOCH;
        }
    }

    public synchronized Status answer(Long userId, boolean agree) {
        return answer(userId, agree, who());
    }

    private Status answer(Long userId, boolean agree, String who) {
        if (!agree) settings.set(KEY_PENDING_NO + who, "1");
        List<JsonNode> replies = each(userId, agree ? "POST" : "DELETE", who);
        settings.set(KEY_PENDING_NO + who, "");
        return combine(replies);
    }

    private String who() {
        String fingerprint = account.accountFingerprintOrNull();
        if (fingerprint == null || fingerprint.isBlank()) throw accountChanged();
        return fingerprint;
    }

    private static IllegalStateException accountChanged() {
        return new IllegalStateException(LangText.of("账户已变化，请重新操作", "The account changed; please try again"));
    }

    static Status combine(List<JsonNode> replies) {
        boolean no = false, open = false, yes = false, ask = false, blocked = false;
        for (JsonNode r : replies) {
            if (!r.path("applies").asBoolean()) continue;
            switch (r.path("answer").asText("")) {
                case "yes" -> yes = true;
                case "no" -> no = true;
                default -> open = true;
            }
            ask |= "ask".equals(r.path("cloud").asText());
            blocked |= "blocked".equals(r.path("cloud").asText());
        }
        // 一边说过不：先按「不」，由界面再给一次「同意」，不当作没问过
        return new Status(blocked || no && ask ? "blocked" : ask ? "ask" : "ok", no ? "no" : yes && !open ? "yes" : "");
    }

    /** 两台都试一遍。回答要两台都记上，少一台就抛，由界面说「没有记上」；只是查的话，有一台说得出就用它的。 */
    private List<JsonNode> each(Long userId, String method, String who) {
        String scope = relay.catalogAccountScope();
        if (!who.equals(account.accountFingerprintOrNull())) throw accountChanged();
        List<JsonNode> out = new ArrayList<>();
        RuntimeException failed = null;
        for (Supplier<JsonNode> server : List.<Supplier<JsonNode>>of(() -> relay.aiConsent(method, scope), () -> caseServer(userId, method, who))) {
            try {
                JsonNode reply = server.get();
                if (reply != null) out.add(reply);
            } catch (RuntimeException e) {
                failed = e;
            }
        }
        // 中途换了账户：读到的可能是两个人的，一个都不用
        if (!who.equals(account.accountFingerprintOrNull())) throw accountChanged();
        if (failed != null && (out.isEmpty() || !"GET".equals(method))) throw failed;
        return out;
    }

    /** 可替换：测试不连真服务器。 */
    Function<HttpRequest, HttpResponse<String>> transport = request -> {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    };

    private JsonNode caseServer(Long userId, String method, String who) {
        CloudConnection connection;
        try {
            connection = official.connectOfficial(userId);
        } catch (OfficialCloudService.NotProvided noCaseServer) {
            return null;
        }
        if (!who.equals(connection.getAccountFingerprint())) throw accountChanged();
        HttpResponse<String> response;
        JsonNode data = null;
        try {
            response = transport.apply(HttpRequest.newBuilder(URI.create(connection.getServerUrl() + "/api/ai/cross-border-consent"))
                    .timeout(Duration.ofSeconds(15)).header("X-Session-Id", connection.getDeviceToken())
                    .method(method, HttpRequest.BodyPublishers.noBody()).build());
            if (response.statusCode() == 200) data = mapper.readTree(response.body());
        } catch (com.fasterxml.jackson.core.JsonProcessingException | IllegalStateException e) {
            log.info("[CloudConsent] case server {} failed: {}", method, e.toString());
        }
        if (data == null || !data.path("applies").isBoolean())
            throw new IllegalStateException(LangText.of("云端请求失败", "Cloud request failed"));
        return data;
    }

    public Map<String, Object> view(Status s) {
        return Map.of("state", s.state(), "answer", s.answer());
    }
}
