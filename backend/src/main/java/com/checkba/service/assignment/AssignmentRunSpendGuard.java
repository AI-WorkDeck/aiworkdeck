// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import com.checkba.model.entity.AssistantAssignment;
import com.checkba.model.entity.AssistantAssignmentRun;
import com.checkba.repository.AssistantAssignmentRepository;
import com.checkba.repository.AssistantAssignmentRunRepository;
import com.checkba.service.ai.AssignmentSpendGuard;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;

/**
 * 交办运行中途的花费闸（dev-board#2509），编排器每一轮发请求之前问：
 * <ol>
 *   <li>第二级（先判）：本月其他运行已花 + 这次已花 ≥ 月上限，或再加上即将发出的这次请求的输入 ≥ 月上限 → STOP，不发请求；</li>
 *   <li>第一级：这次已花 ≥ 单次上限（{@link AssignmentCost#runCeilingMicros}）→ STOP_READING，不再读文件，用已读的写完。</li>
 * </ol>
 * 算不出（模型不在价目表、折不成上限币种）按 STOP：不能确认没超就不再花。
 */
@Component
@Slf4j
public class AssignmentRunSpendGuard implements AssignmentSpendGuard {

    private final AssistantAssignmentRunRepository runs;
    private final AssistantAssignmentRepository assignments;
    private final AssignmentCost cost;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public AssignmentRunSpendGuard(AssistantAssignmentRunRepository runs, AssistantAssignmentRepository assignments, AssignmentCost cost) {
        this(runs, assignments, cost, Clock.systemDefaultZone());
    }

    AssignmentRunSpendGuard(AssistantAssignmentRunRepository runs, AssistantAssignmentRepository assignments, AssignmentCost cost, Clock clock) {
        this.runs = runs;
        this.assignments = assignments;
        this.cost = cost;
        this.clock = clock;
    }

    @Override
    public Verdict check(String conversationId, long nextPromptTokens, long nextOutputTokens, String modelId) {
        return check(conversationId, nextPromptTokens, nextOutputTokens, modelId, false);
    }

    @Override
    public Verdict check(String conversationId, long nextPromptTokens, long nextOutputTokens, String modelId, boolean reserveDraft) {
        AssistantAssignmentRun r = conversationId == null ? null : runs.findFirstByConversationIdOrderByIdDesc(conversationId).orElse(null);
        if (r == null) return Verdict.GO;
        // 不经 AWD 账户的运行（本机模型、自带密钥）不算进月上限：不判花费（复审 17 R17-1），只剩轮数兜底
        if (!AssignmentCost.platformDispatch(r)) return Verdict.GO;
        AssistantAssignment a = assignments.findById(r.getAssignmentId()).orElse(null);
        if (a == null || a.getCapCents() == null) return Verdict.GO;
        String currency = a.getCapCurrency() == null ? "USD" : a.getCapCurrency();
        BigDecimal cap = BigDecimal.valueOf(a.getCapCents()).multiply(BigDecimal.valueOf(10_000));
        BigDecimal spent = cost.runSpentMicros(r, currency);
        BigDecimal next = cost.nextRequestMicros(nextPromptTokens, nextOutputTokens, modelId, currency);
        if (spent == null || next == null) {
            log.warn("[Assignment] run {} spend cannot be worked out; stopping before another request", r.getId());
            return Verdict.STOP;
        }
        BigDecimal others = cost.monthOthersMicros(a, LocalDateTime.now(clock), r.getId());
        BigDecimal month = others.add(spent);
        if (month.compareTo(cap) >= 0 || month.add(next).compareTo(cap) > 0) {
            log.info("[Assignment] run {} stops: month {} + next {} against cap {} (micros)", r.getId(), month, next, cap);
            return Verdict.STOP;
        }
        // 单次上限：五分之一月上限（有下限），但本月剩得不多时不超过剩下的一半（复审 17 F17-2）——
        // 宁可在一半处收起读取、写出一份草稿，也不在月上限处什么都没留下就停
        BigDecimal ceiling = AssignmentCost.runCeilingMicros(a).min(cap.subtract(others).max(BigDecimal.ZERO)
                .divide(BigDecimal.valueOf(2), 0, java.math.RoundingMode.FLOOR));
        // 这次已花再加上下一次请求就会到：现在就收起读取（复审 17 R17-2 B），这一次请求就是写稿的那一轮
        // 第一轮（还没花钱、什么都没读）不收起读取：一份什么都没读的草稿没有用，只受第二级管
        // 还要留一轮写稿时（G3，实测：写稿那一轮带着全部上下文，花费是读取那几轮的十倍）按两倍判：
        // 这一轮之后的写稿轮装不下，就让这一轮直接写稿
        BigDecimal planned = reserveDraft ? next.multiply(BigDecimal.valueOf(2)) : next;
        if (spent.signum() > 0 && spent.add(planned).compareTo(ceiling) >= 0) return Verdict.STOP_READING;
        return Verdict.GO;
    }
}
