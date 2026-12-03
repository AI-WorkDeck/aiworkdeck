// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

/** Test-only access to the package-private host-service notice parser. */
public final class ToolRegistryNoticeAccess {
    private ToolRegistryNoticeAccess() {}

    public static String userNoticeOf(String output) { return ToolRegistry.userNoticeOf(output); }
}
