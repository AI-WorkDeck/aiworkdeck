// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.mobile;

import com.checkba.config.AiModelProperties;
import com.checkba.controller.ai.AiAgentController.AgentChatRequest;
import com.checkba.model.entity.AgentInboxItem;
import com.checkba.model.entity.AgentRunRecord;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectAiMessage;
import com.checkba.model.entity.UserAssistant;
import com.checkba.repository.AgentInboxItemRepository;
import com.checkba.repository.AgentRunRecordRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.LangText;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.ai.AgentInboxService;
import com.checkba.service.ai.AgentOrchestrator;
import com.checkba.service.ai.AgentRunStateService;
import com.checkba.service.ai.AiFailureNotices;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.ConversationIssuanceService;
import com.checkba.service.ai.MobileChatText;
import com.checkba.service.ai.SseEmitterService;
import com.checkba.service.account.AccountException;
import com.checkba.service.assignment.AssignmentConfirmCard;
import com.checkba.service.assignment.AssignmentConfirmation;
import com.checkba.service.assignment.AssignmentCost;
import com.checkba.service.assignment.AssignmentService;
import com.checkba.service.assistant.AssignmentTargets;
import com.checkba.service.assistant.AssistantException;
import com.checkba.service.assistant.AssistantService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 桌面端处理手机「助理」的中转动作（dev-board#2588）：列助理、看交办、对话。
 *
 * <p>对话与桌面上手动发起的一轮是同一条入口（inbox → 编排器），模型路由、脱敏、可见范围、花费都一样；
 * 收下即回执，不等回答，手机轮询 {@code CHAT_HISTORY}。需要确认的卡以「问题 + 选项」回给手机，
 * 没答之前什么都不执行。正文不进本类的日志。
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class DesktopAssistantRelayService {

    /** 云端据此分清「助理动作」与收件箱动作；加动作时旧桌面自动得到「请更新」。 */
    static final Set<String> ACTIONS = Set.of("ASSISTANTS", "TASKS", "CHAT_HISTORY", "CHAT_SEND", "CHAT_ANSWER", "CHAT_STOP");
    static final int MAX_MESSAGE_CHARS = 8_000;
    static final int MAX_SHOWN_CHARS = 20_000;
    /** 一次最多给最近这么多条：更早的在电脑上看。 */
    static final int HISTORY_LIMIT = 100;
    private static final String KEY_PREFIX = AgentInboxService.PHONE_KEY_PREFIX;
    /** 同一请求编号带着另一段话再来：不是重发，这条没发出去（CHAT_SEND 回执的 kind）。 */
    static final String REQUEST_REUSED = "REQUEST_REUSED";
    private static final Set<String> FILE_READERS = Set.of("read_matter_file", "extract_file_text");

    private final AssistantService assistants;
    private final AssignmentService assignments;
    private final AssignmentCost cost;
    private final AssignmentTargets targets;
    private final ConversationIssuanceService issuance;
    private final ProjectAiMessageService messages;
    private final AgentInboxService inbox;
    private final AgentInboxItemRepository inboxRows;
    private final AgentOrchestrator orchestrator;
    private final AgentRunStateService runStates;
    private final AgentRunRecordRepository runRecords;
    private final ChatModelFactory models;
    private final SseEmitterService sse;
    private final ProjectFileRepository files;
    /** 停用开关（云端、桌面各读一次）：关着时云端回 ASSISTANTS_DISABLED，桌面取件时报 off、也不处理。 */
    @Value("${mobile.relay.assistants-enabled:true}")
    private boolean enabled = true;
    /**
     * full = 契约里的全部字段；其他值按 minimal：助理列表、交办与对话动作里，交办的指令全文、案件名、触发目标名、
     * 花费与上限、正在读的文件名不发给手机（字段还在，值为 null）。
     * 只管本类的动作：收件箱的 LIST / DETAIL / DECIDE 不受它管，照发完整回报（v0.97.0 已上线的形状）。
     */
    @Value("${mobile.relay.assistants-detail:full}")
    private String detail = "full";

    boolean enabled() {
        return enabled;
    }

    void requireOwn(Long userId, Long assistantId) {
        if (gone(userId, assistantId)) throw MobileAssistantRelayException.gone();
    }

    private boolean gone(Long userId, Long assistantId) {
        try {
            assistants.requireOwn(userId, assistantId);
            return false;
        } catch (AssistantException e) {
            return true;
        }
    }

    /** 失败之后问的：查不出来就当还在，回通用的失败。 */
    private boolean foundGone(Long userId, Long assistantId) {
        try {
            return assistantId != null && gone(userId, assistantId);
        } catch (RuntimeException e) {
            log.warn("手机助理：查不出助理是否还在 type={}", e.getClass().getSimpleName());
            return false;
        }
    }

    /** 刚收到、没有耽搁过的请求。 */
    Map<String, Object> handle(Long userId, String action, Map<String, Object> raw) {
        return handle(userId, action, raw, RelayDeadline.startingNow());
    }

    /** 处理一个动作，永不抛异常：{ok:true, data} 或 {ok:false, error, code?}。userId 恒为本机用户，不取自线上。过期的不写任何东西。 */
    Map<String, Object> handle(Long userId, String action, Map<String, Object> raw, RelayDeadline deadline) {
        if (!enabled) return refused(MobileAssistantRelayException.disabled());
        Long id = null;
        try {
            Map<String, Object> p = checked(action, raw);
            id = (Long) p.get("assistantId");
            Map<String, Object> data = switch (action) {
                case "ASSISTANTS" -> assistants(userId);
                case "TASKS" -> tasks(userId, id);
                case "CHAT_HISTORY" -> history(userId, id, (String) p.get("conversationId"), (Long) p.get("after"));
                case "CHAT_SEND" -> send(userId, id, (String) p.get("requestId"), (String) p.get("conversationId"), (String) p.get("text"), deadline);
                case "CHAT_ANSWER" -> answer(userId, id, (String) p.get("conversationId"), (String) p.get("questionId"), (String) p.get("optionId"), deadline);
                case "CHAT_STOP" -> stop(userId, id, (String) p.get("conversationId"), deadline);
                default -> throw new MobileAssistantRelayException(MobileAssistantRelayException.UNKNOWN_ACTION,
                        LangText.of("不支持的操作", "Unsupported action"));
            };
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("data", data);
            return out;
        } catch (MobileAssistantRelayException e) {
            return refused(e);
        } catch (AccountException e) {
            return refused(new MobileAssistantRelayException(accountKind(AgentOrchestrator.assignmentAccountKey(e)), MobileChatText.notice(e.getMessage())));
        } catch (IllegalArgumentException | SecurityException e) {
            // 核对之后、收下之前助理被删掉时，编排器拒绝这一轮：同样是「助理已不在」
            return refused(foundGone(userId, id) ? MobileAssistantRelayException.gone()
                    : new MobileAssistantRelayException(null, e.getMessage()));
        } catch (RuntimeException e) {
            // 助理是真删的：处理到一半对话、收件箱条目都没了，抛的不一定是上面两种
            if (foundGone(userId, id)) return refused(MobileAssistantRelayException.gone());
            log.warn("手机助理请求处理失败：action={}, type={}", action, e.getClass().getSimpleName());
            return refused(new MobileAssistantRelayException(null,
                    LangText.of("桌面端处理失败，可稍后重试。", "Desktop failed to handle the request. Try again later.")));
        }
    }

    /** 与交办运行器同一套判定（{@code OrchestratorAssignmentRunner}）；不是账户的事为 null。 */
    private static String accountKind(String failureKey) {
        return AiFailureNotices.isQuotaKey(failureKey) ? MobileAssistantRelayException.NO_BALANCE
                : AgentOrchestrator.ASSIGNMENT_SIGNED_OUT.equals(failureKey) ? MobileAssistantRelayException.NOT_SIGNED_IN : null;
    }

    static Map<String, Object> refused(MobileAssistantRelayException e) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", false);
        if (e.getKind() != null) out.put("code", e.getKind());
        if (MobileAssistantRelayException.COMMAND_EXPIRED.equals(e.getKind())) out.put("timeout", true); // 云端还在等的话，按超时告诉手机
        else out.put("error", e.getMessage());
        return out;
    }

    // ---------------------------------------------------------------- parameters

    /** 一个动作的参数：云端转发前、桌面处理前各核一遍。只留认得的字段，空的不带（可为 null 的键不会出现）。 */
    static Map<String, Object> checked(String action, Map<String, Object> raw) {
        Map<String, Object> out = new LinkedHashMap<>();
        if ("ASSISTANTS".equals(action)) return out;
        out.put("assistantId", number(raw.get("assistantId")));
        if ("TASKS".equals(action)) return out;
        String conversation = token(raw.get("conversationId"), 64);
        if (conversation != null) out.put("conversationId", conversation);
        switch (action) {
            case "CHAT_HISTORY" -> {
                if (raw.get("after") != null && !String.valueOf(raw.get("after")).isBlank()) out.put("after", number(raw.get("after")));
            }
            case "CHAT_SEND" -> {
                String text = raw.get("text") instanceof String s ? s.strip() : "";
                if (text.isEmpty() || text.length() > MAX_MESSAGE_CHARS) {
                    throw new IllegalArgumentException(LangText.of("消息不能为空，也不能超过 8000 字",
                            "A message can't be empty or longer than 8,000 characters"));
                }
                out.put("text", text);
                out.put("requestId", required(token(raw.get("requestId"), 50)));
            }
            case "CHAT_ANSWER" -> {
                required(conversation);
                out.put("questionId", required(token(raw.get("questionId"), 50)));
                out.put("optionId", required(token(raw.get("optionId"), 50)));
            }
            default -> required(conversation);
        }
        return out;
    }

    private static String required(String value) {
        if (value == null) throw invalid();
        return value;
    }

    private static String token(Object raw, int max) {
        String s = raw instanceof String v ? v.strip() : "";
        if (s.isEmpty()) return null;
        if (s.length() > max || !s.matches("[A-Za-z0-9_-]+")) throw invalid();
        return s;
    }

    private static Long number(Object raw) {
        String s = raw == null ? "" : String.valueOf(raw).strip();
        if (!s.matches("[1-9]\\d{0,17}")) throw invalid();
        return Long.valueOf(s);
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException(LangText.of("参数无效", "Invalid parameter"));
    }

    // ---------------------------------------------------------------- assistants and tasks

    @SuppressWarnings("unchecked")
    private Map<String, Object> assistants(Long userId) {
        Map<String, Object> view = assistants.listView(userId);
        cost.refreshRecentAsync();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> row : (List<Map<String, Object>>) view.get("assistants")) {
            Map<String, Object> m = new LinkedHashMap<>(row);
            m.remove("homeProjectId");
            if (minimal()) m.put("monthSpent", null);
            m.put("recentMatterName", minimal() ? null : assistants.coveredMatters(assistants.requireOwn(userId, (Long) row.get("id"))).stream()
                    .max(Comparator.comparing(Project::getUpdatedAt, Comparator.nullsFirst(Comparator.naturalOrder())))
                    .map(Project::getName).orElse(null));
            rows.add(wire(m));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("assistants", rows);
        out.put("pendingTotal", view.get("pendingTotal"));
        return out;
    }

    private Map<String, Object> tasks(Long userId, Long assistantId) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> view : assistants.assignmentsView(userId, assistantId)) {
            Map<String, Object> m = pick(view, "id", "title", "instruction", "projectName", "trigger", "state", "pausedReason",
                    "lastRun", "nextFireAt", "spentMonth", "capCents", "capCurrency");
            Map<String, Object> trigger = pick(view.get("trigger"), "type", "frequency", "dayOfWeek", "timeOfDay", "targetDate", "leadDays", "targetLabel");
            if (minimal() && trigger != null) trigger.put("targetLabel", null);
            m.put("trigger", trigger);
            m.put("lastRun", pick(view.get("lastRun"), "id", "status", "decision", "queuedAt", "startedAt", "finishedAt"));
            m.put("spentMonth", pick(view.get("spentMonth"), "cents", "currency", "pending", "estimate", "unknown"));
            Map<String, Object> waiting = new LinkedHashMap<>();
            waiting.put("count", view.get("waitingFiles") instanceof Map<?, ?> w ? w.get("count") : 0);
            m.put("waitingFiles", waiting);
            if (minimal()) for (String key : List.of("instruction", "projectName", "spentMonth", "capCents")) m.put(key, null);
            rows.add(wire(m));
        }
        cost.refreshRecentAsync();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("assignments", rows);
        return out;
    }

    private boolean minimal() {
        return !"full".equalsIgnoreCase(detail.strip());
    }

    private static Map<String, Object> pick(Object view, String... keys) {
        if (!(view instanceof Map<?, ?> source)) return null;
        Map<String, Object> out = new LinkedHashMap<>();
        for (String key : keys) out.put(key, source.get(key));
        return out;
    }

    /** 时间写成 UTC 文本：中转客户端的序列化器不认 java.time，也不能让手机与云端看出电脑在哪个时区。 */
    private static Map<String, Object> wire(Map<String, Object> view) {
        view.replaceAll((key, value) -> value instanceof LocalDateTime t ? time(t)
                : value instanceof Map<?, ?> nested ? wire(pick(nested, nested.keySet().toArray(String[]::new))) : value);
        return view;
    }

    static String time(LocalDateTime t) {
        return MobileAssignmentInboxService.utcTime(t, ZoneId.systemDefault());
    }

    // ---------------------------------------------------------------- chat: reading

    private Map<String, Object> history(Long userId, Long assistantId, String requested, Long after) {
        UserAssistant a = assistants.requireOwnForChat(userId, assistantId);
        String conversation = requested == null ? latestConversation(userId, a) : requireConversation(userId, a, requested);
        List<Map<String, Object>> shown = new ArrayList<>();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("conversationId", conversation);
        out.put("messages", shown);
        out.put("running", false);
        out.put("activity", null);
        out.put("question", null);
        out.put("failure", null);
        if (conversation == null) return out;

        // 先看在不在跑、再读消息、再看一次：两次都没在跑，读到的才是写完的回答
        String runId = orchestrator.activeRunId(conversation);
        List<ProjectAiMessage> rows = messages.listByConversationIdPage(conversation, null, HISTORY_LIMIT);
        requireSendable(conversation);
        boolean running = runId != null || orchestrator.hasActiveRun(conversation);
        out.put("running", running);
        if (running) out.put("activity", activity(userId, conversation));
        String status = running ? null : status(conversation);
        ProjectAiMessage last = rows.isEmpty() ? null : rows.get(rows.size() - 1);
        MobileChatText.Question open = running ? null : openQuestion(status, last);
        boolean desktopOnlyConfirm = open != null
                && (com.checkba.service.ai.own.OfficialImageConfirmation.isDesktopOnlyConfirm(open.confirmKind())
                || com.checkba.service.ai.own.OfficialImageConfirmation.isOfficialImageTool(
                        awaitingTool(userId, a, conversation, open)));
        if (open != null && !desktopOnlyConfirm) {
            out.put("question", questionView(open, last, awaitingTool(userId, a, conversation, open) != null));
        }
        if (AgentRunStateService.RunStatus.ERROR.name().equals(status)) out.put("failure", failure(conversation, last));

        int unfinished = running ? currentTurnStart(inbox, rows, conversation, runId) : rows.size();
        for (int i = 0; i < rows.size(); i++) {
            ProjectAiMessage row = rows.get(i);
            if (after != null && row.getId() <= after) continue;
            boolean user = "USER".equals(row.getRole());
            // 这一轮还没写完的回答不给：手机按消息编号往后取，先给半截就再也取不到完整的
            if (!user && (i >= unfinished || !"ASSISTANT".equals(row.getRole()))) continue;
            String text = user ? MobileChatText.user(row.getContent(), row.getDisplayContent())
                    : MobileChatText.assistant(row.getContent(), row.getDisplayContent(), open != null && !desktopOnlyConfirm && row == last);
            if (row == last && (AgentRunStateService.RunStatus.AWAITING_APPROVAL.name().equals(status) || desktopOnlyConfirm)) {
                text = (text + "\n\n" + MobileChatText.confirmOnDesktop()).strip();
            }
            // 没写完就停下的：律师点了停止，或更早一轮出错断掉（最近一轮的出错看 failure）。
            // 停下前只有过程、没有正文的照样给一条空的。连过程都还没有时编排器不落助理行，这里就没有这条消息：手机只能从 running=false 知道停了
            boolean stopped = !user && (MobileChatText.stopped(row.getContent())
                    || MobileChatText.cutByError(row.getContent()) && (row != last || out.get("failure") == null));
            if (text.isEmpty() && !stopped) continue;
            shown.add(message(row, user, text, stopped));
        }
        return out;
    }

    /**
     * 一条消息给手机的样子；远程工作台（{@link DesktopWorkbenchRelayService}）同一套。
     * 手机没有回答下方那一行的位置：说法条的接在这条回答后面一起给（只在取的时候接，不存），正文太长先截正文；金额的不给。
     */
    static Map<String, Object> message(ProjectAiMessage row, boolean user, String text, boolean stopped) {
        String law = user || text.isEmpty() ? "" : com.checkba.service.assignment.AssignmentTexts.legalPart(row.getAmountNote());
        if (!law.isEmpty()) law = "\n\n" + law;
        int room = MAX_SHOWN_CHARS - law.length();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", String.valueOf(row.getId()));
        m.put("role", user ? "user" : "assistant");
        m.put("text", cut(text, room) + law);
        m.put("createdAt", time(row.getCreatedAt()));
        m.put("truncated", text.length() > room);
        m.put("stopped", stopped);
        return m;
    }

    static String cut(String text, int max) {
        return text == null || text.length() <= max ? text
                : text.substring(0, Character.isHighSurrogate(text.charAt(max - 1)) ? max - 1 : max);
    }

    /** 云端对桌面回来的对话再套一遍同样的上限，不靠桌面自觉：留最近的 100 条，每条最多 2 万字；丢掉过消息时整体标 truncated。 */
    static Map<String, Object> bounded(Map<String, Object> chat) {
        List<?> given = chat.get("messages") instanceof List<?> l ? l : List.of();
        List<Object> kept = new ArrayList<>();
        for (Object row : given.subList(Math.max(0, given.size() - HISTORY_LIMIT), given.size())) {
            if (row instanceof Map<?, ?> m && m.get("text") instanceof String text && text.length() > MAX_SHOWN_CHARS) {
                Map<Object, Object> shorter = new LinkedHashMap<>(m);
                shorter.put("text", cut(text, MAX_SHOWN_CHARS));
                shorter.put("truncated", true);
                kept.add(shorter);
            } else {
                kept.add(row);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>(chat);
        out.put("messages", kept);
        if (given.size() > HISTORY_LIMIT) out.put("truncated", true);
        return out;
    }

    /** 正在跑的这一轮从哪一行之后开始：它的用户消息还没落库时，已有的行都是前几轮写完的。 */
    static int currentTurnStart(AgentInboxService inbox, List<ProjectAiMessage> rows, String conversation, String runId) {
        int lastUser = rows.size() - 1;
        while (lastUser >= 0 && !"USER".equals(rows.get(lastUser).getRole())) lastUser--;
        if (lastUser < 0) return rows.size();
        String key = rows.get(lastUser).getClientRequestId();
        boolean current = runId == null || key == null || inbox.snapshot(conversation).items().stream()
                .anyMatch(item -> runId.equals(item.runId()) && key.equals(item.clientRequestId()));
        return current ? lastUser + 1 : rows.size();
    }

    /** 最近一轮为什么没成；下一轮开始就没有了。kind 为 null = 不是账户的事，message 照常给。 */
    private Map<String, Object> failure(String conversation, ProjectAiMessage last) {
        String key = orchestrator.assistantFailureKey(conversation);
        String notice = last != null && "ASSISTANT".equals(last.getRole()) ? last.getDisplayContent() : null;
        String message = AiFailureNotices.shown(notice, key);
        Map<String, Object> m = new LinkedHashMap<>();
        // 键只在内存里：重启过、或换模型时才发现没登录的，按落库的那句认
        String kind = accountKind(key == null && AiFailureNotices.isQuotaNotice(message) ? AiFailureNotices.QUOTA_EXHAUSTED : key);
        m.put("kind", kind == null && MobileChatText.signedOut(message) ? MobileAssistantRelayException.NOT_SIGNED_IN : kind);
        m.put("message", MobileChatText.notice(message));
        return m;
    }

    private String activity(Long userId, String conversation) {
        AgentOrchestrator.RunningStep step = orchestrator.runningStep(conversation);
        if (step == null) return null;
        boolean reading = step.fileId() != null && FILE_READERS.contains(step.tool());
        if (reading && minimal()) return LangText.of("正在读文件", "Reading a file");
        String file = !reading ? null
                : files.findById(step.fileId()).filter(f -> assignments.canUse(f.getProjectId(), userId))
                        .map(f -> f.getName()).orElse(null);
        return file == null ? step.displayName() : LangText.of("正在读〈" + file + "〉", "Reading “" + file + "”");
    }

    private String status(String conversation) {
        String status = runStates.statusName(conversation);
        return status != null ? status : runRecords.findByConversationId(conversation).map(AgentRunRecord::getStatus).orElse(null);
    }

    /** 等着律师点选项的那个提问；已经答过、或不是点一下就能答的，为 null。 */
    private static MobileChatText.Question openQuestion(String status, ProjectAiMessage last) {
        if (last == null || !"ASSISTANT".equals(last.getRole())
                || !AgentRunStateService.RunStatus.AWAITING_INPUT.name().equals(status)) return null;
        MobileChatText.Question q = MobileChatText.question(last.getContent());
        return q != null && q.choosable() ? q : null;
    }

    /** 提问是模型写得出来的文字，编号不合格式的换成消息编号，手机才答得回来。 */
    private static String questionId(MobileChatText.Question q, ProjectAiMessage row) {
        return q.id().matches("[A-Za-z0-9_-]{1,50}") ? q.id() : "q" + row.getId();
    }

    /** 真的确认卡背后等着的工具；模型自己写的提问、编号过期的为 null，按普通提问处理。 */
    private String awaitingTool(Long userId, UserAssistant a, String conversation, MobileChatText.Question q) {
        return inbox.awaitingTool(conversation, a.getHomeProjectId(), userId, q.id());
    }

    /** 确认卡（服务端认定的，不看标签）的两个选项固定是「执行 / 取消」的顺序。 */
    private static String optionId(boolean confirm, int index) {
        return confirm ? (index == 0 ? "approve" : "cancel") : "o" + (index + 1);
    }

    private static Map<String, Object> questionView(MobileChatText.Question q, ProjectAiMessage row, boolean confirm) {
        List<Map<String, Object>> options = new ArrayList<>();
        for (int i = 0; i < q.options().size(); i++) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("id", optionId(confirm, i));
            o.put("label", q.options().get(i));
            options.add(o);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", questionId(q, row));
        m.put("text", q.text());
        m.put("options", options);
        return m;
    }

    private String latestConversation(Long userId, UserAssistant a) {
        return messages.listConversations(a.getHomeProjectId(), userId).stream()
                .filter(row -> !messages.localOnly((String) row.get("conversationId"))) // 不经手机中转（dev-board#3009）
                .max(Comparator.comparing(row -> (LocalDateTime) row.get("updatedAt"), Comparator.nullsFirst(Comparator.naturalOrder())))
                .map(row -> (String) row.get("conversationId")).orElse(null);
    }

    /** 会话须是本人在这个助理工作区里的；刚签发、第一条还没落库的按签发登记认。 */
    private String requireConversation(Long userId, UserAssistant a, String conversation) {
        requireOwnConversation(userId, a, conversation);
        requireSendable(conversation);
        return conversation;
    }

    private void requireOwnConversation(Long userId, UserAssistant a, String conversation) {
        boolean stored = messages.isConversationOwnedBy(conversation, userId);
        boolean issued = !stored && userId.equals(issuance.ownerOf(conversation))
                && Objects.equals(a.getHomeProjectId(), issuance.projectOf(conversation));
        if (!stored && !issued || messages.isConversationOfAnotherProject(conversation, a.getHomeProjectId())) throw notHere();
    }

    /** 用过「只用本机 AI」笔记的对话不经手机中转（dev-board#3009）。读完消息再查一次：标记总是先于用到笔记的回答落库。 */
    private void requireSendable(String conversation) {
        if (messages.localOnly(conversation)) throw notHere();
    }

    private static IllegalArgumentException notHere() {
        return new IllegalArgumentException(LangText.of("这段对话不存在，或不是这个助理的", "This conversation doesn't exist, or isn't with this assistant"));
    }

    // ---------------------------------------------------------------- chat: writing

    /** 发送前：对话用过「只用本机 AI」的笔记，或所在案卷里有这样的文件夹，就不发，并告诉手机为什么。查不出来的也不发（dev-board#3009）。 */
    private void requireMaySend(UserAssistant a, String conversation) {
        String kind = null;
        String why = null;
        try {
            if (messages.localOnly(conversation) || ProjectFileAccessService.hasLocalAiPlaceOrThrow(a.getHomeProjectId())) {
                kind = MobileAssistantRelayException.LOCAL_ONLY_CHAT;
                why = LangText.of("这段对话只用本机 AI，不能从手机发送。请到电脑上继续。",
                        "This chat only uses the AI on your computer, so you can't send to it from the phone. Continue on your computer.");
            }
        } catch (RuntimeException e) {
            log.warn("手机助理：查不出对话是否只用本机 AI，按是处理 type={}", e.getClass().getSimpleName());
            kind = MobileAssistantRelayException.LOCAL_ONLY_UNCHECKED;
            why = LangText.of("没能确认这段对话是否只用本机 AI，所以没有发送。请稍后再试，或到电脑上继续。",
                    "Couldn't check whether this chat only uses the AI on your computer, so nothing was sent. Try again later, or continue on your computer.");
        }
        if (why != null) throw new MobileAssistantRelayException(kind, why);
    }

    /**
     * 重发、断线后补发：同一条消息可能还没起跑。已经跑过或撤回的按原样回，不再起跑。
     * 没起跑的这次又没发成，就不会自己跑起来（{@link AgentInboxService#hold}），等手机再发。
     */
    private void resend(UserAssistant a, AgentInboxItem earlier, RelayDeadline deadline) {
        String conversation = earlier.getConversationId();
        synchronized (inbox.conversationLock(conversation)) {
            AgentInboxItem row = inbox.fresh(earlier.getId()); // 等锁的时候可能已经起跑，或在电脑上撤回了
            if (AgentInboxService.isPending(row)) {
                inbox.hold(row.getId());
                requireMaySendWaiting(a, row);
                if (orchestrator.hasActiveRun(conversation)) throw MobileAssistantRelayException.busy();
            }
            deadline.check();
            start(row);
        }
    }

    /** 没起跑的一条：只用本机 AI 的撤下、让出编号；没能确认的留着编号，同一条重试还回到这段对话。持会话锁调用。 */
    private void requireMaySendWaiting(UserAssistant a, AgentInboxItem row) {
        try {
            requireMaySend(a, row.getConversationId());
        } catch (MobileAssistantRelayException refused) {
            inbox.hold(row.getId());
            if (MobileAssistantRelayException.LOCAL_ONLY_CHAT.equals(refused.getKind())) {
                try {
                    inbox.discardUnstarted(row.getId());
                } catch (RuntimeException e) {
                    log.warn("手机助理：没能撤下未起跑的消息 type={}", e.getClass().getSimpleName());
                }
            }
            throw refused;
        }
    }

    /** 编号被另一句话用了：原来那条还没起跑、对话又不能发，也不留着以后跑。普通对话里的不动。 */
    private void withdrawIfNotSendable(UserAssistant a, AgentInboxItem earlier) {
        synchronized (inbox.conversationLock(earlier.getConversationId())) {
            AgentInboxItem row = inbox.fresh(earlier.getId());
            if (!AgentInboxService.isPending(row)) return;
            try {
                requireMaySendWaiting(a, row);
            } catch (MobileAssistantRelayException refused) {
                // 手机照样收到 REQUEST_REUSED
            }
        }
    }

    private synchronized Map<String, Object> send(Long userId, Long assistantId, String requestId, String requested, String text,
                                                  RelayDeadline deadline) {
        deadline.check(); // 可能排在另一条后面等过锁；requireOwnForChat 会补建工作区
        UserAssistant a = assistants.requireOwnForChat(userId, assistantId);
        String key = KEY_PREFIX + requestId;
        // 重发：回第一次那条的会话，不产生第二条（新对话第一次的回执丢了，手机还不知道会话编号）
        AgentInboxItem earlier = inboxRows.findFirstByUserIdAndProjectIdAndClientRequestId(userId, a.getHomeProjectId(), key).orElse(null);
        String conversation;
        boolean reused = earlier != null && !AgentInboxService.DELETED.equals(earlier.getState()) && !text.equals(earlier.getMessage());
        if (reused) {
            conversation = earlier.getConversationId();
            withdrawIfNotSendable(a, earlier);
        } else if (earlier != null) {
            conversation = earlier.getConversationId();
            resend(a, earlier, deadline);
        } else {
            if (requested != null) requireOwnConversation(userId, a, requested);
            conversation = requested != null ? requested : issuance.issue(userId, a.getHomeProjectId());
            requireMaySend(a, conversation);
            submit(userId, a, conversation, text, null, key, deadline);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("conversationId", conversation);
        out.put("accepted", !reused);
        out.put("kind", reused ? REQUEST_REUSED : null);
        return out;
    }

    private void submit(Long userId, UserAssistant a, String conversation, String message, String displayText, String key,
                        RelayDeadline deadline) {
        models.ensurePaidAccess(userId);
        AgentChatRequest request = new AgentChatRequest();
        request.setProjectId(a.getHomeProjectId());
        request.setConversationId(conversation);
        request.setMessage(message);
        request.setDisplayText(displayText);
        request.setClientRequestId(key);
        request.setSubmissionMode(AgentInboxService.QUEUE);
        // 本地 Ollama 没有带工具的流式接口，桌面上也只给「问答」
        request.setMode(models.resolveProvider() == AiModelProperties.Provider.OLLAMA || models.ownAccountAskOnly()
                ? "ASK" : "AGENT");
        request.setClientCapability("none");
        request.setModel(model(userId));
        request.setAppLanguage(LangText.localeCode());
        synchronized (inbox.conversationLock(conversation)) {
            requireMaySend(a, conversation); // 核对账户的时候可能刚标上
            if (orchestrator.hasActiveRun(conversation)) throw MobileAssistantRelayException.busy();
            deadline.check(); // 核对账户要联网，可能耽搁
            AgentInboxItem item = inbox.submit(request, userId);
            if (deadline.expired()) { // 刚存下就睡着了：作废并让出编号，手机重发时才不会跑两轮
                inbox.discardUnstarted(item.getId());
                throw MobileAssistantRelayException.expired();
            }
            start(item);
        }
    }

    /** 交给编排器，立即返回。emitApplied：桌面上正开着这段对话的话，那边也看得到手机发来的这一条。 */
    private void start(AgentInboxItem item) {
        if (AgentInboxService.DELETED.equals(item.getState())) {
            throw new IllegalArgumentException(LangText.of("这条消息已经撤回了", "This message was withdrawn"));
        }
        String run;
        try {
            run = orchestrator.acceptInboxSubmission(item.getId(), true);
        } catch (RuntimeException e) {
            inbox.discardUnstarted(item.getId());
            throw e;
        }
        if (run == null) {
            inbox.discardUnstarted(item.getId());
            throw new IllegalArgumentException(LangText.branded("电脑上的 [[brand]] 正在重启，请稍后再试。",
                    "[[brand]] on your computer is restarting. Please try again in a moment."));
        }
    }

    /** 律师在电脑上最近一次对话用的模型；从没发过时是智能模式，与桌面第一次打开时相同。 */
    private String model(Long userId) {
        for (AgentInboxItem row : inboxRows.findRecentChatInput(userId, PageRequest.of(0, 1))) {
            try {
                String model = inbox.requestMetadataOf(row).getModel();
                if (model != null && !model.isBlank()) return model;
            } catch (IllegalStateException unreadable) {
                // 读不出就用智能模式
            }
        }
        return "auto";
    }

    private synchronized Map<String, Object> answer(Long userId, Long assistantId, String requested, String questionId, String optionId,
                                                    RelayDeadline deadline) {
        deadline.check();
        UserAssistant a = assistants.requireOwnForChat(userId, assistantId);
        String conversation = requested;
        requireOwnConversation(userId, a, conversation);
        requireMaySend(a, conversation); // 与发送同一套检查，在联网核对账户之前
        List<ProjectAiMessage> rows = messages.listByConversationIdPage(conversation, null, 1);
        requireMaySend(a, conversation); // 标记总是先于用到笔记的回答落库
        ProjectAiMessage last = rows.isEmpty() ? null : rows.get(0);
        MobileChatText.Question q = orchestrator.hasActiveRun(conversation) ? null : openQuestion(status(conversation), last);
        int chosen = -1;
        // 只认此刻等着的那个提问和它自己的选项；对不上就什么都不做
        String tool = q == null ? null : awaitingTool(userId, a, conversation, q);
        if (q != null && (com.checkba.service.ai.own.OfficialImageConfirmation.isDesktopOnlyConfirm(q.confirmKind())
                || com.checkba.service.ai.own.OfficialImageConfirmation.isOfficialImageTool(tool))) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("accepted", false);
            return out;
        }
        if (q != null && questionId(q, last).equals(questionId)) {
            for (int i = 0; i < q.options().size(); i++) if (optionId(tool != null, i).equals(optionId)) chosen = i;
        }
        boolean accepted = chosen >= 0;
        if (accepted) deadline.check();
        if (accepted && AssignmentConfirmation.TOOL.equals(tool)) {
            Map<String, Object> done = new AssignmentConfirmCard(assignments, inbox, messages, runStates, sse, targets)
                    .decide(userId, a.getHomeProjectId(), conversation, q.id(), chosen == 0, model(userId));
            accepted = !AssignmentConfirmCard.ALREADY_HANDLED.equals(done.get("status"));
        } else if (accepted) {
            String label = q.options().get(chosen);
            submit(userId, a, conversation, q.answer(label), label, KEY_PREFIX + "answer-" + last.getId(), deadline);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("accepted", accepted);
        return out;
    }

    private Map<String, Object> stop(Long userId, Long assistantId, String requested, RelayDeadline deadline) {
        UserAssistant a = assistants.requireOwnForChat(userId, assistantId);
        String conversation = requireConversation(userId, a, requested);
        Map<String, Object> out = new LinkedHashMap<>();
        deadline.check(); // 过了这么久，正在回答的可能已经是另一条
        out.put("stopped", orchestrator.setCancelled(conversation));
        return out;
    }
}
