// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import java.util.Set;

/** 测试从别的包读编排器里交办运行的工具白名单（dev-board#2509 复审 12）。 */
public final class AgentOrchestratorAssignmentAccess {
    private AgentOrchestratorAssignmentAccess() {}

    public static Set<String> allowlist() {
        return AgentOrchestrator.ASSIGNMENT_RUN_TOOLS;
    }
}
