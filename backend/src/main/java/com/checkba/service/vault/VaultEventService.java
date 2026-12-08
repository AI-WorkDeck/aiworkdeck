// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.vault;

import jakarta.annotation.PreDestroy;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * vault 变化的门铃（SSE）。事件只在本机回环上发给本机前端：
 * {@code ready}（连上/重连后让客户端补读一次）、{@code vault_changed}（变化的相对路径）、
 * {@code vault_reset}（换了 vault 位置，客户端整体重载）、{@code ping}（保活）。
 */
@Service
public class VaultEventService {

    private final Set<SseEmitter> emitters = ConcurrentHashMap.newKeySet();
    /** 进程内订阅者（同步层）：文件变化（paths）与 vault 换位置（null）。 */
    private final List<java.util.function.Consumer<List<String>>> listeners = new java.util.concurrent.CopyOnWriteArrayList<>();

    public void addListener(java.util.function.Consumer<List<String>> listener) {
        listeners.add(listener);
    }

    public SseEmitter connect() {
        SseEmitter emitter = new SseEmitter(0L);
        if (closing) { emitter.complete(); return emitter; }
        emitters.add(emitter);
        emitter.onCompletion(() -> emitters.remove(emitter));
        emitter.onTimeout(() -> close(emitter));
        emitter.onError(e -> emitters.remove(emitter));
        send(emitter, "ready", Map.of());
        return emitter;
    }

    public void changed(List<String> paths) {
        emitters.forEach(e -> send(e, "vault_changed", Map.of("paths", paths)));
        notifyListeners(paths);
    }

    public void reset() {
        emitters.forEach(e -> send(e, "vault_reset", Map.of()));
        notifyListeners(null);
    }

    /** 同步状态变化（团队同步，A2）。 */
    public void syncStatus(Object status) {
        emitters.forEach(e -> send(e, "vault_sync", status));
    }

    private void notifyListeners(List<String> paths) {
        for (var l : listeners) {
            try {
                l.accept(paths);
            } catch (RuntimeException ignored) {
                // 订阅者自己的问题不能打断 SSE 推送
            }
        }
    }

    @Scheduled(fixedDelay = 15_000)
    public void ping() {
        emitters.forEach(e -> send(e, "ping", Map.of()));
    }

    private void send(SseEmitter emitter, String event, Object data) {
        try {
            emitter.send(SseEmitter.event().name(event).data(data));
        } catch (Exception e) {
            close(emitter);
        }
    }

    private void close(SseEmitter emitter) {
        emitters.remove(emitter);
        try { emitter.complete(); } catch (Exception ignored) { }
    }

    private volatile boolean closing;

    // 桌面退出（dev-board#2103）：ContextClosedEvent 在 Web 服务器优雅停机阶段之前发布。此刻不收尾长连接，
    // 优雅停机会把它们当「进行中的请求」一直等满 timeout-per-shutdown-phase（30 s）。@PreDestroy 太晚。
    @org.springframework.context.event.EventListener(org.springframework.context.event.ContextClosedEvent.class)
    public void closeAllOnShutdown() {
        closing = true;
        shutdown();
    }

    @PreDestroy
    public void shutdown() {
        emitters.forEach(this::close);
    }
}
