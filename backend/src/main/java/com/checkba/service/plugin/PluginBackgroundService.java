// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.plugin;

import com.checkba.util.LogSafe;
import com.checkba.service.LangText;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.SystemSettingService;
import com.checkba.service.ai.PluginService;
import com.checkba.service.ai.ToolRegistry;
import com.checkba.service.ai.tools.ToolContext;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 插件后台周期调用（plugin-api {@code PluginHost.background()}，dev-board#1888）。
 *
 * <p>插件 SDK 没有调度器，插件自建线程访问宿主会抛异常，所以腾讯会议的自动同步过去只能由开着的面板驱动。
 * 这里由宿主记下「插件 + 用户 + 项目 + 工具 + 参数」，每 5 分钟按登记身份调一次该工具，
 * 走与面板直调（{@code PluginController.invokeTool}）同一个 {@link ToolRegistry#execute}：
 * manifest 权限、宿主配额、审计全部照旧。身份只来自登记时的可信 ToolCall，不收参数自报。
 *
 * <p>每轮重新核对：插件已停用 / 被撤销时跳过（保留登记，重新启用后恢复）；工具不再声明或用户已失去
 * 项目写权限、案卷已删时删除登记。登记存 system_setting（键不在插件可写的 {@code plugin.<id>.} 命名空间内）。
 */
@Slf4j
@Service
public class PluginBackgroundService {

    static final String SETTING_KEY = "plugin-background.registrations";
    static final int MAX_ENTRIES = 500;
    static final int MAX_ARGS_CHARS = 2048;
    static final String SOURCE = "plugin-background";

    record Entry(String pluginId, Long userId, Long projectId, String tool, String args) {
        boolean sameSlot(String p, Long u, Long pr, String t) {
            return Objects.equals(pluginId, p) && Objects.equals(userId, u) && Objects.equals(projectId, pr) && Objects.equals(tool, t);
        }
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private final SystemSettingService settings;
    private final ProjectMemberService members;
    private final ObjectProvider<PluginService> plugins;
    private final ObjectProvider<ToolRegistry> tools;

    public PluginBackgroundService(SystemSettingService settings, ProjectMemberService members,
                                   ObjectProvider<PluginService> plugins, ObjectProvider<ToolRegistry> tools) {
        this.settings = settings;
        this.members = members;
        this.plugins = plugins;
        this.tools = tools;
    }

    private com.checkba.service.ProjectPresence presence;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setPresence(com.checkba.service.ProjectPresence presence) {
        this.presence = presence;
    }

    /** 开启 / 撤销一项周期调用；userId、projectId 由调用方从可信 ToolCall 取。 */
    public synchronized void schedule(String pluginId, Long userId, Long projectId, String tool, String argsJson, boolean enabled) {
        if (userId == null || projectId == null || projectId <= 0) {
            throw new IllegalArgumentException(LangText.of("后台任务需要在项目内登记", "Background calls must be registered inside a project"));
        }
        List<Entry> entries = read();
        entries.removeIf(e -> e.sameSlot(pluginId, userId, projectId, tool));
        if (enabled) {
            if (!declares(pluginId, tool)) {
                throw new IllegalArgumentException(LangText.of("插件未声明此工具: ", "Tool not declared by this plugin: ") + tool);
            }
            if (!members.hasWritePermission(projectId, userId)) {
                throw new IllegalArgumentException(LangText.of("无权限修改该项目", "No write access to this project"));
            }
            String args = argsJson == null || argsJson.isBlank() ? "{}" : argsJson;
            if (args.length() > MAX_ARGS_CHARS || !isObject(args)) {
                throw new IllegalArgumentException(LangText.of("后台调用参数必须是不超过 2 KB 的 JSON 对象",
                        "Background call arguments must be a JSON object of at most 2 KB"));
            }
            if (entries.size() >= MAX_ENTRIES) {
                throw new IllegalArgumentException(LangText.of("后台调用登记已达上限", "Too many background registrations"));
            }
            entries.add(new Entry(pluginId, userId, projectId, tool, args));
        }
        write(entries);
    }

    @Scheduled(fixedDelay = 300_000, initialDelay = 120_000)
    public void tick() {
        List<Entry> entries;
        synchronized (this) {
            entries = read();
        }
        for (Entry e : entries) {
            try {
                // 案卷删了，登记也不留；插件停用着也一样
                if (presence != null && !presence.exists(e.projectId())) {
                    drop(e);
                    continue;
                }
                run(e);
            } catch (Exception ex) {
                log.warn("plugin background call failed plugin={} tool={} project={}: {}", e.pluginId(), e.tool(), e.projectId(), LogSafe.why(ex));
            }
        }
    }

    void run(Entry e) {
        PluginService ps = plugins.getIfAvailable();
        if (ps == null) return;
        PluginService.PluginMetadata meta = ps.getPlugin(e.pluginId());
        if (meta == null || !ps.isEnabled(e.pluginId()) || ps.revokedReason(e.pluginId()) != null) return; // 停用中：保留登记
        if (!declares(e.pluginId(), e.tool()) || !members.hasWritePermission(e.projectId(), e.userId())) {
            drop(e);
            return;
        }
        ToolRegistry registry = tools.getIfAvailable();
        if (registry == null) return;
        ToolRegistry.ToolResult result = registry.execute(e.tool(), e.args(), new ToolContext(e.projectId(), null, e.userId(), null), SOURCE);
        if (result != null && !result.found()) log.debug("plugin background tool not available: {}", e.tool());
    }

    private synchronized void drop(Entry e) {
        List<Entry> entries = read();
        if (entries.removeIf(x -> x.sameSlot(e.pluginId(), e.userId(), e.projectId(), e.tool()))) write(entries);
    }

    /** An account was closed. Unlike everywhere else, a list that cannot be read is an error here: it also holds other people's. */
    public synchronized void forgetUser(Long userId) {
        String raw = settings.get(SETTING_KEY, null);
        if (raw == null || raw.isBlank()) return;
        List<Entry> entries;
        try {
            entries = new ArrayList<>(JSON.readValue(raw, new TypeReference<List<Entry>>() {}));
        } catch (Exception e) {
            throw new IllegalStateException("plugin background registrations unreadable");
        }
        if (entries.removeIf(e -> Objects.equals(e.userId(), userId))) write(entries);
    }

    private boolean declares(String pluginId, String tool) {
        PluginService ps = plugins.getIfAvailable();
        PluginService.PluginMetadata meta = ps == null ? null : ps.getPlugin(pluginId);
        return meta != null && meta.getTools() != null && tool != null
                && meta.getTools().stream().anyMatch(t -> t != null && tool.equals(t.getName()));
    }

    List<Entry> read() {
        String raw = settings.get(SETTING_KEY, null);
        if (raw == null || raw.isBlank()) return new ArrayList<>();
        try {
            return new ArrayList<>(JSON.readValue(raw, new TypeReference<List<Entry>>() {}));
        } catch (Exception e) {
            log.warn("plugin background registrations unreadable, starting empty: {}", e.toString());
            return new ArrayList<>();
        }
    }

    private void write(List<Entry> entries) {
        try {
            settings.set(SETTING_KEY, JSON.writeValueAsString(entries));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean isObject(String json) {
        try {
            JsonNode node = JSON.readTree(json);
            return node != null && node.isObject();
        } catch (Exception e) {
            return false;
        }
    }
}
