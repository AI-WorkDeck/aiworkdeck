// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.service.LangText;
import com.checkba.util.ZhHantConverter;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 一个字都没出就失败的那一轮落进历史的提示（dev-board#2320），20 语种。
 * 文案与前端当场显示的同一份（agentStream.*Notice / errors.*，frontend/tests/chat/saved-failure-notice.test.mjs 守着两边一致），
 * 不含协议标记与上游原文。
 */
public final class AiFailureNotices {

    private static final Map<String, Map<String, String>> TEXTS =
            load("/i18n/ai-failure-notices.json", new TypeReference<>() { });
    /** 0.94.4 及更早版本写进历史的账户类提示原文（中、英）与兜底前缀；只增不减，新提示靠标记。 */
    private static final List<String> OLD = load("/i18n/ai-old-failure-notices.json", new TypeReference<List<String>>() { })
            .stream().flatMap(t -> Stream.of(t, ZhHantConverter.toTraditional(t))).distinct().toList();

    private AiFailureNotices() {
    }

    private static <T> T load(String resource, TypeReference<T> type) {
        try (var in = AiFailureNotices.class.getResourceAsStream(resource)) {
            if (in == null) throw new IllegalStateException("AI failure notices missing");
            return new ObjectMapper().readValue(in, type);
        } catch (java.io.IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /** 与 userMessage.js 的 KEY_INVALID / TIMEOUT 同一判据：上游只给文本、没有分类时靠它。 */
    private static final Pattern KEY_INVALID = Pattern.compile(
            "(invalid|incorrect|bad)[ _-]?api[ _-]?key|api key[^.]{0,20}(invalid|rejected)", Pattern.CASE_INSENSITIVE);
    private static final Pattern TIMEOUT = Pattern.compile("time(?:d)?[ -]?out|超时", Pattern.CASE_INSENSITIVE);

    /**
     * 这次失败该给哪一句（文案表的键）。当场显示与落库共用这一次判定：键经 {@link #tag} 随 error 载荷下发，
     * 前端照用（useAgentStream.js / userMessage.js），落库取 {@link #text}。
     *
     * @param kind 可为 null（拿不到分类的路径）
     */
    static String keyFor(LlmErrorClassifier.Kind kind, Throwable err) {
        LlmErrorClassifier.Kind k = kind != null ? kind : LlmErrorClassifier.classify(err);
        String raw = err == null || err.getMessage() == null ? "" : err.getMessage();
        return switch (k) {
            case REGION_BLOCKED -> "regionBlocked";
            case QUOTA_EXHAUSTED -> "quotaExhausted";
            case CONTEXT_OVERFLOW -> "contextOverflow";
            case DATA_POLICY_UNAVAILABLE -> "dataPolicyUnavailable";
            case NETWORK_UNREACHABLE -> "networkUnreachable";
            case RATE_LIMITED -> "rateLimited";
            case MODEL_UNAVAILABLE -> "modelUnavailable";
            // 与 taggedErrorMessage 同口径：跑完重试与故障转移仍是传输形态，就是网络的问题
            case TRANSIENT, FATAL -> LlmErrorClassifier.isNetworkUnreachable(err) ? "networkUnreachable"
                    : KEY_INVALID.matcher(raw).find() ? "modelKeyInvalid"
                    : TIMEOUT.matcher(raw).find() ? "timeout"
                    : k == LlmErrorClassifier.Kind.TRANSIENT ? "serverError" : "unknown";
        };
    }

    /** error 载荷的尾巴：让前端当场显示的与落库的是同一句。 */
    static String tag(String key) {
        return " [AI_NOTICE:" + key + "]";
    }

    /**
     * 一条助手消息里模型该读到的部分：去掉末尾只给用户看的失败提示（dev-board#2320）。只有提示时返回空串。
     *
     * @param notice 这一行标记的提示（{@code ProjectAiMessage#displayContent}），没有标记为 null
     */
    public static String forModel(String content, String notice) {
        if (content == null) return "";
        if (notice != null && !notice.isBlank() && content.endsWith(notice)) {
            return content.substring(0, content.length() - notice.length());
        }
        return isOldNotice(content) ? "" : content;
    }

    /** 本字段上线前落库的失败提示没有标记，只能按当时的原文认（整条就是那一句）。 */
    private static boolean isOldNotice(String content) {
        String c = content.strip();
        return c.length() < 400 && OLD.stream().anyMatch(c::startsWith);
    }

    static String text(String key) {
        return LangText.of(TEXTS.get(key));
    }
}
