// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.model.entity.MeetingRecording;
import com.checkba.service.LangText;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.repository.ProjectFileRepository;
import org.springframework.http.ResponseEntity;
import com.checkba.service.meeting.MeetingRecordingService;
import com.checkba.service.meeting.MeetingTranscriptionService;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 会议录音：建档/结束/转写/说话人改名/导出/纪要 prompt。
 * 鉴权模式与 ShareholderMeetingController 一致（X-Session-Id → 项目成员校验）。
 */
@RestController
@RequestMapping("/api/meetings")
@RequiredArgsConstructor
public class MeetingRecordingController {

    private final MeetingRecordingService meetingService;
    private final MeetingTranscriptionService transcriptionService;
    private final ProjectMemberService projectMemberService;
    private final ProjectFileRepository files;
    private final ProjectFileAccessService fileAccess;
    /** 「录音自动转写并生成笔录」开关（dev-board#1888）；字段注入，既有单测的构造器不变。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.meeting.MeetingAutoInterviewService autoInterview;

    // 并发「开始录音」竞态防护：前端 isRecordingActive() 只是同一个 JS 运行时里的
    // 内存标记（utils/meetingRecorder.js 的模块级单例），管不到"同一账号在桌面端 +
    // 浏览器标签页各开一份""同一项目的多个成员各自点了开始"这类跨客户端场景——
    // 这两种都是正常使用即可触发，不需要恶意操作。MeetingRecordingService.create()
    // 经 ProjectFileService.createFile(RENAME) 建音频占位，RENAME 仍是"查名字是否
    // 被占→建档"两步式，中间有窗口：两个并发请求都查到"名字不存在"，各自建出
    // 一行同名 ProjectFile，物理路径只由 projectId/
    // parentId/name 决定（不含行 id），两行会落到同一个物理文件上，后续两段录音的
    // 分片上传各写各的 audioFileId 却写进同一个文件，互相覆盖。
    //
    // 锁必须包住对 meetingService.create() 的整次调用（含其 @Transactional 提交），
    // 而不能放进 create() 内部再对自身方法做同类里自调用——Spring 的事务代理只在
    // "经过代理的外部调用"上生效，同类自调用会绕开代理导致 @Transactional 整个失效。
    // 放在控制器这层、包住经代理的服务调用，两头都对。
    // 单机/单进程部署（当前架构）已经能完整堵住这条路径；水平扩到多实例需要数据库锁，
    // 不在当前架构范围内，届时再加。
    private final java.util.concurrent.ConcurrentHashMap<Long, Object> startRecordingLocks =
            new java.util.concurrent.ConcurrentHashMap<>();

    private Object startRecordingLock(Long projectId) {
        return startRecordingLocks.computeIfAbsent(projectId, k -> new Object());
    }

    private Long requireMemberByProject(String sessionId, Long projectId) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) throw new IllegalArgumentException("未登录");
        if (projectId == null || !projectMemberService.hasReadPermission(projectId, userId)) {
            throw new IllegalArgumentException(LangText.of("无权访问该资源", "You don't have permission to access this resource"));
        }
        return userId;
    }

    private boolean canReadMeeting(MeetingRecording meeting, Long userId) {
        var source = meeting.getAudioFileId() == null ? java.util.Optional.<com.checkba.model.entity.ProjectFile>empty()
                : files.findById(meeting.getAudioFileId());
        if (source.isEmpty()) return !fileAccess.isClient(meeting.getProjectId(), userId);
        return java.util.Objects.equals(meeting.getProjectId(), source.get().getProjectId())
                && fileAccess.canRead(source.get(), userId)
                && fileAccess.canReadTranscript(meeting.getProjectId(), meeting.getTranscriptAttemptId(), userId);
    }

    private Long requireMemberByMeeting(String sessionId, Long meetingId) {
        MeetingRecording meeting = meetingService.get(meetingId);
        Long userId = requireMemberByProject(sessionId, meeting.getProjectId());
        if (!canReadMeeting(meeting, userId)) throw new ProjectFileAccessService.FileAccessDeniedException();
        return userId;
    }

    private Long requireWriterByProject(String sessionId, Long projectId) {
        Long userId = requireMemberByProject(sessionId, projectId);
        if (fileAccess.isClient(projectId, userId) || !projectMemberService.hasWritePermission(projectId, userId))
            throw new ProjectFileAccessService.FileAccessDeniedException();
        return userId;
    }

    private Long requireWriterByMeeting(String sessionId, Long meetingId) {
        return requireWriterByProject(sessionId, meetingService.getProjectId(meetingId));
    }

    @ExceptionHandler(ProjectFileAccessService.FileAccessDeniedException.class)
    public ResponseEntity<Map<String, Object>> onFileAccessDenied(ProjectFileAccessService.FileAccessDeniedException e) {
        return ResponseEntity.status(403).body(Map.of("code", 403, "message", e.getMessage()));
    }

    /** 开始录音：建会议 + 音频文件占位，前端拿 audioFileId 走分片上传。 */
    @PostMapping("/projects/{projectId}")
    public Map<String, Object> create(
            @PathVariable Long projectId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = requireWriterByProject(sessionId, projectId);
        MeetingRecording meeting;
        synchronized (startRecordingLock(projectId)) {
            meeting = meetingService.create(projectId, userId);
        }
        if (autoInterview != null) meeting = autoInterview.markIfEnabled(meeting);
        Map<String, Object> result = new HashMap<>();
        result.put("meeting", meeting);
        result.put("configured", transcriptionService.isConfigured());
        return result;
    }

    @GetMapping("/projects/{projectId}")
    public Map<String, Object> list(
            @PathVariable Long projectId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = requireMemberByProject(sessionId, projectId);
        List<MeetingRecording> meetings = meetingService.list(projectId).stream()
                .filter(meeting -> canReadMeeting(meeting, userId)).toList();
        // 「转写中」的行带上进度提示（阶段/已用时/预计时长），面板卡片就渲染这份列表
        transcriptionService.attachProgress(meetings);
        Map<String, Object> result = new HashMap<>();
        result.put("meetings", meetings);
        result.put("configured", transcriptionService.isConfigured());
        // 生效档位（platform/byok/local）：前端付费转写确认只在 platform 档弹框（dev-board#968）
        result.put("tier", transcriptionService.tierValue());
        // 本项目是否已开启「录音自动转写并生成笔录」：开启时用户已一次性确认费用，结束录音不再逐次弹确认
        result.put("autoInterview", autoInterview != null && autoInterview.isEnabled(projectId));
        return result;
    }

    /**
     * 开关「录音自动转写并生成笔录」（dev-board#1888）。开启前前端已展示费用与授权说明；
     * 只影响之后新建 / 新落盘的录音，已有记录不会被补跑。
     */
    @PutMapping("/projects/{projectId}/auto-interview")
    public Map<String, Object> setAutoInterview(
            @PathVariable Long projectId,
            @RequestBody AutoInterviewDto dto,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        requireWriterByProject(sessionId, projectId);
        if (autoInterview == null || dto == null || dto.getEnabled() == null) {
            throw new IllegalArgumentException(LangText.of("参数无效", "Invalid parameters"));
        }
        autoInterview.setEnabled(projectId, dto.getEnabled());
        return Map.of("autoInterview", autoInterview.isEnabled(projectId));
    }

    /**
     * 按文件反查会议记录（dev-board#1024，播放器字幕按钮用）。没转写过是常态：
     * 返回 200 + {@code meeting:null}，不是 404。HashMap：Map.of 不收 null 值。
     */
    @GetMapping("/projects/{projectId}/by-file/{fileId}")
    public Map<String, Object> byFile(
            @PathVariable Long projectId,
            @PathVariable Long fileId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = requireMemberByProject(sessionId, projectId);
        var source = files.findById(fileId).orElse(null);
        fileAccess.requireRead(source, userId);
        if (!java.util.Objects.equals(projectId, source.getProjectId()))
            throw new ProjectFileAccessService.FileAccessDeniedException();
        MeetingRecording meeting = meetingService.findByAudioFile(projectId, fileId)
                .filter(m -> canReadMeeting(m, userId))
                .map(transcriptionService::attachProgress)
                .orElse(null);
        Map<String, Object> result = new HashMap<>();
        result.put("meeting", meeting);
        return result;
    }

    /** Read-only original text: the recording's ACL, then each original by the attempt it came from. */
    @GetMapping("/{meetingId}/originals")
    public java.util.List<java.util.Map<String, Object>> originals(
            @PathVariable Long meetingId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = requireMemberByMeeting(sessionId, meetingId);
        return meetingService.originals(meetingId).stream().filter(original -> {
            String key = original.getAttemptKey();
            return key == null || !key.startsWith("attempt:") || fileAccess.canReadTranscript(
                    original.getProjectId(), key.substring("attempt:".length()), userId);
        }).map(original -> {
            java.util.Map<String, Object> result = new java.util.LinkedHashMap<>();
            result.put("original", original);
            result.put("label", "historical_standardized".equals(original.getOrigin())
                    ? LangText.of("历史标准化原稿", "Historical standardized original")
                    : LangText.of("标准化原稿", "Standardized original"));
            result.put("missingMetadataLabel", LangText.of("当时未记录", "Not recorded at the time"));
            return result;
        }).toList();
    }

    /** 详情（poll-on-read：转写中会顺手查一次听悟并推进状态）。 */
    @GetMapping("/{meetingId}")
    public MeetingRecording get(
            @PathVariable Long meetingId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = requireMemberByMeeting(sessionId, meetingId);
        MeetingRecording meeting = transcriptionService.refreshIfNeeded(meetingService.get(meetingId));
        // The refresh may just have published text from another attempt
        if (!canReadMeeting(meeting, userId)) throw new ProjectFileAccessService.FileAccessDeniedException();
        return transcriptionService.attachProgress(meeting);
    }

    /** 结束录音。durationMs 可空（崩溃恢复补刀）。凭证已配则自动提交转写。 */
    @PostMapping("/{meetingId}/finish")
    public MeetingRecording finish(
            @PathVariable Long meetingId,
            @RequestBody(required = false) FinishDto dto,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = requireWriterByMeeting(sessionId, meetingId);
        MeetingRecording meeting = meetingService.finish(meetingId, dto == null ? null : dto.getDurationMs());
        boolean autoTranscribe = dto == null || !Boolean.FALSE.equals(dto.getTranscribe());
        // 平台档欠着告知就不自动提交：**这一下才是录音真正离开本机的时刻**，
        // 而这条路上用户没有任何动作。不上传，会议留在「未转写」，
        // 面板上那块告知就摆在眼前，确认后点一下「开始转写」即可——
        // 录音本身完好，什么都没丢。
        if (autoTranscribe && transcriptionService.isConfigured()
                && !transcriptionService.recordingNoticePending()
                && MeetingRecording.STATUS_RECORDED.equals(meeting.getStatus())) {
            // 不能送去转写的录音照样结束、照样留着，只告诉用户为什么没转写（dev-board#484）
            String refusal = transcriptionService.sendRefusal(meeting, userId);
            if (refusal == null) meeting = transcriptionService.startTranscription(meetingId, userId);
            else meeting.setSendRefusal(refusal);
        }
        return meeting;
    }

    /**
     * 资源管理器右键转写（dev-board#227）：把项目里已有的音频文件注册成会议记录并
     * 立即提交转写（与面板 finish 的自动提交同一套闸：凭证已配、平台档告知已确认）。
     * 幂等：同一文件重复注册返回既有记录；仅当记录尚可转写（RECORDED/FAILED/EMPTY）
     * 时才提交，TRANSCRIBED/TRANSCRIBING 的不重复扣费。
     */
    @PostMapping("/projects/{projectId}/register-file")
    public Map<String, Object> registerFile(
            @PathVariable Long projectId,
            @RequestBody RegisterFileDto dto,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = requireWriterByProject(sessionId, projectId);
        if (dto == null || dto.getFileId() == null) {
            throw new IllegalArgumentException(LangText.of("缺少文件标识", "Missing file id"));
        }
        MeetingRecording meeting = meetingService.registerExisting(projectId, dto.getFileId(), userId);
        boolean submitted = false;
        boolean transcribable = MeetingRecording.STATUS_RECORDED.equals(meeting.getStatus())
                || MeetingRecording.STATUS_FAILED.equals(meeting.getStatus())
                || MeetingRecording.STATUS_EMPTY.equals(meeting.getStatus());
        boolean configured = transcriptionService.isConfigured();
        boolean noticePending = transcriptionService.recordingNoticePending();
        String refusal = transcribable ? transcriptionService.sendRefusal(meeting, userId) : null;
        if (transcribable && configured && !noticePending && refusal == null) {
            meeting = transcriptionService.startTranscription(meeting.getId(), userId);
            submitted = true;
        }
        Map<String, Object> result = new HashMap<>();
        result.put("meeting", meeting);
        result.put("configured", configured);
        result.put("submitted", submitted);
        // 没提交的原因之一：平台档还欠一次转写告知。前端据此提示去确认告知，
        // 而不是误说成「配置转写服务后可开始转写」（dev-board#1713 #117/#118）。
        result.put("noticePending", noticePending);
        // 录音不许送去转写时的原因，给律师看的整句；其余情况没有这一项（dev-board#484）
        if (refusal != null) result.put("refusal", refusal);
        return result;
    }

    /** 手动（重新）提交转写。 */
    @PostMapping("/{meetingId}/transcribe")
    public MeetingRecording transcribe(
            @PathVariable Long meetingId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = requireWriterByMeeting(sessionId, meetingId);
        return transcriptionService.startTranscription(meetingId, userId);
    }

    /** 改标题 / 说话人改名（两者均可选）。 */
    @PatchMapping("/{meetingId}")
    public MeetingRecording update(
            @PathVariable Long meetingId,
            @RequestBody UpdateDto dto,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        requireWriterByMeeting(sessionId, meetingId);
        MeetingRecording meeting = meetingService.get(meetingId);
        if (dto.getTitle() != null) {
            meeting = meetingService.rename(meetingId, dto.getTitle());
        }
        if (dto.getSpeakerNames() != null) {
            meeting = meetingService.updateSpeakerNames(meetingId, dto.getSpeakerNames());
        }
        return meeting;
    }

    /**
     * 导出转写稿 docx 到项目的录音文件夹。
     *
     * <p>回 {@code {file, folderName}} 而不是裸 ProjectFile：文件夹名按语言二选一、也可能是
     * 存量安装里早就建好的那一个，界面上「见 X 文件夹」那句话只能用实际名字
     * （见 MeetingRecordingService.FOLDER_NAME 的注释）。
     */
    @PostMapping("/{meetingId}/export")
    public MeetingRecordingService.ExportResult export(
            @PathVariable Long meetingId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = requireWriterByMeeting(sessionId, meetingId);
        return meetingService.exportTranscript(meetingId, userId);
    }

    /** The prompt carries the title and the speakers; the AI is refused the transcript itself as well. */
    private void requireAiMayRead(MeetingRecording meeting) {
        String refusal = ProjectFileAccessService.aiRefusalOfTranscript(fileAccess, meeting);
        if (refusal != null) throw new IllegalArgumentException(refusal);
    }

    /** 「生成纪要」kick-off prompt（前端经 sendExternalPrompt 交给 AI 面板）。 */
    @PostMapping("/{meetingId}/minutes-prompt")
    public Map<String, Object> minutesPrompt(
            @PathVariable Long meetingId,
            @RequestParam(value = "format", required = false) String format,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        requireMemberByMeeting(sessionId, meetingId);
        MeetingRecording meeting = meetingService.get(meetingId);
        if (!MeetingRecording.STATUS_TRANSCRIBED.equals(meeting.getStatus())) {
            throw new IllegalArgumentException(LangText.of("转写完成后才能生成纪要", "Minutes can only be generated after the transcription is finished"));
        }
        requireAiMayRead(meeting);
        Map<String, Object> result = new HashMap<>();
        // format=interview：同一链路改出访谈笔录（问题 31）；缺省仍是会议纪要
        result.put("prompt", "interview".equals(format)
                ? meetingService.buildInterviewKickoffPrompt(meeting)
                : meetingService.buildMinutesKickoffPrompt(meeting));
        return result;
    }

    @PostMapping("/{meetingId}/todos-prompt")
    public Map<String, Object> todosPrompt(
            @PathVariable Long meetingId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        requireMemberByMeeting(sessionId, meetingId);
        Long userId = requireWriterByMeeting(sessionId, meetingId);
        MeetingRecording meeting = meetingService.get(meetingId);
        if (!MeetingRecording.STATUS_TRANSCRIBED.equals(meeting.getStatus())) {
            throw new IllegalArgumentException(LangText.of("转写完成后才能提取待办", "Action items require a completed transcription"));
        }
        requireAiMayRead(meeting);
        var members = new java.util.LinkedHashMap<Long, String>();
        var owner = projectMemberService.getProjectOwner(meeting.getProjectId());
        if (owner != null) members.put(owner.getId(), owner.getDisplayName());
        for (var user : projectMemberService.getMemberUsers(meeting.getProjectId())) {
            members.put(user.getId(), user.getDisplayName());
        }
        // 用户点了「提取待办」就是要求建事项：随后发来的这段提示词不再出确认卡（dev-board#2895）
        return Map.of("prompt", com.checkba.service.ai.ScheduleButtonPrompts.issue(userId,
                meetingService.buildTodosKickoffPrompt(meeting, members)));
    }

    @DeleteMapping("/{meetingId}")
    public void delete(
            @PathVariable Long meetingId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = requireWriterByMeeting(sessionId, meetingId);
        meetingService.delete(meetingId, userId);
    }

    // ==================== DTO ====================

    @Data
    public static class AutoInterviewDto {
        private Boolean enabled;
    }

    @Data
    public static class RegisterFileDto {
        private Long fileId;
    }

    @Data
    public static class FinishDto {
        private Long durationMs;
        /** 显式 false 时跳过自动转写（崩溃恢复补刀时用） */
        private Boolean transcribe;
    }

    @Data
    public static class UpdateDto {
        private String title;
        private Map<String, String> speakerNames;
    }
}
