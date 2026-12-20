// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.mobile;

import com.checkba.service.LangText;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * 手机端「待你决定」交办回报实时中转的内存登记簿（dev-board#2509 Slice 3）。
 *
 * <p>严格内存暂存：不落库、不落盘、不写正文日志；每条请求在完成后立即从内存移除，
 * 超时（默认 30 秒）后由定时清扫移除并以超时结果结束等待方。单 JVM 进程内存，
 * 与 {@link ReferenceRequestStore} 保持同一架构边界。
 */
@Service
@Slf4j
public class MobileAssignmentRelayStore {

    public static final long TTL_MS = 30_000;

    public enum Outcome { OK, STALE, FORBIDDEN }

    public record Pending(String id, CompletableFuture<Map<String, Object>> future) {
    }

    private static final class Request {
        final String id;
        final Long userId;
        final String deviceId;
        final String action;
        final Map<String, Object> params;
        final long createdAt;
        final long seq;
        final CompletableFuture<Map<String, Object>> future = new CompletableFuture<>();
        final AtomicBoolean dispatched = new AtomicBoolean();

        Request(String id, Long userId, String deviceId, String action, Map<String, Object> params,
                long createdAt, long seq) {
            this.id = id;
            this.userId = userId;
            this.deviceId = deviceId;
            this.action = action;
            this.params = params == null ? Map.of() : Map.copyOf(params);
            this.createdAt = createdAt;
            this.seq = seq;
        }

        Map<String, Object> toWire() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("action", action);
            m.put("params", params);
            return m;
        }
    }

    private final LongSupplier clock;
    private final Map<String, Request> requests = new ConcurrentHashMap<>();
    private final AtomicLong seq = new AtomicLong();

    public MobileAssignmentRelayStore() {
        this(System::currentTimeMillis);
    }

    MobileAssignmentRelayStore(LongSupplier clock) {
        this.clock = clock;
    }

    public Pending submit(Long userId, String deviceId, String action, Map<String, Object> params) {
        Request r = new Request(UUID.randomUUID().toString(), userId, deviceId, action, params,
                clock.getAsLong(), seq.incrementAndGet());
        requests.put(r.id, r);
        log.debug("交办手机中转请求登记：id={}, action={}", r.id, action);
        return new Pending(r.id, r.future);
    }

    public List<Map<String, Object>> take(Long userId, String deviceId) {
        if (userId == null || deviceId == null) return List.of();
        List<Request> mine = new ArrayList<>();
        for (Request r : requests.values()) {
            if (userId.equals(r.userId) && deviceId.equals(r.deviceId) && !expired(r) && !r.dispatched.get()) {
                mine.add(r);
            }
        }
        mine.sort(Comparator.comparingLong(r -> r.seq));
        List<Map<String, Object>> out = new ArrayList<>();
        for (Request r : mine) {
            if (r.dispatched.compareAndSet(false, true)) {
                out.add(r.toWire());
            }
        }
        return out;
    }

    public Outcome complete(Long userId, String id, Map<String, Object> result) {
        if (id == null) return Outcome.STALE;
        Request r = requests.get(id);
        if (r == null) return Outcome.STALE;
        if (userId == null || !userId.equals(r.userId)) return Outcome.FORBIDDEN;
        if (!requests.remove(id, r)) return Outcome.STALE;
        if (expired(r)) {
            r.future.complete(timeout());
            return Outcome.STALE;
        }
        r.future.complete(result != null ? result : Map.of("ok", false, "error",
                LangText.of("桌面端没有返回结果，请稍后重试。", "Desktop returned no response. Please try again.")));
        return Outcome.OK;
    }

    @Scheduled(fixedDelay = 10_000)
    public void sweep() {
        int removed = 0;
        for (Request r : requests.values()) {
            if (expired(r) && requests.remove(r.id, r)) {
                r.future.complete(timeout());
                removed++;
            }
        }
        if (removed > 0) {
            log.debug("交办手机中转请求超时清理 {} 条", removed);
        }
    }

    int activeCount() {
        return requests.size();
    }

    private boolean expired(Request r) {
        return clock.getAsLong() - r.createdAt > TTL_MS;
    }

    private static Map<String, Object> timeout() {
        return Map.of("ok", false, "timeout", true, "error",
                LangText.of("桌面端暂时没有回应，请确认电脑上的 AI WorkDeck 在线后重试。",
                        "Your desktop app did not respond in time. Check that AI WorkDeck is open and try again."));
    }
}
