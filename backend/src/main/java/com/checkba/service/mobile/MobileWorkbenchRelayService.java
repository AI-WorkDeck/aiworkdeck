// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;

/**
 * 远程工作台的云端一侧（dev-board#1918）：核形状、转给指明的那台电脑，不存、不记内容，也不判断设备可不可信。
 * 参数照原样转交：{@code body} 是签过的字符串，重新序列化会让电脑核对不上。
 */
@Service
public class MobileWorkbenchRelayService {

    private static final Pattern ACTION = Pattern.compile("WB_[A-Z_]{1,32}");
    private static final int MAX_DEVICE_ID = 64;
    private static final int MAX_FIELD = 256;
    private static final List<String> FIELDS = List.of("commitment", "pairingId", "publicKey", "clientNonce", "name", "keyId", "nonce", "sig");

    private final MobileAssignmentInboxService relay;
    private final boolean enabled;

    public MobileWorkbenchRelayService(MobileAssignmentInboxService relay,
                                       @Value("${mobile.relay.workbench-enabled:false}") boolean enabled) {
        this.relay = relay;
        this.enabled = enabled;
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
        return relay.relayWorkbench(userId, deviceId, action, params);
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
