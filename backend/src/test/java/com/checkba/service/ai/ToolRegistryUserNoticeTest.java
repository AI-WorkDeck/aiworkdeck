// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Host-service results may raise only whitelisted chat notices (dev-board#1897, CEO re-review #1880). */
class ToolRegistryUserNoticeTest {
    @Test
    void onlyWhitelistedKindsFromJsonResultsBecomeNotices() {
        assertEquals("sensitive_mapping_not_applied", ToolRegistry.userNoticeOf("{\"counts\":{},\"userNotice\":\"sensitive_mapping_not_applied\"}"));
        assertNull(ToolRegistry.userNoticeOf("{\"userNotice\":\"overflow\"}"), "kinds outside the whitelist are ignored");
        assertNull(ToolRegistry.userNoticeOf("{\"userNotice\":1}"));
        assertNull(ToolRegistry.userNoticeOf("plain text mentioning \"userNotice\""));
        assertNull(ToolRegistry.userNoticeOf(null));
        assertNull(new ToolRegistry.ToolResult("x", null, true).userNotice(), "existing callers carry no notice");
    }

    /** The orchestrator forwards a tool's notice to the chat as context_notice (source contract, like SseEventNameDocContractTest). */
    @Test
    void orchestratorForwardsToolNoticesToTheChat() throws Exception {
        String source = java.nio.file.Files.readString(java.nio.file.Path.of("src/main/java/com/checkba/service/ai/AgentOrchestrator.java"));
        assertTrue(source.contains("if (guard != null && result.userNotice() != null) sendContextNotice(guard, result.userNotice());"));
        assertTrue(source.contains("sendRunEvent(guard, \"context_notice\""));
    }
}
