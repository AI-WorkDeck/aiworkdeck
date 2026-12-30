// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.UserRepository;
import com.checkba.service.AdminAccessService;
import com.checkba.service.LangText;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.ai.ToolRegistry;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * 工具执行前的统一核对：权限与编号参数，规则只写在 {@link ToolAccessTable}。
 * 由 ToolRegistry 在分发时调用，AI 对话、子 Agent、插件面板与后台、本机 MCP、Office 加载项都经过那里。
 * 页面上不能做的事，AI 也不能替同一个人做。
 */
@Component
public class ToolAccessPolicy {

    /** 插件 JAR 工具里影响整台机器的动作：工具名 → 参数名 → 取值。 */
    static final Map<String, Map<String, Set<String>>> PLUGIN_ADMIN_ACTIONS = Map.of(
            "tencent_meeting_action", Map.of("action", Set.of("login", "logout")));

    private final ProjectMemberService members;
    private final ProjectFileService files;
    private final ProjectFileAccessService fileAccess;
    private final UserRepository users;
    private final AdminAccessService admins;

    public ToolAccessPolicy(ProjectMemberService members, ProjectFileService files, ProjectFileAccessService fileAccess,
                            UserRepository users, AdminAccessService admins) {
        this.members = members;
        this.files = files;
        this.fileAccess = fileAccess;
        this.users = users;
        this.admins = admins;
    }

    /** What a tool answers, without the names of files kept from the AI (dev-board#2801). */
    public String withoutBlockedNames(Long projectId, String output) {
        return fileAccess == null ? output : fileAccess.hideBlockedNames(projectId, output);
    }

    /** 只读成员要改东西时给模型的话：说清没有改，让它如实转述。 */
    public static String readOnly() {
        return "Error: " + LangText.of(
                "你在这个项目里是只读，不能修改。这一步没有执行，什么都没有改。请把这句话如实告诉用户，不要说已经改好；需要修改时请项目管理员调整权限。",
                "You have read-only access to this project and cannot change it. This step was not run and nothing was changed. "
                        + "Tell the user exactly that; do not say it was done. A project administrator can change the access.");
    }

    static String adminOnly() {
        return "Error: " + LangText.of(
                "只有管理员可以做这件事，它会对本实例的所有成员生效。这一步没有执行，请让管理员来操作。",
                "Only an administrator can do this, because it applies to everyone on this instance. This step was not run; ask an administrator to do it.");
    }

    private boolean isAdmin(Long userId) {
        return userId != null && users.findById(userId).map(admins::isAdmin).orElse(false);
    }

    /** @param tool 内置工具名；null = 插件 JAR 工具，按「写当前项目」。@return null = 可以 */
    public String refusal(String tool, Long projectId, Long userId) {
        ToolAccessTable.Entry entry = tool == null ? null : ToolAccessTable.ENTRIES.get(tool);
        Set<ToolAccessTable.Need> needs = entry == null ? Set.of(ToolAccessTable.Need.PROJECT_WRITE) : entry.needs();
        if (needs.contains(ToolAccessTable.Need.ADMIN) && !isAdmin(userId)) return adminOnly();
        if (needs.contains(ToolAccessTable.Need.PROJECT_WRITE) && projectId != null
                && !members.hasWritePermission(projectId, userId)) return readOnly();
        return null;
    }

    /** 编号参数。拒绝与「没有这个编号」逐字相同。在 ProjectContextHolder 装好当前项目与用户之后调。 */
    public String argumentRefusal(String tool, boolean fromPlugin, Function<String, Object> args, Long userId) {
        if (fromPlugin) {
            for (var param : PLUGIN_ADMIN_ACTIONS.getOrDefault(tool, Map.of()).entrySet()) {
                Object value = args.apply(param.getKey());
                if (value != null && param.getValue().contains(String.valueOf(value).trim()) && !isAdmin(userId)) return adminOnly();
            }
            return null;
        }
        ToolAccessTable.Entry entry = ToolAccessTable.ENTRIES.get(tool);
        if (entry == null) return null;
        for (var param : entry.params().entrySet()) {
            Object raw = args.apply(param.getKey());
            if (raw == null || raw instanceof cn.hutool.json.JSONNull) continue;
            if (param.getValue() == ToolAccessTable.Check.FILES) {
                // 编号只收普通数字，逐个核属于当前项目；工具解析后再逐个核一次
                for (String piece : String.valueOf(raw).split("[\\[\\],，;\\s]+")) {
                    String id = piece.replace("\"", "");
                    if (id.isEmpty()) continue;
                    ProjectFile file = id.matches("[0-9]{1,18}") ? ToolFileGuard.inProject(files, Long.parseLong(id)) : null;
                    if (file == null) return ToolFileGuard.notInProject(id);
                    String refused = ToolFileGuard.rejectIfAiBlocked(file, fileAccess);
                    if (refused != null) return refused;
                }
            } else if (ToolRegistry.convert(raw, Long.class) instanceof Long id) { // 与绑定给工具的是同一个值
                String refused = check(param.getValue(), id);
                if (refused != null) return refused;
            }
        }
        return null;
    }

    private String check(ToolAccessTable.Check how, long id) {
        if (id == 0) return null; // 0 = 没给（模型常这样填可选编号）；目标文件夹的 0 是项目根
        switch (how) {
            case FILE -> {
                ProjectFile file = ToolFileGuard.inProject(files, id);
                return file == null ? ToolFileGuard.notInProject(id) : ToolFileGuard.rejectIfAiBlocked(file, fileAccess);
            }
            case READABLE_FILE -> {
                ProjectFile file = files.findFile(id).orElse(null);
                return file == null ? ToolFileGuard.notFound(id) : ToolFileGuard.rejectIfCannotRead(file, fileAccess);
            }
            case FOLDER -> {
                ProjectFile folder = ToolFileGuard.inProject(files, id);
                return folder != null && Boolean.TRUE.equals(folder.getIsFolder()) ? null
                        : "Error: " + LangText.of("目标文件夹不存在或已被删除: ", "Target folder does not exist or has been deleted: ") + id;
            }
            default -> {
                return null;
            }
        }
    }
}
