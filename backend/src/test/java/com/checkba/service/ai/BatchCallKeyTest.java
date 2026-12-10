// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BatchCallKeyTest {

    @Test
    @DisplayName("同名同参（键序、空白不同）是同一条；参数或工具名不同就不是")
    void sameNameAndNormalizedArgsMatch() {
        String a = AgentOrchestrator.batchCallKey("task_create", "{\"title\": \"缴纳上诉费\", \"dueDate\": \"2026-12-16\"}");
        String b = AgentOrchestrator.batchCallKey("task_create", "{\"dueDate\":\"2026-12-16\",\"title\":\"缴纳上诉费\"}");
        assertEquals(a, b);
        assertNotEquals(a, AgentOrchestrator.batchCallKey("task_create", "{\"title\": \"缴纳上诉费\", \"dueDate\": \"2026-12-17\"}"));
        assertNotEquals(a, AgentOrchestrator.batchCallKey("task_update", "{\"title\": \"缴纳上诉费\", \"dueDate\": \"2026-12-16\"}"));
        // 嵌套对象也按键序比较
        assertEquals(AgentOrchestrator.batchCallKey("t", "{\"o\":{\"b\":1,\"a\":2}}"),
                AgentOrchestrator.batchCallKey("t", "{\"o\":{\"a\":2,\"b\":1}}"));
        // 数组顺序有意义，不当成同一条
        assertNotEquals(AgentOrchestrator.batchCallKey("t", "{\"x\":[1,2]}"), AgentOrchestrator.batchCallKey("t", "{\"x\":[2,1]}"));
    }

    @Test
    @DisplayName("空参数等同 {}；不是 JSON 时只认逐字相同（去首尾空白）")
    void blankAndNonJsonArguments() {
        assertEquals(AgentOrchestrator.batchCallKey("t", null), AgentOrchestrator.batchCallKey("t", " {} "));
        assertEquals(AgentOrchestrator.batchCallKey("t", "not json "), AgentOrchestrator.batchCallKey("t", "not json"));
        assertNotEquals(AgentOrchestrator.batchCallKey("t", "not json"), AgentOrchestrator.batchCallKey("t", "not  json"));
    }
}
