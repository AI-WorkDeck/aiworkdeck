// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.service.LangText;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Map;

/**
 * 一个字都没出就失败的那一轮落进历史的提示（dev-board#2320），20 语种。
 * 文案与前端当场显示的同一份（agentStream.*Notice / errors.*，frontend/tests/chat/saved-failure-notice.test.mjs 守着两边一致），
 * 不含协议标记与上游原文。
 */
public final class AiFailureNotices {

    private static final Map<String, Map<String, String>> TEXTS = load();

    private AiFailureNotices() {
    }

    private static Map<String, Map<String, String>> load() {
        try (var in = AiFailureNotices.class.getResourceAsStream("/i18n/ai-failure-notices.json")) {
            if (in == null) throw new IllegalStateException("AI failure notices missing");
            return new ObjectMapper().readValue(in, new TypeReference<>() { });
        } catch (java.io.IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /** @param kind 可为 null（重放失败等拿不到分类的路径） */
    static String forModelFailure(LlmErrorClassifier.Kind kind, Throwable err) {
        LlmErrorClassifier.Kind k = kind != null ? kind : LlmErrorClassifier.classify(err);
        return text(switch (k) {
            case REGION_BLOCKED -> "regionBlocked";
            case QUOTA_EXHAUSTED -> "quotaExhausted";
            case CONTEXT_OVERFLOW -> "contextOverflow";
            case DATA_POLICY_UNAVAILABLE -> "dataPolicyUnavailable";
            case NETWORK_UNREACHABLE -> "networkUnreachable";
            case RATE_LIMITED -> "rateLimited";
            case MODEL_UNAVAILABLE -> "modelUnavailable";
            // 与 taggedErrorMessage 同口径：跑完重试与故障转移仍是传输形态，就是网络的问题
            case TRANSIENT -> LlmErrorClassifier.isNetworkUnreachable(err) ? "networkUnreachable" : "serverError";
            case FATAL -> LlmErrorClassifier.isNetworkUnreachable(err) ? "networkUnreachable" : "unknown";
        });
    }

    static String internalError() {
        return text("internalError");
    }

    /** 历史里的这一条是不是失败提示（任一语种）：它不是 AI 的回答。 */
    public static boolean isNotice(String content) {
        if (content == null) return false;
        String c = content.strip();
        return TEXTS.values().stream().anyMatch(m -> m.containsValue(c));
    }

    private static String text(String key) {
        return LangText.of(TEXTS.get(key));
    }
}
