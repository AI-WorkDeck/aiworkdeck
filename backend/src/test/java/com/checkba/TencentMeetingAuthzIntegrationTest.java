// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba;

import com.checkba.controller.AuthController;
import com.checkba.model.entity.TencentMeetingRecord;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.TencentMeetingRecordRepository;
import com.checkba.service.ai.context.ProjectContextHolder;
import com.checkba.service.ai.tools.TencentMeetingTools;
import com.checkba.service.ai.tools.WebTools;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.Map;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * /api/tmeet in server mode: no anonymous fallback to user 1, records are the caller's own,
 * and link/export into a project needs write permission there. The AI meeting tools follow the same scope.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:tmeet-authz;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "security.local-mode=false"
})
@AutoConfigureMockMvc
@ActiveProfiles("desktop")
class TencentMeetingAuthzIntegrationTest {

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper om;
    @Autowired private TencentMeetingRecordRepository records;
    @Autowired private ProjectFileRepository files;
    @Autowired private TencentMeetingTools tools;

    @MockBean private WebTools webTools;

    @AfterEach
    void clearContext() { ProjectContextHolder.clear(); }

    private String register(String username) throws Exception {
        String body = om.writeValueAsString(Map.of("username", username, "password", "pw123456", "displayName", username));
        MvcResult r = mvc.perform(post("/api/auth/register").contentType(APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andReturn();
        return om.readTree(r.getResponse().getContentAsString()).path("data").path("sessionId").asText();
    }

    private long createProject(String sid, String name) throws Exception {
        MvcResult r = mvc.perform(post("/api/projects").header("X-Session-Id", sid).contentType(APPLICATION_JSON)
                        .content(om.writeValueAsString(Map.of("projectType", "BLANK", "name", name))))
                .andExpect(status().isOk()).andReturn();
        return om.readTree(r.getResponse().getContentAsString()).path("id").asLong();
    }

    private String message(org.springframework.test.web.servlet.RequestBuilder req) throws Exception {
        JsonNode json = om.readTree(mvc.perform(req).andReturn().getResponse().getContentAsString());
        return json.path("message").asText();
    }

    private TencentMeetingRecord meeting(Long userId, String subject) {
        TencentMeetingRecord m = new TencentMeetingRecord();
        m.setUserId(userId);
        m.setMeetingId("m-" + System.nanoTime());
        m.setRecordFileId("r-" + System.nanoTime());
        m.setSubject(subject);
        m.setSmartMinutesText(subject + " minutes");
        return records.save(m);
    }

    @Test
    void meetingsAreTheCallersOwnAndProjectWritesNeedPermission() throws Exception {
        String alice = register("tm_alice_" + System.nanoTime());
        String bob = register("tm_bob_" + System.nanoTime());
        Long aliceId = AuthController.getUserIdFromSession(alice);
        Long bobId = AuthController.getUserIdFromSession(bob);
        long aliceProject = createProject(alice, "Alice tmeet project");
        TencentMeetingRecord aliceMeeting = meeting(aliceId, "Alice secret board meeting");
        TencentMeetingRecord bobMeeting = meeting(bobId, "Bob weekly");

        // anonymous: no fallback to user 1 (this codebase answers "sign in" with code 4010)
        mvc.perform(get("/api/tmeet/meetings/" + aliceMeeting.getId()))
                .andExpect(jsonPath("$.code").value(4010))
                .andExpect(content().string(not(containsString("Alice secret"))));
        mvc.perform(get("/api/tmeet/meetings/0")).andExpect(jsonPath("$.code").value(4010));
        mvc.perform(get("/api/tmeet/meetings")).andExpect(jsonPath("$.code").value(4010));
        mvc.perform(post("/api/tmeet/auth/login-start")).andExpect(jsonPath("$.code").value(4010));

        // bob cannot read alice's meeting: same answer as a missing id
        mvc.perform(get("/api/tmeet/meetings/" + aliceMeeting.getId()).header("X-Session-Id", bob))
                .andExpect(jsonPath("$.code").value(1))
                .andExpect(content().string(not(containsString("Alice secret"))));
        String other = message(get("/api/tmeet/meetings/" + aliceMeeting.getId()).header("X-Session-Id", bob));
        String missing = message(get("/api/tmeet/meetings/987654321").header("X-Session-Id", bob));
        assertEquals(missing.replace("987654321", "ID"), other.replace(String.valueOf(aliceMeeting.getId()), "ID"));
        mvc.perform(get("/api/tmeet/meetings").header("X-Session-Id", bob))
                .andExpect(content().string(containsString("Bob weekly")))
                .andExpect(content().string(not(containsString("Alice secret"))));

        // bob cannot link or export his own meeting into alice's project
        mvc.perform(post("/api/tmeet/meetings/" + bobMeeting.getId() + "/link-project").header("X-Session-Id", bob)
                        .contentType(APPLICATION_JSON).content("{\"projectId\":" + aliceProject + "}"))
                .andExpect(jsonPath("$.code").value(1));
        int filesBefore = files.findByProjectId(aliceProject).size();
        mvc.perform(post("/api/tmeet/meetings/" + bobMeeting.getId() + "/export-doc").header("X-Session-Id", bob)
                        .contentType(APPLICATION_JSON).content("{\"projectId\":" + aliceProject + "}"))
                .andExpect(jsonPath("$.code").value(1));
        assertEquals(filesBefore, files.findByProjectId(aliceProject).size(), "no file may land in alice's project");
        assertNull(records.findById(bobMeeting.getId()).orElseThrow().getProjectId());

        // alice links her own meeting to her own project
        mvc.perform(post("/api/tmeet/meetings/" + aliceMeeting.getId() + "/link-project").header("X-Session-Id", alice)
                        .contentType(APPLICATION_JSON).content("{\"projectId\":" + aliceProject + "}"))
                .andExpect(jsonPath("$.code").value(0));

        // AI tools: bob sees neither alice's meeting in the list nor her transcript, even with her project id
        ProjectContextHolder.setUserId(bobId);
        String bobList = tools.listSynced(aliceProject, null, null, null);
        assertFalse(bobList.contains("Alice secret"), bobList);
        assertTrue(bobList.contains("Bob weekly"), bobList);
        String bobRead = tools.transcript(aliceProject, aliceMeeting.getId());
        assertFalse(bobRead.contains("Alice secret"), bobRead);

        ProjectContextHolder.setUserId(aliceId);
        assertTrue(tools.transcript(aliceProject, aliceMeeting.getId()).contains("Alice secret board meeting"));
        String aliceList = tools.listSynced(aliceProject, null, null, null);
        assertTrue(aliceList.contains("Alice secret") && !aliceList.contains("Bob weekly"), aliceList);
    }
}
