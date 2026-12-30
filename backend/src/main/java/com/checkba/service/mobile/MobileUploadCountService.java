// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.mobile;

import com.checkba.model.entity.MobileUploadCount;
import com.checkba.repository.MobileUploadCountRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.util.HashSet;
import java.util.Set;

/**
 * Counts phone uploads with and without a permit, to know when the ones without can be refused (dev-board#484).
 * Only the numbers are stored. Who has been counted today is kept in memory, so after a restart an account can count
 * twice: the number of older phones is never too low.
 */
@Service
public class MobileUploadCountService {
    private final MobileUploadCountRepository counts;
    private final TransactionTemplate transaction;
    private LocalDate day;
    private final Set<String> seen = new HashSet<>();

    public MobileUploadCountService(MobileUploadCountRepository counts, PlatformTransactionManager manager) {
        this.counts = counts;
        this.transaction = new TransactionTemplate(manager);
    }

    public synchronized void count(Long userId, String userAgent, String referer, boolean withPermit) {
        LocalDate today = LocalDate.now();
        if (!today.equals(day)) {
            seen.clear();
            day = today;
        }
        String platform = platform(userAgent, referer);
        String who = platform + withPermit + userId;
        long fresh = seen.contains(who) ? 0 : 1;
        transaction.executeWithoutResult(tx -> {
            if (counts.add(today, platform, withPermit, fresh) > 0) return;
            MobileUploadCount row = new MobileUploadCount();
            row.setDate(today);
            row.setPlatform(platform);
            row.setWithPermit(withPermit);
            row.setUploads(1);
            row.setAccounts(1);
            counts.save(row);
        });
        seen.add(who);
    }

    /** Older apps do not say what they are; this goes by the libraries they send with. HarmonyOS ends up in "other". */
    static String platform(String userAgent, String referer) {
        String agent = userAgent == null ? "" : userAgent;
        if (referer != null && referer.startsWith("https://servicewechat.com/") || agent.contains("MicroMessenger")) return "miniprogram";
        if (agent.contains("CFNetwork")) return "ios";
        if (agent.startsWith("okhttp") || agent.startsWith("Dalvik")) return "android";
        return agent.startsWith("Mozilla") ? "office" : "other";
    }
}
