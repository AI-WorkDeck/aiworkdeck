// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.service.UserActivityLogService;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;

@RestController
@RequestMapping("/api/activity")
@RequiredArgsConstructor
public class ActivityLogController {

    private final UserActivityLogService userActivityLogService;
    private final com.checkba.service.activity.WorklogSummaryService worklogSummaryService;
    private final com.checkba.service.ProjectMemberService projectMemberService;
    private final com.checkba.repository.UserRepository userRepository;

    @org.springframework.beans.factory.annotation.Value("${security.local-mode:false}")
    private boolean localMode;

    // X-Session-Id 一律 required=false：local-mode 免登请求不带 header，required
    // 会在进 controller 前被 Spring 以 MissingRequestHeaderException 500 掉；
    // 身份判定统一交给 getUserIdFromSession（server 模式 null header 仍按未登录拒绝）。
    @PostMapping("/log")
    public Map<String, Object> logActivity(
            @RequestBody LogRequest request,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new IllegalArgumentException("未登录");
        }

        // 客户成员不记录工作时长，带了项目编号的只收本人能读的项目：照常回成功，不落库。
        // 其他动作类型（内容安全审计、ai_tool 等）由服务端直接写 UserActivityLogService，从这里进来的不落库。
        if (isReportedByClientApps(request.getActionType()) && !isClient(request.getProjectId(), userId)
                && canReportFor(request.getProjectId(), userId)) {
            userActivityLogService.logActivity(
                    userId,
                    request.getActionType(),
                    request.getTargetId(),
                    request.getTargetName(),
                    request.getDuration(),
                    request.getMetaInfo(),
                    request.getProjectId()
            );
        }

        Map<String, Object> result = new HashMap<>();
        result.put("code", 0);
        result.put("message", "Logged");
        return result;
    }

    /** 前端 activityTracker 只上报这两种会话；更早版本的 WORK 整段计时已停用，不再收。 */
    private static boolean isReportedByClientApps(String actionType) {
        return "OPEN_FILE".equals(actionType) || "OPEN_URL".equals(actionType);
    }

    /** 没带项目编号的照收；桌面端只有本机用户一个人，不看项目成员。 */
    private boolean canReportFor(Long projectId, Long userId) {
        return localMode || projectId == null || projectMemberService.hasReadPermission(projectId, userId);
    }

    /** 账号角色是客户（不论带不带项目编号），或在上报的项目里是客户成员。 */
    private boolean isClient(Long projectId, Long userId) {
        boolean clientAccount = userRepository.findById(userId)
                .map(user -> "CLIENT".equalsIgnoreCase(user.getRole())).orElse(false);
        return clientAccount || (projectId != null && projectMemberService.isClient(projectId, userId));
    }

    // from/to：yyyy-MM-dd，可选（dev-board#1713）。都不传时与旧版一致：最近 500 条。
    @GetMapping("/history")
    public Map<String, Object> getActivityHistory(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId,
            @RequestParam(value = "from", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(value = "to", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new IllegalArgumentException("未登录");
        }

        var page = userActivityLogService.getUserLogs(userId, from, to);

        Map<String, Object> result = new HashMap<>();
        result.put("code", 0);
        result.put("data", page.logs());
        result.put("truncated", page.truncated());
        return result;
    }

    /**
     * 本人在某项目上的工作记录汇总（按月、按类别的小时数与用时最多的文件）。插件经 worklog_read 权限的
     * services.request('worklog','summary') 调到这里；只回调用人自己的记录。
     */
    @GetMapping("/project-summary")
    public Map<String, Object> projectSummary(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId,
            @RequestParam("projectId") Long projectId) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new IllegalArgumentException(com.checkba.service.LangText.of("未登录", "Not signed in"));
        }
        Map<String, Object> result = new HashMap<>();
        result.put("code", 0);
        result.put("data", worklogSummaryService.summarize(userId, projectId));
        return result;
    }

    static class LogRequest {
        private String actionType;
        private Long targetId;
        private String targetName;
        private Long duration;
        private String metaInfo;
        private Long projectId;

        public String getActionType() { return actionType; }
        public void setActionType(String actionType) { this.actionType = actionType; }
        public Long getTargetId() { return targetId; }
        public void setTargetId(Long targetId) { this.targetId = targetId; }
        public String getTargetName() { return targetName; }
        public void setTargetName(String targetName) { this.targetName = targetName; }
        public Long getDuration() { return duration; }
        public void setDuration(Long duration) { this.duration = duration; }
        public String getMetaInfo() { return metaInfo; }
        public void setMetaInfo(String metaInfo) { this.metaInfo = metaInfo; }
        public Long getProjectId() { return projectId; }
        public void setProjectId(Long projectId) { this.projectId = projectId; }
    }
}
