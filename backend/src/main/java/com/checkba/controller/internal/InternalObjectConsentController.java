// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller.internal;

import com.checkba.model.entity.AccountBinding;
import com.checkba.repository.AccountBindingRepository;
import com.checkba.service.mobile.CloudStorageQuotaService;
import com.checkba.service.mobile.MobileBackupService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * C54 (D2, CEO 11-30): the official case server (case instance) asks this account cloud (cloud instance), over
 * 127.0.0.1, whether an AI WorkDeck account consented to file cloud backup and may write — the same two facts the
 * desktop checks before a paid large-object upload. Before this, consent lived only in the desktop and the case server
 * accepted any over-allowance upload.
 *
 * <p>Gated exactly like {@link InternalRefController}: not serving ({@code objects.consent.internal.serve}, on only in
 * the cloud profile), no secret configured, wrong or missing {@code X-Internal-Secret} (constant-time compare), or a
 * non-loopback source — every one of them a bare 404, the face nginx's {@code ^~ /api/internal/} shows. The switch is
 * separate from the secret for the reason given there: the same secret is configured on the case instance as its
 * outbound header, and must not open this endpoint in the case JVM.
 *
 * <p>Body {@code {externalAccountId}} → {@code {code:0, known, enabled, canWrite}}; {@code code:2} when the billing
 * service can't say right now (the case server then refuses with a retry message instead of a permanent no).
 * Logs only the outcome, never the account id.
 */
@RestController
@Slf4j
public class InternalObjectConsentController {
    private final boolean serve;
    private final String secret;
    private final AccountBindingRepository bindings;
    private final MobileBackupService backups;
    private final CloudStorageQuotaService quota;

    public InternalObjectConsentController(@Value("${objects.consent.internal.serve:false}") boolean serve,
                                           @Value("${objects.consent.internal.secret:}") String secret,
                                           AccountBindingRepository bindings, MobileBackupService backups,
                                           CloudStorageQuotaService quota) {
        this.serve = serve;
        this.secret = secret == null ? "" : secret.trim();
        this.bindings = bindings;
        this.backups = backups;
        this.quota = quota;
    }

    @PostMapping("/api/internal/object-consent")
    public ResponseEntity<Map<String, Object>> consent(@RequestBody(required = false) Map<String, Object> body,
                                                       @RequestHeader(value = "X-Internal-Secret", required = false) String header,
                                                       HttpServletRequest request) {
        if (!allowed(header, request)) return ResponseEntity.notFound().build();
        Object raw = body == null ? null : body.get("externalAccountId");
        String account = raw instanceof String s ? s.trim() : null;
        Optional<Long> user = account == null || account.isEmpty() ? Optional.empty()
                : bindings.findByExternalAccountId(account).map(AccountBinding::getUserId);
        Map<String, Object> out = new LinkedHashMap<>();
        if (user.isEmpty()) {
            out.put("code", 0); out.put("known", false); out.put("enabled", false); out.put("canWrite", false);
            return ResponseEntity.ok(out);
        }
        try {
            boolean enabled = Boolean.TRUE.equals(backups.consent(user.get()).get("enabled"));
            boolean canWrite = quota.canWrite(user.get());
            out.put("code", 0); out.put("known", true); out.put("enabled", enabled); out.put("canWrite", canWrite);
        } catch (RuntimeException unavailable) {
            log.warn("对象备份同意查询暂不可用: {}", unavailable.getClass().getSimpleName());
            out.put("code", 2); out.put("message", "billing unavailable");
        }
        return ResponseEntity.ok(out);
    }

    private boolean allowed(String header, HttpServletRequest request) {
        if (!serve || secret.isEmpty() || header == null) return false;
        if (!MessageDigest.isEqual(secret.getBytes(StandardCharsets.UTF_8), header.trim().getBytes(StandardCharsets.UTF_8))) return false;
        return InternalRefController.loopback(request == null ? null : request.getRemoteAddr());
    }
}
