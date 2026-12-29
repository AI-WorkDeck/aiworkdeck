// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba;

import com.checkba.controller.AuthController;
import com.checkba.model.entity.*;
import com.checkba.repository.*;
import com.fasterxml.jackson.databind.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.*;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** Creating, changing, finishing and deleting a task and changing its files, over HTTP: for people who may edit the project. */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:task-write;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "security.local-mode=false"
})
@AutoConfigureMockMvc
@ActiveProfiles("desktop")
class TaskWriteAccessTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper om;
    @Autowired UserRepository users;
    @Autowired ProjectMemberRepository members;
    @Autowired ProjectTaskRepository tasks;
    private int addresses;

    @org.junit.jupiter.api.io.TempDir static java.nio.file.Path root;

    @org.springframework.test.context.DynamicPropertySource
    static void ownStorage(org.springframework.test.context.DynamicPropertyRegistry registry) {
        registry.add("storage.local.root-path", () -> root.toAbsolutePath().toString());
    }

    private record Person(Long id, String session) {}

    private Person register(String name) throws Exception {
        String body = om.writeValueAsString(Map.of("username", name + System.nanoTime(), "password", "pw123456", "displayName", name));
        int address = ++addresses;
        String session = om.readTree(mvc.perform(MockMvcRequestBuilders.post("/api/auth/register").contentType(MediaType.APPLICATION_JSON).content(body)
                .with(r -> { r.setRemoteAddr("10.2.0." + address); return r; })).andReturn().getResponse().getContentAsString()).path("data").path("sessionId").asText();
        return new Person(AuthController.getUserIdFromSession(session), session);
    }

    private JsonNode call(HttpMethod verb, String path, Map<String, Object> body, Person who) throws Exception {
        var request = MockMvcRequestBuilders.request(verb, path).header("X-Session-Id", who.session()).contentType(MediaType.APPLICATION_JSON);
        if (body != null) request.content(om.writeValueAsString(body));
        return om.readTree(mvc.perform(request).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    /** The task and its files, as the lawyer sees them. */
    private JsonNode seen(Long project, Person lawyer) throws Exception {
        return call(HttpMethod.GET, "/api/projects/" + project + "/tasks", null, lawyer).path("data").path("tasks");
    }

    @Test void onlyPeopleWhoEditTheProjectChangeItsTasks() throws Exception {
        Person lawyer = register("lawyer");
        Long project = call(HttpMethod.POST, "/api/projects", Map.of("projectType", "BLANK", "name", "p"), lawyer).path("id").asLong();
        List<Long> files = new ArrayList<>();
        for (String name : List.of("a.docx", "b.docx")) {
            files.add(call(HttpMethod.POST, "/api/projects/" + project + "/files/file", Map.of("name", name, "fileType", "docx"), lawyer).path("id").asLong());
        }
        Map<String, Object> draft = Map.of("projectId", project, "title", "hearing", "dueDate", "2027-01-05", "fileIds", List.of(files.get(0)));
        Long task = call(HttpMethod.POST, "/api/tasks", draft, lawyer).path("data").path("id").asLong();
        assertTrue(task > 0);
        JsonNode before = seen(project, lawyer);
        assertEquals(1, before.size());

        for (String role : List.of("CLIENT", "CLIENT_NAMED", "CLIENT_GENERIC", "client account", "READ_ONLY", "no role")) {
            Person person = register("person");
            if (role.equals("client account")) {
                User account = users.findById(person.id()).orElseThrow();
                account.setRole("CLIENT");
                users.save(account);
            }
            if (!role.equals("no role")) {
                ProjectMember m = new ProjectMember();
                m.setProjectId(project); m.setUserId(person.id()); m.setRole(role.equals("client account") ? "PARTICIPANT" : role);
                members.save(m);
            }
            Map<String, JsonNode> answers = new LinkedHashMap<>();
            answers.put("create", call(HttpMethod.POST, "/api/tasks", draft, person));
            answers.put("change", call(HttpMethod.PUT, "/api/tasks/" + task, Map.of("title", "changed", "dueDate", "2027-02-01"), person));
            answers.put("finish", call(HttpMethod.PUT, "/api/tasks/" + task, Map.of("status", "DONE"), person));
            answers.put("other files", call(HttpMethod.PUT, "/api/tasks/" + task, Map.of("fileIds", List.of(files.get(1))), person));
            answers.put("no files", call(HttpMethod.PUT, "/api/tasks/" + task, Map.of("fileIds", List.of()), person));
            answers.put("delete", call(HttpMethod.DELETE, "/api/tasks/" + task, null, person));
            answers.forEach((action, answer) -> assertEquals(1, answer.path("code").asInt(), role + " " + action + ": " + answer));
            assertEquals(1, tasks.count(), role);
            assertEquals(before, seen(project, lawyer), role);
        }

        // the same calls work for the lawyer
        for (Map<String, Object> change : List.<Map<String, Object>>of(Map.of("title", "changed"), Map.of("status", "DONE"), Map.of("fileIds", List.of(files.get(1))))) {
            assertEquals(0, call(HttpMethod.PUT, "/api/tasks/" + task, change, lawyer).path("code").asInt());
        }
        JsonNode after = seen(project, lawyer).get(0);
        assertEquals(List.of("changed", "DONE", files.get(1)), List.of(after.path("title").asText(), after.path("status").asText(), after.path("files").get(0).path("fileId").asLong()));
        assertEquals(0, call(HttpMethod.DELETE, "/api/tasks/" + task, null, lawyer).path("code").asInt());
        assertEquals(0, tasks.count());
    }
}
