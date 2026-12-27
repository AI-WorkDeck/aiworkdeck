// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.listener.ChatModelResponseContext;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Q24 国际平台通道：一轮对话里 OpenRouter 返回的生成 id（{@code gen-…}），按本轮计费标记分组。
 *
 * <p>国际通道直连 OpenRouter，官网账上没有按轮的记录；轮次结束后用同一把运行凭据按 id 查
 * OpenRouter 的实扣金额（{@link TurnCostService}）。只在进程内保存最近 1000 轮、每轮最多 200 个 id，
 * 不落盘、不发给渲染层；id 本身不含内容。
 */
public final class TurnGenerations {

    static final int MAX_TURNS = 1000;
    static final int MAX_PER_TURN = 200;
    private static final Pattern GENERATION_ID = Pattern.compile("^gen-[A-Za-z0-9_-]{1,120}$");

    private static final Map<String, List<String>> BY_TAG = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, false) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, List<String>> eldest) { return size() > MAX_TURNS; }
            });
    /** 轮次里有拿不到生成 id 的国际平台调用（非流式辅助调用）：这一轮的金额查不全。 */
    private static final Map<String, Boolean> INCOMPLETE = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, false) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) { return size() > MAX_TURNS; }
            });

    private static final Pattern TURN_TAG = Pattern.compile("^[0-9a-f]{32}$");

    /**
     * 国际平台通道的非流式调用（记忆摘要、下一句建议、辅助整理…）：OpenRouter 响应体的 {@code id} 就是生成 id。
     * langchain4j 在调用线程上同步回调，所以轮次标记直接取 {@link PlatformTurnScope#current()}；
     * 回来的响应没有生成 id 时这一轮的金额查不全。
     */
    static ChatModelListener nonStreamed(String apiKey) { return new ChatModelListener() {
        @Override public void onRequest(dev.langchain4j.model.chat.listener.ChatModelRequestContext context) {
            Listener l = listener;
            if (l != null) context.attributes().put(PAYER, new Payer(l.payerNow(apiKey)));
        }

        @Override public void onResponse(ChatModelResponseContext context) {
            String tag = tagOrNew(PlatformTurnScope.current());
            Payer payer = context.attributes() == null ? null : (Payer) context.attributes().get(PAYER);
            platformCall(tag, context.response() == null ? null : context.response().id(), payer == null ? null : payer.of());
            finished(tag, context.response() == null ? null : context.response().tokenUsage());
        }
    }; }

    private TurnGenerations() {}

    // ---- every platform call, also outside a turn (dev-board#2632) ----

    /** Knows who pays, and reports the calls to the website. */
    interface Listener {
        /** This platform key was issued to the connection with the fingerprint {@code owner}. */
        void keyObtained(String apiKey, String owner);

        /** The connection that pays for a call sent now with this platform key; null when unknown. */
        Object payerNow(String apiKey);

        /** False when the tag already belongs to another payer: this call is then not reported under it. */
        boolean paidBy(String tag, Object payer);

        void onPlatformCall(String tag);
    }

    private static final String PAYER = "awd.payer";
    private record Payer(Object of) {}

    /** Called wherever a platform key is resolved, so that a key's owner is known before its first call. */
    static void keyObtained(String apiKey, String owner) {
        Listener l = listener;
        if (l != null && apiKey != null && owner != null) l.keyObtained(apiKey, owner);
    }

    /** Taken when the request is sent: the machine can change account before the answer. */
    static Object payerNow(String apiKey) {
        Listener l = listener;
        return l == null ? null : l.payerNow(apiKey);
    }

    static volatile Listener listener;

    /** The turn's tag; a call outside a turn gets a tag of its own, so that the website can price it alone. */
    static String tagOrNew(String tag) {
        return tag != null && TURN_TAG.matcher(tag).matches() ? tag
                : java.util.UUID.randomUUID().toString().replace("-", "");
    }

    /**
     * A call on the international platform channel was answered. Without an id, or with an unknown payer, it only makes
     * the turn incomplete: its amount is an estimate and nothing is reported.
     */
    static void platformCall(String tag, String id, Object payer) {
        Listener l = listener;
        if (id != null && idsFor(tag).contains(id)) return;
        if (id != null && GENERATION_ID.matcher(id).matches() && (l == null || payer != null && l.paidBy(tag, payer))) record(tag, id);
        else markIncomplete(tag);
        if (l != null) l.onPlatformCall(tag);
    }

    private record Finished(String tag, int prompt, int completion, long at) {}
    private static final int MAX_FINISHED = 500;
    private static final long FINISHED_MS = 2 * 60_000;
    private static final java.util.ArrayDeque<Finished> FINISHED = new java.util.ArrayDeque<>();

    /** Called before the caller sees the answer, so the usage row it records can be linked to the call. */
    static void finished(String tag, dev.langchain4j.model.output.TokenUsage usage) {
        if (usage == null || usage.inputTokenCount() == null || usage.outputTokenCount() == null) return;
        synchronized (FINISHED) {
            FINISHED.addLast(new Finished(tag, usage.inputTokenCount(), usage.outputTokenCount(), System.currentTimeMillis()));
            if (FINISHED.size() > MAX_FINISHED) FINISHED.removeFirst();
        }
    }

    /**
     * The tag of the call that a usage row is recorded for. Recording can happen on another thread than the call, so the
     * call is found by its token counts. Among equal ones {@code scope} wins, then the newest; {@code scope} is the answer
     * when none is found.
     */
    static String claim(int prompt, int completion, String scope) {
        long oldest = System.currentTimeMillis() - FINISHED_MS;
        synchronized (FINISHED) {
            Finished hit = null;
            for (Finished f : FINISHED) {
                if (f.at() < oldest || f.prompt() != prompt || f.completion() != completion) continue;
                if (hit == null || f.tag().equals(scope) || !hit.tag().equals(scope)) hit = f;
            }
            if (hit == null) return scope;
            FINISHED.remove(hit);
            return hit.tag();
        }
    }

    static void record(String tag, String generationId) {
        if (tag == null || generationId == null || !GENERATION_ID.matcher(generationId).matches()) return;
        synchronized (BY_TAG) {
            List<String> ids = BY_TAG.computeIfAbsent(tag, k -> new ArrayList<>());
            if (ids.size() >= MAX_PER_TURN) { INCOMPLETE.put(tag, Boolean.TRUE); return; }
            if (!ids.contains(generationId)) ids.add(generationId);
        }
    }

    static void markIncomplete(String tag) {
        if (tag != null) INCOMPLETE.put(tag, Boolean.TRUE);
    }

    static List<String> idsFor(String tag) {
        synchronized (BY_TAG) {
            List<String> ids = tag == null ? null : BY_TAG.get(tag);
            return ids == null ? List.of() : List.copyOf(ids);
        }
    }

    static boolean incomplete(String tag) {
        return tag != null && INCOMPLETE.containsKey(tag);
    }
}
