// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.mobile;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.LongSupplier;

/**
 * 手机「助理」的云端一侧（dev-board#2588）：核参数、限流，经 {@link MobileAssignmentRelayStore} 转给在线的桌面端。
 * 只在内存中转：不落库、不写盘、不记内容（{@code legal/PRIVACY.md}）。桌面本地模式直接交给本机处理。
 */
@Service
public class MobileAssistantsRelayService {

    /** 每人每分钟真正送到电脑的消息；电脑没取走的退还（dev-board#1918）。 */
    static final int SENDS_PER_MINUTE = 6;
    /** 每人每分钟调用发送接口的次数，送没送到都算：电脑不在线时也不能无限打。 */
    static final int SEND_CALLS_PER_MINUTE = 30;

    private final boolean localMode;
    private final MobileAssignmentInboxService relay;
    private final DesktopAssistantRelayService desktop;
    private final boolean enabled;
    private final LongSupplier clock;
    private final Map<Long, Deque<Long>> sends = new HashMap<>();
    private final Map<Long, Deque<Long>> sendCalls = new HashMap<>();

    @Autowired
    public MobileAssistantsRelayService(@Value("${security.local-mode:false}") boolean localMode,
                                        MobileAssignmentInboxService relay, DesktopAssistantRelayService desktop,
                                        @Value("${mobile.relay.assistants-enabled:true}") boolean enabled) {
        this(localMode, relay, desktop, enabled, System::currentTimeMillis);
    }

    public MobileAssistantsRelayService(boolean localMode, MobileAssignmentInboxService relay, DesktopAssistantRelayService desktop,
                                        boolean enabled, LongSupplier clock) {
        this.localMode = localMode;
        this.relay = relay;
        this.desktop = desktop;
        this.enabled = enabled;
        this.clock = clock;
    }

    /** raw：手机给的原始参数。返回动作的数据加在线状态外壳；桌面不在线时数据为空，不抛异常。 */
    @SuppressWarnings("unchecked")
    public CompletableFuture<Map<String, Object>> call(Long userId, String action, Map<String, Object> raw, String deviceId) {
        if (!enabled) throw MobileAssistantRelayException.disabled();
        Map<String, Object> params = DesktopAssistantRelayService.checked(action, raw);
        boolean sending = "CHAT_SEND".equals(action);
        if (sending) limit(sendCalls, userId, SEND_CALLS_PER_MINUTE);
        if (!localMode) {
            return relay.relayAssistant(userId, deviceId, action, params, empty(action),
                    () -> sending ? limit(sends, userId, SENDS_PER_MINUTE) : () -> { });
        }
        if (sending) limit(sends, userId, SENDS_PER_MINUTE);
        Map<String, Object> reply = desktop.handle(userId, action, params);
        if (!Boolean.TRUE.equals(reply.get("ok"))) {
            throw MobileAssistantRelayException.fromDesktop((String) reply.get("code"), (String) reply.get("error"));
        }
        return CompletableFuture.completedFuture(MobileAssignmentInboxService.withDesktop(
                (Map<String, Object>) reply.get("data"), MobileAssignmentInboxService.STATUS_ONLINE));
    }

    /** 远程工作台发消息、回答提问（dev-board#1918）和助理共用同一份次数，换个入口多不出来。先占一次调用。 */
    void countSendCall(Long userId) {
        limit(sendCalls, userId, SEND_CALLS_PER_MINUTE);
    }

    /** 真要送到电脑之前占一条；返回的动作把它退还。 */
    Runnable reserveSend(Long userId) {
        return limit(sends, userId, SENDS_PER_MINUTE);
    }

    /** 占一次，超限就抛；返回的动作把这一次退还。 */
    private Runnable limit(Map<Long, Deque<Long>> counts, Long userId, int perMinute) {
        long now = clock.getAsLong();
        synchronized (counts) {
            counts.values().removeIf(times -> times.isEmpty() || now - times.getLast() >= 60_000);
            Deque<Long> mine = counts.computeIfAbsent(userId, k -> new ArrayDeque<>());
            while (!mine.isEmpty() && now - mine.getFirst() >= 60_000) mine.removeFirst();
            if (mine.size() >= perMinute) throw MobileAssistantRelayException.rateLimited();
            mine.addLast(now);
            return () -> {
                synchronized (counts) {
                    mine.removeFirstOccurrence(now);
                }
            };
        }
    }

    /** 桌面没有给数据时的样子。待决定数为 null：不知道，不是 0。 */
    private static Map<String, Object> empty(String action) {
        Map<String, Object> out = new LinkedHashMap<>();
        switch (action) {
            case "ASSISTANTS" -> {
                out.put("assistants", List.of());
                out.put("pendingTotal", null);
            }
            case "TASKS" -> out.put("assignments", List.of());
            case "CHAT_HISTORY" -> {
                out.put("conversationId", null);
                out.put("messages", List.of());
                out.put("running", false);
                out.put("activity", null);
                out.put("question", null);
                out.put("failure", null);
            }
            case "CHAT_SEND" -> {
                out.put("conversationId", null);
                out.put("accepted", false);
                out.put("kind", null);
            }
            case "CHAT_ANSWER" -> out.put("accepted", false);
            default -> out.put("stopped", false);
        }
        return out;
    }
}
