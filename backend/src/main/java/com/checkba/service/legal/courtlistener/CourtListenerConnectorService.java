// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.legal.courtlistener;

import com.checkba.service.LangText;
import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountService;
import com.checkba.service.ai.PlatformAiUserScope;
import com.checkba.service.ai.context.ProjectContextHolder;
import com.checkba.service.plugin.PluginCredentialStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Per-account / per-workspace CourtListener connector settings and encrypted BYOK token store.
 *
 * <p>Opt-in by default ({@code enabled = false}): when disabled or unconfigured, the product
 * exposes zero CourtListener tools and makes zero outbound network calls to CourtListener.
 */
@Service
public class CourtListenerConnectorService {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final SystemSettingService settings;
    private final PluginCredentialStore credentials;
    private final AccountService account;
    private final CourtListenerClient client;

    public CourtListenerConnectorService(
            SystemSettingService settings,
            PluginCredentialStore credentials,
            AccountService account,
            CourtListenerClient client) {
        this.settings = settings;
        this.credentials = credentials;
        this.account = account;
        this.client = client;
    }

    public record Config(boolean enabled, boolean configured, boolean tested, String lastTestedAt, String updatedAt) {
        static Config empty() {
            return new Config(false, false, false, null, null);
        }
    }

    public record Update(String token, Boolean enabled, Boolean clearToken) {
        @Override
        public String toString() {
            return "Update[redacted]";
        }
    }

    /** Returns local connector state without performing any outbound network requests. */
    public synchronized Map<String, Object> status(Long userId) {
        String scope = scope(userId);
        return view(scope, loadConfig(scope));
    }

    /** Saves or replaces the encrypted API token, clears the token, or updates enabled state. */
    @org.springframework.transaction.annotation.Transactional
    public synchronized Map<String, Object> save(Long userId, Update input, String expectedScope) {
        String scope = checkedScope(userId, expectedScope);
        Config current = loadConfig(scope);
        boolean clear = input != null && Boolean.TRUE.equals(input.clearToken());
        String rawToken = input == null ? null : input.token();
        boolean replacingToken = rawToken != null && !rawToken.isBlank();

        boolean configured = current.configured();
        boolean tested = current.tested();
        String lastTestedAt = current.lastTestedAt();
        boolean enabled = current.enabled();

        if (clear) {
            credentials.remove(secretKey(scope));
            configured = false;
            tested = false;
            lastTestedAt = null;
            enabled = false;
        } else if (replacingToken) {
            String trimmed = rawToken.trim();
            CourtListenerClient.requireValidToken(trimmed);
            credentials.put(secretKey(scope), trimmed);
            configured = true;
            tested = false;
            lastTestedAt = null;
        }

        if (!clear && input != null && input.enabled() != null) {
            boolean wantEnabled = input.enabled();
            if (wantEnabled && !configured) {
                throw new CourtListenerException("not_configured", 400,
                        LangText.of("请先保存 CourtListener API Token，再启用连接器。",
                                "Save a CourtListener API token before enabling the connector."));
            }
            enabled = wantEnabled;
        }

        Config next = new Config(enabled, configured, tested, lastTestedAt, Instant.now().toString());
        persistConfig(scope, next);
        return view(scope, next);
    }

    @org.springframework.transaction.annotation.Transactional
    public synchronized Map<String, Object> setEnabled(Long userId, boolean enabled, String expectedScope) {
        return save(userId, new Update(null, enabled, false), expectedScope);
    }

    @org.springframework.transaction.annotation.Transactional
    public synchronized Map<String, Object> clearToken(Long userId, String expectedScope) {
        return save(userId, new Update(null, false, true), expectedScope);
    }

    /** A user-triggered probe, gated by the same opt-in as assistant calls. */
    public synchronized Map<String, Object> testConnection(Long userId, String expectedScope) {
        String scope = checkedScope(userId, expectedScope);
        Config cfg = loadConfig(scope);
        String token = activeToken(scope, cfg);
        client.testToken(token);
        Config tested = new Config(true, true, true, Instant.now().toString(), cfg.updatedAt());
        persistConfig(scope, tested);
        return view(scope, tested);
    }

    /** Local-only availability check used by ToolRegistry before exposing tools to the model. */
    public boolean isAvailableForCurrentUser() {
        Long userId = currentUser();
        if (userId == null) return false;
        return isAvailableForUser(userId);
    }

    public synchronized boolean isAvailableForUser(Long userId) {
        if (userId == null) return false;
        try {
            String scope = scope(userId);
            Config cfg = loadConfig(scope);
            if (!cfg.enabled() || !cfg.configured()) {
                return false;
            }
            String token = readSecret(scope);
            return !token.isBlank();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Returns the decrypted token only when enabled and configured for the active user. */
    public synchronized String resolveActiveTokenForCurrentUser() {
        Long userId = currentUser();
        if (userId == null) {
            throw new CourtListenerException("not_authenticated", 401,
                    LangText.of("请先登录。", "Sign in first."));
        }
        String scope = scope(userId);
        return activeToken(scope, loadConfig(scope));
    }

    private String activeToken(String scope, Config cfg) {
        if (!cfg.enabled()) {
            throw new CourtListenerException("disabled", 400,
                    LangText.of("CourtListener 连接器当前未启用，请在「设置 → 外部工具连接」中开启。",
                            "The CourtListener connector is currently disabled. Enable it in Settings -> External Tool Connections."));
        }
        if (!cfg.configured()) {
            throw new CourtListenerException("not_configured", 400,
                    LangText.of("尚未配置 CourtListener API Token，请在「设置 → 外部工具连接」中填写。",
                            "No CourtListener API token is configured. Add your token in Settings -> External Tool Connections."));
        }
        String token = readSecret(scope);
        if (token.isBlank()) {
            throw new CourtListenerException("not_configured", 400,
                    LangText.of("无法读取已保存的 CourtListener API Token，请重新保存。",
                            "Saved CourtListener API token could not be read. Save your token again."));
        }
        return token;
    }

    public CourtListenerClient client() {
        return client;
    }

    public static Long currentUser() {
        Long user = PlatformAiUserScope.current();
        return user == null ? ProjectContextHolder.getUserId() : user;
    }

    // ---------------------------------------------------------------- internals

    private Map<String, Object> view(String scope, Config cfg) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("code", 0);
        row.put("scopeToken", scope);
        row.put("enabled", cfg.enabled());
        row.put("configured", cfg.configured());
        row.put("tested", cfg.tested());
        row.put("lastTestedAt", cfg.lastTestedAt());
        row.put("updatedAt", cfg.updatedAt());
        row.put("tokenPageUrl", CourtListenerClient.TOKEN_PAGE_URL);
        return row;
    }

    private String checkedScope(Long userId, String expectedScope) {
        String captured = scope(userId);
        if (!captured.equals(expectedScope)) {
            throw new CourtListenerException("account_changed", 409,
                    LangText.of("账户或工作区已切换，请刷新设置后重试。",
                            "The account or workspace changed. Refresh settings and retry."));
        }
        return captured;
    }

    private String scope(Long userId) {
        if (userId == null) {
            throw new CourtListenerException("not_authenticated", 401,
                    LangText.of("请先登录。", "Sign in first."));
        }
        String accountFp = account == null ? "local" : Objects.toString(account.accountFingerprintOrNull(), "local");
        return digest(userId + ":" + accountFp);
    }

    private String settingKey(String scope) {
        return "connector.courtlistener." + scope;
    }

    private String secretKey(String scope) {
        return "connector.courtlistener." + scope + ".token";
    }

    private Config loadConfig(String scope) {
        String raw = settings.get(settingKey(scope), "");
        if (raw == null || raw.isBlank()) {
            return Config.empty();
        }
        try {
            Config parsed = JSON.readValue(raw, Config.class);
            return parsed == null ? Config.empty() : parsed;
        } catch (Exception e) {
            return Config.empty();
        }
    }

    private void persistConfig(String scope, Config cfg) {
        try {
            settings.set(settingKey(scope), JSON.writeValueAsString(cfg));
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize CourtListener connector config");
        }
    }

    private String readSecret(String scope) {
        try {
            String value = credentials.get(secretKey(scope));
            return value == null ? "" : value.trim();
        } catch (RuntimeException e) {
            throw new CourtListenerException("credential_unavailable", 500,
                    LangText.of("无法解密已保存的 CourtListener API Token，请重新保存。",
                            "Unable to decrypt the saved CourtListener API token. Please save your token again."));
        }
    }

    private static String digest(String text) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash).substring(0, 24);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
