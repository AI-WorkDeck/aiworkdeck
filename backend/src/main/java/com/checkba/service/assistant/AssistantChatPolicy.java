// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assistant;

import com.checkba.model.entity.AssistantAssignmentRun;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.UserAssistant;
import com.checkba.model.entity.UserAssistantMemory;
import com.checkba.repository.AssistantAssignmentRepository;
import com.checkba.repository.AssistantAssignmentRunRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.LangText;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongPredicate;

/**
 * 助理对话在引擎里的唯一判定（dev-board#2588 S2）：对话所在项目是 {@link Project#ASSISTANT} 工作区就是助理对话。
 * 提示装配、工具下发、工具分发（含子 Agent）都问这里。
 */
@Component
public class AssistantChatPolicy {

    /** 看负责的案件：只读。 */
    public static final Set<String> READ_TOOLS = Set.of("list_matters", "list_matter_files", "read_matter_file", "list_matter_tasks");
    /** 只在助理对话里下发的工具（{@code AssistantMatterTools}，offerToModel=false，由编排器补上）。 */
    public static final Set<String> ONLY_TOOLS = Set.of("list_matters", "list_matter_files", "read_matter_file", "list_matter_tasks",
            "assistant_remember", "assistant_forget");
    /**
     * 助理对话里能用的全部工具——默认拒绝，不在这份名单里的一律不下发、不列出、不执行（内置、插件、MCP 都一样）。
     * 加一个之前先确认它碰不到负责范围以外案件的任何东西：不读、不写、不删、不外发。
     */
    public static final Set<String> ASSISTANT_CHAT_TOOLS = Set.of("ask_user", "browse_url",
            "case_search", "create_assignment", "dispatch_subtask", "doc_list_project_files", "extract_file_text",
            "get_law_article", "law_search", "list_matter_files", "list_matter_tasks", "list_matters", "list_tools",
            "memory_list", "memory_read", "read_matter_file", "review_files", "search_project_content",
            "search_project_files", "search_web", "todo_write", "use_skill", "write_docx");
    /** 同一份名单去掉子 Agent 本来就不该有的：再派子任务、问用户、设交办。 */
    public static final Set<String> SUB_AGENT_TOOLS = ASSISTANT_CHAT_TOOLS.stream()
            .filter(t -> !Set.of("dispatch_subtask", "ask_user", "create_assignment").contains(t))
            .collect(java.util.stream.Collectors.toUnmodifiableSet());
    private static final Set<String> MEMORY_TOOLS = Set.of("assistant_remember", "save_memory", "query_memory", "update_project_info",
            "memory_search", "memory_write", "memory_edit", "memory_delete");

    private final AssistantService assistants;
    private final ProjectRepository projects;
    private final AssistantAssignmentRunRepository runs;
    private final AssistantAssignmentRepository assignments;
    private final boolean localMode;

    public AssistantChatPolicy(AssistantService assistants, ProjectRepository projects, AssistantAssignmentRunRepository runs,
                               AssistantAssignmentRepository assignments, @Value("${security.local-mode:false}") boolean localMode) {
        this.assistants = assistants;
        this.projects = projects;
        this.runs = runs;
        this.assignments = assignments;
        this.localMode = localMode;
    }

    public boolean isAssistantWorkspace(Long projectId) {
        return localMode && projectId != null && projects.findById(projectId).map(Project::isAssistantWorkspace).orElse(false);
    }

    /** 这个项目上的对话是哪个助理的；不是助理工作区、助理已删除或不是本人的都为空。 */
    public Optional<UserAssistant> assistantOf(Long projectId, Long userId) {
        if (userId == null || !isAssistantWorkspace(projectId)) return Optional.empty();
        return assistants.findByHomeProject(projectId).filter(a -> userId.equals(a.getUserId()));
    }

    /** 交办运行归哪个助理（运行 → 交办 → 助理）。 */
    public Optional<UserAssistant> assistantForRun(String conversationId) {
        if (!localMode || conversationId == null) return Optional.empty();
        return runs.findFirstByConversationIdOrderByIdDesc(conversationId)
                .map(AssistantAssignmentRun::getAssignmentId)
                .flatMap(assignments::findById)
                .flatMap(assistants::findForAssignment);
    }

    public List<UserAssistantMemory> memories(UserAssistant a) {
        return assistants.memories(a.getId());
    }

    /** 律师以「记住：」开头说的话，存进这个助理的记忆；返回存下的原话，不是助理对话为 null。 */
    public String remember(Long projectId, Long userId, String words, String conversationId) {
        return assistantOf(projectId, userId).map(a -> assistants.remember(userId, a.getId(), words, conversationId).getText()).orElse(null);
    }

    public List<Project> matters(UserAssistant a) {
        return assistants.coveredMatters(a);
    }

    /**
     * 助理对话里能读哪些别的项目的文件：只有负责范围内、本人此刻能用的案件，每次现查。
     * 不是助理工作区时为 null（跨项目只读照旧按本人权限，dev-board#1479）。
     */
    public LongPredicate readableProjects(Long projectId, Long userId) {
        if (!isAssistantWorkspace(projectId)) return null;
        UserAssistant a = assistantOf(projectId, userId).orElse(null);
        return id -> a != null && assistants.covers(a, id);
    }

    /** 助理工作区里已经没有助理（删掉了、或不是本人的）：这一轮不能跑，返回给律师看的一句话；可以跑为 null。 */
    public String closedReason(Long projectId, Long userId) {
        return !isAssistantWorkspace(projectId) || assistantOf(projectId, userId).isPresent() ? null
                : LangText.of("这个助理已经不在了，不能再继续这段对话。", "This assistant no longer exists, so this chat can't continue.");
    }

    /** 助理对话里点名了 {@link #ASSISTANT_CHAT_TOOLS} 以外的工具时，回给模型的一句白话。 */
    public static String refusalFor(String tool) {
        return "Error: " + (tool != null && tool.startsWith("task_")
                ? LangText.of("助理对话里不能改案件的日程，只能查看负责的案件的日程。",
                        "Matter schedules can't be changed from an assistant chat; you can only view the schedules of matters you look after.")
                : "assistant_forget".equals(tool)
                ? LangText.of("助理对话里不能自己删记忆。律师在「记忆」页里删除。",
                        "You can't remove a memory yourself in an assistant chat. The lawyer removes it on the Memory page.")
                : MEMORY_TOOLS.contains(tool)
                ? LangText.of("助理对话里不能自己存记忆。律师以“记住：”开头发一条消息，或在「记忆」页添加，才会存。",
                        "You can't save a memory yourself in an assistant chat. It is saved only when the lawyer starts a message with \"Remember:\" or adds it on the Memory page.")
                : LangText.of("助理对话里做不了这一步：这里只能查看你负责的案件、查法规案例和网页、写新文件。需要这一步时，请律师到那个案件的对话里做。",
                        "This can't be done from an assistant chat: here you can only view the matters you look after, look up law, cases and web pages, "
                                + "and write new files. If this step is needed, ask the lawyer to do it in that matter's own chat."));
    }
}
