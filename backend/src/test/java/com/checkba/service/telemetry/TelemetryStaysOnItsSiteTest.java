// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.telemetry;

import com.checkba.model.entity.TokenUsage;
import com.checkba.repository.TelemetryDailyRollupRepository;
import com.checkba.repository.TelemetryEventRepository;
import com.checkba.repository.TokenUsageRepository;
import com.checkba.service.SystemSettingService;
import com.checkba.service.site.SiteProfileService;
import com.checkba.service.site.SiteProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.core.env.MapPropertySource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What is collected while one site is chosen goes to that site only: daily counts, tokens and the events a user agreed to
 * share, in every order of using, switching, sending and restarting.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:telemetry-site;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect", "spring.jpa.hibernate.ddl-auto=create-drop"
})
class TelemetryStaysOnItsSiteTest {

    private static final Map<String, String> ADDRESS = Map.of("cn", "https://cn.test/t", "intl", "https://intl.test/t");

    @TempDir Path dir;
    @Autowired TelemetryEventRepository events;
    @Autowired TelemetryDailyRollupRepository rollups;
    @Autowired TokenUsageRepository tokens;
    @Autowired JdbcTemplate jdbc;

    private final Map<String, String> stored = new HashMap<>();
    private final List<String[]> posts = new ArrayList<>();
    private int status = 200;
    private String site = "cn";
    private int marker;
    private SiteProfileService sites;
    private SystemSettingService settings;
    private TelemetryUploadService app;

    @BeforeEach
    void setUp() {
        settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), any())).thenAnswer(c -> stored.getOrDefault(c.<String>getArgument(0), c.getArgument(1)));
        org.mockito.Mockito.doAnswer(c -> stored.put(c.getArgument(0), c.getArgument(1))).when(settings).set(anyString(), anyString());
        stored.put(TelemetrySettings.KEY_EVENTS, "true");
        sites = mock(SiteProfileService.class);
        when(sites.statisticsSite()).thenAnswer(c -> site);
        when(sites.siteChosen()).thenReturn(true);
        when(sites.statisticsAddress(any())).thenAnswer(c -> ADDRESS.get(site));
        when(sites.mayContact(any())).thenReturn(true);
        fresh();
    }

    private void fresh() {
        for (String table : new String[]{"telemetry_event", "token_usage"}) jdbc.update("delete from " + table);
        rollups.deleteAllInBatch();
        posts.clear();
        site = "cn";
        marker = 0;
        stored.keySet().removeIf(key -> key.startsWith(TelemetrySettings.KEY_EVENTS_CURSOR));
        restart();
    }

    private void restart() {
        restart(ADDRESS.get(site));
    }

    private void restart(String address) {
        InstallIdentityService identity = new InstallIdentityService(dir.toString());
        TelemetryService telemetry = new TelemetryService(events, identity, "1");
        TelemetryRollupService rollup = new TelemetryRollupService(events, rollups, tokens, identity, telemetry);
        app = new TelemetryUploadService(rollups, events, rollup, new TelemetrySettings(settings), identity, address,
                (url, body) -> {
                    posts.add(new String[]{url, body});
                    return status;
                }, sites);
    }

    /** A tool call and a model call yesterday, and a tool call just now, on the current site. The names say where. */
    private void use() {
        String name = site + "_" + (++marker) + "_";
        Instant yesterday = LocalDate.now().minusDays(1).atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant();
        for (Instant when : new Instant[]{yesterday, Instant.now()}) {
            jdbc.update("insert into telemetry_event (ts, event_name, attrs, app_version, site) values (?, 'ai.tool', ?, '1', ?)",
                    Timestamp.from(when), "{\"toolName\":\"" + name + "\"}", site);
        }
        TokenUsage usage = new TokenUsage();
        usage.setModel(name);
        usage.setPromptTokens(site.equals("cn") ? 1_000_000 : 1);
        usage.setCompletionTokens(0);
        usage.setTotalTokens(0);
        usage.setCostSource("estimate");
        usage.setCreatedAt(LocalDate.now().minusDays(1).atTime(12, 0));
        ReflectionTestUtils.setField(usage, "site", site);
        tokens.saveAndFlush(usage);
    }

    private void step(char c) {
        switch (c) {
            case 'u' -> use();
            case 's' -> site = site.equals("cn") ? "intl" : "cn";
            case 'r' -> restart();
            case 'f' -> { status = 503; app.sync(); status = 200; }
            default -> app.sync();
        }
    }

    private String mixed() {
        for (String[] post : posts) {
            String own = post[0].startsWith("https://cn.test") ? "cn" : "intl", other = own.equals("cn") ? "intl" : "cn";
            if (post[1].contains("\"" + other + "_")) return other + " data went to " + post[0] + ": " + post[1];
            if (own.equals("intl") && post[1].matches(".*\"promptTokens\":\\d{7,}.*")) return "cn tokens went to " + post[0];
        }
        return null;
    }

    /** u: use, s: switch, f: a sync that fails with 503, y: a sync that works, r: restart. */
    @Test
    void everyOrderKeepsTheDataOfASiteThere() {
        List<String> wrong = new ArrayList<>();
        int sent = 0;
        for (int length = 3; length <= 4; length++) {
            for (int n = 0; n < Math.pow(5, length); n++) {
                StringBuilder order = new StringBuilder("u");
                for (int i = 0, rest = n; i < length; i++, rest /= 5) order.append("usfyr".charAt(rest % 5));
                if (order.indexOf("s") < 0) continue;
                fresh();
                (order + "ry").chars().forEach(c -> step((char) c));
                sent += posts.size();
                String mixed = mixed();
                if (mixed != null && wrong.size() < 5) wrong.add(order + ": " + mixed);
            }
        }
        assertEquals("", String.join("\n", wrong));
        assertTrue(sent > 500, "the check has to see data being sent, saw " + sent);
    }

    /** Coming back sends what could not be sent, once more to the same site only. */
    @Test
    void waitingDataIsSentAfterComingBack() {
        "ufsrysry".chars().forEach(c -> step((char) c));
        assertNull(mixed());
        assertTrue(posts.stream().filter(p -> p[1].contains("\"cn_1_\"")).count() > 1);
        assertEquals("https://cn.test/t/events", posts.get(posts.size() - 1)[0]);
        assertTrue(rollups.findAll().stream().allMatch(row -> row.isUploaded()));
    }

    /**
     * The two cases of the review, with the real site service (more settings in StatisticsSiteTest): a computer switched to
     * the international site whose statistics address is the mainland one with a port, and an international server known by
     * its account address only, with and without a statistics address of its own.
     */
    @Test
    void anotherSpellingAndAServerWithoutAStatedSite() {
        String cn = ADDRESS.get("cn"), intl = ADDRESS.get("intl");
        for (Object[] start : new Object[][]{
                {true, "intl", cn.replace(".test", ".test:443"), true}, {true, "intl", "HTTPS://CN.test/t" + "/", true},
                {false, "", intl, true}, {false, "", cn, false}, {false, "intl", intl, true}}) {
            SiteProperties table = new SiteProperties();
            for (String id : new String[]{"cn", "intl"}) {
                SiteProperties.Site row = new SiteProperties.Site();
                row.setBaseUrl(id.equals("cn") ? "https://www.aiworkdeck.com" : "https://www.workdeck.ai");
                row.setTelemetryIngestUrl(ADDRESS.get(id));
                table.getSites().put(id, row);
            }
            sites = new SiteProfileService((boolean) start[0], "https://www.workdeck.ai", (String) start[1], dir.toString(), table);
            MockEnvironment environment = new MockEnvironment();
            if ((boolean) start[3]) environment.setProperty("telemetry.ingest-url", (String) start[2]);
            else environment.getPropertySources().addLast(new MapPropertySource("class path resource [application.yml]", Map.of("telemetry.ingest-url", start[2])));
            ReflectionTestUtils.setField(sites, "environment", environment);
            ReflectionTestUtils.setField(sites, "legacyInstall", true); // the site is chosen
            site = sites.statisticsSite();
            assertEquals("intl", site);
            use();
            posts.clear();
            restart((String) start[2]);
            app.sync();
            assertEquals(2, posts.size(), "daily counts and events");
            for (String[] post : posts) {
                assertTrue(post[0].startsWith(intl + "/"), java.util.Arrays.toString(start) + " -> " + post[0]);
                assertTrue(post[1].contains("\"intl_" + marker + "_"), post[1]);
            }
        }
    }

    /** Rows from before this rule do not say where they were collected, so they stay on the computer. */
    @Test
    void dataWithoutASiteIsNeverSent() {
        use();
        jdbc.update("update telemetry_event set site = null");
        jdbc.update("update token_usage set site = null");
        "ysry".chars().forEach(c -> step((char) c));
        assertEquals(List.of(), posts);
    }
}
