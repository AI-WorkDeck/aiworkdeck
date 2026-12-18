// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.plugin;

/**
 * 插件桥方法（docs.* / extract.*）的业务错误。{@link #code} 就是桥的错误码
 * （permission_denied / not_found / invalid_params / quota_exceeded / run_in_progress / invalid_state / ai_unavailable），
 * 控制器原样回给宿主，宿主原样交给插件。message 已按界面语言写好。
 */
public class PluginBridgeException extends RuntimeException {

    private final String code;

    public PluginBridgeException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String code() {
        return code;
    }

    public static PluginBridgeException invalid(String message) {
        return new PluginBridgeException("invalid_params", message);
    }

    public static PluginBridgeException quota(String message) {
        return new PluginBridgeException("quota_exceeded", message);
    }

    public static PluginBridgeException notFound(String message) {
        return new PluginBridgeException("not_found", message);
    }

    public static PluginBridgeException denied(String message) {
        return new PluginBridgeException("permission_denied", message);
    }
}
