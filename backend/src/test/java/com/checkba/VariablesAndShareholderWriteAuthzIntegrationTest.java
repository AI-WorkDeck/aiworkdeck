// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba;

import com.checkba.model.entity.ProjectVariable;
import com.checkba.repository.ProjectVariableRepository;
import com.checkba.service.ai.tools.WebTools;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * POST /api/variables must not let a caller overwrite (and move) another project's variable by sending its id;
 * variable writes and shareholder-meeting writes need write permission, not just membership.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:variables-authz;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "security.local-mode=false"
})
@AutoConfigureMockMvc
@ActiveProfiles("desktop")
class VariablesAndShareholderWriteAuthzIntegrationTest {

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper om;
    @Autowired private ProjectVariableRepository variables;

    @MockBean private WebTools webTools;

    private String[] register(String prefix) throws Exception {
        String username = prefix + System.nanoTime();
        MvcResult r = mvc.perform(post("/api/auth/register").contentType(APPLICATION_JSON)
                        .content(om.writeValueAsString(Map.of("username", username, "password", "pw123456", "displayName", username))))
                .andExpect(status().isOk()).andReturn();
        return new String[]{username, om.readTree(r.getResponse().getContentAsString()).path("data").path("sessionId").asText()};
    }

    private long createProject(String sid) throws Exception {
        MvcResult r = mvc.perform(post("/api/projects").header("X-Session-Id", sid).contentType(APPLICATION_JSON)
                        .content(om.writeValueAsString(Map.of("projectType", "BLANK", "name", "p" + System.nanoTime()))))
                .andExpect(status().isOk()).andReturn();
        return om.readTree(r.getResponse().getContentAsString()).path("id").asLong();
    }

    private JsonNode json(MvcResult r) throws Exception {
        String body = r.getResponse().getContentAsString();
        return body.isEmpty() ? om.nullNode() : om.readTree(body);
    }

    private JsonNode saveVariable(String sid, Map<String, Object> body) throws Exception {
        return json(mvc.perform(post("/api/variables").header("X-Session-Id", sid)
                .contentType(APPLICATION_JSON).content(om.writeValueAsString(body))).andReturn());
    }

    @Test
    void variableIdFromAnotherProjectIsRefusedAndWritesNeedWritePermission() throws Exception {
        String alice = register("va_alice_")[1];
        String bob = register("va_bob_")[1];
        String[] carol = register("va_carol_");
        long aliceProject = createProject(alice);
        long bobProject = createProject(bob);

        JsonNode created = saveVariable(alice, Map.of("projectId", aliceProject, "name", "甲方", "value", "Alice Co", "type", "TEXT"));
        long aliceVar = created.path("id").asLong();
        assertTrue(aliceVar > 0, created.toString());

        // bob sends alice's variable id with his own project and a new name: must not touch alice's row
        saveVariable(bob, Map.of("id", aliceVar, "projectId", bobProject, "name", "pwn", "value", "Bob", "type", "TEXT"));
        ProjectVariable after = variables.findById(aliceVar).orElseThrow();
        assertEquals(aliceProject, after.getProjectId(), "alice's variable was moved to bob's project");
        assertEquals("Alice Co", after.getValue(), "alice's variable was overwritten");
        assertEquals("甲方", after.getName());

        // the variable library's legitimate rename (same project, own id) still works
        JsonNode renamed = saveVariable(alice, Map.of("id", aliceVar, "projectId", aliceProject, "name", "甲方名称", "value", "Alice Co", "type", "TEXT"));
        assertEquals(aliceVar, renamed.path("id").asLong(), renamed.toString());
        assertEquals("甲方名称", variables.findById(aliceVar).orElseThrow().getName());

        // carol is a READ_ONLY member of alice's project: she may read, not create or delete
        mvc.perform(post("/api/projects/" + aliceProject + "/members").header("X-Session-Id", alice)
                        .contentType(APPLICATION_JSON).content(om.writeValueAsString(Map.of("username", carol[0], "role", "READ_ONLY"))))
                .andExpect(status().isOk());
        saveVariable(carol[1], Map.of("projectId", aliceProject, "name", "carol", "value", "x", "type", "TEXT"));
        assertTrue(variables.findByProjectIdAndName(aliceProject, "carol").isEmpty(), "read-only member created a variable");
        mvc.perform(delete("/api/variables/" + aliceVar).header("X-Session-Id", carol[1])).andReturn();
        assertTrue(variables.findById(aliceVar).isPresent(), "read-only member deleted a variable");

        // shareholder-meeting create is a write too
        JsonNode sm = json(mvc.perform(post("/api/shareholder-meeting/projects/" + aliceProject).header("X-Session-Id", carol[1])
                .contentType(APPLICATION_JSON).content("{\"companyName\":\"Carol Co\",\"meetingName\":\"carol\"}")).andReturn());
        assertFalse(sm.path("id").isNumber(), "read-only member created a shareholder-meeting check: " + sm);

        // alice (owner) still deletes her own variable
        mvc.perform(delete("/api/variables/" + aliceVar).header("X-Session-Id", alice)).andExpect(status().isOk());
        assertTrue(variables.findById(aliceVar).isEmpty());
    }
}
