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
     * 助理对话里拿掉的工具：写日程会改到案件；{@code task_list} 不看负责范围；其余三样读写的是这个空壳项目的项目记忆，
     * 由 {@code assistant_remember} 承接。
     */
    public static final Set<String> HIDDEN_TOOLS = Set.of("task_create", "task_update", "task_list",
            "save_memory", "query_memory", "update_project_info");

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

    /** 助理对话里不能用的工具：回给模型的一句白话；能用为 null。 */
    public String refusal(String tool, Long projectId) {
        if (!HIDDEN_TOOLS.contains(tool) || !isAssistantWorkspace(projectId)) return null;
        return "Error: " + (tool.startsWith("task_")
                ? LangText.of("助理对话里不能改案件的日程，只能查看负责的案件的日程。",
                        "Matter schedules can't be changed from an assistant chat; you can only view the schedules of matters you look after.")
                : LangText.of("助理对话不属于任何案件，没有项目记忆；要记住的事请记成你自己的一条记忆。",
                        "An assistant chat isn't in any matter, so it has no project memory. Save it as one of your own memories instead."));
    }
}
