// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.repository.AgentRunRecordRepository;
import com.checkba.service.telemetry.TelemetryTurnTracker;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 审计条目：「AgentRunStateService.states map grows unboundedly for the life of the process」。
 * 每个在本进程内跑过至少一轮的 conversationId 永久占一条，从不摘除。修法是给每条记录的更新时刻
 * 配一个每日一次的惰性过期扫描（对齐 TodoListService.purgeStaleLists 的既有先例）。
 */
@DisplayName("AgentRunStateService：states 无界增长")
class AgentRunStateServiceTest {

    private AgentRunStateService service;

    @BeforeEach
    void setUp() {
        AgentRunRecordRepository recordRepository = mock(AgentRunRecordRepository.class);
        when(recordRepository.findByConversationId(anyString())).thenReturn(Optional.empty());
        TelemetryTurnTracker turnTracker = mock(TelemetryTurnTracker.class);
        service = new AgentRunStateService(recordRepository, turnTracker);
    }

    @Test
    @DisplayName("修复：超过 7 天未再更新的会话状态，purgeStaleStates 应把内存条目清掉")
    void purgeStaleStatesRemovesOldEntries() {
        long[] now = {1_000_000L};
        service.setClockMillis(() -> now[0]);

        service.mark("conv-old", AgentRunStateService.RunStatus.FINISHED);
        assertEquals(1, service.statesSize());

        now[0] += Duration.ofDays(8).toMillis();
        service.purgeStaleStates();

        assertEquals(0, service.statesSize(), "超过 7 天未更新的记录应被清掉，不能无限期占着内存");
        assertNull(service.get("conv-old"), "过期后应回到「本进程内从未跑过」的既有语义");
    }

    @Test
    @DisplayName("正在做的那一步：只在跑着时有；做完再留 10 秒；这一轮停下就没了；没有中文名的工具不显示上一步")
    void stepFollowsTheRunningTool() {
        long[] now = {1_000_000L};
        service.setClockMillis(() -> now[0]);
        service.beginStep("c", "修改正文", "合同.docx");
        assertNull(service.stepOf("c"), "没在跑就没有这一步");

        service.mark("c", AgentRunStateService.RunStatus.RUNNING);
        service.beginStep("c", "修改正文", "合同.docx");
        now[0] += 60_000;
        assertEquals("修改正文 · 合同.docx", service.stepOf("c"), "还在做就一直显示");
        service.endStep("c");
        now[0] += 10_000;
        assertEquals("修改正文 · 合同.docx", service.stepOf("c"));
        now[0] += 1;
        assertNull(service.stepOf("c"), "做完很久的事不能还说正在做");

        service.beginStep("c", "查找资料", null);
        assertEquals("查找资料", service.stepOf("c"));
        service.beginStep("c", null, null);
        assertNull(service.stepOf("c"));

        service.beginStep("c", "查找资料", null);
        service.mark("c", AgentRunStateService.RunStatus.AWAITING_INPUT);
        assertNull(service.stepOf("c"));
    }

    @Test
    @DisplayName("未超过 7 天的记录不受影响：purgeStaleStates 不会误删刚更新的状态")
    void purgeStaleStatesKeepsFreshEntries() {
        long[] now = {1_000_000L};
        service.setClockMillis(() -> now[0]);

        service.mark("conv-fresh", AgentRunStateService.RunStatus.RUNNING);

        now[0] += Duration.ofDays(1).toMillis();
        service.purgeStaleStates();

        assertEquals(1, service.statesSize(), "未超过过期窗口的记录不该被误删");
        assertEquals(AgentRunStateService.RunStatus.RUNNING.name(), service.statusName("conv-fresh"));
    }

    /** dev-board#2821：当前文档只留最近几个会话的，正文有上限。 */
    @Test
    void turnDocumentsAreBounded() {
        var runs = new AgentRunStateService(null, null);
        for (int i = 0; i < 6; i++) runs.noteTurnDocument("c" + i, "合同.docx", "x".repeat(SuggestionGrounding.MAX_SCAN + 5));
        assertNull(runs.turnDocument("c0"));
        assertEquals(SuggestionGrounding.MAX_SCAN, runs.turnDocument("c5").text().length());
        runs.noteTurnDocument("c5", null, null);
        assertNull(runs.turnDocument("c5"));
    }
}
