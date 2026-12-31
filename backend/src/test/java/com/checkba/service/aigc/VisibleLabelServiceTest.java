// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.aigc;

import com.checkba.model.entity.TokenUsage;
import com.checkba.repository.TokenUsageRepository;
import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** When a copied or exported answer has the visible label, and when the user is asked (dev-board#3062). */
class VisibleLabelServiceTest {

    @TempDir Path dir;
    private final Map<String, String> stored = new java.util.concurrent.ConcurrentHashMap<>();
    private SystemSettingService settings;
    private AccountService account;
    private TokenUsageRepository usage;
    private String connected = "acct-a";
    private VisibleLabelService service;

    @BeforeEach
    void setUp() {
        settings = settings(stored);
        account = mock(AccountService.class);
        when(account.currentAccountIdOrNull()).thenAnswer(i -> connected);
        usage = mock(TokenUsageRepository.class);
        calls("cloud", "platform", "platform");
        calls("mixed", "platform", "byok");
        calls("own", "byok");
        service = on(AigcTestLabels.mainland(dir, true));
    }

    static SystemSettingService settings(Map<String, String> stored) {
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), any())).thenAnswer(i -> stored.getOrDefault(i.getArgument(0), i.getArgument(1)));
        doAnswer(i -> { stored.putAll(i.getArgument(0)); return null; }).when(settings).setMany(anyMap());
        doAnswer(i -> { stored.put(i.getArgument(0), i.getArgument(1)); return null; }).when(settings).set(anyString(), any());
        doAnswer(i -> { stored.remove(i.<String>getArgument(0)); return null; }).when(settings).remove(anyString());
        when(settings.getByPrefix(anyString())).thenAnswer(i -> {
            Map<String, String> found = new HashMap<>();
            stored.forEach((k, v) -> { if (k.startsWith(i.getArgument(0))) found.put(k, v); });
            return found;
        });
        return settings;
    }

    private VisibleLabelService on(AigcFileLabels labels) { return new VisibleLabelService(labels, settings, account, usage); }

    private void calls(String conversationId, String... sources) {
        List<TokenUsage> rows = Stream.of(sources).map(s -> {
            TokenUsage row = new TokenUsage();
            row.setCostSource(s);
            return row;
        }).toList();
        when(usage.findByConversationId(conversationId)).thenReturn(rows);
    }

    private boolean asks(String conversationId) { return (boolean) service.status(conversationId).get("ask"); }

    @Test
    @DisplayName("默认带；国际版、服务器、没选站点、自己的密钥、本机模型都不变")
    void theLabelIsOnByDefaultAndOnlyForThePlatformOnTheMainlandDesktop() {
        assertEquals(true, service.labelFor("cloud"));
        assertEquals(true, service.labelFor("mixed"), "one answer of the platform is enough");
        assertNull(service.labelFor("own"));
        assertNull(service.labelFor("unknown"));
        assertNull(service.labelFor(null));
        assertEquals(true, on(AigcTestLabels.mainland(dir, false)).labelFor("cloud"), "written by the platform before the switch to an own key");
        for (AigcFileLabels other : List.of(AigcTestLabels.international(dir),
                AigcTestLabels.of(false, "https://www.aiworkdeck.com", "cn", dir, true),
                AigcTestLabels.of(true, "https://www.aiworkdeck.com", "", dir, true),
                AigcTestLabels.of(true, "https://self-hosted.example", "cn", dir, true))) {
            VisibleLabelService there = on(other);
            assertNull(there.labelFor("cloud"));
            assertEquals(false, there.status("cloud").get("enabled"));
            assertEquals(false, there.status("cloud").get("ask"));
            assertFalse(there.answer(true, "v1"));
        }
        assertTrue(stored.isEmpty());
    }

    @Test
    @DisplayName("条款没生效或没连账户：不问、不能选不加、一律带")
    void withoutTermsOrAccountTheLabelStays() {
        assertFalse(asks("cloud"));
        assertFalse(service.answer(true, ""));
        service.rememberTerms("v1");
        connected = null;
        assertFalse(asks("cloud"));
        assertFalse(service.answer(true, "v1"));
        assertEquals(true, service.labelFor("cloud"));
        assertTrue(service.outbox().isEmpty());
    }

    @Test
    @DisplayName("申请后不带、不再问；改回后又带；换账户不沿用；条款变了再问并恢复成带")
    void aRequestHoldsForOneAccountAndOneVersion() {
        service.rememberTerms("v1");
        assertTrue(asks("cloud"));
        assertFalse(asks("own"));
        assertFalse(service.answer(true, "v0"), "the user saw other terms");
        assertTrue(service.answer(true, "v1"));
        assertEquals(false, service.labelFor("cloud"));
        assertFalse(asks("cloud"));

        connected = "acct-b";
        assertEquals(true, service.labelFor("cloud"));
        assertTrue(asks("cloud"));
        connected = "acct-a";

        service.rememberTerms("v2");
        assertEquals(true, service.labelFor("cloud"));
        assertTrue(asks("cloud"));
        assertTrue(service.answer(true, "v2"));
        assertEquals(false, service.labelFor("cloud"));
        assertTrue(service.answer(false, "v2"));
        assertEquals(true, service.labelFor("cloud"));
        assertFalse(asks("cloud"));

        service.rememberTerms("");
        assertEquals(true, service.labelFor("cloud"));
        assertFalse(asks("cloud"));
    }

    @Test
    @DisplayName("选保留不发给官网；申请与撤回各发一条，撤回写的是当初那一版条款")
    void onlyRequestsAndWithdrawalsGoToTheSite() {
        service.rememberTerms("v1");
        assertTrue(service.answer(false, "v1"));
        assertFalse(asks("cloud"), "keeping the label is an answer too");
        assertTrue(service.outbox().isEmpty());
        service.answer(true, "v1");
        service.answer(true, "v1");
        service.rememberTerms("v2");
        service.answer(false, "v2");
        assertEquals(List.of("off v1", "on v1"), service.outbox().values().stream().map(p -> p.answer() + " " + p.termsVersion()).toList());
        assertTrue(service.outbox().values().stream().allMatch(p -> p.answeredAt().matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z")));
    }

    @Test
    @DisplayName("选保留时条款刚好换了版本：新的一版还会问")
    void keepingUnderOldTermsDoesNotAnswerTheNewOnes() {
        service.rememberTerms("v2");
        assertTrue(service.answer(false, "v1"));
        assertTrue(asks("cloud"));
    }

    @Test
    @DisplayName("复制与导出只在本机账本里各记一行，没有文字；旧账本照样能读")
    void copiesAndExportsAreRecordedOnThisComputer() throws Exception {
        AigcFileLabels labels = AigcTestLabels.mainland(dir, true);
        service.copied(7L, "cloud", true);
        service.copied(7L, "own", true);
        labels.exportAnswer(AigcTestLabels.sample("docx"), 7L, "cloud", true, false);
        labels.exportAnswer(AigcTestLabels.sample("docx"), 7L, "mixed", false, true);
        List<String> lines = rows();
        assertEquals(3, lines.size(), "one line for each");
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        List<String> seen = new ArrayList<>();
        for (String line : lines) {
            var n = json.readTree(line);
            Set<String> names = new TreeSet<>();
            n.fieldNames().forEachRemaining(names::add);
            assertEquals(Set.of("id", "at", "userId", "conversationId", "source", "visible"), names);
            seen.add(n.get("source").asText() + " " + n.get("conversationId").asText() + " " + n.get("visible").asBoolean());
        }
        assertEquals(List.of("copy-answer cloud true", "export-answer cloud false", "export-answer mixed true"), seen);
        assertTrue(stored.isEmpty(), "nothing waits to be sent");

        AigcLabelLedger ledger = AigcTestLabels.ledger(dir);
        ledger.add("old-row", 7L, "cloud", "write-docx");
        assertFalse(rows().get(3).contains("visible"));
        assertNull(ledger.find("old-row").visible());
    }

    @Test
    @DisplayName("隐藏标识：申请不加可见标识后照样写；混用过自己密钥的对话不写，可见标识照加")
    void theImplicitRecordDoesNotDependOnTheVisibleLabel() throws Exception {
        AigcFileLabels labels = AigcTestLabels.mainland(dir, true);
        for (boolean visible : new boolean[]{true, false}) {
            byte[] out = labels.exportAnswer(AigcTestLabels.sample("docx"), 7L, "cloud", true, visible);
            assertEquals(visible, AigcVisibleMark.onDocx(out));
            assertEquals(visible, AigcTestLabels.entryOf(out, "docx", dir, "export-answer").visible());
        }
        byte[] mixed = labels.exportAnswer(AigcTestLabels.sample("docx"), 7L, "mixed", false, true);
        assertNull(AigcTestLabels.record(mixed, "docx"));
        assertTrue(AigcVisibleMark.onDocx(mixed));
    }

    /** The file has empty lines between the rows. */
    private List<String> rows() throws java.io.IOException {
        return Files.readAllLines(dir.resolve("aigc-labels/labels.jsonl")).stream().filter(l -> !l.isBlank()).toList();
    }
}
