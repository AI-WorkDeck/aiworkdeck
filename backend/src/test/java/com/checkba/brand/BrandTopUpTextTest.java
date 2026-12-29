// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.brand;

import com.checkba.service.account.TopUp;
import com.checkba.service.ai.AiFailureNotices;
import com.checkba.service.ai.LlmErrorClassifier;
import com.checkba.service.assignment.AssignmentTexts;
import com.checkba.service.mobile.CloudBillingText;
import com.checkba.service.platform.GatewayException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/** Where a brand sells no top-up on a site, no message asks for one; it names the operator of the service instead. */
class BrandTopUpTextTest {

    private static final List<String> KEYS = List.of("creditsUsedUp", "balanceTooLowForRequest", "quotaExhausted", "turnStopped",
            "assignmentNotRun", "overdueBody", "clientAgentNoBalance");
    private static final Pattern TOP_UP = Pattern.compile("充值|儲值|チャージ|충전|(?i:top[ -]?up|recharge|recarg|ricaric|aufladen|пополн|nạp thêm|isi ulang)");

    private final List<Supplier<String>> texts = List.of(
            () -> new GatewayException(GatewayException.Kind.NO_CREDITS, "").userHint(),
            () -> AssignmentTexts.failure(AssignmentTexts.NO_BALANCE, null),
            () -> CloudBillingText.get("overdueBody"),
            () -> AiFailureNotices.shown(null, AiFailureNotices.QUOTA_EXHAUSTED),
            () -> AiFailureNotices.shown(null, AiFailureNotices.BALANCE_TOO_LOW));

    @AfterEach
    void defaultSite() {
        TopUp.register(() -> null);
    }

    @Test
    void theTextFollowsTheRuleForOrders() throws Exception {
        List<String> ours = texts.stream().map(Supplier::get).toList();
        assertEquals("账户余额不足，充值后重试。", ours.get(0));
        BrandTestSupport.with("onesite", () -> texts.forEach(text -> {
            assertFalse(TOP_UP.matcher(text.get()).find(), text.get());
            assertTrue(Pattern.compile("运营方|operator").matcher(text.get()).find(), text.get());
        }));
        // each site by itself: the mainland sells top-up here, the international site does not
        BrandTestSupport.withChange("acme", brand -> { }, folder -> Files.writeString(folder.resolve("pricing.json"),
                "{\"cn\":{\"topUp\":{\"amounts\":[5000]}},\"intl\":{\"pro\":{\"monthly\":1300}}}"), () -> {
            assertTrue(TopUp.offered());
            TopUp.register(() -> "intl");
            assertFalse(TopUp.offered());
            assertFalse(BrandConfig.get().sells("intl", "topUp"));
        });
        assertEquals(ours, texts.stream().map(Supplier::get).toList());
    }

    @Test
    void everyTextExistsInAllLanguagesAndKeepsItsPlaceholders() {
        Set<String> languages = Set.copyOf(BrandConfig.get().list("features.locales"));
        assertEquals(20, languages.size());
        for (String key : KEYS) {
            assertEquals(languages, TopUp.allLanguages(key).keySet(), key);
            TopUp.allLanguages(key).forEach((language, text) -> {
                assertFalse(TOP_UP.matcher(text).find(), language + " " + text);
                assertEquals(key.equals("overdueBody"), text.contains("{deadline}"), language + " " + key);
            });
        }
    }

    @Test
    void theErrorIsStillKnownAsNoCreditInEveryLanguage() {
        TopUp.allLanguages("creditsUsedUp").forEach((language, text) -> assertEquals(LlmErrorClassifier.Kind.QUOTA_EXHAUSTED,
                LlmErrorClassifier.classify(new RuntimeException(text)), language));
        TopUp.allLanguages("quotaExhausted").values().forEach(text -> assertTrue(AiFailureNotices.isQuotaNotice(text), text));
        TopUp.allLanguages("balanceTooLowForRequest").values().forEach(text -> assertTrue(AiFailureNotices.isQuotaNotice(text), text));
        assertFalse(TopUp.isUsedUp("timeout"));
    }

    /** A new "no credit, top up" text must have a second version. */
    @Test
    void noTextOfTheBackendAsksForATopUpUnconditionally() throws Exception {
        Pattern asks = Pattern.compile("\"[^\"]*(余额|额度|Credits)[^\"]*充值[^\"]*\"");
        List<String> found = new ArrayList<>();
        try (var files = Files.walk(Path.of("src/main/java"))) {
            for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                // The account of the user's own AI provider: topping up there has nothing to do with what a brand sells
                if (file.endsWith("OwnAiException.java")) continue;
                List<String> lines = Files.readAllLines(file);
                for (int i = 0; i < lines.size(); i++) {
                    String line = lines.get(i).strip();
                    if (line.startsWith("*") || line.startsWith("//") || !asks.matcher(line).find()) continue;
                    if (!String.join("\n", lines.subList(Math.max(0, i - 4), i + 1)).contains("TopUp.")) found.add(file + ":" + (i + 1) + " " + line);
                }
            }
        }
        assertEquals(List.of(), found);
    }
}
