// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller;

import com.checkba.service.SystemSettingService;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.own.OwnAiAccounts;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;

/**
 * Hand-over of the user's own AI accounts from the desktop shell. Needs the per-child control token, which the
 * renderer and connected devices do not have; the local access filter still applies. No response except
 * {@link #legacyKey} carries a key.
 */
@RestController
@RequestMapping("/api/desktop/own-ai")
@ConditionalOnProperty(name = "security.local-mode", havingValue = "true")
public class DesktopOwnAiController {
    private static final String TOKEN = "X-AWD-Backend-Control-Token";

    private final OwnAiAccounts accounts;
    private final SystemSettingService settings;
    private final byte[] controlToken;

    @Autowired
    public DesktopOwnAiController(OwnAiAccounts accounts, SystemSettingService settings) {
        this(accounts, settings, System.getenv("AWD_BACKEND_CONTROL_TOKEN"));
    }

    DesktopOwnAiController(OwnAiAccounts accounts, SystemSettingService settings, String controlToken) {
        this.accounts = accounts;
        this.settings = settings;
        this.controlToken = controlToken == null ? new byte[0] : controlToken.getBytes(StandardCharsets.UTF_8);
    }

    public record AccountsRequest(Map<String, OwnAiAccounts.Account> accounts) {
        @Override public String toString() { return "AccountsRequest[redacted]"; }
    }

    public record LegacyKey(String apiKey, String baseUrl) {
        @Override public String toString() { return "LegacyKey[redacted]"; }
    }

    @PostMapping("/accounts")
    public ResponseEntity<Void> replace(@RequestHeader(value = TOKEN, required = false) String token,
                                        @RequestBody AccountsRequest request) {
        if (!owner(token)) return ResponseEntity.status(403).build();
        accounts.replaceAll(request.accounts() == null ? Map.of() : request.accounts());
        return ResponseEntity.noContent().build();
    }

    /** The OpenRouter key older versions stored in system_setting. Only the stored one: never an environment value. */
    @GetMapping("/legacy-key")
    public ResponseEntity<LegacyKey> legacyKey(@RequestHeader(value = TOKEN, required = false) String token) {
        if (!owner(token)) return ResponseEntity.status(403).build();
        return ResponseEntity.ok(new LegacyKey(stored(ChatModelFactory.SETTING_OPENROUTER_API_KEY),
                stored(ChatModelFactory.SETTING_OPENROUTER_BASE_URL)));
    }

    /** Clears the old copy only while it is still the key the shell has saved and read back. */
    @PostMapping("/legacy-key/clear")
    public ResponseEntity<Void> clearLegacyKey(@RequestHeader(value = TOKEN, required = false) String token,
                                               @RequestBody LegacyKey moved) {
        if (!owner(token)) return ResponseEntity.status(403).build();
        String current = stored(ChatModelFactory.SETTING_OPENROUTER_API_KEY);
        if (current.isEmpty() || !current.equals(moved.apiKey())) return ResponseEntity.status(409).build();
        settings.set(ChatModelFactory.SETTING_OPENROUTER_API_KEY, "");
        return ResponseEntity.noContent().build();
    }

    private String stored(String key) {
        String value = settings.get(key, "");
        return value == null ? "" : value;
    }

    private boolean owner(String token) {
        return controlToken.length > 0 && token != null
                && MessageDigest.isEqual(controlToken, token.getBytes(StandardCharsets.UTF_8));
    }
}
