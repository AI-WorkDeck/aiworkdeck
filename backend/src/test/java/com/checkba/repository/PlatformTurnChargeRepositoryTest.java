// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.PlatformTurnCharge;
import com.checkba.model.entity.TokenUsage;
import com.checkba.service.account.AccountService;
import com.checkba.service.ai.ModelPriceDisplayService;
import com.checkba.service.ai.PlatformModelCatalog;
import com.checkba.service.ai.RecentUsageService;
import com.checkba.service.ai.TurnCostService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.TestPropertySource;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** Recent Usage on a real schema (dev-board#2632): the table and columns exist, and a long history stays fast. */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:turn-charge-test;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
class PlatformTurnChargeRepositoryTest {

    @Autowired
    private PlatformTurnChargeRepository charges;
    @Autowired
    private TokenUsageRepository usage;

    @Test
    void twentyThousandTurnsAreReadFromTheStore() {
        LocalDateTime start = LocalDateTime.now().minusDays(100);
        List<TokenUsage> rows = new ArrayList<>();
        List<PlatformTurnCharge> paid = new ArrayList<>();
        for (int i = 0; i < 20_000; i++) {
            TokenUsage u = new TokenUsage();
            u.setUserId(7L);
            u.setModel("m");
            u.setPromptTokens(10);
            u.setCompletionTokens(1);
            u.setTotalTokens(11);
            u.setCostSource("platform");
            u.setProviderCost(new BigDecimal("0.001"));
            u.setTurnTag(String.format("%032x", i));
            u.setBilledTo("intl:a");
            u.setPresentationSpend(i == 3);
            u.setCreatedAt(start.plusMinutes(i));
            rows.add(u);
            PlatformTurnCharge c = new PlatformTurnCharge();
            c.setTurnTag(u.getTurnTag());
            c.setMicros(1200L);
            c.setNonWalletMicros(0L);
            c.setCurrency("USD");
            c.setCalls(1);
            c.setPartial(false);
            c.setSettled(true);
            c.setBilledTo("intl:a");
            c.setCheckedAt(u.getCreatedAt().plusMinutes(2));
            paid.add(c);
        }
        PlatformTurnCharge stopped = new PlatformTurnCharge();   // charged, but no usage row was recorded
        stopped.setTurnTag("f".repeat(32));
        stopped.setMicros(700L);
        stopped.setNonWalletMicros(0L);
        stopped.setCurrency("USD");
        stopped.setCalls(1);
        stopped.setKnownCalls(1);
        stopped.setPartial(false);
        stopped.setSettled(true);
        stopped.setBilledTo("intl:a");
        stopped.setCheckedAt(LocalDateTime.now());
        stopped.setStartedAt(start.plusMinutes(5));
        paid.add(stopped);
        PlatformTurnCharge unfinished = new PlatformTurnCharge();   // a further call came after its amount was read
        org.springframework.beans.BeanUtils.copyProperties(stopped, unfinished);
        unfinished.setTurnTag("e".repeat(32));
        unfinished.setKnownCalls(2);
        paid.add(unfinished);
        usage.saveAll(rows);
        charges.saveAll(paid);
        org.springframework.test.context.transaction.TestTransaction.flagForCommit();
        org.springframework.test.context.transaction.TestTransaction.end();   // the service reads on its own thread

        AccountService account = mock(AccountService.class);
        org.mockito.Mockito.when(account.billingAccountOrNull()).thenReturn("intl:a");
        RecentUsageService service = new RecentUsageService(charges, mock(TurnCostService.class),
                mock(ModelPriceDisplayService.class), mock(PlatformModelCatalog.class), account);
        List<TokenUsage> read = usage.findByUserId(7L);
        long t0 = System.nanoTime();
        var lines = service.lines(7L, read, 50, Duration.ofSeconds(2));
        long ms = (System.nanoTime() - t0) / 1_000_000;
        System.out.println("recent usage: 20000 turns in " + ms + " ms");

        assertEquals(20_001, lines.size());
        assertTrue(lines.stream().allMatch(l -> "charged".equals(l.state())));
        assertEquals(20_000L * 1200 + 700, lines.stream().mapToLong(RecentUsageService.Line::micros).sum());
        var extra = lines.stream().filter(l -> l.model() == null).toList();
        assertEquals(1, extra.size());
        assertEquals(700L, extra.get(0).micros());
        assertTrue(lines.indexOf(extra.get(0)) > 19_000, "in its place by time");
        assertEquals(1, lines.stream().filter(RecentUsageService.Line::partial).count());
        assertTrue(ms < 10_000, "took " + ms + " ms");
    }
}
