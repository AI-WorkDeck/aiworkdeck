// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

/** 远程访问的拒绝（dev-board#1918）：{@code {code:1, kind, message}}，页面只按 kind 分支。不带任何请求内容。 */
public class RemoteAccessException extends MobileAssistantRelayException {

    /** 云端没开放这个功能。 */
    public static final String REMOTE_DISABLED = "REMOTE_DISABLED";
    /** 电脑上没打开远程访问。 */
    public static final String REMOTE_OFF = "REMOTE_OFF";
    /** 没允许过、已撤销、太久没用、换了账户或电脑，都是这一个。 */
    public static final String DEVICE_NOT_ALLOWED = "DEVICE_NOT_ALLOWED";
    public static final String REQUEST_EXPIRED = "REQUEST_EXPIRED";
    public static final String REQUEST_REPEATED = "REQUEST_REPEATED";
    public static final String REQUEST_INVALID = "REQUEST_INVALID";
    /** 主人没在电脑上点「添加设备」，或那 10 分钟过了、已经允许了一台。 */
    public static final String ADDING_CLOSED = "ADDING_CLOSED";
    /** 点一次「添加设备」能用的申请次数用完了。 */
    public static final String PAIRING_LIMIT = "PAIRING_LIMIT";
    public static final String PAIRING_GONE = "PAIRING_GONE";
    /** 项目不存在、不是本人能看的、或本人在里面只是客户：不区分。 */
    public static final String PROJECT_GONE = "PROJECT_GONE";
    /** 对话不存在、不是本人的、或不在这个项目里：不区分。 */
    public static final String CONVERSATION_GONE = "CONVERSATION_GONE";
    /** 设为「只用本机 AI」的内容，远程只列项目名称。 */
    public static final String CONTENT_WITHHELD = "CONTENT_WITHHELD";
    /** 电脑正在回答这段对话。 */
    public static final String AI_BUSY = "AI_BUSY";
    /** 有提问在等而没说是回答它、或回答的不是现在这一个：先刷新。 */
    public static final String CONVERSATION_CHANGED = "CONVERSATION_CHANGED";
    /** 确认、付款、审批停在那里，只能在电脑上处理。 */
    public static final String ANSWER_ON_COMPUTER = "ANSWER_ON_COMPUTER";
    /** 要先在电脑上登录、同意条款或处理余额；没有启动 AI。 */
    public static final String ACCOUNT_ON_COMPUTER = "ACCOUNT_ON_COMPUTER";
    /** 同一个 requestId 带着另一段话。 */
    public static final String MESSAGE_ID_REUSED = "MESSAGE_ID_REUSED";
    /** 正在重启、连不上网：没有收下，稍后再试。 */
    public static final String COMPUTER_NOT_READY = "COMPUTER_NOT_READY";
    /** Office / WPS 插件同步来的对话，只能看。 */
    public static final String CONVERSATION_READ_ONLY = "CONVERSATION_READ_ONLY";
    /** 只在本机设置页出现。 */
    static final String ACCOUNT_NEEDED = "ACCOUNT_NEEDED";

    RemoteAccessException(String kind) {
        super(kind, RemoteAccessText.get(kind));
    }
}
