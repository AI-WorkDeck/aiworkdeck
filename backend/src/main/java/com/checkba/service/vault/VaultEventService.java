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

    public SseEmitter connect() {
        SseEmitter emitter = new SseEmitter(0L);
        emitters.add(emitter);
        emitter.onCompletion(() -> emitters.remove(emitter));
        emitter.onTimeout(() -> close(emitter));
        emitter.onError(e -> emitters.remove(emitter));
        send(emitter, "ready", Map.of());
        return emitter;
    }

    public void changed(List<String> paths) {
        emitters.forEach(e -> send(e, "vault_changed", Map.of("paths", paths)));
    }

    public void reset() {
        emitters.forEach(e -> send(e, "vault_reset", Map.of()));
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

    @PreDestroy
    public void shutdown() {
        emitters.forEach(this::close);
    }
}
