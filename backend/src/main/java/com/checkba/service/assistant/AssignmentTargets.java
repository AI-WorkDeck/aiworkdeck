// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assistant;

import cn.hutool.json.JSONUtil;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.UserAssistant;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.LangText;
import org.springframework.stereotype.Component;

/**
 * 一张交办落在哪个案件、归哪个助理（dev-board#2588 S2）。闸前校验、确认卡、工具执行、确认卡接口都用这一份判定。
 */
@Component
public class AssignmentTargets {

    /**
     * problem 非空 = 不能建（一句能让模型改参数的话）。fromAssistant：在助理对话里建的，归属就是这个助理；
     * 否则归属在建的时候由 {@link AssistantService#resolveForMatter} 定，这里的名字只供确认卡显示（还没有默认助理时为空）。
     */
    public record Target(Long projectId, String matterName, Long assistantId, String assistantName,
                         boolean fromAssistant, String problem) {}

    private final AssistantChatPolicy policy;
    private final AssistantService assistants;
    private final ProjectRepository projects;

    public AssignmentTargets(AssistantChatPolicy policy, AssistantService assistants, ProjectRepository projects) {
        this.policy = policy;
        this.assistants = assistants;
        this.projects = projects;
    }

    private com.checkba.service.ProjectMemberService members;

    @org.springframework.beans.factory.annotation.Autowired
    public void setMembers(com.checkba.service.ProjectMemberService members) {
        this.members = members;
    }

    /** 交办会往案件里存文件：对那个案件只读的人不能设。 */
    private boolean readOnly(Long projectId, Long userId) {
        return members != null && !members.hasWritePermission(projectId, userId);
    }

    private static Target readOnlyProblem() {
        return problem(LangText.of("你在这个案件里是只读，不能设交办。", "You have read-only access to this matter, so a standing instruction can't be set for it."));
    }

    public boolean assistantChat(Long projectId, Long userId) {
        return policy.assistantOf(projectId, userId).isPresent();
    }

    /** chatProjectId：对话所在项目（助理对话里是它的隐藏工作区）。 */
    public Target resolve(String argsJson, Long chatProjectId, Long userId) {
        Object raw = matterIdArg(argsJson);
        Long matterId = raw == null ? null : String.valueOf(raw).strip().matches("[1-9]\\d{0,17}")
                ? Long.valueOf(String.valueOf(raw).strip()) : Long.valueOf(-1);
        if (!policy.isAssistantWorkspace(chatProjectId)) {
            if (matterId != null && !matterId.equals(chatProjectId)) {
                return problem(LangText.of("案件对话里只能给当前案件设交办，不要填 matterId。",
                        "In a matter's chat, a standing instruction can only be set for that matter; leave matterId out."));
            }
            if (readOnly(chatProjectId, userId)) return readOnlyProblem();
            // 只读：出卡之前不建默认助理（律师可能点取消）
            UserAssistant a = assistants.findForMatter(userId, chatProjectId).orElse(null);
            return new Target(chatProjectId, nameOf(chatProjectId), a == null ? null : a.getId(), a == null ? null : AssistantTemplates.displayName(a), false, null);
        }
        UserAssistant a = policy.assistantOf(chatProjectId, userId).orElse(null);
        if (a == null) return problem(LangText.of("这个助理已经不在了。", "This assistant no longer exists."));
        if (matterId == null) {
            return problem(LangText.of("还没说清是哪个案件，请填 matterId；律师没说清时先问是哪个案件。",
                    "It does not say which matter yet; fill in matterId, and ask the lawyer which matter if that is unclear."));
        }
        if (!assistants.covers(a, matterId)) {
            return problem(LangText.of("这个案件不在你负责的范围里，不能为它设交办。",
                    "You don't look after that matter, so a standing instruction can't be set for it."));
        }
        if (readOnly(matterId, userId)) return readOnlyProblem();
        return new Target(matterId, nameOf(matterId), a.getId(), AssistantTemplates.displayName(a), true, null);
    }

    private String nameOf(Long projectId) {
        return projects.findById(projectId).map(Project::getName).orElse(null);
    }

    private static Target problem(String text) {
        return new Target(null, null, null, null, false, text);
    }

    private static Object matterIdArg(String argsJson) {
        try {
            Object v = argsJson == null || argsJson.isBlank() ? null : JSONUtil.parseObj(argsJson).get("matterId");
            return v == null || v instanceof cn.hutool.json.JSONNull || String.valueOf(v).isBlank() ? null : v;
        } catch (RuntimeException notJson) {
            return null;
        }
    }
}
