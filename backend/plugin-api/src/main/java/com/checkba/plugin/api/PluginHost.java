// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.plugin.api;

/**
 * 宿主门面：插件拿到项目文件/文本抽取/标签/证据链接/后台任务/编辑器/设置/LLM 的唯一入口。
 * 每个方法在宿主侧都先做项目成员鉴权，并受每插件每分钟的调用配额约束（超限抛 {@link HostQuotaException}）。
 */
public interface PluginHost {
    String pluginId();
    /** 当前工具调用上下文（ThreadLocal 透传）；非工具调用期（如后台任务线程）为 null，此时用 {@link JobContext#call()}。 */
    ToolCall call();
    Files files();
    Text text();
    Tags tags();
    Evidence evidence();
    Jobs jobs();
    Docs docs();
    Settings settings();
    Llm llm();
    default Notifications notifications() {
        throw new UnsupportedOperationException("Message center notifications are unavailable on this host");
    }
    /** 宿主驱动的周期调用（面板关着也运行）；旧宿主默认抛 UnsupportedOperationException。 */
    default Background background() {
        throw new UnsupportedOperationException("Background scheduling is unavailable on this host");
    }
    /** 项目事项；旧宿主默认抛 UnsupportedOperationException。 */
    default Tasks tasks() {
        throw new UnsupportedOperationException("Project tasks are unavailable on this host");
    }
    /** Available on hosts supporting native plugin Agent sessions. */
    default PluginSessions sessions() {
        throw new UnsupportedOperationException("Native Agent sessions are unavailable on this host");
    }
}
