// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.keep;

import com.checkba.config.AiModelProperties;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectAiMessage;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.SystemSettingService;
import com.checkba.service.ai.AgentRunStateService;
import com.checkba.service.ai.AllowedModels;
import com.checkba.service.ai.AuxModelResolver;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.ClientCapabilityService;
import com.checkba.service.ai.CrossBorderConsentService;
import com.checkba.service.ai.PlatformAiChannel;
import com.checkba.service.ai.PlatformCreditsGate;
import com.checkba.service.ai.PlatformModelCatalog;
import com.checkba.service.ai.PlatformUsageAccountant;
import com.checkba.service.ai.TokenUsageService;
import com.checkba.service.ai.memory.MatterNames;
import com.checkba.service.ai.memory.document.MemoryDocumentService;
import com.checkba.service.ai.memory.document.MemoryOrganizationGateway;
import com.checkba.service.ai.memory.document.MemorySpaceView;
import com.checkba.service.ai.own.OwnAiAccounts;
import com.checkba.service.ai.own.OwnAiProvider;
import com.checkba.service.ai.own.OwnAiRouting;
import com.checkba.service.ai.own.OwnAiRoutingFixture;
import com.checkba.service.telemetry.TelemetryService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * End-to-end routing verification for #2723 (own AI account) + #2685 ({@link KeepAskService})
 * + #2695 ({@link KeptLinesService}): when the user's own AI account is selected, splitting,
 * edited-line checking, and kept-line move/edit checks route strictly through {@code OWN_ACCOUNT}
 * and never silently fall back to official AI ({@code AWD_CLOUD}).
 */
@DataJpaTest(properties = {"spring.jpa.database-platform=org.hibernate.dialect.H2Dialect", "security.local-mode=true"})
@Import({MemoryDocumentService.class, MatterNames.class, ClientCapabilityService.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class KeepOwnAccountRoutingTest {

    private static final AtomicLong USERS = new AtomicLong(28630);
    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired private MemoryDocumentService pages;
    @Autowired private MatterNames matterNames;
    @Autowired private ProjectRepository projects;
    @Autowired private ClientCapabilityService clients;
    @MockBean private MemoryOrganizationGateway organizations;
    @MockBean private ProjectMemberService members;

    private ProjectAiMessageService messages;
    private AgentRunStateService runs;
    private TokenUsageService usage;
    private PlatformAiChannel platformAiChannel;
    private PlatformCreditsGate platformCreditsGate;
    private PlatformModelCatalog platformModelCatalog;
    private PlatformUsageAccountant usageAccountant;
    private CrossBorderConsentService crossBorderConsent;
    private TelemetryService telemetryService;

    private HttpServer ownServer;
    private OwnAiRoutingFixture fixture;
    private ChatModelFactory factory;
    private KeepAskService service;
    private KeptLinesService keptLines;

    private final List<String> seenAuth = new CopyOnWriteArrayList<>();
    private final List<String> seenModels = new CopyOnWriteArrayList<>();
    private final AtomicReference<String> nextContent = new AtomicReference<>("");

    private Long user;
    private Project matter;
    private Project other;

    @BeforeEach
    void setUp() throws IOException {
        seenAuth.clear();
        seenModels.clear();
        nextContent.set("{\"items\":[{\"text\":\"写函一律用“贵公司”\",\"names\":[],\"fact\":false}]}");

        ownServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ownServer.createContext("/chat/completions", exchange -> {
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            if (auth != null) seenAuth.add(auth);
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            try {
                String model = JSON.readTree(body).path("model").asText("");
                if (!model.isBlank()) seenModels.add(model);
            } catch (Exception ignored) { }
            String content = nextContent.get();
            String deltaJson = JSON.writeValueAsString(Map.of(
                    "id", "own-1",
                    "choices", List.of(Map.of("index", 0, "delta", Map.of("role", "assistant", "content", content), "finish_reason", "stop")),
                    "usage", Map.of("prompt_tokens", 12, "completion_tokens", 8, "total_tokens", 20)
            ));
            byte[] sse = ("data: " + deltaJson + "\n\ndata: [DONE]\n\n").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, sse.length);
            try (OutputStream out = exchange.getResponseBody()) { out.write(sse); }
        });
        ownServer.start();
        String serverBase = "http://127.0.0.1:" + ownServer.getAddress().getPort();

        fixture = new OwnAiRoutingFixture(serverBase);
        fixture.selection.setActive("deepseek");

        AiModelProperties props = new AiModelProperties();
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), any())).thenAnswer(inv -> inv.getArgument(1));

        platformAiChannel = mock(PlatformAiChannel.class);
        platformCreditsGate = mock(PlatformCreditsGate.class);
        platformModelCatalog = mock(PlatformModelCatalog.class);
        usageAccountant = mock(PlatformUsageAccountant.class);
        crossBorderConsent = mock(CrossBorderConsentService.class);
        telemetryService = mock(TelemetryService.class);

        factory = new ChatModelFactory(
                props,
                settings,
                platformAiChannel,
                platformCreditsGate,
                usageAccountant,
                new AuxModelResolver(settings, AllowedModels.QWEN_3_7_FLASH.getModelId()),
                telemetryService);
        ReflectionTestUtils.setField(factory, "localMode", true);
        ReflectionTestUtils.setField(factory, "ownAiRouting", fixture.routing);
        ReflectionTestUtils.setField(factory, "platformModelCatalog", platformModelCatalog);
        ReflectionTestUtils.setField(factory, "crossBorderConsent", crossBorderConsent);

        messages = mock(ProjectAiMessageService.class);
        runs = mock(AgentRunStateService.class);
        usage = mock(TokenUsageService.class);

        service = new KeepAskService(messages, members, runs, factory, usage, pages, matterNames, projects, clients);
        keptLines = new KeptLinesService(pages, service, projects, members);

        when(organizations.listSpaces(anyLong())).thenReturn(List.of());
        when(members.hasReadPermission(any(), any())).thenReturn(true);
        when(members.hasWritePermission(any(), any())).thenReturn(true);
        user = USERS.incrementAndGet();
        matter = project("栖山酒店设备争议（棠浦电器）");
        other = project("云岫书店租赁合同审阅");
        when(messages.canUseConversation("c-own", user)).thenReturn(true);
        ProjectAiMessage msg = new ProjectAiMessage();
        msg.setRole("ASSISTANT");
        msg.setContent("好的。");
        msg.setProjectId(matter.getId());
        when(messages.listByConversationIdPage(eq("c-own"), isNull(), anyInt())).thenReturn(List.of(msg));
    }

    @AfterEach
    void tearDown() {
        if (ownServer != null) ownServer.stop(0);
    }

    @Test
    void keepAskSplitRoutesStrictlyToOwnAccountEvenWithForeignTurnModel() {
        assertEquals(AiModelProperties.Provider.OWN_ACCOUNT, factory.resolveProvider());
        assertTrue(factory.usesOwnAccount());

        // Even if the conversation carries an official model id, routing must stay strictly on OWN_ACCOUNT.
        when(runs.turnModel("c-own")).thenReturn("qwen/qwen3.7-flash");
        service.turnEnded("c-own", user, matter.getId(), null, List.of("以后写函都用贵公司"));

        KeepAskService.Question q = service.question(user, "c-own");

        assertNotNull(q);
        assertFalse(q.none());
        assertEquals(List.of("写函一律用“贵公司”"), q.lines().stream().map(KeepAskService.Line::text).toList());
        assertEquals(List.of(false), q.lines().stream().map(KeepAskService.Line::here).toList());
        assertEquals(List.of("Bearer fake-deepseek"), seenAuth);
        assertEquals(List.of("deepseek-v4-pro"), seenModels);
        verifyNoInteractions(platformAiChannel, platformCreditsGate, platformModelCatalog, usageAccountant, crossBorderConsent);
    }

    @Test
    void keepAskSplitAndEditedCheckUseOwnAccountModelAndNeverOfficialAi() {
        when(runs.turnModel("c-own")).thenReturn("deepseek-flash");
        service.turnEnded("c-own", user, matter.getId(), null, List.of("以后写函都用贵公司"));

        KeepAskService.Question q = service.question(user, "c-own");
        assertNotNull(q);
        assertFalse(q.none());

        // Edited line saved for allMatters triggers a second model check; must also stay on OWN_ACCOUNT.
        KeepAskService.Result saved = service.save(
                user, "c-own", List.of(new KeepAskService.Choice("写函一律用“贵公司”", false, true)), true);

        assertEquals(1, saved.saved().size());
        assertEquals("user", saved.saved().get(0).space());
        assertEquals(List.of("Bearer fake-deepseek", "Bearer fake-deepseek"), seenAuth);
        assertEquals(List.of("deepseek-flash", "deepseek-flash"), seenModels);
        verifyNoInteractions(platformAiChannel, platformCreditsGate, platformModelCatalog, usageAccountant, crossBorderConsent);
    }

    @Test
    void keepAskNeverFallsBackToOfficialWhenOwnAccountHasNoKey() {
        // Own account stays selected, but its API key is missing -> OwnAiException, never AWD_CLOUD.
        fixture.accounts.replaceAll(Map.of());
        when(runs.turnModel("c-own")).thenReturn("deepseek-flash");
        service.turnEnded("c-own", user, matter.getId(), null, List.of("以后写函都用贵公司"));

        KeepAskService.Question q = service.question(user, "c-own");

        assertNotNull(q);
        assertTrue(q.none(), "Missing own-account key must fail cleanly with none=true");
        assertTrue(q.lines().isEmpty());
        assertTrue(seenAuth.isEmpty(), "No upstream request should be sent without a key");
        assertEquals(0, pages.kept(user, matter.getId()).size());
        verifyNoInteractions(platformAiChannel, platformCreditsGate, platformModelCatalog, usageAccountant, crossBorderConsent);

        // Edited allMatters check also refuses to fall back to official AI and keeps the line safely in the matter.
        KeepAskService.Result saved = service.save(
                user, "c-own", List.of(new KeepAskService.Choice("先发给赵一看", false, true)), true);
        assertEquals(1, saved.saved().size());
        assertEquals("project", saved.saved().get(0).space(), "Unchecked edited line must stay in project");
        assertTrue(seenAuth.isEmpty());
        verifyNoInteractions(platformAiChannel, platformCreditsGate, platformModelCatalog, usageAccountant, crossBorderConsent);
    }

    @Test
    void keptLinesMoveAndEditRouteStrictlyToOwnAccountAuxModelNeverOfficial() {
        String projectSpace = space("project");
        pages.write(user, projectSpace, "kept/own-move.md", "# 写函一律用“贵公司”\n", 0);
        KeptLinesService.Line initial = keptLines.page(user, matter.getId()).lines().get(0);

        // Moving from project to user (all matters) invokes KeepAskService.onlyHereAsked -> getAuxChatModel -> OWN_ACCOUNT aux model.
        KeptLinesService.Changed moved = keptLines.move(
                user, new KeptLinesService.Target(matter.getId(), initial.space(), initial.path(), initial.revision(), null, "user", null));
        assertFalse(moved.here());
        assertEquals("user", moved.line().space());

        // Editing a user (all matters) line in a matter shared with a colleague also checks via OWN_ACCOUNT aux model.
        com.checkba.model.entity.ProjectMember colleague = new com.checkba.model.entity.ProjectMember();
        colleague.setProjectId(matter.getId());
        colleague.setUserId(user + 1000);
        colleague.setRole("PARTICIPANT");
        when(members.getProjectMembers(matter.getId())).thenReturn(List.of(colleague));
        nextContent.set("{\"items\":[{\"text\":\"写函落款统一写我方团队\",\"names\":[],\"fact\":false}]}");
        KeptLinesService.Changed edited = keptLines.edit(
                user, new KeptLinesService.Target(matter.getId(), moved.line().space(), moved.line().path(), moved.line().revision(), "写函落款统一写我方团队", null, null));
        assertFalse(edited.here());
        assertEquals("user", edited.line().space());
        assertEquals("写函落款统一写我方团队", edited.line().text());

        assertEquals(List.of("Bearer fake-deepseek", "Bearer fake-deepseek"), seenAuth);
        assertEquals(List.of("deepseek-flash", "deepseek-flash"), seenModels);
        verifyNoInteractions(platformAiChannel, platformCreditsGate, platformModelCatalog, usageAccountant, crossBorderConsent);
    }

    @Test
    void keptLinesNeverFallsBackToOfficialWhenOwnAccountHasNoKey() {
        String projectSpace = space("project");
        pages.write(user, projectSpace, "kept/own-nokey.md", "# 写函一律用“贵公司”\n", 0);
        KeptLinesService.Line initial = keptLines.page(user, matter.getId()).lines().get(0);

        fixture.accounts.replaceAll(Map.of());

        ResponseStatusException err = assertThrows(ResponseStatusException.class, () ->
                keptLines.move(user, new KeptLinesService.Target(matter.getId(), initial.space(), initial.path(), initial.revision(), null, "user", null)));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, err.getStatusCode());
        assertEquals("project", keptLines.page(user, matter.getId()).lines().get(0).space(), "Line must stay in project when own account cannot check it");
        assertTrue(seenAuth.isEmpty());
        verifyNoInteractions(platformAiChannel, platformCreditsGate, platformModelCatalog, usageAccountant, crossBorderConsent);
    }

    private String space(String scope) {
        return pages.localSpaces(user, matter.getId()).stream()
                .filter(s -> scope.equals(s.scope()) && s.id() != null)
                .map(MemorySpaceView::id)
                .findFirst()
                .orElseThrow();
    }

    private Project project(String name) {
        Project p = new Project();
        p.setName(name);
        p.setProjectType("BLANK");
        p.setUserId(user);
        p.setListedCompanyName("");
        p.setTargetCompanyName("");
        return projects.saveAndFlush(p);
    }
}
