// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectMember;
import com.checkba.model.entity.User;
import com.checkba.model.entity.UserActivityLog;
import com.checkba.model.entity.WebFavorite;
import com.checkba.repository.ProjectMemberRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserActivityLogRepository;
import com.checkba.repository.UserRepository;
import com.checkba.repository.WebFavoriteRepository;
import com.checkba.service.SystemSettingService;
import com.checkba.service.UserSessionService;
import com.checkba.service.ai.tools.WebTools;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/** A server with several users: records tied to a project follow project access, server-wide settings follow the administrator. */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:scoped-records;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "security.local-mode=false", "security.admin.allow-all-users=false"
})
@AutoConfigureMockMvc
@ActiveProfiles("desktop")
class ProjectScopedRecordsTest {
    private static final String NEEDS_ADMIN = "仅管理员可操作";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper om;
    @Autowired UserRepository users;
    @Autowired ProjectRepository projects;
    @Autowired ProjectMemberRepository members;
    @Autowired WebFavoriteRepository favorites;
    @Autowired UserActivityLogRepository logs;
    @Autowired SystemSettingService settings;
    @Autowired UserSessionService sessions;
    @MockBean WebTools webTools;

    @TempDir static Path root;

    @DynamicPropertySource
    static void ownStorage(DynamicPropertyRegistry registry) {
        registry.add("storage.local.root-path", () -> root.toAbsolutePath().toString());
    }

    private record Account(Long id, String session) {}

    private JsonNode send(String method, String path, Object body, Account who) throws Exception {
        var req = request(HttpMethod.valueOf(method), path).header("X-App-Language", "zh-CN");
        if (body != null) req.contentType(MediaType.APPLICATION_JSON).content(om.writeValueAsString(body));
        if (who != null) req.header("X-Session-Id", who.session());
        return om.readTree(mvc.perform(req).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
    }

    /** Saved directly: sign-up is limited per address. */
    private Account account(String name) {
        User user = new User();
        user.setUsername(name + System.nanoTime());
        user.setPassword("synthetic");
        user.setDisplayName(name);
        user.setRole("USER");
        user.setSubscriptionType("FREE");
        user.setCreatedAt(LocalDateTime.now());
        user.setUpdatedAt(LocalDateTime.now());
        Long id = users.save(user).getId();
        return new Account(id, sessions.issue(id));
    }

    private Account admin() {
        Long id = users.findByUsername("admin").orElseThrow().getId();
        return new Account(id, sessions.issue(id));
    }

    private Long project(Account owner, String name) {
        Project project = new Project();
        project.setName(name);
        project.setProjectType("OTHER");
        project.setListedCompanyName("");
        project.setTargetCompanyName("");
        project.setUserId(owner.id());
        return projects.save(project).getId();
    }

    /** An ordinary account of another firm, with a matter of its own. */
    private Account stranger() {
        Account other = account("otherfirm");
        project(other, "other firm matter");
        return other;
    }

    private void join(Long projectId, Account who, String role) {
        ProjectMember member = new ProjectMember();
        member.setProjectId(projectId);
        member.setUserId(who.id());
        member.setRole(role);
        members.save(member);
    }

    // ---- favourites ----

    private JsonNode favorite(Long projectId, Account who) throws Exception {
        return send("POST", "/api/projects/" + projectId + "/favorites", Map.of("title", "t", "content", "c"), who);
    }

    private JsonNode myFavorites(Account who) throws Exception { return send("GET", "/api/favorites/my", null, who); }

    @Test
    void aFavouriteIsStoredOnlyForAProjectTheCallerCanRead() throws Exception {
        Account owner = account("owner"), client = account("client"), stranger = stranger();
        Long projectId = project(owner, "Matter A");
        join(projectId, client, "CLIENT");

        JsonNode refused = favorite(projectId, stranger);
        assertEquals(1, refused.path("code").asInt());
        assertEquals("无权访问该项目", refused.path("message").asText());
        assertEquals(refused, favorite(999_999L, stranger), "same answer for a project that does not exist");
        assertEquals(0, favorites.findByUserIdOrderByCreatedAtDesc(stranger.id()).size());

        for (Account who : List.of(owner, client)) {
            assertTrue(favorite(projectId, who).path("id").asLong() > 0);
            assertEquals("Matter A", myFavorites(who).path(0).path("projectName").asText());
            assertEquals(1, send("GET", "/api/projects/" + projectId + "/favorites", null, who).size());
        }
    }

    @Test
    void myFavouritesNameOnlyProjectsTheCallerCanReadNow() throws Exception {
        Account owner = account("owner"), colleague = account("colleague"), stranger = stranger();
        Long projectId = project(owner, "Matter B");
        join(projectId, colleague, "PARTICIPANT");
        favorite(projectId, colleague);
        for (Long pid : new Long[]{projectId, null}) {
            WebFavorite row = new WebFavorite();
            row.setUserId(stranger.id());
            row.setProjectId(pid);
            row.setTitle("t");
            row.setContent("c");
            row.setCreatedAt(LocalDateTime.now());
            favorites.save(row);
        }

        JsonNode rows = myFavorites(stranger);
        assertEquals(2, rows.size());
        for (JsonNode row : rows) assertTrue(row.path("projectName").isNull(), row.toString());

        assertEquals("Matter B", myFavorites(colleague).path(0).path("projectName").asText());
        send("DELETE", "/api/projects/" + projectId + "/members/" + colleague.id(), null, owner);
        JsonNode after = myFavorites(colleague);
        assertEquals(1, after.size());
        assertTrue(after.path(0).path("projectName").isNull());
    }

    // ---- work records ----

    private void report(Account who, Long projectId) throws Exception {
        Map<String, Object> body = new HashMap<>(Map.of("actionType", "OPEN_FILE", "targetId", 7,
                "targetName", "a.docx", "duration", 5000, "metaInfo", ""));
        if (projectId != null) body.put("projectId", projectId);
        assertEquals("Logged", send("POST", "/api/activity/log", body, who).path("message").asText());
    }

    private JsonNode history(Account who, String range) throws Exception {
        return send("GET", "/api/activity/history" + range, null, who).path("data");
    }

    private void row(Long projectId, Long userId, String target, LocalDateTime at) {
        UserActivityLog row = new UserActivityLog();
        row.setProjectId(projectId);
        row.setUserId(userId);
        row.setActionType("ai_tool");
        row.setTargetName(target);
        row.setDuration(1L);
        row.setTimestamp(at);
        logs.save(row);
    }

    @Test
    void aWorkRecordWithAProjectIsStoredOnlyWhenTheCallerCanReadIt() throws Exception {
        Account owner = account("owner"), client = account("client"), stranger = stranger();
        Long projectId = project(owner, "Matter C");
        join(projectId, client, "CLIENT");

        report(stranger, projectId);
        report(stranger, 999_999L);
        assertEquals(0, history(stranger, "").size());
        report(stranger, null);
        assertEquals(1, history(stranger, "").size());

        report(client, projectId);
        assertEquals(0, history(client, "").size());

        report(owner, projectId);
        assertEquals("Matter C", history(owner, "").path(0).path("projectName").asText());
    }

    @Test
    void historyNamesOnlyProjectsTheCallerCanReadNow() throws Exception {
        Account owner = account("owner"), colleague = account("colleague"), stranger = stranger();
        Long projectId = project(owner, "Matter D");
        join(projectId, colleague, "PARTICIPANT");
        row(projectId, stranger.id(), "x", LocalDateTime.now());
        report(colleague, projectId);

        for (String range : List.of("", "?from=2020-01-01")) {
            JsonNode foreign = history(stranger, range);
            assertEquals(1, foreign.size());
            assertFalse(foreign.path(0).hasNonNull("projectName"), foreign.toString());
            assertEquals("Matter D", history(colleague, range).path(0).path("projectName").asText());
        }
        send("DELETE", "/api/projects/" + projectId + "/members/" + colleague.id(), null, owner);
        for (String range : List.of("", "?from=2020-01-01")) {
            assertEquals(1, history(colleague, range).size());
            assertFalse(history(colleague, range).path(0).hasNonNull("projectName"));
        }
    }

    // ---- server-wide settings ----

    /** The default language is also read through a static pointer, so it must not outlive a test, failed ones included. */
    @AfterEach
    void restoreServerSettings() {
        settings.setMany(Map.of("app.language", "zh-CN", "telemetry.rollup.enabled", "true", "telemetry.events.enabled", "false",
                "document.generator.enabled", "true", "legal.userAgreement.version", "", "legal.userAgreement.acceptedAt", ""));
        settings.setMany(Map.of("ai.crossBorder.consentAt", "", "ai.crossBorder.consentVersion", "", "ai.crossBorder.consentAccount", "",
                "ai.crossBorder.consentSite", "", "ai.crossBorder.consentPendingAt", ""));
    }

    private void assertNeedsAdmin(String method, String path, Object body, Account who) throws Exception {
        JsonNode answer = send(method, path, body, who);
        assertEquals(1, answer.path("code").asInt(), answer.toString());
        assertEquals(NEEDS_ADMIN, answer.path("message").asText());
    }

    @Test
    void usageTotalsAreForTheAdministrator() throws Exception {
        assertNeedsAdmin("GET", "/api/telemetry/summary", null, stranger());
        assertEquals(4010, send("GET", "/api/telemetry/summary", null, null).path("code").asInt());
        JsonNode totals = send("GET", "/api/telemetry/summary", null, admin());
        assertEquals(0, totals.path("code").asInt(-1));
        assertTrue(totals.has("counters"));
    }

    @Test
    void telemetrySwitchesAreSetByTheAdministratorAndReadByEveryone() throws Exception {
        Account user = stranger(), admin = admin();
        send("POST", "/api/telemetry/settings", Map.of("rollupEnabled", false, "eventsEnabled", false), admin);
        assertNeedsAdmin("POST", "/api/telemetry/settings", Map.of("rollupEnabled", true, "eventsEnabled", true), user);
        JsonNode seen = send("GET", "/api/telemetry/settings", null, user);
        assertFalse(seen.path("rollupEnabled").asBoolean(true));
        assertFalse(seen.path("eventsEnabled").asBoolean(true));
        assertTrue(send("POST", "/api/telemetry/settings", Map.of("rollupEnabled", true), admin).path("rollupEnabled").asBoolean());
    }

    @Test
    void theDocumentPropertySwitchIsSetByTheAdministratorAndReadByEveryone() throws Exception {
        Account user = stranger(), admin = admin();
        String path = "/api/document/generator/settings";
        assertFalse(send("PUT", path, Map.of("enabled", false), admin).path("enabled").asBoolean(true));
        assertNeedsAdmin("PUT", path, Map.of("enabled", true), user);
        assertFalse(send("GET", path, null, user).path("enabled").asBoolean(true));
        assertTrue(send("PUT", path, Map.of("enabled", true), admin).path("enabled").asBoolean());
    }

    @Test
    void theDefaultLanguageIsSetByTheAdministratorAndEachRequestStillHasItsOwn() throws Exception {
        Account user = stranger(), admin = admin();
        assertEquals(0, send("POST", "/api/app/language", Map.of("language", "ja-JP"), admin).path("code").asInt(-1));
        assertEquals("ja-JP", settings.get("app.language", null));
        assertNeedsAdmin("POST", "/api/app/language", Map.of("language", "en-US"), user);
        assertEquals("ja-JP", settings.get("app.language", null));
        assertEquals("zh-CN", send("GET", "/api/app/language", null, user).path("language").asText());
    }

    @Test
    void crossBorderConsentIsGivenByAnyUserAndWithdrawnByTheAdministrator() throws Exception {
        Account user = stranger(), admin = admin();
        String path = "/api/ai/cross-border-consent", key = "ai.crossBorder.consentAt";
        assertEquals(401, mvc.perform(request(HttpMethod.POST, path)).andReturn().getResponse().getStatus());
        assertFalse(send("POST", path, null, user).path("consentAt").asText().isBlank());
        String given = settings.get(key, "");
        assertFalse(given.isBlank());
        assertNeedsAdmin("DELETE", path, null, user);
        assertEquals(given, settings.get(key, ""));
        JsonNode seen = send("GET", path, null, user);
        assertFalse(seen.path("consentAt").asText().isBlank());
        assertTrue(seen.path("shared").asBoolean());
        assertEquals("", send("DELETE", path, null, admin).path("consentAt").asText("x"));
        assertFalse(send("POST", path, null, admin).path("consentAt").asText().isBlank());
    }

    @Test
    void theAcceptedTermsVersionIsRecordedByTheAdministrator() throws Exception {
        Account user = stranger(), admin = admin();
        String path = "/api/license/agreement", key = "legal.userAgreement.version";
        assertNeedsAdmin("POST", path, Map.of("version", "v0"), null);
        assertNeedsAdmin("POST", path, Map.of("version", "v0"), new Account(0L, "no-such-session"));
        assertNeedsAdmin("POST", path, Map.of("version", "v0"), user);
        assertEquals("", settings.get(key, ""));
        assertEquals(0, send("POST", path, Map.of("version", "v1"), admin).path("code").asInt(-1));
        assertNeedsAdmin("POST", path, Map.of("version", "v2"), user);
        assertEquals("v1", settings.get(key, null));
    }
}
