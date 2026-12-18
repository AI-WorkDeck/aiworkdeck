// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.model.entity.AssistantAssignment;
import com.checkba.service.LangText;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ai.ConversationIssuanceService;
import com.checkba.service.ai.SseEmitterService;
import com.checkba.service.assignment.AssignmentDraft;
import com.checkba.service.assignment.AssignmentService;
import com.checkba.service.assignment.AssignmentTexts;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * 交办（dev-board#2509）：律师在对话里交给 AI 助手一件长期任务，之后由后台引擎按触发条件自动运行。
 * 执行前必须经确认卡（{@code @ToolMeta(confirm = true)}）；只在桌面端提供；子 Agent 与交办自己的运行都拿不到。
 */
@Component
public class AssignmentTools implements AgentToolComponent {

    public static final String TOOL = "create_assignment";

    private final AssignmentService assignments;
    private final ProjectAiMessageService messages;
    private final SseEmitterService sse;
    private final boolean localMode;

    public AssignmentTools(AssignmentService assignments, ProjectAiMessageService messages, SseEmitterService sse,
                           @Value("${security.local-mode:false}") boolean localMode) {
        this.assignments = assignments;
        this.messages = messages;
        this.sse = sse;
        this.localMode = localMode;
    }

    @Override
    public boolean isAvailable() {
        return localMode;
    }

    /** 这类会话里不下发交办工具：交办自己的运行不能再建交办。 */
    public static Set<String> hiddenInScope(String conversationScope) {
        return ConversationIssuanceService.ASSIGNMENT_SCOPE.equals(conversationScope) ? Set.of(TOOL) : Set.of();
    }

    @Tool("为当前项目设一条交办：以后 AI 助手会自动重复做同一件事。"
            + "何时用：用户要你以后每当某事发生、或按固定时间去做一件事（「以后对方每发来新文件，先出摘要和风险清单」「每周一上午出本案进展」"
            + "「每次…都…」「from now on whenever…」「every Monday…」），这是交办，调用本工具；"
            + "不要存成记忆或偏好——记忆只记事实和回答方式上的偏好。"
            + "触发方式只有两种：NEW_FILE（有新文件进入本项目）和 SCHEDULE（每天或每周的固定时间）。"
            + "用户要按日期触发（如期限前一周）时，告诉用户暂不支持，不要调用本工具。"
            + "每次运行只读文件、把结果存成新文件，不改原文件。"
            + "不要在文字里请用户确认：设立前会自动弹出确认卡。"
            + "title 与 instruction 用用户的语言写；instruction 只写每次做什么，一句话，不重复触发条件，不加用户没要求的步骤。")
    @ToolMeta(displayName = "交办", category = "task", access = ToolMeta.Access.WRITE, confirm = true)
    public String create_assignment(
            @P("简短标题，不超过 12 个汉字，如「新文件摘要」") String title,
            @P("每次做什么：一句话，约 40 字以内，如「出摘要和风险清单」；不写何时触发（由 triggerType 表达），不添加用户没说的步骤") String instruction,
            @P("NEW_FILE 或 SCHEDULE") String triggerType,
            @P(value = "SCHEDULE 时填 DAILY 或 WEEKLY", required = false) String frequency,
            @P(value = "WEEKLY 时填星期几，1=周一 … 7=周日", required = false) Integer dayOfWeek,
            @P(value = "SCHEDULE 时填 24 小时制本地时间 HH:mm；用户只说「上午」等没给时刻时填 09:00", required = false) String timeOfDay,
            Long projectId,
            String conversationId,
            Long userId) {
        if (!localMode) {
            return "Error: " + LangText.of("交办只在桌面端可用。", "Standing instructions are only available in the desktop app.");
        }
        if (projectId == null || userId == null) {
            return "Error: " + LangText.of("交办要在项目对话里设置。", "Set up standing instructions from a project conversation.");
        }
        if (!hiddenInScope(messages.conversationScopeOf(conversationId)).isEmpty()) {
            return "Error: " + LangText.of("交办运行中不能再新建交办。", "A standing instruction run cannot create another one.");
        }
        AssignmentDraft draft;
        try {
            draft = new AssignmentDraft(title, instruction, triggerType, frequency, dayOfWeek, timeOfDay).validate();
        } catch (IllegalArgumentException e) {
            return "Error: " + e.getMessage() + LangText.of(" 交办没有建立。", " Nothing was set up.");
        }
        AssistantAssignment created;
        try {
            created = assignments.create(draft, projectId, userId, conversationId,
                    ToolContextHolder.currentModelId(), LangText.localeCode());
        } catch (IllegalArgumentException e) {
            return "Error: " + e.getMessage() + LangText.of(" 交办没有建立。", " Nothing was set up.");
        }
        if (sse != null && conversationId != null) {
            sse.send(conversationId, "client_action",
                    "{\"action\":\"assignment_changed\",\"projectId\":" + projectId + "}");
        }
        String when = AssignmentTexts.when(created);
        return LangText.of(
                "已设好交办「" + created.getTitle() + "」：" + when + "自动运行。结果会存成新文件，并出现在消息中心的待处理里。"
                        + "用一两句话告诉用户已设好，可以在 AI 面板顶部的「交办」里暂停、修改或删除。",
                "Standing instruction \"" + created.getTitle() + "\" is set: it runs " + lowerFirst(when) + ". "
                        + "Results are saved as new files and appear under Pending in the message center. "
                        + "Tell the user in a sentence or two that it is set, and that they can pause, edit or delete it "
                        + "from Standing instructions at the top of the AI panel.");
    }

    private static String lowerFirst(String s) {
        return s == null || s.isEmpty() ? "" : Character.toLowerCase(s.charAt(0)) + s.substring(1);
    }
}
