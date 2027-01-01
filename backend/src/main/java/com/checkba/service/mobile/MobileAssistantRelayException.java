// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.mobile;

import com.checkba.service.LangText;

/**
 * 手机「助理」中转的业务失败（dev-board#2588）：{@code {code:1, kind?, message}}，手机只按 kind 分支。
 * message 可能是桌面端给的原话，所以全局处理器只记 kind，不记 message。
 */
public class MobileAssistantRelayException extends RuntimeException {

    public static final String ASSISTANTS_DISABLED = "ASSISTANTS_DISABLED";
    public static final String ASSISTANT_BUSY = "ASSISTANT_BUSY";
    public static final String RATE_LIMITED = "RATE_LIMITED";
    /** 等电脑回应的请求太多（本人的，或整个云端的）；过一会儿重试即可。 */
    public static final String RELAY_BUSY = "RELAY_BUSY";
    /** 助理已删除，或不是本人的（两者不区分）。 */
    public static final String ASSISTANT_GONE = "ASSISTANT_GONE";
    /** AI 额度用完；电脑上没登录账户。名字同交办的 pausedReason。 */
    public static final String NO_BALANCE = "NO_BALANCE";
    public static final String NOT_SIGNED_IN = "NOT_SIGNED_IN";
    /** 这段对话只用本机 AI，不能从手机发送；没能确认是不是，也没有发送（dev-board#3009）。 */
    public static final String LOCAL_ONLY_CHAT = "LOCAL_ONLY_CHAT";
    public static final String LOCAL_ONLY_UNCHECKED = "LOCAL_ONLY_UNCHECKED";
    /** 只在桌面与云端之间用：云端换成 desktopStatus=UPDATE_REQUIRED。 */
    static final String UNKNOWN_ACTION = "UNKNOWN_ACTION";

    /** 只在桌面与云端之间用：电脑没有执行这条指令，因为它已经过期（{@link RelayDeadline}）。 */
    static final String COMMAND_EXPIRED = "COMMAND_EXPIRED";

    private final String kind;

    /** kind 可空：没有专门分支的失败。 */
    MobileAssistantRelayException(String kind, String message) {
        super(message);
        this.kind = kind;
    }

    static MobileAssistantRelayException disabled() {
        return new MobileAssistantRelayException(ASSISTANTS_DISABLED,
                LangText.of("手机助理暂未开放。", "Assistants aren't available on the phone yet."));
    }

    static MobileAssistantRelayException busy() {
        return new MobileAssistantRelayException(ASSISTANT_BUSY,
                LangText.of("它还在回答，请稍等。", "Still answering. One moment."));
    }

    static MobileAssistantRelayException rateLimited() {
        return new MobileAssistantRelayException(RATE_LIMITED,
                LangText.of("操作太频繁，请稍后再试。", "Too many messages. Please try again in a moment."));
    }

    static MobileAssistantRelayException relayBusy() {
        return new MobileAssistantRelayException(RELAY_BUSY,
                LangText.of("当前请求过多，请稍后再试。", "Too many pending requests. Please try again in a moment."));
    }

    static MobileAssistantRelayException gone() {
        return new MobileAssistantRelayException(ASSISTANT_GONE,
                LangText.of("这个助理不存在", "This assistant doesn't exist"));
    }

    static MobileAssistantRelayException expired() {
        return new MobileAssistantRelayException(COMMAND_EXPIRED, null);
    }

    /** 桌面回的拒绝。认得的码用云端自己的话（跟手机的语言走）；账户类与「只用本机 AI」带 kind、话照转；其余照转、不带 kind。 */
    static MobileAssistantRelayException fromDesktop(String code, String message) {
        if (ASSISTANT_BUSY.equals(code)) return busy();
        if (ASSISTANTS_DISABLED.equals(code)) return disabled();
        if (ASSISTANT_GONE.equals(code)) return gone();
        boolean known = NO_BALANCE.equals(code) || NOT_SIGNED_IN.equals(code)
                || LOCAL_ONLY_CHAT.equals(code) || LOCAL_ONLY_UNCHECKED.equals(code);
        return new MobileAssistantRelayException(known ? code : null, message);
    }

    public String getKind() {
        return kind;
    }
}
