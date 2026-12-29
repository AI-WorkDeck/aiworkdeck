// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.evidence;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * evidence.retrieve.v1 检索请求（RFC #14 讨论产出的稳定契约，勿随意改字段）。
 *
 * 契约与传输解耦：本地实现、远程服务、MCP 插件都消费同一份请求结构，
 * MCP 只是传输适配层之一，不是契约本身。
 *
 * @param workspaceId   工作区标识。本地实现解释为项目 ID（纯数字或 "project:<id>"）
 * @param query         检索文本
 * @param asOf          时点语义：只返回该日期（含）之前生效的证据；null = 现在
 * @param sourceFilters 来源过滤（如记忆作用域 project/file/global），空列表 = 不过滤
 * @param accessContext 访问上下文（userId/conversationId 等），实现据此做权限裁剪
 * @param limit         结果上限，非正数按实现默认值处理
 * @param remoteReadOnly 宿主内部标记，不属于对外契约（不进 MCP 参数，也不进插件的公开 record）：这次检索来自手机或网页
 *                       远程发起的一轮（dev-board#1918）。插件来源在自己的线程池里跑，线程变量带不过去，只能写在请求里
 */
public record EvidenceQuery(
        String workspaceId,
        String query,
        LocalDate asOf,
        List<String> sourceFilters,
        Map<String, String> accessContext,
        int limit,
        boolean remoteReadOnly) {

    public EvidenceQuery {
        sourceFilters = sourceFilters == null ? List.of() : List.copyOf(sourceFilters);
        accessContext = accessContext == null ? Map.of() : Map.copyOf(accessContext);
    }

    public EvidenceQuery(String workspaceId, String query, LocalDate asOf, List<String> sourceFilters,
                         Map<String, String> accessContext, int limit) {
        this(workspaceId, query, asOf, sourceFilters, accessContext, limit, false);
    }
}
