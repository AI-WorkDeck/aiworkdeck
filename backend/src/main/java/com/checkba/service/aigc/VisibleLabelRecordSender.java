// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.aigc;

import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountService;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Talks to the mainland site about the visible label (dev-board#3062, {@code /api/account/ai-label}): which version of
 * the label terms is in force, and the user's request for no label or its withdrawal. Four fields leave the computer;
 * never what was exported or copied, or when. Undelivered answers stay here and go out later with their own time, only
 * for the account that gave them.
 */
@Service
public class VisibleLabelRecordSender {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(VisibleLabelRecordSender.class);
    static final Duration PAUSE = Duration.ofMinutes(10);
    static final Duration TERMS_AGE = Duration.ofHours(6);

    private final VisibleLabelService labels;
    private final AccountService account;
    private final SystemSettingService settings;
    private Instant notBefore = Instant.MIN;
    /** The site refused this key: not tried again until the user signs in. */
    private String refusedKey;

    public VisibleLabelRecordSender(VisibleLabelService labels, AccountService account, SystemSettingService settings) {
        this.labels = labels;
        this.account = account;
        this.settings = settings;
    }

    @Scheduled(fixedDelay = 30_000, initialDelay = 20_000)
    public void run() {
        if (Instant.now().isBefore(notBefore) || !labels.enabled()) return;
        try {
            AccountService.ConnectionSnapshot connection = account.connectionSnapshot();
            if (connection == null || connection.key() == null) return;
            refreshTerms(connection);
            sendAll(connection);
        } catch (RuntimeException e) {
            pause(e.getClass().getSimpleName());
        }
    }

    private void refreshTerms(AccountService.ConnectionSnapshot connection) {
        VisibleLabelService.Terms known = labels.terms();
        if (known != null && Instant.parse(known.at()).isAfter(Instant.now().minus(TERMS_AGE))) return;
        String version = account.visibleLabelTerms(connection);
        // Cannot tell (offline, site down): what was known stays.
        if (version == null) pause("terms");
        else labels.rememberTerms(version);
    }

    private void sendAll(AccountService.ConnectionSnapshot connection) {
        if (connection.key().equals(refusedKey)) return;
        for (Map.Entry<String, VisibleLabelService.Pending> entry : labels.outbox().entrySet()) {
            VisibleLabelService.Pending p = entry.getValue();
            // The person first, then that the connection is still theirs, then its key.
            if (!p.account().equals(labels.connectedAccount())) continue;
            if (!account.isCurrentConnection(connection)) return;
            int status = account.sendVisibleLabelRecord(connection, fields(p));
            if (status == 200) {
                settings.remove(entry.getKey());
            } else if (status == 400 || status == 409) {
                log.warn("the site does not take a visible-label record ({}), dropped", status);
                settings.remove(entry.getKey());
            } else {
                if (status == 401 || status == 403) refusedKey = connection.key();
                pause("status " + status);
                return;
            }
        }
    }

    private void pause(String why) {
        notBefore = Instant.now().plus(PAUSE);
        log.info("visible-label record not delivered ({}), later", why);
    }

    private static Map<String, Object> fields(VisibleLabelService.Pending p) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", p.id());
        body.put("answer", p.answer());
        body.put("answeredAt", p.answeredAt());
        body.put("termsVersion", p.termsVersion());
        return body;
    }
}
