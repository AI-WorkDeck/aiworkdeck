// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** [NativeBatch] 日志的 writeAfterRead 判据（model-matrix 统计原生批次里「读之后跟写」，dev-board#1982 后续）。 */
class NativeBatchWriteAfterReadTest {

    private static final Predicate<String> READ = Set.of("deadline_compute", "task_list", "doc_select")::contains;

    @Test
    void writeAfterAReadIsFlagged() {
        assertTrue(AgentOrchestrator.writeAfterRead(List.of("deadline_compute", "task_create"), READ));
        assertTrue(AgentOrchestrator.writeAfterRead(List.of("task_create", "task_list", "task_update"), READ));
    }

    @Test
    void readsOnlyWritesOnlyOrWriteBeforeReadAreNot() {
        assertFalse(AgentOrchestrator.writeAfterRead(List.of("deadline_compute", "task_list"), READ));
        assertFalse(AgentOrchestrator.writeAfterRead(List.of("task_create", "task_update"), READ));
        assertFalse(AgentOrchestrator.writeAfterRead(List.of("task_create", "task_list"), READ));
    }

    @Test
    void selectThenActIsNotWriteAfterRead() {
        // 选中后操作是设计好的一批两步：写入依赖选区状态，不依赖 doc_select 返回的内容
        assertFalse(AgentOrchestrator.writeAfterRead(List.of("doc_select", "doc_delete_selection"), READ));
        assertTrue(AgentOrchestrator.writeAfterRead(List.of("deadline_compute", "doc_select", "task_create"), READ));
    }
}
