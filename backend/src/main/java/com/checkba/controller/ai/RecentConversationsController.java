// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller.ai;

import com.checkba.controller.AuthController;
import com.checkba.model.entity.Project;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.ProjectService;
import com.checkba.service.ai.AgentRunStateService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 左栏要的「每个案件最近几条对话」，一次取齐。
 *
 * <p>只有本人发起的对话；只含现在还能看的案件和本人自己的临时项目。助理的隐藏工作区不在内，
 * 以客户身份参加的案件也不在内（客户不使用工作台的 AI）。
 */
@RestController
@RequiredArgsConstructor
public class RecentConversationsController {

    /** 还没结束或没跑成的，条数再多也要带上，否则左栏不知道有事等着处理 */
    private static final Set<String> PRESSING = Set.of("RUNNING", "PAUSED", "AWAITING_APPROVAL", "AWAITING_INPUT", "ERROR", "INTERRUPTED");
    private static final int MAX_PER_PROJECT = 200;

    private final ProjectService projectService;
    private final ProjectMemberService projectMemberService;
    private final ProjectAiMessageService projectAiMessageService;
    private final AgentRunStateService agentRunStateService;

    @GetMapping("/api/ai/conversations/recent")
    public Map<Long, Map<String, Object>> recent(@RequestParam(defaultValue = "6") int limit,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) throw new IllegalArgumentException("请先登录");
        // 先去掉客户身份的案件再查对话，那些案件的内容一条也不取
        List<Long> projectIds = projectMemberService.withoutClientProjects(projectService.getTaskVisibleProjects(userId), userId)
                .stream().map(Project::getId).toList();
        Map<Long, Map<String, Object>> found = projectAiMessageService.listRecentConversations(projectIds, userId,
                Math.max(1, Math.min(limit, MAX_PER_PROJECT)), id -> PRESSING.contains(String.valueOf(agentRunStateService.statusName(id))));
        for (Map<String, Object> project : found.values()) {
            for (Map<String, Object> row : rows(project)) {
                row.put("runStatus", agentRunStateService.statusName(row.get("conversationId").toString()));
            }
        }
        return found;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rows(Map<String, Object> project) {
        return (List<Map<String, Object>>) project.get("conversations");
    }
}
