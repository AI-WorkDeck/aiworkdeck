// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba;

import com.checkba.controller.AuthController;
import com.checkba.model.entity.AgentRunRecord;
import com.checkba.model.entity.ProjectMember;
import com.checkba.repository.AgentRunRecordRepository;
import com.checkba.repository.ProjectMemberRepository;
import com.checkba.repository.ProjectTaskRepository;
import com.checkba.service.ai.tools.WebTools;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** 项目概览的保存接口在 HTTP 层的样子（dev-board#2641）：请求体、回包、权限、客户看到什么。 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:profile-save-http;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1;OPTIMIZE_REUSE_RESULTS=FALSE",
        "security.local-mode=false", "security.admin.allow-all-users=false"
})
@AutoConfigureMockMvc
@ActiveProfiles("desktop")
class ProfileSaveHttpTest {
    private static final String STEP = "zz-约客户谈调解";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper om;
    @Autowired ProjectMemberRepository members;
    @Autowired ProjectTaskRepository tasks;
    @Autowired AgentRunRecordRepository runs;
    @MockBean WebTools webTools;

    private static int addresses;
    private Person lawyer;
    private long project;

    /** 不用 @TempDir：建项目后版本仓库在后台线程里写，JUnit 删目录时它可能还在写，整个类会因收尾失败而变红。 */
    @org.springframework.test.context.DynamicPropertySource
    static void ownStorage(org.springframework.test.context.DynamicPropertyRegistry registry) throws java.io.IOException {
        String root = java.nio.file.Files.createTempDirectory("profile-save-http-").toString();
        registry.add("storage.local.root-path", () -> root);
    }

    private record Person(Long id, String session) {}

    private Person register(String name) throws Exception {
        String body = om.writeValueAsString(Map.of("username", name + System.nanoTime(), "password", "pw123456", "displayName", name));
        int address = ++addresses;
        String session = om.readTree(mvc.perform(MockMvcRequestBuilders.post("/api/auth/register").contentType(MediaType.APPLICATION_JSON).content(body)
                .with(r -> { r.setRemoteAddr("10.3.0." + address); return r; })).andReturn().getResponse().getContentAsString()).path("data").path("sessionId").asText();
        return new Person(AuthController.getUserIdFromSession(session), session);
    }

    private Person member(String role) throws Exception {
        Person p = register("member");
        ProjectMember m = new ProjectMember();
        m.setProjectId(project); m.setUserId(p.id()); m.setRole(role);
        members.save(m);
        return p;
    }

    private long newProject(Person owner) throws Exception {
        return call(HttpMethod.POST, "/api/projects", "{\"projectType\":\"BLANK\",\"name\":\"p\"}", owner).path("id").asLong();
    }

    /** 业务上的成败都是 HTTP 200。 */
    private JsonNode call(HttpMethod verb, String path, String body, Person who) throws Exception {
        var request = MockMvcRequestBuilders.request(verb, path).contentType(MediaType.APPLICATION_JSON);
        if (who != null) request.header("X-Session-Id", who.session());
        if (body != null) request.content(body);
        MvcResult result = mvc.perform(request).andReturn();
        assertEquals(200, result.getResponse().getStatus(), verb + " " + path);
        return om.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private JsonNode put(String key, String body) throws Exception {
        return call(HttpMethod.PUT, "/api/projects/" + project + "/profile/" + key, body, lawyer);
    }

    private JsonNode step(String action, Map<String, String> body, Person who) throws Exception {
        return call(HttpMethod.POST, "/api/projects/" + project + "/profile/nextStep/" + action, om.writeValueAsString(body), who);
    }

    private static List<String> names(JsonNode node) {
        List<String> out = new ArrayList<>();
        node.fieldNames().forEachRemaining(out::add);
        java.util.Collections.sort(out);
        return out;
    }

    @BeforeEach
    void setUp() throws Exception {
        lawyer = register("lawyer");
        project = newProject(lawyer);
        assertTrue(project > 0);
    }

    @Test
    void expectedIsComparedOnlyWhenTheKeyIsThere() throws Exception {
        assertEquals("甲", put("client", "{\"value\":\"甲\",\"expected\":null}").path("data").path("fieldValue").asText());

        JsonNode refused = put("client", "{\"value\":\"乙\",\"expected\":null}");
        assertEquals(List.of("code", "data", "message", "reason"), names(refused));
        assertEquals(1, refused.path("code").asInt());
        assertEquals("PROFILE_CHANGED", refused.path("reason").asText());
        assertEquals(List.of("confidence", "evidence", "fieldKey", "fieldValue", "label", "source", "updatedAt"), names(refused.path("data").path("field")));
        assertEquals(call(HttpMethod.GET, "/api/projects/" + project + "/profile", null, lawyer).path("data").path("fields").get(0),
                refused.path("data").path("field"), "与读接口的形状和内容一致");

        JsonNode old = put("client", "{\"value\":\"乙\"}");
        assertEquals(0, old.path("code").asInt(), "没有这个键：照旧直接写");
        assertEquals(List.of("code", "data"), names(old));
        assertEquals("乙", old.path("data").path("fieldValue").asText());
        JsonNode saved = put("client", "{\"value\":\"丙\",\"expected\":\"乙\"}");
        assertEquals(names(old), names(saved));
        assertEquals(names(old.path("data")), names(saved.path("data")), "成功的形状不变");
    }

    @Test
    void completingAndRestoringOverHttp() throws Exception {
        put("nextStep", "{\"value\":\"" + STEP + "\"}");
        String uid = UUID.randomUUID().toString();
        JsonNode changed = step("complete", Map.of("expected", "别的", "taskUid", uid), lawyer);
        assertEquals("PROFILE_CHANGED", changed.path("reason").asText());
        assertEquals(STEP, changed.path("data").path("field").path("fieldValue").asText());

        JsonNode done = step("complete", Map.of("expected", STEP, "taskUid", uid), lawyer);
        assertEquals(0, done.path("code").asInt(), done.toString());
        assertTrue(done.path("data").path("field").path("fieldValue").isNull());
        JsonNode task = done.path("data").path("task");
        assertEquals(List.of(uid, STEP, "DONE", "next_step"), List.of(task.path("uid").asText(), task.path("title").asText(),
                task.path("status").asText(), task.path("source").asText()));
        assertEquals(task, call(HttpMethod.GET, "/api/projects/" + project + "/tasks", null, lawyer).path("data").path("tasks").get(0));

        JsonNode undone = step("restore", Map.of("taskUid", uid, "value", STEP), lawyer);
        assertEquals(0, undone.path("code").asInt(), undone.toString());
        assertEquals(List.of("field", "taskKept"), names(undone.path("data")));
        assertEquals(STEP, undone.path("data").path("field").path("fieldValue").asText());
        assertFalse(undone.path("data").path("taskKept").asBoolean());
    }

    @Test
    void peopleWhoMayNotWriteGetForbidden() throws Exception {
        put("nextStep", "{\"value\":\"" + STEP + "\"}");
        long task = call(HttpMethod.POST, "/api/tasks", "{\"projectId\":" + project + ",\"title\":\"t\",\"dueDate\":\"2027-01-05\"}", lawyer).path("data").path("id").asLong();
        long before = tasks.count();
        String uid = UUID.randomUUID().toString();
        List<Person> refused = new ArrayList<>(List.of(register("stranger")));
        for (String role : List.of("CLIENT", "CLIENT_NAMED", "CLIENT_GENERIC", "READ_ONLY")) refused.add(member(role));
        for (Person person : refused) {
            Map<String, JsonNode> answers = writes(uid, task, person);
            answers.forEach((what, answer) -> {
                assertEquals(1, answer.path("code").asInt(), what);
                assertEquals("无权修改该项目", answer.path("message").asText(), what);
                assertEquals("FORBIDDEN", answer.path("reason").asText(), what);
                assertEquals(List.of("code", "message", "reason"), names(answer), what);
            });
        }
        // 没登录、别的业务错误都不是 FORBIDDEN
        for (JsonNode answer : writes(uid, task, null).values()) {
            assertEquals(4010, answer.path("code").asInt());
            assertFalse(answer.has("reason"));
        }
        assertFalse(put("nope", "{\"value\":\"x\",\"expected\":null}").has("reason"));
        assertEquals(before, tasks.count());
        assertEquals(STEP, call(HttpMethod.GET, "/api/projects/" + project + "/profile", null, lawyer).path("data").path("fields").get(3).path("fieldValue").asText());
    }

    private Map<String, JsonNode> writes(String uid, long task, Person who) throws Exception {
        Map<String, JsonNode> answers = new LinkedHashMap<>();
        String profile = "/api/projects/" + project + "/profile/client";
        answers.put("save", call(HttpMethod.PUT, profile, "{\"value\":\"x\",\"expected\":null}", who));
        answers.put("old save", call(HttpMethod.PUT, profile, "{\"value\":\"x\"}", who));
        answers.put("complete", step("complete", Map.of("expected", STEP, "taskUid", uid), who));
        answers.put("restore", step("restore", Map.of("taskUid", uid, "value", STEP), who));
        answers.put("create task", call(HttpMethod.POST, "/api/tasks", "{\"projectId\":" + project + ",\"title\":\"t\",\"dueDate\":\"2027-01-05\"}", who));
        answers.put("change task", call(HttpMethod.PUT, "/api/tasks/" + task, "{\"status\":\"DONE\"}", who));
        answers.put("delete task", call(HttpMethod.DELETE, "/api/tasks/" + task, null, who));
        return answers;
    }

    @Test
    void aUidOfAnotherProjectIsAnsweredLikeAMalformedOne() throws Exception {
        long mine = project;
        Person other = register("other");
        project = newProject(other);
        String theirs = UUID.randomUUID().toString();
        call(HttpMethod.PUT, "/api/projects/" + project + "/profile/nextStep", "{\"value\":\"" + STEP + "\"}", other);
        assertEquals(0, step("complete", Map.of("expected", STEP, "taskUid", theirs), other).path("code").asInt());
        project = mine;
        put("nextStep", "{\"value\":\"甲\"}");
        JsonNode malformed = step("complete", Map.of("expected", "甲", "taskUid", "not-a-uuid"), lawyer);
        assertEquals(List.of("code", "message"), names(malformed));
        assertEquals("任务不存在", malformed.path("message").asText());
        assertEquals(malformed, step("complete", Map.of("expected", "甲", "taskUid", theirs), lawyer));
        assertEquals(malformed, step("restore", Map.of("value", "甲", "taskUid", theirs), lawyer));
        assertEquals(malformed, step("restore", Map.of("value", "甲", "taskUid", "not-a-uuid"), lawyer));
        assertEquals(malformed, call(HttpMethod.POST, "/api/projects/" + project + "/profile/nextStep/complete", null, lawyer), "没有请求体");
    }

    private static final String NOTE = "zz-note";

    /** 每个客户都能读到的四个事项接口，各取一条事项。 */
    private Map<String, JsonNode> taskViews(Person who) throws Exception {
        String own = "/api/projects/" + project;
        Map<String, JsonNode> rows = new LinkedHashMap<>();
        rows.put("project tasks", call(HttpMethod.GET, own + "/tasks", null, who).path("data").path("tasks").path(0));
        rows.put("project summary", call(HttpMethod.GET, own + "/tasks/summary", null, who).path("data").path("nextDue"));
        rows.put("calendar", call(HttpMethod.GET, "/api/calendar", null, who).path("data").path("tasks").path(0));
        rows.put("calendar summary", call(HttpMethod.GET, "/api/calendar/summary", null, who).path("data").path("nextDue"));
        return rows;
    }

    private long taskWithNotesAndAssignee() throws Exception {
        String due = java.time.LocalDate.now().plusDays(3).toString();
        return call(HttpMethod.POST, "/api/tasks", om.writeValueAsString(Map.of("projectId", project, "title", "开庭", "dueDate", due, "dueTime", "09:30",
                "notes", NOTE, "assigneeId", lawyer.id())), lawyer).path("data").path("id").asLong();
    }

    private List<Person> clients() throws Exception {
        List<Person> clients = new ArrayList<>();
        for (String role : List.of("CLIENT", "CLIENT_NAMED", "CLIENT_GENERIC")) clients.add(member(role));
        return clients;
    }

    private void onlyTheLawyerGets(String... fields) throws Exception {
        taskWithNotesAndAssignee();
        taskViews(lawyer).forEach((view, row) -> {
            for (String field : fields) assertTrue(row.hasNonNull(field), view + "." + field + ": " + row);
        });
        for (Person client : clients()) {
            taskViews(client).forEach((view, row) -> {
                assertEquals(List.of("开庭", "OPEN"), List.of(row.path("title").asText(), row.path("status").asText()), view);
                assertTrue(row.hasNonNull("dueDate") && row.hasNonNull("dueTime"), view);
                for (String field : fields) assertFalse(row.hasNonNull(field), view + "." + field + ": " + row);
            });
        }
    }

    @Test
    void taskNotesAreForTheLawyer() throws Exception { onlyTheLawyerGets("notes"); }

    @Test
    void theAssigneeIsForTheLawyer() throws Exception { onlyTheLawyerGets("assigneeId", "assigneeName"); }

    @Test
    void theNextStepIsForTheLawyer() throws Exception {
        put("nextStep", "{\"value\":\"" + STEP + "\"}");
        String profile = "/api/projects/" + project + "/profile";
        assertEquals(STEP, call(HttpMethod.GET, profile, null, lawyer).path("data").path("fields").get(3).path("fieldValue").asText());
        assertEquals(STEP, card(lawyer).path("profile").path("nextStep").asText());
        for (Person client : clients()) {
            List<String> keys = new ArrayList<>();
            call(HttpMethod.GET, profile, null, client).path("data").path("fields").forEach(f -> keys.add(f.path("fieldKey").asText()));
            assertEquals(List.of("client", "matterType", "openedAt", "counterparty"), keys);
            assertFalse(card(client).path("profile").has("nextStep"));
        }
    }

    private JsonNode card(Person who) throws Exception {
        for (JsonNode card : call(HttpMethod.GET, "/api/projects/my", null, who)) if (card.path("id").asLong() == project) return card;
        throw new AssertionError("no card");
    }

    /** 三个字段逐个写：客户被拒、库里不变；同样的写法律师都成。 */
    @Test
    void aClientCannotWriteNotesAssigneeOrNextStep() throws Exception {
        long task = taskWithNotesAndAssignee();
        put("nextStep", "{\"value\":\"" + STEP + "\"}");
        for (Person client : clients()) {
            for (JsonNode answer : fieldWrites(task, client).values()) assertEquals("FORBIDDEN", answer.path("reason").asText(), answer.toString());
        }
        assertEquals(1, call(HttpMethod.GET, "/api/projects/" + project + "/tasks", null, lawyer).path("data").path("tasks").size());
        assertEquals(NOTE, tasks.findById(task).orElseThrow().getNotes());
        assertEquals(lawyer.id(), tasks.findById(task).orElseThrow().getAssigneeId());
        assertEquals(STEP, card(lawyer).path("profile").path("nextStep").asText());
        fieldWrites(task, lawyer).forEach((what, answer) -> assertEquals(0, answer.path("code").asInt(), what + answer));
    }

    private Map<String, JsonNode> fieldWrites(long task, Person who) throws Exception {
        String create = "{\"projectId\":" + project + ",\"title\":\"t\",\"dueDate\":\"2027-01-05\",";
        Map<String, JsonNode> answers = new LinkedHashMap<>();
        answers.put("notes", call(HttpMethod.PUT, "/api/tasks/" + task, "{\"notes\":\"x\"}", who));
        answers.put("assignee", call(HttpMethod.PUT, "/api/tasks/" + task, "{\"assigneeId\":" + who.id() + "}", who));
        answers.put("new with notes", call(HttpMethod.POST, "/api/tasks", create + "\"notes\":\"x\"}", who));
        answers.put("new with assignee", call(HttpMethod.POST, "/api/tasks", create + "\"assigneeId\":" + who.id() + "}", who));
        answers.put("new from the next step", call(HttpMethod.POST, "/api/tasks", create + "\"origin\":\"next_step\"}", who));
        answers.put("next step", call(HttpMethod.PUT, "/api/projects/" + project + "/profile/nextStep", "{\"value\":\"x\"}", who));
        return answers;
    }

    @Test
    void theClientSeesNothingOfARecordedStep() throws Exception {
        Person client = member("CLIENT");
        AgentRunRecord run = new AgentRunRecord();
        run.setProjectId(project); run.setUserId(lawyer.id()); run.setConversationId("conv-" + project); run.setStatus("RUNNING");
        runs.save(run);
        put("nextStep", "{\"value\":\"" + STEP + "\"}");
        String uid = UUID.randomUUID().toString();
        long id = step("complete", Map.of("expected", STEP, "taskUid", uid), lawyer).path("data").path("task").path("id").asLong();

        List<String> views = List.of("/api/projects/" + project + "/tasks", "/api/projects/" + project + "/tasks/summary", "/api/calendar",
                "/api/calendar/summary", "/api/projects/" + project + "/overview/stats", "/api/projects/" + project + "/profile");
        // 已完成的一条，以及律师又把它改回未完成（汇总只算未完成的，否则那两处的断言是空的）
        for (String status : List.of("DONE", "OPEN")) {
            assertEquals(0, call(HttpMethod.PUT, "/api/tasks/" + id, "{\"status\":\"" + status + "\"}", lawyer).path("code").asInt());
            for (String view : views) {
                String seen = call(HttpMethod.GET, view, null, client).toString();
                assertFalse(seen.contains(STEP) || seen.contains(uid), view + ": " + seen);
            }
            assertEquals(0, call(HttpMethod.GET, views.get(0), null, client).path("data").path("tasks").size());
            assertEquals(0, call(HttpMethod.GET, views.get(2), null, client).path("data").path("tasks").size());
            for (String summary : List.of(views.get(1), views.get(3))) {
                JsonNode counts = call(HttpMethod.GET, summary, null, client).path("data");
                assertEquals(List.of(0, 0, 0), List.of(counts.path("overdue").asInt(), counts.path("today").asInt(), counts.path("week").asInt()));
                assertTrue(counts.path("nextDue").isNull());
            }
            assertEquals(0, call(HttpMethod.GET, views.get(4), null, client).path("data").path("backgroundRuns").size());
        }
        // 同样的四处，律师看得到
        for (int i = 0; i < 4; i++) assertTrue(call(HttpMethod.GET, views.get(i), null, lawyer).toString().contains(STEP), views.get(i));
        assertEquals(1, call(HttpMethod.GET, views.get(4), null, lawyer).path("data").path("backgroundRuns").size());
        // 客户自己去调也拿不到内容
        for (JsonNode answer : writes(uid, id, client).values()) assertFalse(answer.toString().contains(STEP) || answer.toString().contains(uid));
    }
}
