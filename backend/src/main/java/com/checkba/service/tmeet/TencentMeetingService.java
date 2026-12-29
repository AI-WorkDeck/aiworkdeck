// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.tmeet;

import com.checkba.util.LogSafe;
import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.TencentMeetingRecord;
import com.checkba.model.entity.TencentMeetingSyncConfig;
import com.checkba.repository.TencentMeetingRecordRepository;
import com.checkba.repository.TencentMeetingSyncConfigRepository;
import com.checkba.service.LangText;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ProjectMemberService;
import com.checkba.storage.StorageServiceFactory;
import com.checkba.service.tmeet.dto.*;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.Builder;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

@Service
@Slf4j
@RequiredArgsConstructor
public class TencentMeetingService {

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final TmeetCliService tmeetCliService;
    private final TencentMeetingRecordRepository recordRepository;
    private final TencentMeetingSyncConfigRepository configRepository;
    private final ProjectFileService projectFileService;
    private final StorageServiceFactory storageServiceFactory;
    private final ProjectMemberService projectMemberService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.ProjectPresence presence;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.repository.TencentMeetingDeletionRepository deletions;
    @jakarta.persistence.PersistenceContext
    private jakarta.persistence.EntityManager entityManager;
    private final ObjectMapper objectMapper = new ObjectMapper();
    /** 正在同步的用户：手动点击与定时任务重叠会各插一份记录，进程内互斥即可。 */
    private final Set<Long> runningUsers = ConcurrentHashMap.newKeySet();

    public TmeetAuthStatus getAuthStatus() {
        return tmeetCliService.getAuthStatus();
    }

    public Map<String, Object> startLogin() {
        return tmeetCliService.startLogin();
    }

    public boolean logout() {
        return tmeetCliService.logout();
    }

    @Transactional
    public TencentMeetingSyncConfig getOrCreateConfig(Long userId) {
        return configRepository.findByUserId(userId)
                .orElseGet(() -> {
                    TencentMeetingSyncConfig cfg = new TencentMeetingSyncConfig();
                    cfg.setUserId(userId);
                    cfg.setAutoSync(true);
                    cfg.setSyncIntervalMinutes(60);
                    cfg.setSyncDays(7);
                    return configRepository.save(cfg);
                });
    }

    @Transactional
    public TencentMeetingSyncConfig updateConfig(Long userId, TencentMeetingSyncConfig update) {
        TencentMeetingSyncConfig cfg = getOrCreateConfig(userId);
        if (update.getAutoSync() != null) cfg.setAutoSync(update.getAutoSync());
        if (update.getSyncIntervalMinutes() != null && update.getSyncIntervalMinutes() > 0) {
            cfg.setSyncIntervalMinutes(update.getSyncIntervalMinutes());
        }
        if (update.getSyncDays() != null && update.getSyncDays() > 0) {
            cfg.setSyncDays(update.getSyncDays());
        }
        if (update.getExcludeKeywords() != null) {
            cfg.setExcludeKeywords(update.getExcludeKeywords().trim());
        }
        return configRepository.save(cfg);
    }

    /**
     * 同步腾讯会议：拉取用户有权限的已结束会议与云录制，保存逐字稿与智能纪要。
     * 不挂方法级 @Transactional：外部 CLI 子进程拉取列表与逐字稿耗时长，持事务会占住连接池，
     * 且异常抛出会把 catch 块回写的 FAILED 状态一并回滚。单条 save 由 Repository 短事务独立提交。
     */
    public SyncSummary syncMeetings(Long userId, Long projectId, boolean force) {
        return syncMeetings(userId, projectId, force, false);
    }

    /** reimport：本人点了「重新导入」，随案卷删掉的会议也导回来；其余同步一律跳过它们（dev-board#3032）。 */
    public SyncSummary syncMeetings(Long userId, Long projectId, boolean force, boolean reimport) {
        TmeetAuthStatus auth = tmeetCliService.getAuthStatus();
        if (!auth.isLoggedIn()) {
            throw new IllegalStateException(LangText.of("腾讯会议未登录，请先在插件界面扫码登录", "Tencent Meeting is not signed in; please scan the QR code in the plugin panel first"));
        }

        if (projectId != null) requireWrite(projectId, userId);
        if (!runningUsers.add(userId)) {
            throw new IllegalStateException(LangText.of("同步正在进行中", "Sync already in progress"));
        }
        try {
            return doSyncMeetings(userId, projectId, force, reimport);
        } finally {
            runningUsers.remove(userId);
        }
    }

    private SyncSummary doSyncMeetings(Long userId, Long projectId, boolean force, boolean reimport) {
        TencentMeetingSyncConfig cfg = getOrCreateConfig(userId);
        cfg.setLastSyncStatus("RUNNING");
        cfg.setLastSyncMessage(LangText.of("正在拉取会议列表中...", "Fetching meeting list..."));
        configRepository.save(cfg);

        int added = 0;
        int skipped = 0;
        int deleted = 0;
        int totalFound = 0;

        try {
            int days = cfg.getSyncDays() != null && cfg.getSyncDays() > 0 ? cfg.getSyncDays() : 7;
            LocalDateTime now = LocalDateTime.now();
            LocalDateTime since = now.minusDays(days);
            LocalDateTime until = now.plusHours(1);

            Set<String> excludeKeywords = parseKeywords(cfg.getExcludeKeywords());

            // 1. 合并「参加过的会议」与「自己的录制」
            Map<String, TmeetMeetingItem> candidateMeetings = new LinkedHashMap<>();

            try {
                List<TmeetMeetingItem> ended = tmeetCliService.listEndedMeetings(since, until, 50, null);
                for (TmeetMeetingItem m : ended) {
                    for (TmeetMeetingItem.TmeetRecordFile r : m.getRecords()) {
                        if (r.getRecordFileId() != null && !r.getRecordFileId().isBlank()) {
                            candidateMeetings.putIfAbsent(r.getRecordFileId(), m);
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("拉取已结束会议列表告警: {}", LogSafe.why(e));
            }

            try {
                List<TmeetMeetingItem> recorded = tmeetCliService.listRecordings(since, until, 50, null);
                for (TmeetMeetingItem m : recorded) {
                    for (TmeetMeetingItem.TmeetRecordFile r : m.getRecords()) {
                        if (r.getRecordFileId() != null && !r.getRecordFileId().isBlank()) {
                            candidateMeetings.putIfAbsent(r.getRecordFileId(), m);
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("拉取录制列表告警: {}", LogSafe.why(e));
            }

            totalFound = candidateMeetings.size();
            log.info("找到 {} 个腾讯会议录制项进行同步校验", totalFound);

            for (Map.Entry<String, TmeetMeetingItem> entry : candidateMeetings.entrySet()) {
                String recordFileId = entry.getKey();
                TmeetMeetingItem meeting = entry.getValue();

                // 检查排除关键词
                String subject = meeting.getSubject() != null ? meeting.getSubject() : "未命名会议";
                if (shouldExclude(subject, excludeKeywords)) {
                    skipped++;
                    continue;
                }

                // 查重：只看本人的那一行（同一场会议的录制编号，几位参会人是一样的）；已同步且无需强制覆盖则跳过
                Optional<TencentMeetingRecord> existingOpt = recordRepository.findFirstByUserIdAndRecordFileIdOrderByIdAsc(userId, recordFileId);
                if (existingOpt.isEmpty() && !reimport && deletions != null && deletions.existsByUserIdAndRecordFileId(userId, recordFileId)) {
                    skipped++;
                    deleted++;
                    continue;
                }
                if (existingOpt.isPresent() && !force) {
                    // 如果传入了 projectId 且原有记录尚未绑定，顺便绑定
                    if (projectId != null) fileIfUnfiled(existingOpt.get().getId(), projectId);
                    skipped++;
                    continue;
                }

                if (presence != null && !presence.exists(projectId)) {
                    skipped++;
                    continue;
                }

                // 拉取该录制文件的逐字稿与智能纪要
                List<TmeetParagraph> paragraphs = Collections.emptyList();
                try {
                    paragraphs = tmeetCliService.getTranscript(meeting.getMeetingId(), recordFileId);
                } catch (Exception e) {
                    log.warn("拉取逐字稿失败 (meetingId={}, fid={}): {}", meeting.getMeetingId(), recordFileId, LogSafe.why(e));
                }

                TmeetSmartMinutes smartMinutes = null;
                try {
                    smartMinutes = tmeetCliService.getSmartMinutes(recordFileId);
                } catch (Exception e) {
                    log.warn("拉取智能纪要失败 (fid={}): {}", recordFileId, LogSafe.why(e));
                }

                Set<String> speakers = new LinkedHashSet<>();
                for (TmeetParagraph p : paragraphs) {
                    if (p.getSpeakerName() != null && !p.getSpeakerName().isBlank()) {
                        speakers.add(p.getSpeakerName());
                    }
                }

                // 找到对应的 recordFile 元数据
                TmeetMeetingItem.TmeetRecordFile matchedFile = meeting.getRecords().stream()
                        .filter(r -> recordFileId.equals(r.getRecordFileId()))
                        .findFirst()
                        .orElse(null);

                String speakersJson = objectMapper.writeValueAsString(speakers);
                String transcriptJson = objectMapper.writeValueAsString(paragraphs);
                TmeetSmartMinutes minutes = smartMinutes;
                boolean stored = store(existingOpt.orElse(null), projectId, userId, recordFileId, record -> {
                    record.setUserId(userId);
                    record.setMeetingId(meeting.getMeetingId());
                    record.setMeetingCode(meeting.getMeetingCode());
                    record.setRecordFileId(recordFileId);
                    record.setSubject(subject);
                    record.setMeetingType(meeting.getMeetingType());
                    record.setSubMeetingId(meeting.getSubMeetingId());
                    record.setStartTime(matchedFile != null && matchedFile.getMediaStartTime() != null
                            ? matchedFile.getMediaStartTime() : meeting.getStartTime());
                    record.setEndTime(meeting.getEndTime());
                    if (matchedFile != null && matchedFile.getDuration() != null) {
                        record.setDuration(matchedFile.getDuration());
                    }
                    record.setSpeakersJson(speakersJson);
                    record.setTranscriptJson(transcriptJson);
                    if (minutes != null) {
                        record.setSmartMinutesText(minutes.getMinute());
                        record.setSmartMinutesJson(minutes.getRawJson());
                    }
                    record.setStatus(TencentMeetingRecord.STATUS_SYNCED);
                    record.setSyncedAt(LocalDateTime.now());
                    record.setError(null);
                });
                if (stored) added++;
                else skipped++;
            }

            String message = LangText.of(
                    String.format("同步完成：扫描 %d 场，新增 %d 场，跳过 %d 场", totalFound, added, skipped),
                    String.format("Sync completed: scanned %d, added %d, skipped %d", totalFound, added, skipped));
            // 重新读取再回写状态字段：同步期间用户可能改了配置，不能用开头读到的旧实例整行覆盖
            TencentMeetingSyncConfig fresh = getOrCreateConfig(userId);
            fresh.setLastSyncAt(LocalDateTime.now());
            fresh.setLastSyncStatus("SUCCESS");
            fresh.setLastSyncMessage(message);
            configRepository.save(fresh);

            return SyncSummary.builder()
                    .addedCount(added)
                    .skippedCount(skipped)
                    .deletedCount(deleted)
                    .totalFound(totalFound)
                    .message(message)
                    .build();

        } catch (Exception e) {
            log.error("腾讯会议同步发生异常", LogSafe.trace(e));
            TencentMeetingSyncConfig fresh = getOrCreateConfig(userId);
            fresh.setLastSyncStatus("FAILED");
            fresh.setLastSyncMessage(LangText.of("同步失败: ", "Sync failed: ") + e.getMessage());
            configRepository.save(fresh);
            throw new RuntimeException(LangText.of("腾讯会议同步失败: ", "Tencent Meeting sync failed: ") + e.getMessage(), e);
        }
    }

    private enum Stored { YES, CASE_GONE, ROW_GONE, MOVED }

    /**
     * 把下载来的内容写进本人的那一行。以锁里读回的为准：下载期间本人归进（或移出）了案卷的，听本人的；
     * 案卷或这一行已被删掉的，不写，返回 false。先锁案卷、再锁记录。
     *
     * @param seen   下载前读到的那一行；null = 还没有
     * @param target 这次同步指定的案卷；null = 没有指定
     */
    private boolean store(TencentMeetingRecord seen, Long target, Long userId, String recordFileId, Consumer<TencentMeetingRecord> fill) {
        if (presence == null) {
            TencentMeetingRecord record = seen != null ? seen : new TencentMeetingRecord();
            if (target != null) record.setProjectId(target);
            fill.accept(record);
            recordRepository.save(record);
            return true;
        }
        if (seen == null) {
            boolean saved = presence.write(target, false, () -> {
                save(new TencentMeetingRecord(), target, userId, recordFileId, fill);
                return true;
            });
            if (!saved) rememberDeleted(userId, recordFileId);
            return saved;
        }
        while (true) {
            List<Long> current = recordRepository.projectIdOf(seen.getId());
            if (current.isEmpty()) return false;
            Long now = current.get(0);
            Long to = target != null && Objects.equals(now, seen.getProjectId()) ? target : now;
            Stored result = presence.write(to, Stored.CASE_GONE, () -> {
                TencentMeetingRecord row = locked(seen.getId()).orElse(null);
                if (row == null) return Stored.ROW_GONE;
                if (!Objects.equals(row.getProjectId(), now)) return Stored.MOVED;
                save(row, to, userId, recordFileId, fill);
                return Stored.YES;
            });
            if (result != Stored.MOVED) return result == Stored.YES;
        }
    }

    private void save(TencentMeetingRecord row, Long projectId, Long userId, String recordFileId, Consumer<TencentMeetingRecord> fill) {
        row.setProjectId(projectId);
        fill.accept(row);
        recordRepository.save(row);
        deletions.deleteByUserIdAndRecordFileId(userId, recordFileId);
    }

    /** 正往案卷里导入时案卷被删：这一场也算随案卷删掉，下次同步不再自己导回来。 */
    private void rememberDeleted(Long userId, String recordFileId) {
        if (deletions.existsByUserIdAndRecordFileId(userId, recordFileId)) return;
        var deletion = new com.checkba.model.entity.TencentMeetingDeletion();
        deletion.setUserId(userId);
        deletion.setRecordFileId(recordFileId);
        deletion.setDeletedAt(LocalDateTime.now());
        try {
            deletions.save(deletion);
        } catch (org.springframework.dao.DataIntegrityViolationException e) {
            log.debug("这一场已经记过随案卷删除: {}", LogSafe.why(e));
        }
    }

    /** 锁住这一行并读到最新内容；事务里先前读过它时，只锁不会更新已经读到的。空 = 已随案卷删掉。 */
    private Optional<TencentMeetingRecord> locked(Long id) {
        Optional<TencentMeetingRecord> row = recordRepository.lockById(id);
        row.ifPresent(entityManager::refresh);
        return row;
    }

    /** 还没归进任何案卷的一场，归进这个案卷；案卷已删、或本人已归进别处，都不动。 */
    public void fileIfUnfiled(Long id, Long projectId) {
        if (presence == null) {
            recordRepository.findById(id).filter(row -> row.getProjectId() == null).ifPresent(row -> {
                row.setProjectId(projectId);
                recordRepository.save(row);
            });
            return;
        }
        presence.write(projectId, null, () -> {
            locked(id).filter(row -> row.getProjectId() == null).ifPresent(row -> {
                row.setProjectId(projectId);
                recordRepository.save(row);
            });
            return null;
        });
    }

    /** 归进案卷：在调用方的事务里、锁住案卷之后用。 */
    private TencentMeetingRecord file(TencentMeetingRecord record, Long projectId) {
        TencentMeetingRecord row = presence == null ? record : locked(record.getId())
                .orElseThrow(() -> new IllegalArgumentException(LangText.of("会议记录不存在: id=", "Meeting record not found: id=") + record.getId()));
        row.setProjectId(projectId);
        return recordRepository.save(row);
    }

    /** 权限检查之后案卷可能刚被删掉；在本事务里锁住它，删掉了就不写。 */
    private void requireStillThere(Long projectId) {
        if (presence != null && !presence.lock(projectId)) {
            throw new IllegalArgumentException(LangText.of("无权写入该项目", "No write permission on this project"));
        }
    }

    public List<TencentMeetingRecord> listMeetings(Long userId, Long projectId, String keyword) {
        List<TencentMeetingRecord> list;
        if (keyword != null && !keyword.isBlank()) {
            list = recordRepository.findByUserIdAndSubjectContainingIgnoreCaseOrderByStartTimeDesc(userId, keyword.trim());
        } else {
            list = recordRepository.findByUserIdOrderByStartTimeDesc(userId);
        }
        return list;
    }

    public TencentMeetingRecord getMeeting(Long id, Long userId) {
        // 别人的记录与不存在的记录同一回复，不泄露 id 是否存在
        return recordRepository.findById(id)
                .filter(r -> r.getUserId() != null && r.getUserId().equals(userId))
                .orElseThrow(() -> new IllegalArgumentException(LangText.of("会议记录不存在: id=", "Meeting record not found: id=") + id));
    }

    /** 绑定/导出会把会议内容写进项目：调用者必须对目标项目有写权限。 */
    private void requireWrite(Long projectId, Long userId) {
        if (projectId == null || !projectMemberService.hasWritePermission(projectId, userId)) {
            throw new IllegalArgumentException(LangText.of("无权写入该项目", "No write permission on this project"));
        }
    }

    @Transactional
    public TencentMeetingRecord linkProject(Long id, Long projectId, Long userId) {
        TencentMeetingRecord record = getMeeting(id, userId);
        if (projectId != null) requireWrite(projectId, userId);
        requireStillThere(projectId);
        return file(record, projectId);
    }

    /**
     * 渲染纯文本逐字稿（格式：[01:23] 张三：内容）
     */
    public String renderTranscriptText(TencentMeetingRecord record) {
        if (record.getTranscriptJson() == null || record.getTranscriptJson().isBlank()) {
            return "";
        }
        try {
            List<TmeetParagraph> paragraphs = objectMapper.readValue(
                    record.getTranscriptJson(), new TypeReference<List<TmeetParagraph>>() {});
            StringBuilder sb = new StringBuilder();
            for (TmeetParagraph p : paragraphs) {
                sb.append("[").append(p.getStartTime()).append("] ")
                        .append(p.getSpeakerName()).append("：")
                        .append(p.getText()).append("\n\n");
            }
            return sb.toString().trim();
        } catch (Exception e) {
            log.warn("解析逐字稿 JSON 失败: {}", LogSafe.why(e));
            return "";
        }
    }

    /**
     * 构造「生成会议纪要」的 kick-off prompt。
     * 开头必须以 skill 触发词「腾讯会议纪要」开头以命中注入。
     */
    public String buildMinutesKickoffPrompt(TencentMeetingRecord record) {
        StringBuilder sb = new StringBuilder();
        sb.append("腾讯会议纪要：请根据腾讯会议「").append(record.getSubject()).append("」");
        if (record.getMeetingCode() != null && !record.getMeetingCode().isBlank()) {
            sb.append("（会议号：").append(record.getMeetingCode()).append("）");
        }
        sb.append("的转写记录（recordId=").append(record.getId()).append("），整理一份结构完备的专业会议纪要。\n\n");

        if (record.getStartTime() != null) {
            sb.append("- 开会时间：").append(record.getStartTime().format(TIME_FMT)).append("\n");
        }
        if (record.getDuration() != null) {
            sb.append("- 会议时长：").append(record.getDuration()).append("\n");
        }
        if (record.getSpeakersJson() != null) {
            try {
                List<String> sp = objectMapper.readValue(record.getSpeakersJson(), new TypeReference<>() {});
                if (!sp.isEmpty()) {
                    sb.append("- 与会发言人：").append(String.join("、", sp)).append("\n");
                }
            } catch (Exception ignored) {}
        }

        sb.append("\n请调用 meeting_get_transcript 工具（source=tencent, meetingId=").append(record.getId())
                .append("）读取全文及智能纪要素材，提炼以下四大模块：\n")
                .append("1. 会议基本信息与背景概览\n")
                .append("2. 核心议题讨论与各方关键陈述\n")
                .append("3. 明确达成的决议与共识事项\n")
                .append("4. 后续任务安排（Action Items，包括事项、责任人与时间点）");

        return sb.toString();
    }

    /**
     * 构造「准备 ToDo List」的 kick-off prompt。
     * 开头以触发词「腾讯会议待办」开头以命中注入。
     */
    public String buildTodosKickoffPrompt(TencentMeetingRecord record) {
        StringBuilder sb = new StringBuilder();
        sb.append("腾讯会议待办：请提取腾讯会议「").append(record.getSubject()).append("」");
        if (record.getMeetingCode() != null && !record.getMeetingCode().isBlank()) {
            sb.append("（会议号：").append(record.getMeetingCode()).append("）");
        }
        sb.append("（recordId=").append(record.getId()).append("）中的所有行动项（Action Items / ToDo List）。\n\n");

        sb.append("请按以下要求处理：\n")
                .append("1. 调用 meeting_get_transcript（source=tencent, meetingId=").append(record.getId()).append("）读取会议全文；\n")
                .append("2. 提炼出明确的待办事项、负责人与预期完成时间；\n")
                .append("3. 会议里说了具体日期的重要待办，调用系统工具 task_create（dateBasis=DOCUMENT，dateSource 摘录含该日期的原话）添加到当前项目日程；日期未明确的不要推算或占位，在汇总里标「未加入日程（日期未明确）」；\n")
                .append("4. 输出清晰易读的待办清单表格汇总。");

        return sb.toString();
    }

    /**
     * 将会议逐字稿与纪要导出为项目内的文档（Markdown 或 DOCX）。
     */
    @Transactional
    public ProjectFile exportToProjectDoc(Long recordId, Long projectId, Long userId) {
        TencentMeetingRecord record = getMeeting(recordId, userId);
        requireWrite(projectId, userId);
        String transcript = renderTranscriptText(record);

        StringBuilder md = new StringBuilder();
        md.append("# ").append(record.getSubject()).append("\n\n");
        if (record.getStartTime() != null) {
            md.append("- **时间**：").append(record.getStartTime().format(TIME_FMT)).append("\n");
        }
        if (record.getMeetingCode() != null) {
            md.append("- **会议号**：").append(record.getMeetingCode()).append("\n");
        }
        if (record.getDuration() != null) {
            md.append("- **时长**：").append(record.getDuration()).append("\n");
        }
        if (record.getSpeakersJson() != null) {
            try {
                List<String> sp = objectMapper.readValue(record.getSpeakersJson(), new TypeReference<>() {});
                if (!sp.isEmpty()) {
                    md.append("- **发言人**：").append(String.join("、", sp)).append("\n");
                }
            } catch (Exception ignored) {}
        }
        md.append("- **来源**：腾讯会议 (tmeet)\n\n");

        if (record.getSmartMinutesText() != null && !record.getSmartMinutesText().isBlank()) {
            md.append("## 智能纪要\n\n").append(record.getSmartMinutesText()).append("\n\n");
        }

        md.append("## 逐字稿\n\n");
        if (!transcript.isEmpty()) {
            md.append(transcript).append("\n");
        } else {
            md.append("（暂无转写文本）\n");
        }

        byte[] bytes = md.toString().getBytes(StandardCharsets.UTF_8);
        String fileName = "腾讯会议_" + sanitize(record.getSubject()) + ".md";

        ProjectFile file = projectFileService.createFile(projectId, null, fileName, "md",
                (long) bytes.length, null, null, userId, ProjectFileService.ConflictPolicy.RENAME);
        // 放在 createFile 之后：它在云端先锁所有者再锁案卷，顺序不能反。
        requireStillThere(projectId);
        storageServiceFactory.getStorageService().save(file.getFilePath(), new ByteArrayInputStream(bytes));

        // 顺便把该会议关联到该项目
        file(record, projectId);

        return file;
    }

    private Set<String> parseKeywords(String kwStr) {
        if (kwStr == null || kwStr.isBlank()) return Collections.emptySet();
        Set<String> set = new HashSet<>();
        for (String s : kwStr.split("[,，\\s]+")) {
            if (!s.isBlank()) set.add(s.trim().toLowerCase());
        }
        return set;
    }

    private boolean shouldExclude(String subject, Set<String> excludeKeywords) {
        if (excludeKeywords.isEmpty() || subject == null) return false;
        String s = subject.toLowerCase();
        for (String kw : excludeKeywords) {
            if (s.contains(kw)) return true;
        }
        return false;
    }

    private String sanitize(String name) {
        if (name == null) return "未命名";
        return name.replaceAll("[\\\\/:*?\"<>|\\r\\n]+", "_").trim();
    }

    @Data
    @Builder
    public static class SyncSummary {
        private int addedCount;
        private int skippedCount;
        /** 随案卷删掉、这次没有导回来的场数（也算在 skippedCount 里）。 */
        private int deletedCount;
        private int totalFound;
        private String message;
    }
}
