// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectAiMessage;
import com.checkba.model.entity.ProjectRemote;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRemoteRepository;
import com.checkba.service.LocalIdentityService;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.ProjectService;
import com.checkba.service.ai.AgentInboxService;
import com.checkba.service.ai.AgentOrchestrator;
import com.checkba.service.ai.AskUserQuestion;
import com.checkba.service.ai.MobileChatText;
import com.checkba.service.vault.VaultLocalAiFolders;
import com.checkba.service.vault.VaultService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.checkba.service.mobile.RemoteAccessException.*;

/**
 * 远程工作台在电脑上做什么（dev-board#1918）：看项目、本人的对话和历史，发消息、回答提问、停止。
 * 发出去的一轮只能查看（{@link RemoteTurnPolicy}）。
 *
 * <p>只由 {@link RemoteDeviceService} 在核对过设备之后调用，没有别的入口。每个动作都重新核对项目和对话；
 * 不存在、不是本人的、只是客户的，回同一个 kind，不让人试出哪些编号存在。本类不写日志。
 */
@Service
@ConditionalOnProperty(name = "security.local-mode", havingValue = "true")
@RequiredArgsConstructor
class DesktopWorkbenchRelayService {

    static final Set<String> ACTIONS = Set.of("WB_PROJECTS", "WB_CONVERSATIONS", "WB_HISTORY", "WB_SEND", "WB_ANSWER", "WB_STOP");
    /** 会让 AI 开始回答的动作：{@link #prepare} → {@link #checkAccount} → {@link #start}，不走 {@link #handle}。 */
    static final Set<String> TURNS = Set.of("WB_SEND", "WB_ANSWER");
    /** 每页条数。历史每条最多 2 万字，一页转成 JSON 最多约 6 MB，不会超过中转的 8 MB。 */
    static final int PAGE_SIZE = 50;
    private static final int MAX_TITLE_CHARS = 200;
    /** 知识库根目录里「只用本机 AI」的名单（dev-board#3009）。 */
    static final String LOCAL_AI_LIST = "awd-local-ai-folders.json";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final LocalIdentityService identity;
    private final ProjectService projects;
    private final ProjectMemberService members;
    private final ProjectFileRepository files;
    private final ProjectRemoteRepository remotes;
    private final ProjectAiMessageService messages;
    private final AgentOrchestrator orchestrator;
    private final AgentInboxService inbox;
    private final VaultService vault;
    private final RemoteChatTurns turns;

    /** body 是签过的那段 JSON。 */
    Map<String, Object> handle(String action, String body) {
        Long userId = me();
        JsonNode in = parse(body);
        return switch (action) {
            case "WB_PROJECTS" -> projects(userId);
            case "WB_CONVERSATIONS" -> stillOpen(readable(userId, in), p -> conversations(userId, p, text(in, "cursor")));
            case "WB_HISTORY" -> stillOpen(readable(userId, in), p -> history(userId, p, text(in, "conversationId"), text(in, "before")));
            case "WB_STOP" -> stop(userId, readable(userId, in), text(in, "conversationId"));
            default -> throw new MobileAssistantRelayException(MobileAssistantRelayException.UNKNOWN_ACTION, null);
        };
    }

    /** 读的时候文件夹可能刚被设为「只用本机 AI」：读完再看一次，不行就不发。 */
    private Map<String, Object> stillOpen(Project project, Function<Project, Map<String, Object>> read) {
        Map<String, Object> out = read.apply(project);
        if (contentWithheld(project)) throw new RemoteAccessException(CONTENT_WITHHELD);
        return out;
    }

    /** 本机登录的用户；不认线上传来的任何身份。 */
    private Long me() {
        Long userId = identity.localUserId();
        if (userId == null) throw new RemoteAccessException(REQUEST_INVALID);
        return userId;
    }

    // ---------------------------------------------------------------- 发消息、回答、停止

    /**
     * 正文要写全：conversationId 为 null = 新开对话；WB_SEND 的 questionId 必须是 null、newMessage 必须是 true，
     * WB_ANSWER 必须写明回答的是哪个提问。没写的键按无效处理，不猜。
     */
    RemoteChatTurns.Turn prepare(String action, String body) {
        Long userId = me();
        JsonNode in = parse(body);
        Project project = readable(userId, in);
        boolean answering = "WB_ANSWER".equals(action);
        String conversation = text(in, "conversationId");
        String question = text(in, "questionId");
        String requestId = text(in, "requestId");
        JsonNode message = in.get("text");
        if (!in.has("conversationId") || !in.has("questionId") || requestId == null || !requestId.matches("[A-Za-z0-9_-]{8,64}")
                || answering != (question != null) || answering && conversation == null
                || in.path("newMessage").asBoolean(false) == answering
                || message == null || !message.isTextual() || message.textValue().isBlank()
                || message.textValue().length() > DesktopAssistantRelayService.MAX_MESSAGE_CHARS
                || AskUserQuestion.isAnswerMessage(message.textValue())) {
            throw new RemoteAccessException(REQUEST_INVALID);
        }
        RemoteChatTurns.Turn turn = new RemoteChatTurns.Turn(userId, project.getId(), conversation, question, message.textValue(), requestId);
        turns.prepare(turn);
        return turn;
    }

    /** 可能联网，不要拿着锁调用。 */
    void checkAccount(RemoteChatTurns.Turn turn) {
        turns.checkAccount(turn);
    }

    /** 重新核对项目（可能刚被移出，或刚设为只用本机 AI），再收下。 */
    Map<String, Object> start(RemoteChatTurns.Turn turn, String body, RelayDeadline deadline) {
        readable(me(), parse(body));
        return turns.start(turn, deadline);
    }

    private Map<String, Object> stop(Long userId, Project project, String conversation) {
        if (conversation == null) throw new RemoteAccessException(REQUEST_INVALID);
        turns.requireConversation(userId, project.getId(), conversation);
        return turns.stop(conversation);
    }

    /** 退出登录、换账户、关掉远程访问：停掉手机发起、还没写完的回答。 */
    void stopRemoteTurns() {
        orchestrator.stopRemoteTurns();
    }

    private static JsonNode parse(String body) {
        try {
            JsonNode in = JSON.readTree(body);
            if (in != null && in.isObject()) return in;
        } catch (JsonProcessingException e) {
            // 原话里带着请求内容，不往外带
        }
        throw new RemoteAccessException(REQUEST_INVALID);
    }

    /** 可空的短字符串；给了别的类型或太长就拒绝。 */
    private static String text(JsonNode in, String field) {
        JsonNode v = in.get(field);
        if (v == null || v.isNull()) return null;
        if (!v.isTextual() || v.textValue().isBlank() || v.textValue().length() > 200) throw new RemoteAccessException(REQUEST_INVALID);
        return v.textValue();
    }

    // ---------------------------------------------------------------- 项目

    private Map<String, Object> projects(Long userId) {
        List<Project> visible = projects.getUserProjects(userId).stream().filter(p -> !members.isClient(p.getId(), userId)).toList();
        Map<Long, LocalDateTime> lastActivity = new HashMap<>();
        if (!visible.isEmpty()) {
            for (Object[] row : files.findLastActivityByProjectIds(visible.stream().map(Project::getId).toList())) {
                lastActivity.put((Long) row[0], (LocalDateTime) row[1]);
            }
        }
        Set<Long> inLibrary = remotes.findAll().stream().map(ProjectRemote::getProjectId).collect(Collectors.toSet());
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Project p : visible) {
            LocalDateTime active = lastActivity.get(p.getId());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", p.getId());
            m.put("name", p.getName());
            m.put("updatedAt", DesktopAssistantRelayService.time(active == null ? p.getUpdatedAt() : active));
            m.put("inCaseLibrary", inLibrary.contains(p.getId()));
            m.put("contentWithheld", contentWithheld(p));
            rows.add(m);
        }
        return Map.of("projects", rows);
    }

    /** 与列表同一条规则：列表里没有的打不开。 */
    private Project readable(Long userId, JsonNode in) {
        JsonNode id = in.get("projectId");
        if (id == null || !id.isIntegralNumber()) throw new RemoteAccessException(REQUEST_INVALID);
        Project project = projects.getUserProjects(userId).stream().filter(p -> p.getId().equals(id.longValue())).findFirst()
                .filter(p -> !members.isClient(p.getId(), userId))
                .orElseThrow(() -> new RemoteAccessException(PROJECT_GONE));
        if (contentWithheld(project)) throw new RemoteAccessException(CONTENT_WITHHELD);
        return project;
    }

    /**
     * 「只用本机 AI」（dev-board#3009）的内容不离开这台电脑，远程只看得到项目名称。
     *
     * <p>项目文件夹与设过名单的知识库有重叠就算：在知识库里面，或者把知识库包在里面。不去读名单里具体是哪几个文件夹，
     * 宁可多拦。查不清也算。没有自选文件夹的项目由程序存放，不会与知识库重叠。
     * 名单文件不在了，按这台电脑记住的上次名单算。项目之外用到这类笔记的对话，见 {@link #history} 和 {@link #conversations}。
     */
    boolean contentWithheld(Project project) {
        String folder = project.getLocalRoot();
        if (folder == null || folder.isBlank()) return false;
        if (ProjectFileAccessService.hasLocalAiPlace(project.getId())) return true;
        try {
            Path root = real(Path.of(folder));
            for (Path at = root; at != null; at = at.getParent()) if (listed(at)) return true;
            Path library = vault.rootIfPresent();
            return library != null && real(library).startsWith(root) && listed(library);
        } catch (IOException | RuntimeException e) {
            return true;
        }
    }

    /** 名单在（占位文件、冲突副本也算），或者看不出在不在。 */
    private static boolean listed(Path folder) {
        return !Files.notExists(folder.resolve(LOCAL_AI_LIST)) || VaultLocalAiFolders.mayHoldList(folder);
    }

    /** 解析链接；已经不在磁盘上的按字面算。 */
    private static Path real(Path path) throws IOException {
        return Files.exists(path) ? path.toRealPath() : path.toAbsolutePath().normalize();
    }

    // ---------------------------------------------------------------- 对话

    /** 翻页的位置：置顶、时间、编号三样一起比，同一时刻的几段对话不会漏。 */
    private record Place(boolean pinned, LocalDateTime at, String id) {
        static final Comparator<Place> ORDER = Comparator.comparing(Place::pinned).thenComparing(Place::at).thenComparing(Place::id).reversed();

        static Place of(Map<String, Object> row) {
            return new Place(Boolean.TRUE.equals(row.get("pinned")), (LocalDateTime) row.get("updatedAt"), (String) row.get("conversationId"));
        }

        static Place parse(String cursor) {
            try {
                String[] parts = cursor.split("\\|", 3);
                return new Place("1".equals(parts[0]), LocalDateTime.parse(parts[1]), parts[2]);
            } catch (RuntimeException e) {
                throw new RemoteAccessException(REQUEST_INVALID);
            }
        }

        @Override
        public String toString() {
            return (pinned ? "1" : "0") + "|" + at + "|" + id;
        }
    }

    private Map<String, Object> conversations(Long userId, Project project, String cursor) {
        Place after = cursor == null ? null : Place.parse(cursor);
        List<Map<String, Object>> rows = messages.listConversations(project.getId(), userId).stream()
                .filter(row -> after == null || Place.ORDER.compare(Place.of(row), after) > 0)
                .sorted(Comparator.comparing(Place::of, Place.ORDER))
                .filter(row -> !messages.localOnly((String) row.get("conversationId"))) // 排在后面：只查这一页用得到的
                .limit(PAGE_SIZE + 1).toList();
        List<Map<String, Object>> shown = new ArrayList<>();
        for (Map<String, Object> row : rows.subList(0, Math.min(PAGE_SIZE, rows.size()))) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", row.get("conversationId"));
            m.put("title", DesktopAssistantRelayService.cut((String) row.get("title"), MAX_TITLE_CHARS));
            m.put("updatedAt", DesktopAssistantRelayService.time((LocalDateTime) row.get("updatedAt")));
            m.put("pinned", Boolean.TRUE.equals(row.get("pinned")));
            shown.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("conversations", shown);
        out.put("nextCursor", rows.size() > PAGE_SIZE ? Place.of(rows.get(PAGE_SIZE - 1)).toString() : null);
        return out;
    }

    /** 最近一页，或 before 之前的一页，按时间正序。 */
    private Map<String, Object> history(Long userId, Project project, String conversation, String before) {
        if (conversation == null || before != null && !before.matches("[0-9]{1,18}")) throw new RemoteAccessException(REQUEST_INVALID);
        turns.requireConversation(userId, project.getId(), conversation);
        // 先看在不在跑、再读消息、再看一次：两次都没在跑，读到的才是写完的回答
        String runId = orchestrator.activeRunId(conversation);
        List<ProjectAiMessage> rows = messages.listByConversationIdPage(conversation, before == null ? null : Long.valueOf(before), PAGE_SIZE);
        // 读完消息再看标记：标记总是先于用到笔记的回答落库
        if (messages.localOnly(conversation)) throw new RemoteAccessException(CONVERSATION_GONE);
        boolean running = runId != null || orchestrator.hasActiveRun(conversation);
        // 正在写的回答只会在最近一页，写完才给
        int unfinished = running && before == null
                ? DesktopAssistantRelayService.currentTurnStart(inbox, rows, conversation, runId) : rows.size();
        ProjectAiMessage last = rows.isEmpty() ? null : rows.get(rows.size() - 1);
        RemoteChatTurns.Waiting waiting = running || before != null ? null : turns.waiting(userId, project.getId(), conversation, last);
        List<Map<String, Object>> shown = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            ProjectAiMessage row = rows.get(i);
            boolean user = "USER".equals(row.getRole());
            if (!user && (i >= unfinished || !"ASSISTANT".equals(row.getRole()))) continue;
            // 归属按首条消息认；中途混进别人或别的项目的行也不给
            if (row.getUserId() != null && !row.getUserId().equals(userId)
                    || row.getProjectId() != null && !Objects.equals(row.getProjectId(), project.getId())) continue;
            String text = user ? MobileChatText.user(row.getContent(), row.getDisplayContent())
                    : MobileChatText.assistant(row.getContent(), row.getDisplayContent(), waiting != null && row == last);
            boolean stopped = !user && (MobileChatText.stopped(row.getContent()) || MobileChatText.cutByError(row.getContent()));
            if (text.isEmpty() && !stopped) continue;
            shown.add(DesktopAssistantRelayService.message(row, user, text, stopped));
        }
        Long earliest = rows.isEmpty() ? null : rows.get(0).getId();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("messages", shown);
        out.put("running", running);
        out.put("question", waiting == null ? null : waiting.view());
        // 按读到的最早一行算，不按给出去的：整页都是不给看的行时也能接着往前翻
        out.put("nextBefore", messages.hasMoreBefore(conversation, earliest) ? String.valueOf(earliest) : null);
        return out;
    }
}
