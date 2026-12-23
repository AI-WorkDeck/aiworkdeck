// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.vault;

import com.checkba.service.ai.memory.document.MemorySpaceView;

import java.util.List;
import java.util.Map;

/**
 * 官网对「这个账户在哪个团队」的一次完整回答；teamKey 为 null = 不在任何团队。官网有两个接口带着这个答案，
 * 只在这里解读。不完整的（空内容、错误对象、缺 id 或缺名称、说不清可不可用）一律返回 null：还在团队里的人不能因此丢掉团队知识库。
 */
public record TeamAnswer(String teamKey, String name) {

    private static final TeamAnswer NONE = new TeamAnswer(null, "");

    /** {@code GET /api/account/team}：{@code {team:{id,name,…},…}} 或 {@code {team:null, invites:[…]}}。 */
    public static TeamAnswer ofAccount(Map<String, Object> body) {
        if (body == null || !body.containsKey("team")) return null;
        if (body.get("team") == null) return body.get("invites") instanceof List<?> ? NONE : null;
        if (!(body.get("team") instanceof Map<?, ?> team) || !(team.get("id") instanceof String || team.get("id") instanceof Number)) return null;
        return team("team:" + team.get("id"), team.get("name"));
    }

    /** 共享记忆的空间列表：恰好一行 team，要么带 id 与名称，要么原因码是 {@code no_team}。 */
    public static TeamAnswer ofSpaces(List<MemorySpaceView> spaces) {
        List<MemorySpaceView> rows = spaces.stream().filter(s -> "team".equals(s.scope())).toList();
        if (rows.size() != 1) return null;
        MemorySpaceView row = rows.get(0);
        if (row.available()) return team(row.id(), row.label());
        return row.id() == null && "no_team".equals(row.reason()) ? NONE : null;
    }

    private static TeamAnswer team(String key, Object name) {
        if (key == null || !key.matches("team:[A-Za-z0-9_-]{1,100}")) return null;
        return name instanceof String s && !s.isBlank() ? new TeamAnswer(key, s) : null;
    }
}
