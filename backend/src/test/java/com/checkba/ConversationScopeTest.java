// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba;

import com.checkba.controller.AuthController;
import com.checkba.model.entity.*;
import com.checkba.repository.*;
import com.checkba.service.ai.tools.WebTools;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.*;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.*;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/** Calls every route that takes a conversation, with one lawyer's conversation, as four other people. */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:conversation-scope;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "security.local-mode=false"
})
@AutoConfigureMockMvc
@ActiveProfiles("desktop")
class ConversationScopeTest {
    private static final String BODY = "zzbody", TITLE = "zztitle", FILE = "zzfile", CONV = "conv-of-the-lawyer";
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper om;
    @Autowired @Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping mapping;
    @Autowired UserRepository users;
    @Autowired ProjectMemberRepository members;
    @Autowired ProjectAiMessageRepository messages;
    @Autowired ProjectAiMessageAttachmentRepository attachments;
    @Autowired ProjectFileRepository files;
    @MockBean WebTools webTools;
    /** No model is asked and no request leaves the machine. */
    @MockBean com.checkba.service.ai.ChatModelFactory models;

    private int registered;

    record Person(Long id, String session) {}

    private Person register(String name) throws Exception {
        String body = om.writeValueAsString(Map.of("username", name + System.nanoTime(), "password", "pw123456", "displayName", name));
        String session = om.readTree(mvc.perform(MockMvcRequestBuilders.post("/api/auth/register").contentType(MediaType.APPLICATION_JSON).content(body)
                        .with(r -> { r.setRemoteAddr("10.1." + registered / 200 + "." + (1 + registered++ % 200)); return r; }))
                .andReturn().getResponse().getContentAsString()).path("data").path("sessionId").asText();
        return new Person(AuthController.getUserIdFromSession(session), session);
    }

    @Test void aConversationIsReadByItsOwnerOnly() throws Exception {
        Person owner = register("owner");
        Map<String, Person> others = new LinkedHashMap<>();
        for (String n : List.of("CLIENT", "clientAccount", "PARTICIPANT", "noRole")) others.put(n, register(n));
        User account = users.findById(others.get("clientAccount").id()).orElseThrow();
        account.setRole("CLIENT"); users.save(account);
        Long project = om.readTree(mvc.perform(MockMvcRequestBuilders.post("/api/projects").header("X-Session-Id", owner.session())
                .contentType(MediaType.APPLICATION_JSON).content("{\"projectType\":\"BLANK\",\"name\":\"p\"}")).andReturn().getResponse().getContentAsString()).path("id").asLong();
        others.forEach((n, p) -> {
            if (n.equals("noRole")) return;
            ProjectMember m = new ProjectMember();
            m.setProjectId(project); m.setUserId(p.id()); m.setRole(n.equals("clientAccount") ? "CLIENT" : n); members.save(m);
        });
        Long first = null;
        for (String role : List.of("USER", "ASSISTANT")) {
            ProjectAiMessage m = new ProjectAiMessage();
            m.setProjectId(project); m.setUserId(owner.id()); m.setRole(role); m.setContent(BODY + "-" + role); m.setConversationId(CONV);
            m.setConversationTitle(TITLE); m.setCreatedAt(LocalDateTime.now());
            Long id = messages.save(m).getId();
            if (first == null) first = id;
        }
        ProjectAiMessageAttachment a = new ProjectAiMessageAttachment();
        a.setMessageId(first); a.setFileId("1"); a.setName(FILE + ".docx"); a.setKind("file"); a.setCreatedAt(LocalDateTime.now());
        attachments.save(a);

        Set<String> leaks = new TreeSet<>(), titles = new TreeSet<>(), ownerReads = new TreeSet<>();
        int walked = 0;
        for (HttpMethod verb : List.of(HttpMethod.GET, HttpMethod.POST)) for (var e : mapping.getHandlerMethods().entrySet()) {
            var verbs = e.getKey().getMethodsCondition().getMethods();
            if (!verbs.contains(RequestMethod.valueOf(verb.name()))) continue;
            for (String pattern : e.getKey().getPatternValues()) {
                boolean takes = pattern.matches("(?i).*(conversation|/ai/|/agent/|transcript|export|summar|search|history|chat).*")
                        || Arrays.stream(e.getValue().getMethodParameters()).anyMatch(p -> p.hasParameterAnnotation(org.springframework.web.bind.annotation.RequestParam.class)
                        && String.valueOf(p.getParameter().getName()).toLowerCase().contains("conversation"));
                if (!takes || pattern.startsWith("/api/auth/")) continue;
                walked++;
                for (var who : others.entrySet()) {
                    String out = call(verb, pattern, e.getValue(), project, first, who.getValue().session());
                    if (out.contains(BODY) || out.contains(FILE)) leaks.add(who.getKey() + " " + verb + " " + pattern);
                    if (out.contains(TITLE)) titles.add(who.getKey() + " " + verb + " " + pattern);
                }
                if (verb == HttpMethod.GET && call(verb, pattern, e.getValue(), project, first, owner.session()).contains(BODY)) ownerReads.add(pattern);
            }
        }
        assertTrue(ownerReads.size() >= 2, "the text must reach its owner, else nothing is proven: " + ownerReads);
        assertEquals(Set.of(), leaks);
        assertEquals(Set.of("PARTICIPANT GET /api/projects/{projectId}/conversations"), titles, "titles are for the lawyers of the project (" + walked + " routes)");
    }

    /** Saving an answer as a Word file adds a file to the project: for people who may add files there. */
    @Test void onlyPeopleWhoEditTheProjectSaveAnAnswerToIt() throws Exception {
        Person owner = register("saver");
        Long project = om.readTree(mvc.perform(MockMvcRequestBuilders.post("/api/projects").header("X-Session-Id", owner.session())
                .contentType(MediaType.APPLICATION_JSON).content("{\"projectType\":\"BLANK\",\"name\":\"p\"}")).andReturn().getResponse().getContentAsString()).path("id").asLong();
        for (String role : List.of("noRole", "CLIENT", "CLIENT_NAMED", "READ_ONLY", "PARTICIPANT")) {
            Person person = register(role);
            if (!role.equals("noRole")) {
                ProjectMember m = new ProjectMember();
                m.setProjectId(project); m.setUserId(person.id()); m.setRole(role); members.save(m);
            }
            long before = files.count();
            for (String parent : List.of("null", "987654")) {
                if (role.equals("PARTICIPANT") && !parent.equals("null")) continue;
                int status = mvc.perform(MockMvcRequestBuilders.post("/api/ai/export-docx").header("X-Session-Id", person.session()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":" + project + ",\"parentId\":" + parent + ",\"fileName\":\"answer\",\"markdown\":\"text\"}")).andReturn().getResponse().getStatus();
                assertEquals(role.equals("PARTICIPANT") ? 200 : 403, status, role);
            }
            assertEquals(before + (role.equals("PARTICIPANT") ? 1 : 0), files.count(), role);
        }
    }

    private String call(HttpMethod verb, String pattern, org.springframework.web.method.HandlerMethod method, Long project, Long message, String session) {
        var m = Pattern.compile("\\{([^}:]+)(?::[^}]*)?\\}").matcher(pattern);
        StringBuilder path = new StringBuilder();
        while (m.find()) m.appendReplacement(path, value(m.group(1), pattern, project, message));
        m.appendTail(path);
        try {
            var r = MockMvcRequestBuilders.request(verb, java.net.URI.create(path.toString().replace("**", "x"))).header("X-Session-Id", session);
            for (var p : method.getMethodParameters()) {
                org.springframework.web.bind.annotation.RequestParam q = p.getParameterAnnotation(org.springframework.web.bind.annotation.RequestParam.class);
                if (q == null) continue;
                String name = !q.value().isEmpty() ? q.value() : !q.name().isEmpty() ? q.name() : p.getParameter().getName();
                // optional filters such as "before" would empty the answer
                if (!q.required() && !name.matches("(?i).*(project|conversation|message).*|q|query|keyword")) continue;
                r.param(name, name.matches("(?i)q|query|keyword") ? "zz" : value(name, pattern, project, message));
            }
            if (verb == HttpMethod.POST) r.contentType(MediaType.APPLICATION_JSON).content("{\"conversationId\":\"" + CONV + "\",\"projectId\":" + project + ",\"messageId\":" + message + ",\"query\":\"zz\"}");
            return mvc.perform(r).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        } catch (Exception refused) { return ""; }
    }

    private static String value(String name, String pattern, Long project, Long message) {
        String n = name.toLowerCase();
        if (n.contains("conversation") || n.equals("id") && pattern.contains("conversation")) return CONV;
        if (n.contains("project")) return String.valueOf(project);
        if (n.contains("message")) return String.valueOf(message);
        return n.contains("limit") || n.contains("size") ? "50" : "1";
    }
}
