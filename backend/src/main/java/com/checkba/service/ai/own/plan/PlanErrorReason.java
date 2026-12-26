// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own.plan;

/**
 * Failure reason codes for subscription plan providers (INTERFACE-PLANS.md §4).
 */
public enum PlanErrorReason {
    NOT_READY("not_ready"),
    SIGNED_OUT("signed_out"),
    USAGE_LIMIT("usage_limit"),
    NOT_INSTALLED("not_installed"),
    OUTDATED("outdated"),
    BROKEN("broken"),
    RATE_LIMITED("rate_limited"),
    BUSY("busy"),
    UNREACHABLE("unreachable"),
    CONTEXT("context"),
    MODEL_UNAVAILABLE("model_unavailable"),
    REFUSED("refused"),
    OTHER("other");

    private final String code;

    PlanErrorReason(String code) {
        this.code = code;
    }

    public String code() {
        return code;
    }
}
