// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own.plan;

import com.checkba.service.LangText;
import com.checkba.service.ai.own.OwnAiException;

import java.util.Objects;

/**
 * Failure raised when invoking a subscription plan CLI provider ({@code chatgpt-plan}, {@code claude-plan}).
 *
 * <p>Formats {@code AI_OWN_ACCOUNT:<provider>:<reason>[@<unixSeconds>]: <readable>}.
 * Never embeds raw CLI stdout/stderr, emails, MCP tokens, or conversation text in its message,
 * cause chain, or {@link #toString()}. Readable wording omits official-account login phrases
 * ("登录" / "请先" / "未授权") per INTERFACE-PLANS.md §4.
 */
public final class PlanErrorException extends RuntimeException {

    private final PlanProvider provider;
    private final PlanErrorReason reason;
    private final Long resetAtEpochSeconds;
    private final String userMessage;

    public PlanErrorException(PlanProvider provider, PlanErrorReason reason) {
        this(provider, reason, null);
    }

    public PlanErrorException(PlanProvider provider, PlanErrorReason reason, Long resetAtEpochSeconds) {
        this(Objects.requireNonNull(provider, "provider"),
                Objects.requireNonNull(reason, "reason"),
                normalizeReset(reason, resetAtEpochSeconds),
                formatUserMessage(provider, reason));
    }

    private PlanErrorException(PlanProvider provider, PlanErrorReason reason,
                               Long resetAtEpochSeconds, String userMessage) {
        super(buildTaggedMessage(provider, reason, resetAtEpochSeconds, userMessage), null);
        this.provider = provider;
        this.reason = reason;
        this.resetAtEpochSeconds = resetAtEpochSeconds;
        this.userMessage = userMessage;
    }

    private static Long normalizeReset(PlanErrorReason reason, Long resetAtEpochSeconds) {
        if (reason != PlanErrorReason.USAGE_LIMIT) return null;
        if (resetAtEpochSeconds == null || resetAtEpochSeconds <= 0L) return null;
        return resetAtEpochSeconds;
    }

    private static String buildTaggedMessage(PlanProvider provider, PlanErrorReason reason,
                                             Long resetAtEpochSeconds, String userMessage) {
        String reasonToken = (reason == PlanErrorReason.USAGE_LIMIT && resetAtEpochSeconds != null)
                ? reason.code() + "@" + resetAtEpochSeconds
                : reason.code();
        return OwnAiException.MARKER + ":" + provider.id() + ":" + reasonToken + ": " + userMessage;
    }

    public PlanProvider provider() {
        return provider;
    }

    public PlanErrorReason reason() {
        return reason;
    }

    public String reasonToken() {
        if (reason == PlanErrorReason.USAGE_LIMIT && resetAtEpochSeconds != null) {
            return reason.code() + "@" + resetAtEpochSeconds;
        }
        return reason.code();
    }

    public Long resetAtEpochSeconds() {
        return resetAtEpochSeconds;
    }

    public String userMessage() {
        return userMessage;
    }

    public String taggedMessage() {
        return getMessage();
    }

    @Override
    public String toString() {
        return getClass().getName() + ": " + getMessage();
    }

    private static String formatUserMessage(PlanProvider provider, PlanErrorReason reason) {
        String name = provider.displayName();
        String cli = provider == PlanProvider.CHATGPT_PLAN ? "Codex" : "Claude Code";
        return switch (reason) {
            case NOT_READY -> LangText.of(
                    "个人 AI 套餐正在准备中，稍后重试",
                    "Your AI plan is still getting ready; retry shortly");
            case SIGNED_OUT -> LangText.of(
                    name + " 套餐凭证已失效，可在设置中重新连接或切换其他账户",
                    name + " plan session is no longer valid; reconnect in settings or switch accounts");
            case USAGE_LIMIT -> LangText.of(
                    name + " 套餐额度已用完，官方 AI 不会自动接手",
                    name + " plan usage limit reached; official AI will not take over automatically");
            case NOT_INSTALLED -> LangText.of(
                    "未找到 " + cli + " 程序，可在设置中查看安装说明",
                    cli + " was not found; check installation instructions in settings");
            case OUTDATED -> LangText.of(
                    cli + " 版本过低，需要在设置中更新后再使用",
                    cli + " version is outdated; update it before using this plan");
            case BROKEN -> LangText.of(
                    cli + " 无法正常启动，可在设置中重新检查环境",
                    cli + " failed to start; recheck the installation in settings");
            case RATE_LIMITED -> LangText.of(
                    name + " 套餐触发请求频率限制，稍后重试或切换其他账户",
                    name + " plan rate limit reached; retry later or switch accounts");
            case BUSY -> LangText.of(
                    name + " 服务暂时繁忙或出现故障，稍后重试或切换其他账户",
                    name + " service is temporarily busy or unavailable; retry later or switch accounts");
            case UNREACHABLE -> LangText.of(
                    "无法连接到 " + name + " 服务，检查网络后重试",
                    "Could not reach " + name + "; check your network and retry");
            case CONTEXT -> LangText.of(
                    "本次对话内容超出 " + name + " 所选模型的上下文长度限制，缩短内容或更换模型",
                    "This conversation exceeds the context limit of the selected " + name + " model; shorten it or switch models");
            case MODEL_UNAVAILABLE -> LangText.of(
                    name + " 所选模型当前不可用或不存在，可在设置中更换模型",
                    "The selected " + name + " model is unavailable; choose another model in settings");
            case REFUSED -> LangText.of(
                    name + " 拒绝回答该请求，可调整表述后重试或切换其他账户",
                    name + " refused to answer this request; rephrase and retry or switch accounts");
            case OTHER -> LangText.of(
                    name + " 套餐请求未完成，稍后重试或切换其他账户",
                    name + " plan request failed; retry later or switch accounts");
        };
    }
}
