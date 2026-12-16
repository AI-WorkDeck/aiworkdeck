// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba;

import com.checkba.service.ai.tools.WebTools;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import java.nio.file.Path;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.http.MediaType.APPLICATION_JSON;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:quickstart-auth;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "security.admin.initial-password=synthetic-admin-fixture-not-used"
})
@ActiveProfiles("dev")
@AutoConfigureMockMvc
@org.springframework.test.annotation.DirtiesContext
class QuickstartAuthenticationIntegrationTest {
    static Path temp = Path.of("target/test-home/quickstart-auth-" + java.util.UUID.randomUUID());
    @DynamicPropertySource static void isolate(DynamicPropertyRegistry properties) {
        properties.add("storage.local.root-path", () -> temp.resolve("storage").toString());
        properties.add("security.license.dir", () -> temp.resolve("license").toString());
    }
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired org.springframework.core.env.Environment environment;
    @MockBean WebTools webTools;

    JsonNode body(MockHttpServletRequestBuilder request) throws Exception {
        return json.readTree(mvc.perform(request).andReturn().getResponse().getContentAsByteArray());
    }
    String register(String username) throws Exception {
        var result = body(post("/api/auth/register").contentType(APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("username", username, "password", "synthetic-test-password-2446", "displayName", "Synthetic"))));
        assertEquals(0, result.path("code").asInt(-1));
        assertFalse(result.path("data").path("sessionId").asText().isBlank());
        return result.path("data").path("sessionId").asText();
    }
    @Test void devUsesRealSessionsAndNeverMakesRegisteredUsersAdministrators() throws Exception {
        assertFalse(environment.getProperty("security.local-mode", Boolean.class, true));
        assertFalse(environment.getProperty("security.admin.allow-all-users", Boolean.class, true));
        String owner = register("quickstart_owner_2446");
        String stranger = register("quickstart_stranger_2446");
        var project = body(post("/api/projects").header("X-Session-Id", owner).contentType(APPLICATION_JSON)
                .content("{\"projectType\":\"BLANK\",\"name\":\"Synthetic demo\"}"));
        long id = project.path("id").asLong(); assertTrue(id > 0);
        assertEquals(id, body(get("/api/projects/" + id).header("X-Session-Id", owner)).path("id").asLong());
        for (String session : new String[]{"", "incorrect", stranger}) {
            assertNotEquals(0, body(get("/api/projects/" + id).header("X-Session-Id", session)).path("code").asInt());
            assertNotEquals(0, body(put("/api/projects/" + id).header("X-Session-Id", session)
                    .contentType(APPLICATION_JSON).content("{\"name\":\"Unauthorized\",\"projectType\":\"BLANK\"}")).path("code").asInt());
            assertEquals(1, body(get("/api/admin/config").header("X-Session-Id", session)).path("code").asInt());
        }
        assertEquals(1, body(get("/api/admin/config").header("X-Session-Id", owner)).path("code").asInt());
        assertEquals(1, body(post("/api/auth/register").contentType(APPLICATION_JSON)
                .content("{\"username\":\"Admin\",\"password\":\"synthetic-test-password-2446\"}")).path("code").asInt());
    }
}
