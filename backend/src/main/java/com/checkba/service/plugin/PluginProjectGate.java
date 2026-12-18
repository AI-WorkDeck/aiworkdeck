// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.plugin;

import com.checkba.service.LangText;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.ai.PluginService;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 插件文档库与抽取运行共用的闸（dev-board#2506），顺序同 aiComplete：
 * 插件存在、已启用、未封禁 → manifest 声明所需权限（服务端是权威）→ 项目读/写权限 → 不是客户角色。
 * 登录会话由控制器先查。pluginId 来自宿主拼的路径，插件自己选不了。
 */
@Component
public class PluginProjectGate {

    private final PluginService pluginService;
    private final ProjectMemberService projectMemberService;

    public PluginProjectGate(PluginService pluginService, ProjectMemberService projectMemberService) {
        this.pluginService = pluginService;
        this.projectMemberService = projectMemberService;
    }

    public void require(String pluginId, Long projectId, Long userId, boolean write, String... permissions) {
        requirePlugin(pluginId, permissions);
        if (projectId == null || userId == null) {
            throw PluginBridgeException.denied(LangText.of("无权访问该项目", "No access to this project"));
        }
        boolean allowed = write ? projectMemberService.hasWritePermission(projectId, userId)
                : projectMemberService.hasReadPermission(projectId, userId);
        // 客户角色看不到插件文档与抽取结果：里面是内部文件的摘录与律师的工作底稿
        if (!allowed || projectMemberService.isClient(projectId, userId)) {
            throw PluginBridgeException.denied(LangText.of("无权访问该项目", "No access to this project"));
        }
    }

    /** 只查插件本身：存在、启用、未封禁、声明了所需权限。 */
    public void requirePlugin(String pluginId, String... permissions) {
        PluginService.PluginMetadata meta = pluginId == null ? null : pluginService.getPlugin(pluginId);
        if (meta == null || !pluginService.isEnabled(pluginId) || pluginService.revokedReason(pluginId) != null) {
            throw PluginBridgeException.notFound(LangText.of("插件不存在或未启用：", "Plugin not found or disabled: ") + pluginId);
        }
        List<String> declared = meta.getPermissions() == null ? List.of() : meta.getPermissions();
        for (String p : permissions) {
            if (!declared.contains(p)) {
                throw PluginBridgeException.denied(LangText.of("插件未声明权限：", "Plugin does not declare the permission: ") + p);
            }
        }
    }
}
