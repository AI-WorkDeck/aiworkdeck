// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.memory;

import com.checkba.model.entity.MemoryEntry;
import com.checkba.model.entity.ProjectMember;
import com.checkba.model.entity.ProjectMemory;
import com.checkba.repository.MemoryEntryRepository;
import com.checkba.repository.ProjectAiMessageRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.ProjectMemberService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * 项目核心信息卡（{@link ProjectMemory}）给谁看哪几行：一个项目里只有本人时整张卡照旧；有别的成员时，每人只看到
 * 从自己的对话里来的那几行。卡上没有记来源，来源用写进卡的那条项目记忆（{@link MemoryEntry#getConversationId()}）
 * 和对话的发起人认；对不上来源的行不给。
 */
@Component
@RequiredArgsConstructor
public class ProjectFactAccess {

    private final ProjectRepository projects;
    private final ProjectMemberService members;
    private final MemoryEntryRepository entries;
    private final ProjectAiMessageRepository messages;

    /** viewer 能看到的那份卡。只有本人一个成员时原样返回；否则返回新对象，只留来源是本人对话的行。 */
    public ProjectMemory forViewer(ProjectMemory pm, Long viewerId) {
        if (pm == null || pm.getProjectId() == null) return pm;
        if (onlyMember(pm.getProjectId(), viewerId)) return pm;
        return ownLines(pm, entries.findProjectLevel(pm.getProjectId()), ownConversation(pm.getProjectId(), viewerId));
    }

    /** 项目里只有 viewer 一个人：负责人是本人，成员表里也没有别人。 */
    public boolean onlyMember(Long projectId, Long viewerId) {
        if (projectId == null || viewerId == null) return false;
        Long owner = projects.findById(projectId).map(com.checkba.model.entity.Project::getUserId).orElse(null);
        if (!viewerId.equals(owner)) return false;
        List<ProjectMember> list = members.getProjectMembers(projectId);
        return list == null || list.stream().allMatch(m -> m == null || viewerId.equals(m.getUserId()));
    }

    private Predicate<String> ownConversation(Long projectId, Long viewerId) {
        Map<String, Boolean> seen = new HashMap<>();
        return conversationId -> conversationId != null && viewerId != null && seen.computeIfAbsent(conversationId,
                id -> messages.findFirstByConversationId(id)
                        .map(m -> viewerId.equals(m.getUserId()) && projectId.equals(m.getProjectId()))
                        .orElse(false));
    }

    /** 只留有一条现存项目记忆写着同样内容、且那条记忆来自 own 认可的对话的行。 */
    static ProjectMemory ownLines(ProjectMemory pm, List<MemoryEntry> living, Predicate<String> own) {
        List<MemoryEntry> mine = living.stream().filter(e -> own.test(e.getConversationId())).toList();
        ProjectMemory out = ProjectMemory.builder().id(pm.getId()).projectId(pm.getProjectId())
                .createdAt(pm.getCreatedAt()).updatedAt(pm.getUpdatedAt()).build();
        out.setProjectName(scalar(pm.getProjectName(), "projectname", mine));
        out.setProjectType(scalar(pm.getProjectType(), "projecttype", mine));
        out.setListedCompany(scalar(pm.getListedCompany(), "listedcompany", mine));
        out.setTargetCompany(scalar(pm.getTargetCompany(), "targetcompany", mine));
        out.setTransactionStructure(scalar(pm.getTransactionStructure(), "transactionstructure", mine));
        if (pm.getTransactionAmount() != null && mine.stream().anyMatch(e -> "transactionamount".equals(scalarField(CoreCard.key(e)))
                && sameAmount(pm.getTransactionAmount(), CoreCard.value(e)))) {
            out.setTransactionAmount(pm.getTransactionAmount());
        }
        out.setKeyVariables(keptPairs(pm.getKeyVariables(), mine));
        out.setKeyDates(keptPairs(pm.getKeyDates(), mine));
        if (pm.getCheckConclusions() != null) {
            out.setCheckConclusions(new ArrayList<>(pm.getCheckConclusions().stream().filter(c -> c != null
                    && mine.stream().anyMatch(e -> CoreCard.key(e).equals(c.get("topic")) && CoreCard.value(e).equals(c.get("conclusion"))))
                    .toList()));
        }
        if (pm.getLegalRefs() != null) {
            out.setLegalRefs(new ArrayList<>(pm.getLegalRefs().stream().filter(r -> r != null
                    && mine.stream().anyMatch(e -> CoreCard.ref(CoreCard.key(e), CoreCard.value(e)).equals(r))).toList()));
        }
        // 交易各方、关键变量之外的抽取结果没有来源可对：多人项目里不给
        return out;
    }

    /** 从 stored 上拿掉 shown 里的那些行（多人项目里「清理」只清本人看得到的）。返回有没有改。 */
    public static boolean takeOutShown(ProjectMemory stored, ProjectMemory shown) {
        boolean changed = false;
        if (shown.getProjectName() != null && shown.getProjectName().equals(stored.getProjectName())) { stored.setProjectName(null); changed = true; }
        if (shown.getProjectType() != null && shown.getProjectType().equals(stored.getProjectType())) { stored.setProjectType(null); changed = true; }
        if (shown.getListedCompany() != null && shown.getListedCompany().equals(stored.getListedCompany())) { stored.setListedCompany(null); changed = true; }
        if (shown.getTargetCompany() != null && shown.getTargetCompany().equals(stored.getTargetCompany())) { stored.setTargetCompany(null); changed = true; }
        if (shown.getTransactionStructure() != null && shown.getTransactionStructure().equals(stored.getTransactionStructure())) { stored.setTransactionStructure(null); changed = true; }
        if (shown.getTransactionAmount() != null && stored.getTransactionAmount() != null
                && shown.getTransactionAmount().compareTo(stored.getTransactionAmount()) == 0) { stored.setTransactionAmount(null); changed = true; }
        Map<String, String> vars = removePairs(stored.getKeyVariables(), shown.getKeyVariables());
        if (vars != null) { stored.setKeyVariables(vars); changed = true; }
        Map<String, String> dates = removePairs(stored.getKeyDates(), shown.getKeyDates());
        if (dates != null) { stored.setKeyDates(dates); changed = true; }
        if (stored.getCheckConclusions() != null && shown.getCheckConclusions() != null && !shown.getCheckConclusions().isEmpty()) {
            List<Map<String, String>> kept = new ArrayList<>(stored.getCheckConclusions());
            if (kept.removeIf(c -> c != null && shown.getCheckConclusions().stream().anyMatch(s -> Objects.equals(s.get("topic"), c.get("topic"))
                    && Objects.equals(s.get("conclusion"), c.get("conclusion"))))) {
                stored.setCheckConclusions(kept);
                changed = true;
            }
        }
        if (stored.getLegalRefs() != null && shown.getLegalRefs() != null && !shown.getLegalRefs().isEmpty()) {
            List<String> kept = new ArrayList<>(stored.getLegalRefs());
            if (kept.removeAll(shown.getLegalRefs())) {
                stored.setLegalRefs(kept);
                changed = true;
            }
        }
        return changed;
    }

    private static Map<String, String> removePairs(Map<String, String> stored, Map<String, String> shown) {
        if (stored == null || shown == null || shown.isEmpty()) return null;
        Map<String, String> kept = new LinkedHashMap<>(stored);
        boolean removed = kept.entrySet().removeIf(e -> e.getValue() != null && e.getValue().equals(shown.get(e.getKey())));
        return removed ? kept : null;
    }

    private static Map<String, String> keptPairs(Map<String, String> pairs, List<MemoryEntry> mine) {
        if (pairs == null) return null;
        Map<String, String> kept = new LinkedHashMap<>();
        pairs.forEach((k, v) -> {
            if (k != null && v != null && mine.stream().anyMatch(e -> CoreCard.key(e).equals(k) && CoreCard.value(e).equals(v))) {
                kept.put(k, v);
            }
        });
        return kept;
    }

    private static String scalar(String value, String field, List<MemoryEntry> mine) {
        if (value == null) return null;
        return mine.stream().anyMatch(e -> field.equals(scalarField(CoreCard.key(e))) && value.equals(CoreCard.value(e))) ? value : null;
    }

    private static boolean sameAmount(BigDecimal amount, String value) {
        try {
            String digits = value.replaceAll("[^\\d.]", "");
            return !digits.isBlank() && amount.compareTo(new BigDecimal(digits)) == 0;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /** 与 {@code MemoryManager#consolidateIntoProjectMemoryTx} 写这几栏时认的名称一致。 */
    static String scalarField(String key) {
        return switch (key.toLowerCase(Locale.ROOT).replaceAll("[\\s_\\-：:]", "")) {
            case "projectname", "项目名称", "项目名", "案件名称" -> "projectname";
            case "projecttype", "项目类型", "交易类型", "案件类型" -> "projecttype";
            case "listedcompany", "上市公司", "上市公司名称" -> "listedcompany";
            case "targetcompany", "标的公司", "目标公司", "标的企业" -> "targetcompany";
            case "transactionstructure", "交易结构", "交易方案" -> "transactionstructure";
            case "transactionamount", "交易金额", "交易对价", "标的金额" -> "transactionamount";
            default -> null;
        };
    }
}
