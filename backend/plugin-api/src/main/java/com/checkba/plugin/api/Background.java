// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.plugin.api;

/**
 * 宿主驱动的周期调用：插件没有自己的调度器，自建线程也拿不到调用上下文。登记后，宿主大约每 5 分钟
 * 以登记时的用户与项目（取自可信 {@link ToolCall}）调一次本插件 manifest 声明的工具，面板关着也照跑。
 * 每次调用与面板直调同一条链路（权限、配额、审计照旧），工具自己负责节流与「开关已关」时的空操作。
 */
public interface Background {
    /**
     * 为当前调用的用户/项目开启或关闭一项周期调用。同一用户、项目、工具只保留一条，重复开启只更新参数。
     *
     * @param tool     本插件 manifest {@code tools[]} 声明的工具名
     * @param argsJson 每次调用的参数（JSON 对象，不超过 2 KB）
     * @param enabled  false = 撤销
     */
    void schedule(String tool, String argsJson, boolean enabled);
}
