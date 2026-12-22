// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assistant;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.UserAssistant;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.LangText;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.ScratchTransferService;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/** 助理在对话里写的文件落在它的隐藏工作区；律师从界面上把其中一份存进案件（dev-board#2588）。 */
@Component
public class AssistantFiles {
    /** AI 写的文件用的占位作者（同 FileTools.AGENT_USER_ID）：存进案件后也不触发「来了新文件」的交办。 */
    static final Long AGENT_USER_ID = 10001L;

    private final AssistantService assistants;
    private final ProjectFileRepository files;
    private final ProjectRepository projects;
    private final ProjectMemberService members;
    private final ScratchTransferService transfers;

    public AssistantFiles(AssistantService assistants, ProjectFileRepository files, ProjectRepository projects,
                          ProjectMemberService members, ScratchTransferService transfers) {
        this.assistants = assistants;
        this.files = files;
        this.projects = projects;
        this.members = members;
        this.transfers = transfers;
    }

    /** 复制进案件的根目录（律师亲手存下的是成稿，不放「AI Assistant Files」：那里不能给客户共享、不进打包与知识库）；原件留着。返回新文件与案件名。 */
    public Map<String, Object> saveToMatter(Long userId, Long assistantId, Long fileId, Long projectId) {
        UserAssistant a = assistants.requireOwn(userId, assistantId);
        ProjectFile file = fileId == null ? null : files.findById(fileId).orElse(null);
        if (file == null || Boolean.TRUE.equals(file.getIsDeleted()) || Boolean.TRUE.equals(file.getIsFolder())
                || !a.getHomeProjectId().equals(file.getProjectId())) {
            throw new AssistantException(404, LangText.of("这份文件不存在", "This file doesn't exist"));
        }
        if (!assistants.covers(a, projectId)) {
            throw new IllegalArgumentException(LangText.of("这个助理不负责该案件，不能存进去",
                    "This assistant doesn't handle that matter, so the file can't be saved there"));
        }
        if (!members.hasWritePermission(projectId, userId)) {
            throw new IllegalArgumentException(LangText.of("你在这个案件里只能查看，不能存文件",
                    "You can only view this matter, so the file can't be saved there"));
        }
        ProjectFile saved = transfers.copyToRoot(fileId, projectId, AGENT_USER_ID, userId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("fileId", saved.getId());
        out.put("name", saved.getName());
        out.put("projectId", projectId);
        out.put("projectName", projects.findById(projectId).map(Project::getName).orElse(""));
        return out;
    }
}
