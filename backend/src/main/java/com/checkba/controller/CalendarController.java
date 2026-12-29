// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.model.entity.Project;
import com.checkba.service.ProjectService;
import com.checkba.service.task.ProjectTaskService;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 全局日历页数据源（dev-board #49，spec：
 * docs/superpowers/specs/2026-08-20-calendar-view-design.md）。
 *
 * GET /api/calendar?from=&to= → 当前用户可见的全部项目的任务聚合，不新建表。
 * 「用户可见项目」用 ProjectService.getTaskVisibleProjects：与 /api/projects/my 同一套判定
 * （创建的项目 ∪ 成员项目），另加本人的临时项目与独立文件工作区——它们不进项目列表，
 * 但里面的事项要在日程、待办与提醒里出现。
 */
@RestController
@RequestMapping("/api/calendar")
public class CalendarController {

    private final ProjectService projectService;
    private final ProjectTaskService taskService;

    public CalendarController(ProjectService projectService, ProjectTaskService taskService) {
        this.projectService = projectService;
        this.taskService = taskService;
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> list(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) throw new IllegalArgumentException("未登录");

        List<Map<String, Object>> tasks = taskService.listForUser(userId, from, to);
        return ok(Map.of("tasks", tasks));
    }

    /**
     * 事项概览计数（dev-board#895）：{overdue, today, week, nextDue}，范围同 GET /api/calendar
     * （当前用户可见的全部项目），只算 OPEN；nextDue 补 projectName，与列表口径一致。
     * 给项目列表页概览条与日程徽标用。
     */
    @GetMapping("/summary")
    public ResponseEntity<Map<String, Object>> summary(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) throw new IllegalArgumentException("未登录");

        Map<Long, String> projectNames = new HashMap<>();
        for (Project p : projectService.getTaskVisibleProjects(userId)) {
            projectNames.put(p.getId(), p.getName());
        }
        Map<String, Object> summary = taskService.summarize(userId, List.copyOf(projectNames.keySet()));
        Object next = summary.get("nextDue");
        if (next instanceof Map<?, ?>) {
            @SuppressWarnings("unchecked")
            Map<String, Object> nextDue = (Map<String, Object>) next;
            nextDue.put("projectName", projectNames.get(nextDue.get("projectId")));
        }
        return ResponseEntity.ok(Map.of("code", 0, "data", summary));
    }

    private ResponseEntity<Map<String, Object>> ok(Map<String, Object> data) {
        return ResponseEntity.ok(Map.of("code", 0, "data", data));
    }
}
