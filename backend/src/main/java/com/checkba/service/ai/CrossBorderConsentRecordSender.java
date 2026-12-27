// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 把桌面端给出的每次同意、每次撤回送到官网留痕（dev-board#2650，契约见官网 doc/desktop-contract.md 的 ai-consent）。
 * 只是留痕：能不能用 AI 仍只看本机那份。没送到就留在本机，隔一会儿再送，时间始终是当时的。
 * 只送给给出回答的那个账户；换了账户或站点就等它再连上。
 */
@Service
@Slf4j
public class CrossBorderConsentRecordSender {

    static final Duration PAUSE = Duration.ofMinutes(10);

    private final CrossBorderConsentService consent;
    private final AccountService account;
    private final SystemSettingService settings;
    private final boolean localMode;
    private Instant notBefore = Instant.MIN;
    /** 官网不认的那把 Key：同一把不再拿去试，等重新登录。 */
    private String refusedKey;

    public CrossBorderConsentRecordSender(CrossBorderConsentService consent, AccountService account, SystemSettingService settings,
                                          @Value("${security.local-mode:false}") boolean localMode) {
        this.consent = consent;
        this.account = account;
        this.settings = settings;
        this.localMode = localMode;
    }

    @Scheduled(fixedDelay = 30_000, initialDelay = 30_000)
    public void send() {
        if (!localMode || Instant.now().isBefore(notBefore)) return;
        try {
            sendAll();
        } catch (RuntimeException e) {
            pause(e.getClass().getSimpleName());
        }
    }

    private void sendAll() {
        AccountService.ConnectionSnapshot connection = account.connectionSnapshot();
        if (connection == null || connection.key() == null || connection.key().equals(refusedKey)) return;
        consent.queueEarlier();
        String site = consent.currentSite();
        for (Map.Entry<String, CrossBorderConsentService.Answer> entry : consent.outbox().entrySet()) {
            CrossBorderConsentService.Answer a = entry.getValue();
            if (a.held() && CrossBorderConsentService.isFresh(a.answeredAt())) continue;
            if (a.account().isBlank()) {
                settings.remove(entry.getKey());   // 勾了同意却没有连上账户：不是任何人的
                continue;
            }
            // 先认人，再确认这期间没有换过连接，然后才用它的 Key
            if (!consent.isConnected(a.account()) || !a.site().equals(site)) continue;
            if (!account.isCurrentConnection(connection)) return;
            int status = account.sendConsentRecord(connection, fields(a));
            if (status == 200) {
                settings.remove(entry.getKey());
            } else if (status == 400 || status == 409) {
                log.warn("官网不收这条同意留痕（{}），不再重发", status);
                settings.remove(entry.getKey());
            } else {
                settings.set(entry.getKey(), CrossBorderConsentService.write(a.retry()));
                if (status == 401 || status == 403) refusedKey = connection.key();
                pause("status " + status);
                return;
            }
        }
    }

    private void pause(String why) {
        notBefore = Instant.now().plus(PAUSE);
        log.info("同意留痕暂时没有送到（{}），稍后再送", why);
    }

    /** 送出的只有这五项。 */
    private static Map<String, Object> fields(CrossBorderConsentService.Answer a) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", a.id());
        body.put("answer", a.answer());
        body.put("answeredAt", a.answeredAt());
        body.put("noticeVersion", a.noticeVersion());
        body.put("kind", a.kind());
        return body;
    }
}
