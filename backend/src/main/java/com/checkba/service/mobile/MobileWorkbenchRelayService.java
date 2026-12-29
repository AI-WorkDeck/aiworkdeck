// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * 远程工作台的云端一侧（dev-board#1918）：核形状、转给指明的那台电脑，不存、不记内容，也不判断设备可不可信。
 * 参数照原样转交：{@code body} 是签过的字符串，重新序列化会让电脑核对不上。
 *
 * <p>发消息、回答提问限次（和助理共用一份）；停止不限，任何时候都能停。同一项目里同一 requestId 的重发不再占一条，
 * 电脑会回上次的结果；为此只在内存里记一会儿编号，不记正文。
 */
@Service
public class MobileWorkbenchRelayService {

    private static final Pattern ACTION = Pattern.compile("WB_[A-Z_]{1,32}");
    private static final int MAX_DEVICE_ID = 64;
    private static final int MAX_FIELD = 256;
    private static final List<String> FIELDS = List.of("commitment", "pairingId", "publicKey", "clientNonce", "name", "keyId", "nonce", "sig");

    private static final Pattern REQUEST_ID = Pattern.compile("[A-Za-z0-9_-]{8,64}");
    private static final long RESEND_MS = 10 * 60_000L;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final MobileAssignmentInboxService relay;
    private final MobileAssistantsRelayService sends;
    private final boolean enabled;
    private final LongSupplier clock;
    /** 占过一条的消息。 */
    private final Map<String, Counted> counted = new HashMap<>();

    /** 占的那一条，和还没被拒绝的份数：同一编号可以有几份同时在路上，全被拒了才退还。 */
    private static final class Counted {
        final long at;
        final Runnable refund;
        int copies;

        Counted(long at, Runnable refund) {
            this.at = at;
            this.refund = refund;
        }
    }

    @Autowired
    public MobileWorkbenchRelayService(MobileAssignmentInboxService relay, MobileAssistantsRelayService sends,
                                       @Value("${mobile.relay.workbench-enabled:false}") boolean enabled) {
        this(relay, sends, enabled, System::currentTimeMillis);
    }

    MobileWorkbenchRelayService(MobileAssignmentInboxService relay, MobileAssistantsRelayService sends, boolean enabled, LongSupplier clock) {
        this.relay = relay;
        this.sends = sends;
        this.enabled = enabled;
        this.clock = clock;
    }

    /** 电脑不在线、没回应或版本太旧时回状态外壳，不抛异常；拒绝时抛带 kind 的异常。 */
    public CompletableFuture<Map<String, Object>> call(Long userId, String deviceId, String action, Map<?, ?> given) {
        if (!enabled) throw new RemoteAccessException(RemoteAccessException.REMOTE_DISABLED);
        if (deviceId == null || deviceId.isBlank() || deviceId.length() > MAX_DEVICE_ID
                || action == null || !ACTION.matcher(action).matches()) throw invalid();
        Map<String, Object> params = new LinkedHashMap<>();
        for (String field : FIELDS) copy(given, field, MAX_FIELD, params);
        copy(given, "body", RemoteDeviceService.MAX_BODY_CHARS, params);
        Object ts = given.get("ts");
        if (ts != null) {
            if (!(ts instanceof Long || ts instanceof Integer)) throw invalid();
            params.put("ts", ts);
        }
        if (!DesktopWorkbenchRelayService.TURNS.contains(action)) {
            return relay.relayWorkbench(userId, deviceId, action, params, () -> () -> { });
        }
        sends.countSendCall(userId);
        String message = messageKey((String) params.get("body"));
        String key = message == null ? null : userId + "|" + deviceId + "|" + message;
        return relay.relayWorkbench(userId, deviceId, action, params, () -> reserve(userId, key));
    }

    /** 占一条；这条消息占过了就不再占。退还时把它忘掉。返回的动作可能跑不止一次，只有第一次算。 */
    private Runnable reserve(Long userId, String key) {
        if (key == null) return sends.reserveSend(userId);
        synchronized (counted) {
            long now = clock.getAsLong();
            counted.values().removeIf(c -> now - c.at >= RESEND_MS);
            Counted mine = counted.get(key);
            if (mine == null) counted.put(key, mine = new Counted(now, sends.reserveSend(userId)));
            mine.copies++;
            Counted place = mine;
            AtomicBoolean refused = new AtomicBoolean();
            return () -> {
                if (!refused.compareAndSet(false, true)) return;
                synchronized (counted) {
                    if (--place.copies > 0) return;
                    counted.remove(key, place);
                }
                place.refund.run();
            };
        }
    }

    /** 项目号加编号，只为认出重发；有一个读不出来就当成一条新的，对不对由电脑判断。 */
    private static String messageKey(String body) {
        if (body == null) return null;
        try {
            JsonNode message = MAPPER.readTree(body);
            JsonNode project = message.path("projectId");
            String id = message.path("requestId").textValue();
            // 超出 long 的数取出来会绕回到别的项目号上
            if (!project.isIntegralNumber() || !project.canConvertToLong() || id == null || !REQUEST_ID.matcher(id).matches()) return null;
            return project.longValue() + "|" + id;
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private static void copy(Map<?, ?> given, String field, int max, Map<String, Object> out) {
        Object value = given.get(field);
        if (value == null) return;
        if (!(value instanceof String s) || s.length() > max) throw invalid();
        out.put(field, s);
    }

    private static RemoteAccessException invalid() {
        return new RemoteAccessException(RemoteAccessException.REQUEST_INVALID);
    }
}
