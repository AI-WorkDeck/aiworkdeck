// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.model.entity.AssistantAssignment;
import com.checkba.model.entity.Project;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.LangText;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ai.ClientCapabilityService;
import com.checkba.service.ai.ConversationIssuanceService;
import com.checkba.service.ai.SseEmitterService;
import com.checkba.service.assignment.AssignmentConfirmation;
import com.checkba.service.assignment.AssignmentDraft;
import com.checkba.service.assignment.AssignmentService;
import com.checkba.service.assignment.AssignmentTexts;
import com.checkba.service.assistant.AssignmentTargets;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.springframework.beans.factory.annotation.Autowired;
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

    private ProjectRepository projects;
    private ClientCapabilityService capabilities;

    @Autowired(required = false)
    public void setProjects(ProjectRepository projects) {
        this.projects = projects;
    }

    @Autowired(required = false)
    public void setCapabilities(ClientCapabilityService capabilities) {
        this.capabilities = capabilities;
    }

    /** 交办落在哪个案件、归哪个助理（dev-board#2588）；手工装配的测试里为 null，行为与没有助理时一样。 */
    private AssignmentTargets targets;

    @Autowired(required = false)
    public void setTargets(AssignmentTargets targets) {
        this.targets = targets;
    }

    /** 这份参数在这次对话里要建到哪儿；没有接上时为 null（建在当前项目）。 */
    public AssignmentTargets.Target target(String argsJson, Long projectId, Long userId) {
        return targets == null || !localMode || projectId == null || userId == null ? null : targets.resolve(argsJson, projectId, userId);
    }

    @Override
    public boolean isAvailable() {
        return localMode;
    }

    /**
     * 这一轮能不能设交办；null = 能，否则是交给模型转述的原因（dev-board#2509 复审 5 / 17）。
     * 与前端 {@code assignmentsAvailable}（桌面 + 有名字的项目 + 不是随手工作区 + 不是客户视角）同一口径，
     * 另加 Office / WPS 任务窗格：那几处都没有「交办」列表，建了就既看不到也停不了。编排器据此不下发，工具里再拦一次。
     */
    public String unavailableReason(Long projectId, Long userId, String conversationId) {
        if (!localMode) {
            return LangText.of("交办只在桌面端可用。", "Standing instructions are only available in the desktop app.");
        }
        if (capabilities != null && conversationId != null) {
            ClientCapabilityService.Capability cap = capabilities.capabilityOf(conversationId);
            if (cap == ClientCapabilityService.Capability.OFFICE || cap == ClientCapabilityService.Capability.WEB) {
                return LangText.of("交办要在桌面端工作台的项目对话里设置，这里设不了。",
                        "Set up standing instructions from a project chat in the desktop workbench, not here.");
            }
        }
        if (projectId == null || userId == null) {
            return LangText.of("交办要在项目对话里设置。", "Set up standing instructions from a project conversation.");
        }
        if (projects != null) {
            Project p = projects.findById(projectId).orElse(null);
            // 助理对话里可以设：建到哪个案件由 matterId 定（target）
            boolean assistantChat = p != null && targets != null && targets.assistantChat(projectId, userId);
            if (p == null || (p.isHiddenWorkspace() && !assistantChat)) {
                return LangText.of("交办只能设在正式项目里，这里设不了。先把材料放进一个项目，再在项目对话里设置。",
                        "Standing instructions can only be set in a project. Put the material in a project and set it up from that project's chat.");
            }
        }
        if (assignments != null && !assignments.canUse(projectId, userId)) {
            return LangText.of("你在这个项目里不能设交办。", "You cannot set up standing instructions in this project.");
        }
        return null;
    }

    /**
     * 这次对话里交办工具到底下不下发——唯一的判定（复审 M1）：工具清单、提示里的交办规则、
     * 「该调交办没调」的补一轮提醒，都只认它。交办自己的运行（assignment 作用域）也不下发。
     */
    public boolean offeredIn(Long projectId, Long userId, String conversationId) {
        if (!isAvailable() || unavailableReason(projectId, userId, conversationId) != null) return false;
        String scope = messages == null || conversationId == null ? null : messages.conversationScopeOf(conversationId);
        return hiddenInScope(scope).isEmpty();
    }

    /** 这类会话里不下发交办工具：交办自己的运行不能再建交办。 */
    public static Set<String> hiddenInScope(String conversationScope) {
        return ConversationIssuanceService.ASSIGNMENT_SCOPE.equals(conversationScope) ? Set.of(TOOL) : Set.of();
    }

    @Tool("为当前项目设一条交办：以后 AI 助手会自动重复做同一件事，或在指定日期前自动执行。"
            + "何时用：用户要你以后每当某事发生、按固定时间、或在开庭/截止等日期前若干天做事"
            + "（「以后对方每发来新文件，先出摘要和风险清单」「每周一上午出本案进展」"
            + "「每次…都…」「from now on whenever…」「every Monday…」“开庭前 7 天备好材料清单”），这是交办，调用本工具；"
            + "不要存成记忆或偏好——记忆只记事实和回答方式上的偏好。"
            + "触发：NEW_FILE（新文件）、SCHEDULE（每天/每周）、DATE_APPROACHING（目标日期前 N 天；已有日程先用 task_list 查日期与事项 ID）。"
            + "产出：默认 NEW_DRAFT（新文件，不改原文件）；要求用修订模式提修改建议时用 PROPOSE_REVISION（仅生成待审修订，接受前不改原文件）。"
            + "不要在文字里请用户确认：设立前会自动弹出确认卡。"
            + "title 与 instruction 用用户的语言写；instruction 尽量照用户原话只写每次做什么，一句话，不重复触发条件，不加括号补充，不加未要求步骤，不要替用户编造未说明的代理立场。")
    @ToolMeta(displayName = "设置交办", category = "task", access = ToolMeta.Access.WRITE, confirm = true)
    public String create_assignment(
            @P("简短标题，一个完整的短语，16 个汉字以内（英文约 40 个字符以内），如「新文件摘要与风险清单」；宁可换个说法也不要从词中间截断，不要写成「新文件摘要与风险」这样说了一半的标题") String title,
            @P("每次做什么，尽量照用户原话，一句话、40 字以内，如用户说「以后对方每发来新文件，先出摘要和风险清单」就写「先出摘要和风险清单」。不写何时触发（「每发来新文件时」「每周一」由 triggerType 表达），不加括号补充说明，不添加用户没说的步骤（例如不要加「再按用户指令做进一步处理」），也不编造未说明的代理立场") String instruction,
            @P("NEW_FILE、SCHEDULE 或 DATE_APPROACHING") String triggerType,
            @P(value = "SCHEDULE 时填 DAILY 或 WEEKLY", required = false) String frequency,
            @P(value = "WEEKLY 时填星期几，1=周一 … 7=周日", required = false) Integer dayOfWeek,
            @P(value = "SCHEDULE 或 DATE_APPROACHING 时填本地时间 HH:mm；用户只说「上午」等没给时刻时填 09:00", required = false) String timeOfDay,
            @P(value = "DATE_APPROACHING 目标日期 yyyy-MM-dd", required = false) String targetDate,
            @P(value = "DATE_APPROACHING 提前天数（0–365）", required = false) Integer leadDays,
            @P(value = "DATE_APPROACHING 目标名称（如“开庭”）", required = false) String targetLabel,
            @P(value = "DATE_APPROACHING 关联已有日程的 task_list ID", required = false) Long sourceTaskId,
            @P(value = "NEW_DRAFT（默认）或 PROPOSE_REVISION（待审修订建议）", required = false) String outputMode,
            // 说明以 ToolRegistry.ASSISTANT_PARAM_MARKER 开头：普通对话的规格里没有这个参数
            @P(value = "助理对话专用：案件 ID（必填），来自 list_matters", required = false) Long matterId,
            Long projectId,
            String conversationId,
            Long userId) {
        String unavailable = unavailableReason(projectId, userId, conversationId);
        if (unavailable != null) {
            AssignmentConfirmation.withdraw(conversationId);
            return "Error: " + unavailable + LangText.of(" 交办没有建立。", " Nothing was set up.");
        }
        if (!hiddenInScope(messages.conversationScopeOf(conversationId)).isEmpty()) {
            return "Error: " + LangText.of("交办运行中不能再新建交办。", "A standing instruction run cannot create another one.");
        }
        // 只执行律师在确认卡上点过「确认」的那份参数（编排器重放时放进来）；上面的形参只是给模型看的参数表
        String approved = AssignmentConfirmation.takeApproved(conversationId);
        if (approved == null) {
            return "Error: " + LangText.of("交办要先在确认卡上确认，这次没有建立。", "A standing instruction needs the confirmation card first. Nothing was set up.");
        }
        AssignmentDraft draft;
        try {
            draft = AssignmentDraft.fromArgsJson(approved).validate();
        } catch (IllegalArgumentException e) {
            return "Error: " + e.getMessage() + LangText.of(" 交办没有建立。", " Nothing was set up.");
        }
        AssignmentTargets.Target target = target(approved, projectId, userId);
        if (target != null && target.problem() != null) {
            return "Error: " + target.problem() + LangText.of(" 交办没有建立。", " Nothing was set up.");
        }
        Long matter = target == null ? projectId : target.projectId();
        AssistantAssignment created;
        try {
            created = target != null && target.fromAssistant()
                    ? assignments.create(draft, matter, userId, conversationId,
                            ToolContextHolder.currentModelId(), LangText.localeCode(), target.assistantId())
                    : assignments.create(draft, matter, userId, conversationId,
                            ToolContextHolder.currentModelId(), LangText.localeCode());
        } catch (IllegalArgumentException e) {
            return "Error: " + e.getMessage() + LangText.of(" 交办没有建立。", " Nothing was set up.");
        }
        if (sse != null && conversationId != null) {
            sse.send(conversationId, "client_action",
                    "{\"action\":\"assignment_changed\",\"projectId\":" + matter + "}");
        }
        return confirmationReply(created, target);
    }

    /** 确认后直出给用户的确定性回复（零模型调用路径与工具回执共用）。 */
    public static String confirmationSentence(AssistantAssignment created) {
        return confirmationSentence(created, null);
    }

    /** 同上；助理对话里建的写明是哪个案件（那里没有「本项目」）。 */
    public static String confirmationSentence(AssistantAssignment created, AssignmentTargets.Target target) {
        String matter = target == null || !target.fromAssistant() || target.matterName() == null ? null
                : com.checkba.service.assistant.AssistantPrompt.oneLine(target.matterName().replaceAll(QUOTES, ""), 200);
        // 交给用户 / 模型照抄的这句话里不放任何引号（dev-board#2509 F）
        String what = created.getInstruction() == null ? "" : created.getInstruction().strip()
                .replaceAll(QUOTES, "")
                .replaceAll("[。．.！!；;，,、：:\\s]+$", "");
        boolean newFile = AssistantAssignment.NEW_FILE.equals(created.getTriggerType());
        boolean propose = created.isProposeRevision();
        String whenZh = newFile ? "以后每有新文件进入本项目，" : AssignmentTexts.when(created) + "，";
        String whenEn = newFile ? "from now on, whenever a new file arrives in this project, "
                : lowerFirst(AssignmentTexts.when(created)) + ", ";
        String outZh = propose ? "，以待审修订建议呈现且在经你接受前不改原文件，" : "，存成新文件，";
        String outEn = propose ? ", propose tracked-change revisions without modifying original files until you accept, "
                : ", save the result as a new file ";
        String sentenceZh = "交办已设好：" + whenZh + "我" + what + outZh
                + "并在右上角消息中心提醒你。可在上方的交办列表里暂停、修改或删除。";
        String sentenceEn = "Standing instruction set: " + whenEn + "I will " + what + outEn
                + "and let you know in the message center at the top right. "
                + "You can pause, edit or delete it in the standing instructions list above.";
        if (matter != null) {
            sentenceZh = "交办已设好，案件：" + matter + "。" + (newFile ? "以后每有新文件进入这个案件，" : whenZh) + "我" + what + outZh
                    + "并在右上角消息中心提醒你。可在这个助理的交办里暂停、修改或删除。";
            sentenceEn = "Standing instruction set for " + matter + ": "
                    + (newFile ? "from now on, whenever a new file arrives in this matter, " : whenEn) + "I will " + what + outEn
                    + "and let you know in the message center at the top right. "
                    + "You can pause, edit or delete it in this assistant's standing instructions.";
        }
        return LangText.of(sentenceZh, sentenceEn);
    }

    /** 取消确认卡后直出给用户的确定性回复（零模型调用）。 */
    public static String cancellationSentence() {
        return LangText.of("好的，已取消设置这条交办。", "Okay, I cancelled setting up this standing instruction.");
    }

    /**
     * 确认后给模型的结果（走查 W6）：一句现成的话，用 AI 助手自己的口吻、产品用词，照原样回给用户；
     * 不让模型自由发挥成「系统会自动生成」「这条规则」之类。
     */
    static String confirmationReply(AssistantAssignment created) {
        return confirmationReply(created, null);
    }

    static String confirmationReply(AssistantAssignment created, AssignmentTargets.Target target) {
        String sentence = confirmationSentence(created, target);
        return LangText.of(
                "回复用户时只说下面这句话，一字不改，不要增减内容，不要说「系统」「规则」或「机器人」：\n" + sentence,
                "Reply to the user with exactly the sentence below, unchanged, adding nothing; never say \"system\", \"rule\" or \"bot\":\n"
                        + sentence);
    }

    /** 交给模型照抄的句子里去掉的引号：中英文单双引号、直角引号、书名号不算（文件名要用）。 */
    static final String QUOTES = "[\"'“”‘’「」『』]";

    private static String lowerFirst(String s) {
        return s == null || s.isEmpty() ? "" : Character.toLowerCase(s.charAt(0)) + s.substring(1);
    }
}
