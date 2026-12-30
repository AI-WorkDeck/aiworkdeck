// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.UserActivityLog;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserActivityLogRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class UserActivityLogService {

    /** 用户活动保留 180 天；内容安全检查记录的期限可配置，由 {@link SafetyRecordRetention} 清理。 */
    public static final long RETENTION_DAYS = 180;

    /** 不带日期范围时的老上限（与 findTop500 一致）。 */
    static final int LEGACY_MAX_ROWS = 500;

    /**
     * 带日期范围时的单次上限（dev-board#1713）：工作记录默认查本月，一个月几千条是常态，
     * 500 条会把月初的记录静默截掉。仍然封顶，防止一次拉回半年全量；超出时 truncated=true，前端提示。
     */
    static final int RANGE_MAX_ROWS = 5000;

    /** 工作记录查询结果：logs 已按时间倒序；truncated 表示还有更早的记录没返回。 */
    public record LogPage(List<UserActivityLog> logs, boolean truncated) {}

    /** 工具调用记录：AI、MCP 与插件界面的工具调用（ToolRegistry、LocalMcpServerTools 写入）。 */
    private static final String TOOL_CALL = "ai_tool";

    /** 本服务器要不要写工具调用记录；只管这一类，关掉时其余类型照常写。 */
    @Value("${tool-call-records.enabled:true}")
    private boolean toolCallRecords = true;

    private final UserActivityLogRepository repository;
    private final ProjectRepository projectRepository;
    private final ProjectMemberService projectMemberService;

    @Value("${security.local-mode:false}")
    private boolean localMode;

    @jakarta.annotation.PostConstruct
    void announce() {
        log.info("工具调用记录：{}", toolCallRecords ? "写入" : "不写入");
    }

    /** Server-observed network metadata plus the client User-Agent; never includes request content. */
    public record RequestMetadata(String sourceAddress, Integer sourcePort, String deviceCharacteristics) {}

    public void logActivity(Long userId, String actionType, Long targetId, String targetName, Long duration, String metaInfo, Long projectId) {
        logActivity(userId, actionType, targetId, targetName, duration, metaInfo, projectId, null);
    }

    public void logActivity(Long userId, String actionType, Long targetId, String targetName, Long duration,
                            String metaInfo, Long projectId, RequestMetadata request) {
        if (!toolCallRecords && TOOL_CALL.equals(actionType)) return;
        UserActivityLog log = new UserActivityLog();
        log.setUserId(userId);
        log.setActionType(actionType);
        log.setTargetId(targetId);
        log.setTargetName(targetName);
        log.setDuration(duration);
        log.setMetaInfo(metaInfo);
        log.setProjectId(projectId);
        if (request != null) {
            log.setSourceAddress(trim(request.sourceAddress(), 128));
            log.setSourcePort(request.sourcePort());
            log.setDeviceCharacteristics(trim(request.deviceCharacteristics(), 512));
        }
        repository.save(log);
    }

    private static String trim(String value, int max) {
        if (value == null) return null;
        String cleaned = value.replaceAll("[\\p{Cntrl}]", " ").trim();
        return cleaned.length() > max ? cleaned.substring(0, max) : cleaned;
    }

    public List<UserActivityLog> getUserLogs(Long userId) {
        return fillProjectNames(userId, repository.findTop500ByUserIdOrderByTimestampDesc(userId));
    }

    /**
     * from/to 是闭区间的日期（按服务器本地时区，to 当天整天都算）；两个都不传时退回最近 500 条。
     * 只传一头时另一头不设限。
     */
    public LogPage getUserLogs(Long userId, LocalDate from, LocalDate to) {
        if (from == null && to == null) {
            List<UserActivityLog> logs = getUserLogs(userId);
            return new LogPage(logs, logs.size() >= LEGACY_MAX_ROWS);
        }
        LocalDateTime start = from != null ? from.atStartOfDay() : LocalDateTime.of(1970, 1, 1, 0, 0);
        LocalDateTime end = to != null ? to.plusDays(1).atStartOfDay() : LocalDateTime.now().plusYears(100);
        List<UserActivityLog> rows = repository.findByUserIdAndTimestampGreaterThanEqualAndTimestampLessThanOrderByTimestampDesc(
                userId, start, end, PageRequest.of(0, RANGE_MAX_ROWS + 1));
        boolean truncated = rows.size() > RANGE_MAX_ROWS;
        List<UserActivityLog> logs = truncated ? rows.subList(0, RANGE_MAX_ROWS) : rows;
        return new LogPage(fillProjectNames(userId, logs), truncated);
    }

    // 按 projectId 批量补 projectName（一次 IN 查询，不逐条查）；查不到的（项目已删除）、本人现在读不到的
    // 与老数据没有 projectId 的，projectName 都留空，前端归到「未关联项目」。
    private List<UserActivityLog> fillProjectNames(Long userId, List<UserActivityLog> logs) {
        List<Long> projectIds = logs.stream()
                .map(UserActivityLog::getProjectId)
                .filter(id -> id != null)
                .distinct()
                .filter(id -> localMode || projectMemberService.hasReadPermission(id, userId))
                .collect(Collectors.toList());

        if (!projectIds.isEmpty()) {
            Map<Long, String> nameById = projectRepository.findAllById(projectIds).stream()
                    .collect(Collectors.toMap(Project::getId, Project::getName));
            logs.forEach(log -> {
                if (log.getProjectId() != null) {
                    log.setProjectName(nameById.get(log.getProjectId()));
                }
            });
        }

        return logs;
    }

    /**
     * 注销账号时删本人的行，须在调用方的事务里执行。
     * 内容安全检查记录按隐私政策留存，不提前删，由 {@link SafetyRecordRetention} 到期清理。
     */
    public void deleteForClosedAccount(Long userId) {
        repository.deleteByUserIdExceptActionType(userId,
                com.checkba.service.mobile.MobileAssistantContentSafetyService.ACTION_TYPE);
    }

    /**
     * 定时清理超出保留窗口的活动日志——此前这张表没有 TTL/归档/@Scheduled 清理，
     * 行数随全量历史使用单调增长（不止活跃用户，所有历史用户都在贡献行数）。
     * 写法与同一份代码里 UserSessionService.purgeExpired() 一致。
     */
    @Scheduled(fixedDelay = 24 * 60 * 60 * 1000, initialDelay = 15 * 60 * 1000)
    public void purgeOld() {
        int removed = repository.deleteExpiredExcept(LocalDateTime.now().minusDays(RETENTION_DAYS),
                com.checkba.service.mobile.MobileAssistantContentSafetyService.ACTION_TYPE);
        if (removed > 0) {
            log.info("清理过期用户活动日志 {} 条", removed);
        }
    }
}
