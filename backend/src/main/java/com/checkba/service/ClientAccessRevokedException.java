// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

/**
 * C47 (lane C 0.91.2 retest): the lawyer revoked this client's access to the case. The generic 「无权访问该资源」 left
 * the client calling the lawyer confused; this says what happened. Only a user whose invitation for that very project
 * was revoked gets it ({@link ProjectMemberService#clientAccessRevoked}); everyone else keeps the generic answer.
 */
public class ClientAccessRevokedException extends IllegalArgumentException {
    public static final String REASON = "ACCESS_REVOKED";

    public ClientAccessRevokedException() {
        super(LangText.of("律师已收回你对这份案卷的访问。如需继续，请联系律师。",
                "The lawyer has withdrawn your access to this case file. Please contact your lawyer if you need to continue."));
    }

    public String getReason() {
        return REASON;
    }
}
