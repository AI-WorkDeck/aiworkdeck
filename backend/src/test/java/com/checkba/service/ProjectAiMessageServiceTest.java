// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.model.entity.ProjectAiMessage;
import com.checkba.repository.ProjectAiMessageRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

/**
 * AI 对话消息持久化的轮次隔离测试。
 *
 * 回归背景：旧实现在保存 ASSISTANT 消息时按"会话最后一条 ASSISTANT 距今 30 秒内则更新"
 * 判断轮次，用户两轮提问间隔小于 30 秒时，第二轮回复会原地覆盖第一轮回复，
 * 导致历史记录里上一轮的 AI 回复丢失。
 */
class ProjectAiMessageServiceTest {

    private ProjectAiMessageRepository repository;
    private ProjectAiMessageService service;
    /** 模拟 JPA：save 时给新实体分配自增 ID，并记录所有落库实体 */
    private final List<ProjectAiMessage> savedRows = new ArrayList<>();

    private com.checkba.service.ai.ConversationIssuanceService issuanceService;

    @Test
    void officeToolPayloadsNeverReachInsertOrUpdateButFinalAnswerRemains() {
        var caps = new com.checkba.service.ai.ClientCapabilityService();
        caps.record("office", "office");
        org.springframework.test.util.ReflectionTestUtils.setField(service, "clientCapabilities", caps);
        String payload = "<process name=\"读取\"><tool_code>office_read_content(secret)</tool_code>"
                + "<tool_output status=\"SUCCESS\">PRIVATE DOCUMENT</tool_output></process><final>结论</final>";
        Long id = service.upsertAssistantMessage("1", 2L, "office", null, payload);
        assertFalse(savedRows.get(0).getContent().contains("PRIVATE DOCUMENT"));
        assertFalse(savedRows.get(0).getContent().contains("secret"));
        assertTrue(savedRows.get(0).getContent().contains("status=\"SUCCESS\""));
        assertTrue(savedRows.get(0).getContent().contains("<final>结论</final>"));
        service.upsertAssistantMessage("1", 2L, "office", id, "<tool_output>PARTIAL PRIVATE");
        assertFalse(savedRows.get(0).getContent().contains("PARTIAL PRIVATE"));
        service.saveMessage("1", 2L, "office", "ASSISTANT", payload);
        assertFalse(savedRows.get(1).getContent().contains("PRIVATE DOCUMENT"));
        service.saveMessage("1", 2L, "office", "USER", "用户主动引用 PRIVATE DOCUMENT");
        assertTrue(savedRows.get(2).getContent().contains("PRIVATE DOCUMENT"));
        service.upsertAssistantMessage("1", 2L, "office", id,
                "<code>office_replace_text(searchText=\"PRIVATE ALIAS\")</code><final>done</final>");
        assertFalse(savedRows.get(0).getContent().contains("PRIVATE ALIAS"));
        assertTrue(savedRows.get(0).getContent().contains("<final>done</final>"));
        service.upsertAssistantMessage("1", 2L, "desktop", null, payload);
        assertEquals(payload, savedRows.get(3).getContent());
    }

    @Test
    void deletingConversationClearsInboxSummaryAndTransientDocumentBody() {
        var inbox = mock(com.checkba.service.ai.AgentInboxService.class);
        var cache = mock(com.checkba.service.ai.InlineContentCache.class);
        var summaries = mock(com.checkba.repository.ConversationSummaryRepository.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "agentInboxService", inbox);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "inlineContentCache", cache);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "conversationSummaries", summaries);
        service.deleteConversation("private-conversation");
        verify(inbox).deleteConversation("private-conversation");
        verify(cache).evict("private-conversation");
        verify(summaries).deleteByConversationId("private-conversation");
        verify(repository).deleteByConversationId("private-conversation");
    }

    @Test
    void deletingOrRollingBackConversationClearsItsSuggestionEvidence() {
        var suggestions = mock(com.checkba.repository.ChatSuggestionRepository.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "chatSuggestions", suggestions);
        service.deleteConversation("c");
        verify(suggestions).deleteByConversationId("c");
        var message = new ProjectAiMessage(); message.setId(1L); message.setConversationId("other");
        message.setCreatedAt(java.time.LocalDateTime.now());
        when(repository.findById(1L)).thenReturn(Optional.of(message));
        assertThrows(IllegalArgumentException.class, () -> service.truncateHistory("c", 1L));
        verifyNoMoreInteractions(suggestions);
        service.truncateHistory("other", 1L);
        verify(suggestions).deleteByConversationId("other");
    }

    @BeforeEach
    void setUp() {
        repository = mock(ProjectAiMessageRepository.class);
        // 默认配置：不强制签发、非 local-mode（与 application.yml 默认一致）
        issuanceService = new com.checkba.service.ai.ConversationIssuanceService(false, false);
        service = new ProjectAiMessageService(repository, issuanceService,
                mock(com.checkba.repository.AgentRunRecordRepository.class),
                mock(com.checkba.repository.UserRepository.class));
        savedRows.clear();
        AtomicLong idGen = new AtomicLong(0);
        when(repository.save(any(ProjectAiMessage.class))).thenAnswer(inv -> {
            ProjectAiMessage msg = inv.getArgument(0);
            if (msg.getId() == null) {
                msg.setId(idGen.incrementAndGet());
                savedRows.add(msg);
            }
            return msg;
        });
        when(repository.findById(anyLong())).thenAnswer(inv -> {
            Long id = inv.getArgument(0);
            return savedRows.stream().filter(m -> id.equals(m.getId())).findFirst();
        });
    }

    @Test
    void 两轮回复各自落新行_即使间隔小于30秒() {
        // 第一轮：首次保存（existingMessageId = null）
        Long turn1Id = service.upsertAssistantMessage("1", 2L, "conv-1", null, "第一轮回复");
        // 第二轮紧接着开始（编排器每轮开始会清掉行 ID，再次传 null）
        Long turn2Id = service.upsertAssistantMessage("1", 2L, "conv-1", null, "第二轮回复");

        assertNotNull(turn1Id);
        assertNotNull(turn2Id);
        assertNotEquals(turn1Id, turn2Id, "两轮回复必须是两行，不允许覆盖");
        assertEquals(2, savedRows.size());
        assertEquals("第一轮回复", savedRows.get(0).getContent(), "第一轮回复内容不得被第二轮覆盖");
        assertEquals("第二轮回复", savedRows.get(1).getContent());
    }

    @Test
    void 同一轮内增量保存更新同一行不产生重复() {
        Long firstId = service.upsertAssistantMessage("1", 2L, "conv-1", null, "工具执行中的部分内容");
        Long secondId = service.upsertAssistantMessage("1", 2L, "conv-1", firstId, "完整的最终回复");

        assertEquals(firstId, secondId, "同一轮内的增量保存应更新同一行");
        assertEquals(1, savedRows.size(), "同一轮不应产生第二行");
        assertEquals("完整的最终回复", savedRows.get(0).getContent());
    }

    @Test
    void 思考记录随ASSISTANT行落库_五参更新不抹掉它() {
        // dev-board#1060：思考全文进 reasoning 列；之后没有新思考的增量保存（五参）不许把它清掉
        String reasoning = "[{\"text\":\"想\",\"startedAt\":1,\"endedAt\":2,\"anchor\":0}]";
        Long id = service.upsertAssistantMessage("1", 2L, "conv-1", null, "部分回复", reasoning);
        assertEquals(reasoning, savedRows.get(0).getReasoning());
        service.upsertAssistantMessage("1", 2L, "conv-1", id, "完整回复");
        assertEquals(reasoning, savedRows.get(0).getReasoning(), "五参更新保留已有思考记录");
        assertEquals("完整回复", savedRows.get(0).getContent(), "思考不进 content");
        service.upsertAssistantMessage("1", 2L, "conv-1", null, "非思考型模型");
        assertNull(savedRows.get(1).getReasoning(), "没有思考的行保持 null，存量行为不变");
    }

    @Test
    @org.junit.jupiter.api.DisplayName("金额提醒单独存一列，不进正文；后来接着写时清掉（dev-board#2810）")
    void theAmountNoteIsKeptApartFromTheAnswerAndClearedByALaterSave() {
        Long id = service.upsertAssistantMessage("1", 2L, "conv-1", null, "违约金2,265元", null, null, "请核对");
        ProjectAiMessage row = repository.findById(id).orElseThrow();
        assertEquals("违约金2,265元", row.getContent());
        assertEquals("请核对", row.getAmountNote());
        assertNull(row.getDisplayContent());
        service.upsertAssistantMessage("1", 2L, "conv-1", id, "改写后的回答");
        assertNull(repository.findById(id).orElseThrow().getAmountNote());
    }

    @Test
    @org.junit.jupiter.api.DisplayName("换到备用模型后写出回答的模型名单独存一列，后来的保存不清掉")
    void theAnsweringModelIsStoredApartFromTheAnswer() {
        Long id = service.upsertAssistantMessage("1", 2L, "conv-1", null, "好的", null, null, null, "Kimi K3");
        ProjectAiMessage row = repository.findById(id).orElseThrow();
        assertEquals("Kimi K3", row.getAnsweredModel());
        assertEquals("好的", row.getContent());
        service.upsertAssistantMessage("1", 2L, "conv-1", id, "清理后的回答");
        assertEquals("Kimi K3", repository.findById(id).orElseThrow().getAnsweredModel());
    }

    @Test
    @org.junit.jupiter.api.DisplayName("失败提示的标记随这一行落库，后来接着写成正常回答时清掉（dev-board#2320）")
    void noticeMarkIsStoredAndClearedByALaterAnswer() {
        Long id = service.upsertAssistantMessage("1", 2L, "conv-1", null, "额度用完", null, "额度用完");
        assertEquals(com.checkba.service.ai.AiFailureNotices.mark("额度用完"), savedRows.get(0).getDisplayContent());
        service.upsertAssistantMessage("1", 2L, "conv-1", id, "正常回答");
        assertNull(savedRows.get(0).getDisplayContent());
    }

    @Test
    void 传入的行ID不存在时退化为插入新行() {
        Long id = service.upsertAssistantMessage("1", 2L, "conv-1", 999L, "回复内容");

        assertNotNull(id);
        assertEquals(1, savedRows.size());
        assertEquals("回复内容", savedRows.get(0).getContent());
    }

    @Test
    void saveMessage总是插入新行_不再按时间窗口更新旧消息() {
        service.saveMessage("1", 2L, "conv-1", "ASSISTANT", "第一条");
        service.saveMessage("1", 2L, "conv-1", "ASSISTANT", "第二条");

        assertEquals(2, savedRows.size());
        assertEquals("第一条", savedRows.get(0).getContent());
        assertEquals("第二条", savedRows.get(1).getContent());
        // 不应再有"查最后一条同角色消息"之类的轮次猜测查询
        verify(repository, never()).findById(anyLong());
    }

    // ===== 契约 D：发送内容 ≠ 显示内容 =====

    @Test
    void 显示内容单独落列_模型看的content一字不动() {
        service.saveMessage("1", 2L, "conv-1", "USER",
                "已修订计划（共 3 处改动）：\n1. …\n2. …\n3. …", "已修订计划");

        assertEquals(1, savedRows.size());
        ProjectAiMessage row = savedRows.get(0);
        assertTrue(row.getContent().contains("共 3 处改动"), "模型看的那份必须带全细节");
        assertEquals("已修订计划", row.getDisplayContent(), "用户看的那份是一句人话");
    }

    /**
     * 「缺省 = 与今天行为完全一致」是这条通道的存量兼容前提：
     * 五参版本与空白显示内容都必须落 null，不许写空串占位——前端各端一律按
     * displayContent || content 回退，空串在不同客户端上的真假判断会分歧。
     */
    @Test
    void 未给显示内容时落null_空白也归一为null() {
        service.saveMessage("1", 2L, "conv-1", "USER", "普通消息");
        service.saveMessage("1", 2L, "conv-1", "USER", "普通消息", "   ");

        assertEquals(2, savedRows.size());
        assertNull(savedRows.get(0).getDisplayContent());
        assertNull(savedRows.get(1).getDisplayContent());
    }

    @Test
    void 项目ID非法时upsert返回null且不落库() {
        assertNull(service.upsertAssistantMessage(null, 2L, "conv-1", null, "内容"));
        assertNull(service.upsertAssistantMessage("not-a-number", 2L, "conv-1", null, "内容"));
        ArgumentCaptor<ProjectAiMessage> captor = ArgumentCaptor.forClass(ProjectAiMessage.class);
        verify(repository, never()).save(captor.capture());
    }

    /**
     * 回归：安全加固时把「会话可用」误用成「会话归属」，新会话（还没有任何消息）
     * 被判为无主，用户一进项目、AI 面板拉历史就 403，连带整个页面初始化中断
     * （app-e2e 表现为版本时间线不刷新，J10 整条链路失败）。
     * 两个语义必须分开：读写用可用性，破坏性操作用严格归属。
     */
    @Test
    void 新会话尚无消息时可用但不判定归属() {
        when(repository.findFirstByConversationId("conv-new")).thenReturn(Optional.empty());

        assertTrue(service.canUseConversation("conv-new", 7L), "新会话必须可用，否则每个新会话都被挡成 403");
        assertFalse(service.isConversationOwnedBy("conv-new", 7L), "无消息的会话没有归属人");
    }

    @Test
    void 已有消息的会话只有首条作者可用() {
        ProjectAiMessage first = new ProjectAiMessage();
        first.setUserId(7L);
        when(repository.findFirstByConversationId("conv-owned")).thenReturn(Optional.of(first));

        assertTrue(service.canUseConversation("conv-owned", 7L));
        assertFalse(service.canUseConversation("conv-owned", 8L), "别人的会话不可用");
        assertTrue(service.isConversationOwnedBy("conv-owned", 7L));
        assertFalse(service.isConversationOwnedBy("conv-owned", 8L));
    }

    @Test
    void 未登录一律不可用() {
        assertFalse(service.canUseConversation("conv-new", null));
        assertFalse(service.canUseConversation(null, 7L));
    }

    // ===== conversationId 服务端签发登记（2026-08 安全审计遗留：关掉空会话抢占窗口） =====

    @Test
    void 已签发的空会话只有签发对象可用_登记优先于空会话任何人可用() {
        String issued = issuanceService.issue(7L, 1L);
        when(repository.findFirstByConversationId(issued)).thenReturn(Optional.empty());

        assertTrue(service.canUseConversation(issued, 7L), "签发给谁就归谁");
        assertFalse(service.canUseConversation(issued, 8L),
                "首条消息落库前，其他登录用户不得再抢占已签发的会话");
    }

    @Test
    void 强制签发开启时_未登记的空会话被拒_已签发的可用() {
        com.checkba.service.ai.ConversationIssuanceService issuance =
                new com.checkba.service.ai.ConversationIssuanceService(true, false);
        ProjectAiMessageService enforcing = new ProjectAiMessageService(repository, issuance,
                mock(com.checkba.repository.AgentRunRecordRepository.class),
                mock(com.checkba.repository.UserRepository.class));

        when(repository.findFirstByConversationId("conv-1754400000000")).thenReturn(Optional.empty());
        assertFalse(enforcing.canUseConversation("conv-1754400000000", 7L),
                "官方云配下客户端自造 ID 必须被拒，强制走签发端点");

        String issued = issuance.issue(7L, 1L);
        when(repository.findFirstByConversationId(issued)).thenReturn(Optional.empty());
        assertTrue(enforcing.canUseConversation(issued, 7L), "经签发的会话可用");
    }

    @Test
    void 强制签发开启时_已有消息的会话仍按DB归属判定_进程重启丢登记不影响历史() {
        ProjectAiMessageService enforcing = new ProjectAiMessageService(
                repository, new com.checkba.service.ai.ConversationIssuanceService(true, false),
                mock(com.checkba.repository.AgentRunRecordRepository.class),
                mock(com.checkba.repository.UserRepository.class));
        ProjectAiMessage first = new ProjectAiMessage();
        first.setUserId(7L);
        when(repository.findFirstByConversationId("conv-old")).thenReturn(Optional.of(first));

        assertTrue(enforcing.canUseConversation("conv-old", 7L),
                "历史会话（登记已随进程重启丢失）必须仍可被归属者使用");
        assertFalse(enforcing.canUseConversation("conv-old", 8L));
    }

    @Test
    void localMode下恒不强制签发_桌面自造ID流程不变() {
        ProjectAiMessageService localMode = new ProjectAiMessageService(
                repository, new com.checkba.service.ai.ConversationIssuanceService(true, true),
                mock(com.checkba.repository.AgentRunRecordRepository.class),
                mock(com.checkba.repository.UserRepository.class));
        when(repository.findFirstByConversationId("conv-1754400000000")).thenReturn(Optional.empty());

        assertTrue(localMode.canUseConversation("conv-1754400000000", 7L),
                "local-mode（单机免登、回环监听）不强制签发，前端自造 ID 照常可用");
    }

    // ---- 会话置顶（dev-board#796）----

    /** 仓储汇总行：[conversationId, updatedAt, lastContent, title, firstUserMessage, sourceChannel, pinned] */
    /** 列序与 findConversationSummaries 一致；末列是分叉出身（dev-board#779 K18），本组用例用不到。 */
    private Object[] summaryRow(String conversationId, String title, Object pinned) {
        return new Object[]{conversationId, java.time.LocalDateTime.now(), "AI 的回复正文",
                title, "用户的第一句话", null, pinned, null};
    }

    // ---- C34 recovery title (dev-board#1868, lane Q 0.91.1 sheet) ----
    // A conversation without an LLM title fell back to the LAST message, which after a crash recovery is the
    // interrupted answer ending in 「> **[进程中断]** …」, so the list showed raw asterisks and the marker.

    private Object[] untitled(String conversationId, String lastContent, String firstUser) {
        return new Object[]{conversationId, java.time.LocalDateTime.now(), lastContent, null, firstUser, null, null, null};
    }

    @Test
    void 没有生成标题时用律师自己问的那句话起名_不用AI那条被中断的回答() {
        when(repository.findConversationSummaries(1L, 2L)).thenReturn(List.<Object[]>of(untitled("conv-cut",
                "> **[Process interrupted]** The app was closed while this task was running. Click Resume below to pick it up again.",
                "<p>Write a detailed memo on the supplier agreement</p>")));
        Object title = service.listConversations(1L, 2L).get(0).get("title");
        assertEquals("Write a detailed memo on the supplier agreement", title);
    }

    @Test
    void 连用户那句也没有时_AI正文起名也去掉中断标记与markdown() {
        when(repository.findConversationSummaries(1L, 2L)).thenReturn(List.<Object[]>of(untitled("conv-cut2",
                "> **[进程中断]** 任务执行中应用被关闭，点击下方「继续执行」可接着执行。\n\n**备忘录**：供应商协议的主要风险", "")));
        String title = String.valueOf(service.listConversations(1L, 2L).get(0).get("title"));
        assertFalse(title.contains("*"), title);
        assertFalse(title.contains("进程中断") || title.contains("Process interrupted"), title);
        assertFalse(title.startsWith(">"), title);
    }

    @Test
    void 繁体界面落下的中断标记也不进标题_审查2317() {
        // zh-TW 落库的是转换后的繁体标记（LangText.of → ZhHantConverter），标题清理要认得
        when(repository.findConversationSummaries(1L, 2L)).thenReturn(List.<Object[]>of(untitled("conv-cut-hant",
                "> **[進程中斷]** 任務執行中應用被關閉，點擊下方「繼續執行」可接著執行。\n\n**備忘錄**：供應商協議的主要風險\n\n[已中斷]\n\n[生成出錯，已中斷]", "")));
        String title = String.valueOf(service.listConversations(1L, 2L).get(0).get("title"));
        assertFalse(title.contains("進程中斷") || title.contains("已中斷") || title.contains("出錯"), title);
        assertFalse(title.contains("*") || title.startsWith(">"), title);
        assertTrue(title.contains("備忘錄"), title);
    }

    @Test
    void 置顶的会话排在最前_组内仍按仓储给的最后活跃时间倒序() {
        when(repository.findConversationSummaries(1L, 2L)).thenReturn(List.of(
                summaryRow("conv-new", "最近聊的", null),
                summaryRow("conv-pinned-a", "钉住的甲", Boolean.TRUE),
                summaryRow("conv-old", "更早的", Boolean.FALSE),
                summaryRow("conv-pinned-b", "钉住的乙", Boolean.TRUE)));

        List<java.util.Map<String, Object>> list = service.listConversations(1L, 2L);

        assertEquals(List.of("conv-pinned-a", "conv-pinned-b", "conv-new", "conv-old"),
                list.stream().map(m -> m.get("conversationId")).toList(),
                "置顶项在前；两组内部保持仓储原序（稳定排序）");
        assertEquals(true, list.get(0).get("pinned"));
        assertEquals(false, list.get(2).get("pinned"));
    }

    /**
     * JPQL 标量子查询的返回类型按方言而异（H2 回 Boolean，部分 MySQL 驱动把 BIT(1) 回成 Number）。
     * 按 Boolean 强转会在某一端静默失败——表现是「置顶点了没反应」，而没有任何地方报错。
     */
    @Test
    void 置顶标记同时认Boolean与数字_方言差异不会让置顶静默失效() {
        when(repository.findConversationSummaries(1L, 2L)).thenReturn(List.of(
                summaryRow("conv-bit", "MySQL 的 BIT(1)", 1),
                summaryRow("conv-zero", "数字 0 = 未置顶", 0),
                summaryRow("conv-bool", "H2 的 Boolean", Boolean.TRUE)));

        List<java.util.Map<String, Object>> list = service.listConversations(1L, 2L);

        assertEquals(List.of("conv-bit", "conv-bool", "conv-zero"),
                list.stream().map(m -> m.get("conversationId")).toList());
        assertEquals(false, list.get(2).get("pinned"));
    }

    @Test
    void 置顶写在会话首条消息上_与标题同一存储位() {
        ProjectAiMessage first = new ProjectAiMessage();
        when(repository.findFirstByConversationId("conv-1")).thenReturn(Optional.of(first));

        service.updateConversationPinned("conv-1", true);
        assertEquals(Boolean.TRUE, first.getConversationPinned());
        assertTrue(service.isConversationPinned("conv-1"));

        service.updateConversationPinned("conv-1", false);
        assertEquals(Boolean.FALSE, first.getConversationPinned());
        assertFalse(service.isConversationPinned("conv-1"));
    }

    @Test
    void 还没有任何消息的会话置顶是空操作_不抛异常() {
        when(repository.findFirstByConversationId("conv-empty")).thenReturn(Optional.empty());

        service.updateConversationPinned("conv-empty", true);

        assertFalse(service.isConversationPinned("conv-empty"));
        verify(repository, never()).save(any(ProjectAiMessage.class));
    }
}
