// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba;

import com.checkba.controller.AuthController;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.User;
import com.checkba.repository.ProjectMemberRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserActivityLogRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.LocalIdentityService;
import com.checkba.service.SystemSettingService;
import com.checkba.service.ai.tools.WebTools;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/** The desktop app: one local user, no session header, projects without member rows. */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:desktop-scoped-records;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "security.license.dir=${java.io.tmpdir}/awd-desktop-scoped-records",
        // proves that the desktop does not depend on the administrator setting
        "security.admin.allow-all-users=false"
})
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("desktop")
class DesktopScopedRecordsTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper om;
    @Autowired ProjectRepository projects;
    @Autowired ProjectMemberRepository members;
    @Autowired UserActivityLogRepository logs;
    @Autowired SystemSettingService settings;
    @Autowired UserRepository users;
    @Autowired LocalIdentityService identity;
    @MockBean WebTools webTools;

    @AfterAll
    static void resetLocalIdentityStatic() { AuthController.registerLocalIdentityService(null); }

    /** The local user is an ordinary name, not the seeded admin. */
    @BeforeEach
    void selectLocalUser() {
        User user = users.findByUsername("lawyer").orElseGet(() -> {
            User fresh = new User();
            fresh.setUsername("lawyer");
            fresh.setPassword("synthetic");
            fresh.setDisplayName("lawyer");
            fresh.setCreatedAt(LocalDateTime.now());
            fresh.setUpdatedAt(LocalDateTime.now());
            return users.save(fresh);
        });
        identity.select(user.getId());
    }

    private JsonNode send(String method, String path, Object body) throws Exception {
        var req = request(HttpMethod.valueOf(method), path);
        if (body != null) req.contentType(MediaType.APPLICATION_JSON).content(om.writeValueAsString(body));
        return om.readTree(mvc.perform(req).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
    }

    private Long project(Long owner, String name) {
        Project project = new Project();
        project.setName(name);
        project.setProjectType("OTHER");
        project.setListedCompanyName("");
        project.setTargetCompanyName("");
        project.setUserId(owner);
        Long id = projects.save(project).getId();
        assertEquals(0, members.findByProjectId(id).size());
        return id;
    }

    private static List<String> names(JsonNode rows) {
        List<String> out = new ArrayList<>();
        for (JsonNode row : rows) out.add(row.path("projectName").asText());
        return out;
    }

    private void report(Long projectId) throws Exception {
        Map<String, Object> body = new HashMap<>(Map.of("actionType", "OPEN_FILE", "targetId", 7, "targetName", "a.docx", "duration", 5000, "metaInfo", ""));
        if (projectId != null) body.put("projectId", projectId);
        assertEquals(0, send("POST", "/api/activity/log", body).path("code").asInt(-1));
    }

    @Test
    void favouritesAndWorkRecordsOfTheLocalUserAreKeptAndNamed() throws Exception {
        Long me = AuthController.getUserIdFromSession(null);
        Long mine = project(me, "Local matter");

        assertTrue(send("POST", "/api/projects/" + mine + "/favorites", Map.of("title", "t", "content", "c")).path("id").asLong() > 0);
        assertTrue(names(send("GET", "/api/favorites/my", null)).contains("Local matter"));

        report(mine);
        report(null);
        report(999_999L);
        assertEquals(3, logs.findTop500ByUserIdOrderByTimestampDesc(me).size());
        int named = 0;
        for (JsonNode row : send("GET", "/api/activity/history", null).path("data"))
            if ("Local matter".equals(row.path("projectName").asText())) named++;
        assertEquals(1, named);
    }

    /** A desktop database can hold several local identities; the person at the desk sees the names of all their projects. */
    @Test
    void aFavouriteInAProjectOfAnotherLocalIdentityKeepsItsName() throws Exception {
        Long other = project(users.findByUsername("admin").orElseThrow().getId(), "Earlier identity's matter");
        assertTrue(send("POST", "/api/projects/" + other + "/favorites", Map.of("title", "t", "content", "c")).path("id").asLong() > 0);
        assertTrue(names(send("GET", "/api/favorites/my", null)).contains("Earlier identity's matter"));
    }

    @Test
    void theLocalUserReadsTotalsAndChangesSettings() throws Exception {
        assertEquals(0, send("GET", "/api/telemetry/summary", null).path("code").asInt(-1));
        assertTrue(send("POST", "/api/telemetry/settings", Map.of("eventsEnabled", true)).path("eventsEnabled").asBoolean());
        assertFalse(send("PUT", "/api/document/generator/settings", Map.of("enabled", false)).path("enabled").asBoolean(true));
        assertEquals("ja-JP", send("POST", "/api/app/language", Map.of("language", "ja-JP")).path("language").asText());
        send("POST", "/api/app/language", Map.of("language", "zh-CN"));
        assertFalse(send("POST", "/api/ai/cross-border-consent", null).path("consentAt").asText().isBlank());
        send("DELETE", "/api/ai/cross-border-consent", null);
        assertEquals("", settings.get("ai.crossBorder.consentAt", ""));
        assertEquals(0, send("POST", "/api/license/agreement", Map.of("version", "v1")).path("code").asInt(-1));
        assertEquals("v1", settings.get("legal.userAgreement.version", null));
    }
}
