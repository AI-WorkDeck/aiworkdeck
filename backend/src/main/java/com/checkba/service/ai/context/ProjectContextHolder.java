// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.context;

/**
 * Holds the current Project ID and Conversation ID for the request.
 * Used by AI services to access context without passing parameters.
 */
public class ProjectContextHolder {
    private static final ThreadLocal<String> PROJECT_ID = new ThreadLocal<>();
    private static final ThreadLocal<String> CONVERSATION_ID = new ThreadLocal<>();
    private static final ThreadLocal<Long> USER_ID = new ThreadLocal<>();
    /** 助理对话里跨项目只读的范围（dev-board#2588）：只有负责的案件；null = 不另设限。 */
    private static final ThreadLocal<java.util.function.LongPredicate> READABLE_PROJECTS = new ThreadLocal<>();

    public static void setReadableProjects(java.util.function.LongPredicate readable) {
        READABLE_PROJECTS.set(readable);
    }

    public static java.util.function.LongPredicate getReadableProjects() {
        return READABLE_PROJECTS.get();
    }

    /** 这次调用允不允许读别的项目 projectId（本人权限另行判断）。 */
    public static boolean mayReadProject(Long projectId) {
        java.util.function.LongPredicate readable = READABLE_PROJECTS.get();
        return readable == null || (projectId != null && readable.test(projectId));
    }

    public static void setProjectId(String projectId) {
        PROJECT_ID.set(projectId);
    }

    public static String getProjectId() {
        return PROJECT_ID.get();
    }

    public static Long getProjectIdAsLong() {
        String id = PROJECT_ID.get();
        if (id == null) return null;
        try {
            return Long.parseLong(id);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public static void setConversationId(String conversationId) {
        CONVERSATION_ID.set(conversationId);
    }

    public static String getConversationId() {
        return CONVERSATION_ID.get();
    }

    public static void setUserId(Long userId) {
        USER_ID.set(userId);
    }

    public static Long getUserId() {
        return USER_ID.get();
    }

    public static void clear() {
        PROJECT_ID.remove();
        CONVERSATION_ID.remove();
        USER_ID.remove();
        READABLE_PROJECTS.remove();
    }
}

