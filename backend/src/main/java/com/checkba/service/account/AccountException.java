// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.account;

import com.checkba.service.LangText;
import com.checkba.service.ServerMaintenance;

/**
 * 与官网账户通信的失败分类。
 *
 * 分类的意义在调用侧：{@link Kind#NETWORK}（断网/超时/DNS）**不能**清除本地已存的连接，
 * 否则用户一进地铁就被断开；{@link Kind#UNAUTHORIZED}（官网明确拒绝）才是真的失效。
 * 这与 PR-A 的 {@code LicenseService} 4xx=INVALID / 5xx=UNREACHABLE 判定同源。
 *
 * message 经 {@code LangText.of} 按应用语言双语化（zh/en），且**不含 awdk_ Key 明文**——
 * 它会进日志、进前端 toast。
 */
public class AccountException extends RuntimeException {

    public enum Kind {
        /** 网络不可达：断网、超时、DNS 失败、5xx。保留本地连接。 */
        NETWORK,
        /** 鉴权失败：401/403，Key 无效或已被吊销。可清除本地连接。 */
        UNAUTHORIZED,
        /** 业务冲突：409（如未分配 AI 额度）。 */
        CONFLICT,
        /** 本地尚未连接账户，请求根本没发出去。 */
        NOT_CONNECTED,
        /**
         * 官网按业务规则拒绝（4xx + JSON 里带机器码 error，如团队端点的 phone_required /
         * already_in_team / bad_code）。凭据本身有效，绝不能据此清除本地连接。
         * 机器码放在 {@link #getReason()}，给前端做定向文案。
         */
        REJECTED,
        /** 官网返回了预期外的内容（字段缺失、非 JSON）。 */
        MALFORMED
    }

    /** The website took the request but its answer was lost (HTTP 502): the change may already be there. */
    public static final String REASON_MAYBE_PROCESSED = "maybe_processed";

    private final Kind kind;
    private final String reason;

    public AccountException(Kind kind, String message) {
        this(kind, message, null);
    }

    public AccountException(Kind kind, String message, String reason) {
        super(message);
        this.kind = kind;
        this.reason = reason;
    }

    /** A 5xx from the website: under maintenance when it says so, otherwise temporarily unavailable. The connection stays. */
    static AccountException serverDown(AccountTransport.Reply reply) {
        if (ServerMaintenance.in(reply.status(), reply.body())) {
            return new AccountException(Kind.NETWORK, ServerMaintenance.text(), ServerMaintenance.REASON);
        }
        if (reply.maybeProcessed()) {
            return new AccountException(Kind.NETWORK, LangText.of("请求可能已经处理。刷新确认后，再决定要不要重试",
                    "The request may already have been processed. Refresh to check before you decide whether to try again"),
                    REASON_MAYBE_PROCESSED);
        }
        return new AccountException(Kind.NETWORK, LangText.branded("[[brand]] 服务器暂时不可用，请稍后重试",
                "The [[brand]] server is temporarily unavailable, please retry shortly"));
    }

    public Kind getKind() {
        return kind;
    }

    /**
     * 机器码：REJECTED 时是官网返回的业务机器码；NOT_CONNECTED 时是「哪个功能要账户」
     * （{@link AccountRequired} 的 REASON_* 之一，决定前端登录弹层顶部那句说明）；其余为 null。
     */
    public String getReason() {
        return reason;
    }
}
