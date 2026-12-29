// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.model.entity.ProjectAiMessage;
import com.checkba.repository.ProjectAiMessageRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * 插件对话镜像导入 + fork-from-here（dev-board#298）。
 *
 * 导入三不变式：幂等（sourceMessageId 撞上走更新不插行）、脏数据拒收（空白 content /
 * 坏 role——langchain4j 对空白消息抛异常，历史上能报废整条会话）、createdAt 严格递增
 * （历史回放只按 created_at ASC、无 id tiebreaker，同刻多条顺序未定义）。
 */
class ProjectAiMessageImportForkTest {

    private ProjectAiMessageRepository repository;
    private ProjectAiMessageService service;
    private final List<ProjectAiMessage> rows = new ArrayList<>();

    @BeforeEach
    void setUp() {
        repository = mock(ProjectAiMessageRepository.class);
        service = new ProjectAiMessageService(repository,
                new com.checkba.service.ai.ConversationIssuanceService(false, false),
                mock(com.checkba.repository.AgentRunRecordRepository.class),
                mock(com.checkba.repository.UserRepository.class));
        rows.clear();
        AtomicLong idGen = new AtomicLong(0);
        when(repository.save(any(ProjectAiMessage.class))).thenAnswer(inv -> {
            ProjectAiMessage msg = inv.getArgument(0);
            if (msg.getId() == null) {
                msg.setId(idGen.incrementAndGet());
                rows.add(msg);
            }
            return msg;
        });
        when(repository.findByConversationIdAndSourceMessageId(anyString(), any())).thenAnswer(inv ->
                rows.stream().filter(m -> inv.getArgument(0).equals(m.getConversationId())
                        && inv.getArgument(1).equals(m.getSourceMessageId())).findFirst());
        when(repository.maxCreatedAtByConversationId(anyString())).thenAnswer(inv ->
                rows.stream().filter(m -> inv.getArgument(0).equals(m.getConversationId()))
                        .map(ProjectAiMessage::getCreatedAt)
                        .max(Comparator.naturalOrder()).orElse(null));
        when(repository.findByConversationIdOrderByCreatedAtAsc(anyString())).thenAnswer(inv ->
                rows.stream().filter(m -> inv.getArgument(0).equals(m.getConversationId()))
                        .sorted(Comparator.comparing(ProjectAiMessage::getCreatedAt))
                        .collect(java.util.stream.Collectors.toList()));
    }

    @Test
    @DisplayName("导入幂等：同一 sourceMessageId 重复投递走更新，不插重复行")
    void importIsIdempotentBySourceMessageId() {
        LocalDateTime ts = LocalDateTime.of(2026, 8, 30, 10, 0, 0);
        service.importExternalMessage(1L, 9L, "conv-x-abc", "USER", "第一版", null, "office-word", 11L, ts);
        service.importExternalMessage(1L, 9L, "conv-x-abc", "USER", "第二版", null, "office-word", 11L, ts);
        assertEquals(1, rows.size());
        assertEquals("第二版", rows.get(0).getContent());
        assertEquals("office-word", rows.get(0).getSourceChannel());
    }

    @Test
    @DisplayName("空白 content 与坏 role 拒收（返回 null、不落行）")
    void blankContentAndBadRoleAreRejected() {
        assertNull(service.importExternalMessage(1L, 9L, "conv-x", "USER", "   ", null, "office-word", 1L,
                LocalDateTime.now()));
        assertNull(service.importExternalMessage(1L, 9L, "conv-x", "SYSTEM", "内容", null, "office-word", 2L,
                LocalDateTime.now()));
        assertTrue(rows.isEmpty());
    }

    @Test
    @DisplayName("createdAt 严格递增：不晚于同会话现存最大时间戳的导入行被钳到 max+1ms")
    void createdAtIsClampedStrictlyIncreasing() {
        LocalDateTime ts = LocalDateTime.of(2026, 8, 30, 10, 0, 0);
        service.importExternalMessage(1L, 9L, "conv-x", "USER", "问", null, "office-word", 1L, ts);
        service.importExternalMessage(1L, 9L, "conv-x", "ASSISTANT", "答", null, "office-word", 2L, ts);
        assertEquals(2, rows.size());
        assertTrue(rows.get(1).getCreatedAt().isAfter(rows.get(0).getCreatedAt()),
                "同刻投递的第二条必须被钳到严格更晚，否则回放顺序未定义");
    }

    @Test
    @DisplayName("镜像判定：首条消息带 sourceChannel 即只读镜像；本地会话与分叉产物不是")
    void mirroredConversationIsDetectedByFirstMessage() {
        when(repository.findFirstByConversationId(anyString())).thenAnswer(inv ->
                rows.stream().filter(m -> inv.getArgument(0).equals(m.getConversationId()))
                        .min(Comparator.comparing(ProjectAiMessage::getCreatedAt)));
        service.importExternalMessage(1L, 9L, "conv-m", "USER", "问", null, "office-word", 1L,
                LocalDateTime.of(2026, 8, 30, 10, 0, 0));
        assertTrue(service.isMirroredConversation("conv-m"));
        String forked = service.forkConversation("conv-m", 9L);
        assertFalse(service.isMirroredConversation(forked), "分叉产物是普通本地会话，必须可写");
        assertFalse(service.isMirroredConversation("conv-nonexistent"));
    }

    @Test
    @DisplayName("fork：整条会话复制成新本地会话——标题带分支后缀、来源字段清空、原始时间保留")
    void forkCopiesConversationAsPlainLocal() {
        LocalDateTime ts = LocalDateTime.of(2026, 8, 30, 10, 0, 0);
        service.importExternalMessage(1L, 9L, "conv-x", "USER", "问", null, "wps-word", 1L, ts);
        service.importExternalMessage(1L, 9L, "conv-x", "ASSISTANT", "答", null, "wps-word", 2L, ts.plusSeconds(5));
        rows.get(0).setConversationTitle("合同审查");

        String forked = service.forkConversation("conv-x", 33L);

        assertTrue(forked.startsWith("conv-"));
        assertNotEquals("conv-x", forked);
        List<ProjectAiMessage> copies = rows.stream()
                .filter(m -> forked.equals(m.getConversationId())).toList();
        assertEquals(2, copies.size());
        assertEquals("合同审查（分支）", copies.get(0).getConversationTitle());
        assertNull(copies.get(0).getSourceChannel(), "分叉出来的是普通本地会话，不再是镜像");
        assertNull(copies.get(0).getSourceMessageId());
        assertEquals(33L, copies.get(0).getUserId(), "归属改成发起 fork 的用户，否则历史列表里看不见");
        assertEquals(ts, copies.get(0).getCreatedAt(), "原始时间保留，回放顺序不变");
    }

    @Test
    @DisplayName("金额提醒随镜像导入、更新和分叉走，始终不在正文里（dev-board#2810）")
    void theAmountNoteTravelsWithImportAndFork() {
        LocalDateTime ts = LocalDateTime.of(2026, 8, 30, 10, 0, 0);
        service.importExternalMessage(1L, 9L, "conv-x", "ASSISTANT", "违约金2,265元", null, "office-word", 1L, ts, "请核对");
        assertEquals("请核对", rows.get(0).getAmountNote());
        rows.get(0).setAnsweredModel("Kimi K3");rows.get(0).setAigcLabel("{\"AIGC\":{}}");
        String forked = service.forkConversation("conv-x", 9L);
        ProjectAiMessage copy = rows.stream().filter(m -> forked.equals(m.getConversationId())).findFirst().orElseThrow();
        assertEquals("请核对", copy.getAmountNote());
        assertEquals("Kimi K3", copy.getAnsweredModel(), "回答是哪个模型写的随分叉走");
        assertEquals("{\"AIGC\":{}}", copy.getAigcLabel(), "生成合成标识随分叉走（dev-board#3046）");
        assertEquals("违约金2,265元", copy.getContent());
        service.importExternalMessage(1L, 9L, "conv-x", "ASSISTANT", "改写", null, "office-word", 1L, ts, null);
        assertNull(rows.get(0).getAmountNote());
    }

    /** dev-board#3009: once a note from a folder closed to cloud AI came in, what follows and what is copied stays marked. */
    @Test
    void theLocalAiMarkIsCarriedByLaterMessagesAndByBranches() {
        when(repository.existsByConversationIdAndLocalOnlyTrue(anyString())).thenAnswer(inv -> rows.stream()
                .anyMatch(m -> inv.getArgument(0).equals(m.getConversationId()) && Boolean.TRUE.equals(m.getLocalOnly())));
        when(repository.findById(any())).thenAnswer(inv -> rows.stream().filter(m -> m.getId().equals(inv.getArgument(0))).findFirst());
        when(repository.markLocalOnly(any())).thenAnswer(inv -> (int) rows.stream()
                .filter(m -> m.getId().equals(inv.getArgument(0))).peek(m -> m.setLocalOnly(true)).count());
        LocalDateTime ts = LocalDateTime.of(2026, 12, 28, 10, 0, 0);
        service.importExternalMessage(1L, 9L, "conv-l", "USER", "before", null, "office-word", 1L, ts);
        service.importExternalMessage(1L, 9L, "conv-l", "USER", "asks", null, "office-word", 2L, ts.plusSeconds(1));
        assertFalse(service.localOnly("conv-l"));
        assertFalse(service.localOnly(null));

        service.markLocalOnly(rows.get(1).getId());
        service.importExternalMessage(1L, 9L, "conv-l", "ASSISTANT", "answers", null, "office-word", 3L, ts.plusSeconds(2));
        assertTrue(service.localOnly("conv-l"));
        assertEquals(Boolean.TRUE, rows.get(2).getLocalOnly());

        assertTrue(service.localOnly(service.forkConversation("conv-l", 9L)));
        String earlier = service.forkConversation("conv-l", 9L, "", "conv-l", rows.get(0).getId(), rows.get(0).getId());
        assertFalse(service.localOnly(earlier), "a branch from before the note is an ordinary conversation");
        assertThrows(java.util.NoSuchElementException.class, () -> service.markLocalOnly(999L), "a mark that cannot be kept is not passed over");
    }
}
