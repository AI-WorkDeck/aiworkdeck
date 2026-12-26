// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba;

import com.checkba.model.entity.*;
import com.checkba.repository.*;
import com.checkba.service.ai.tools.WebTools;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.*;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Calls every route of the application as a client member of a project and as someone without a role in it, with the ids of
 * that project, and checks two things. No answer, error messages included, may contain text that is not shared with them. And the routes that take a
 * project, file, task or conversation and answer a client must be the ones in {@code security/client-member-routes.txt}: a
 * new one fails here until someone decides and adds a line.
 *
 * <p>Bodies are built from the request class of the route, uploads are a few bytes. What it cannot see: a route that refuses
 * the lawyer too (printed as NOT-REACHED: another body, a plugin, an account or a network service is missing), the actions behind {@code POST /api/message-center/action} and {@code /api/im}, and data that is not seeded below.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:client-routes;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "security.local-mode=false", "security.admin.allow-all-users=false"
})
@AutoConfigureMockMvc
@ActiveProfiles("desktop")
class ClientMemberRoutesTest {

    /** Everything seeded that the client must not see carries this mark. */
    private static final String PRIVATE = "zzprivate";
    /** Display name of the lawyer who leads the matter; also part of the user name and the avatar. */
    private static final String LAWYER = "zzquillonvarga";
    private static final Pattern ID_NAMES = Pattern.compile("(?i).*(project|file|task|matter|conversation|doc|run|table|meeting|request|item|id).*");

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper om;
    @Autowired @org.springframework.beans.factory.annotation.Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping mapping;
    @Autowired UserRepository users;
    @Autowired ProjectRepository projects;
    @Autowired ProjectMemberRepository members;
    @Autowired ProjectFileRepository files;
    @Autowired ProjectTaskRepository tasks;
    @Autowired ProjectTaskFileRepository taskFiles;
    @Autowired ProjectVariableRepository variables;
    @Autowired ProjectProfileFieldRepository profile;
    @Autowired TagRepository tags;
    @Autowired ProjectAiMessageRepository messages;
    @Autowired DdRequestRepository ddRequests;
    @Autowired DdItemRepository ddItems;
    @Autowired DdSubmissionRepository ddSubmissions;
    @Autowired DdCommentRepository ddComments;
    @Autowired com.checkba.storage.StorageServiceFactory storage;
    @MockBean WebTools webTools;
    /** No model is asked and no request leaves the machine. */
    @MockBean com.checkba.service.ai.ChatModelFactory models;

    @org.junit.jupiter.api.io.TempDir static java.nio.file.Path root;

    @org.springframework.test.context.DynamicPropertySource
    static void ownStorage(org.springframework.test.context.DynamicPropertyRegistry registry) {
        registry.add("storage.local.root-path", () -> root.toAbsolutePath().toString());
        // the walk installs skills and plugins; they do not belong in the source tree
        registry.add("ai.skills.dir", () -> root.resolve("skills").toString());
        registry.add("ai.plugins.dir", () -> root.resolve("plugins").toString());
    }

    private record Person(Long id, String session) {}

    private Person register(String name) throws Exception {
        String body = om.writeValueAsString(Map.of("username", name + System.nanoTime(), "password", "pw123456", "displayName", name));
        JsonNode data = om.readTree(mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON).content(body))
                .andReturn().getResponse().getContentAsString()).path("data");
        String session = data.path("sessionId").asText();
        return new Person(com.checkba.controller.AuthController.getUserIdFromSession(session), session);
    }

    private Long file(Long project, Long owner, String name, boolean visible) {
        ProjectFile f = new ProjectFile();
        f.setProjectId(project); f.setIsFolder(false); f.setName(name); f.setFileType("docx"); f.setSortOrder(0); f.setUserId(owner);
        f.setUid(UUID.randomUUID().toString()); f.setCreatedAt(LocalDateTime.now()); f.setUpdatedAt(f.getCreatedAt());
        f.setFilePath("projects/" + project + "/" + name);
        f.setIsDeleted(false); f.setClientVisible(visible);
        return files.save(f).getId();
    }

    private Long folder(Long project, Long parent, Long owner, String name) {
        ProjectFile f = files.findById(file(project, owner, name, false)).orElseThrow();
        f.setIsFolder(true); f.setFileType("folder"); f.setParentId(parent);
        return files.save(f).getId();
    }

    private Long task(Long project, Long owner, String title, String source, Long file) {
        ProjectTask t = new ProjectTask();
        t.setUid(UUID.randomUUID().toString()); t.setProjectId(project); t.setTitle(title); t.setDueDate(java.time.LocalDate.now().plusDays(1));
        t.setStatus("OPEN"); t.setSource(source); t.setUserId(owner); t.setType("TODO"); t.setPriority("NORMAL");
        t.setNotes(PRIVATE + "-note"); t.setAssigneeId(owner); t.setFileId(file);
        Long id = tasks.save(t).getId();
        taskFiles.save(new ProjectTaskFile(id, file));
        return id;
    }

    @Test
    void onlyDecidedRoutesAnswerAClientAndNoneShowsPrivateText() throws Exception {
        Person lawyer = register(LAWYER), client = register("client"), account = register("account"), second = register("second"), stranger = register("stranger");
        User a = users.findById(account.id()).orElseThrow();
        a.setRole("CLIENT");
        users.save(a);
        User lead = users.findById(lawyer.id()).orElseThrow();
        lead.setAvatarUrl("/avatars/" + LAWYER + ".png");
        users.save(lead);
        Long project = om.readTree(mvc.perform(post("/api/projects").header("X-Session-Id", lawyer.session())
                .contentType(MediaType.APPLICATION_JSON).content(om.writeValueAsString(Map.of("projectType", "BLANK", "name", "shared matter"))))
                .andReturn().getResponse().getContentAsString()).path("id").asLong();
        assertTrue(project > 0);
        for (Person p : List.of(client, account, second)) {
            ProjectMember m = new ProjectMember();
            m.setProjectId(project); m.setUserId(p.id()); m.setRole("CLIENT");
            members.save(m);
        }
        Long hidden = file(project, second.id(), PRIVATE + "-memo.docx", false);   // uploaded by the other client
        file(project, lawyer.id(), "shared.docx", true);
        storage.getStorageService().save("projects/" + project + "/" + PRIVATE + "-memo.docx",
                new java.io.ByteArrayInputStream((PRIVATE + "-text").getBytes(StandardCharsets.UTF_8)));
        Long plugins = folder(project, null, lawyer.id(), com.checkba.service.ai.PluginDevService.DEV_ROOT_FOLDER);
        folder(project, plugins, lawyer.id(), PRIVATE + "-plugin");
        Long task = task(project, lawyer.id(), "hearing", "user", hidden);
        task(project, lawyer.id(), PRIVATE + "-step", "next_step", hidden);
        ProjectVariable v = new ProjectVariable();
        v.setProjectId(project); v.setName(PRIVATE + "-variable"); v.setValue(PRIVATE + "-value"); v.setType("TEXT"); v.setCreatorId(lawyer.id());
        variables.save(v);
        ProjectProfileField next = new ProjectProfileField();
        next.setUid(UUID.randomUUID().toString()); next.setProjectId(project); next.setFieldKey("nextStep"); next.setFieldValue(PRIVATE + "-next"); next.setSource("user");
        profile.save(next);
        Tag tag = new Tag();
        tag.setProjectId(project); tag.setName(PRIVATE + "-tag"); tag.setColor("#000000"); tag.setType("NORMAL");
        tags.save(tag);
        ProjectAiMessage message = new ProjectAiMessage();
        message.setProjectId(project); message.setUserId(lawyer.id()); message.setRole("USER"); message.setContent(PRIVATE + "-question");
        message.setConversationId("conv-lawyer"); message.setCreatedAt(LocalDateTime.now());
        messages.save(message);

        DdRequest checklist = new DdRequest();
        checklist.setProjectId(project); checklist.setName("checklist"); checklist.setStatus("PUBLISHED"); checklist.setCreatedBy(lawyer.id());
        checklist = ddRequests.save(checklist);
        DdItem item = new DdItem();
        item.setDdRequestId(checklist.getId()); item.setTitle("licence"); item.setStatus("REJECTED"); item.setSortOrder(0); item.setLevel(0);
        item.setUploadedBy(second.id()); item.setUploadedFileId(hidden);
        item = ddItems.save(item);
        DdSubmission submission = new DdSubmission();
        submission.setProjectId(project); submission.setRequestId(checklist.getId()); submission.setItemId(item.getId()); submission.setVersion(1);
        submission.setSubmittedBy(second.id()); submission.setSubmittedAt(LocalDateTime.now().minusHours(1)); submission.setIdempotencyKey("k");
        submission.setFileIds(List.of(hidden)); submission.setReason(PRIVATE + "-reason"); submission.setReviewReason(PRIVATE + "-review");
        submission.setReviewStatus("REJECTED"); submission.setAiStatus("MANUAL_REQUIRED"); submission.setAiResultJson("{\"summary\":\"" + PRIVATE + "-ai\"}");
        submission = ddSubmissions.save(submission);
        item.setCurrentSubmissionId(submission.getId());
        ddItems.save(item);
        for (Map.Entry<Long, String> c : List.of(Map.entry(second.id(), PRIVATE + "-comment"), Map.entry(lawyer.id(), "驳回：" + PRIVATE + "-review"))) {
            DdComment comment = new DdComment();
            comment.setDdItemId(item.getId()); comment.setUserId(c.getKey()); comment.setContent(c.getValue());
            ddComments.save(comment);
        }

        Map<String, String> ids = Map.of("project", String.valueOf(project), "file", String.valueOf(hidden), "task", String.valueOf(task),
                "conversation", "conv-lawyer", "request", String.valueOf(checklist.getId()), "item", String.valueOf(item.getId()),
                "submission", String.valueOf(submission.getId()));
        String project1 = mvc.perform(MockMvcRequestBuilders.get("/api/projects/" + project).header("X-Session-Id", client.session()))
                .andReturn().getResponse().getContentAsString();
        assertTrue(project1.contains("shared matter"), project1);
        for (Person p : List.of(lawyer, client, account)) {
            boolean staff = p == lawyer;
            JsonNode stats = om.readTree(mvc.perform(MockMvcRequestBuilders.get("/api/projects/" + project + "/overview/stats").header("X-Session-Id", p.session()))
                    .andReturn().getResponse().getContentAsString()).path("data");
            assertTrue(stats.has("fileCount"), stats.toString());
            assertEquals(staff, stats.has("memberCount"), stats.toString());
            JsonNode card = om.readTree(mvc.perform(MockMvcRequestBuilders.get("/api/projects/my").header("X-Session-Id", p.session()))
                    .andReturn().getResponse().getContentAsString()).path(0);
            assertEquals("shared matter", card.path("name").asText(), card.toString());
            for (String field : List.of("managerId", "managerName", "managerAvatarUrl")) assertEquals(staff, card.hasNonNull(field), card.toString());
            if (staff) assertEquals(LAWYER, card.path("managerName").asText());
        }
        Set<String> answered = new TreeSet<>(), withoutRole = new TreeSet<>(), leaks = new TreeSet<>(), shownToLawyer = new TreeSet<>(), named = new TreeSet<>();
        int walked = 0;
        for (HttpMethod verb : List.of(HttpMethod.GET, HttpMethod.POST, HttpMethod.PUT, HttpMethod.PATCH, HttpMethod.DELETE)) {
            for (var e : new ArrayList<>(mapping.getHandlerMethods().entrySet())) {
                if (!e.getValue().getBeanType().getName().startsWith("com.checkba.")) continue;
                Set<RequestMethod> verbs = e.getKey().getMethodsCondition().getMethods();
                if (verb == HttpMethod.GET ? !verbs.isEmpty() && !verbs.contains(RequestMethod.GET) : !verbs.contains(RequestMethod.valueOf(verb.name()))) continue;
                for (String pattern : e.getKey().getPatternValues()) {
                    if (pattern.startsWith("/api/auth/")) continue;   // signing in and out is not project data
                    walked++;
                    String route = verb + " " + pattern;
                    for (Person p : List.of(client, account)) {
                        Answer got = call(verb, pattern, e.getValue(), ids, p.session());
                        if (got.text().contains(PRIVATE)) leaks.add(route);
                        if (got.text().contains(LAWYER)) named.add(route + " | " + fieldsWith(got.text(), LAWYER));
                        if (got.served() && touchesProjectData(pattern, e.getValue())) answered.add(route);
                    }
                    Answer none = call(verb, pattern, e.getValue(), ids, stranger.session());
                    if (none.text().contains(PRIVATE)) leaks.add("no role: " + route);
                    if (none.text().contains(LAWYER)) named.add("no role: " + route + " | " + fieldsWith(none.text(), LAWYER));
                    if (none.served() && touchesProjectData(pattern, e.getValue())) withoutRole.add(route);
                    if (verb == HttpMethod.GET && call(verb, pattern, e.getValue(), ids, lawyer.session()).text().contains(PRIVATE)) shownToLawyer.add(pattern);
                }
            }
        }
        // which calls would have worked for the lawyer: the rest was refused for another reason and is listed, not proven
        Set<String> notReached = new TreeSet<>();
        int tried = 0;
        for (HttpMethod verb : List.of(HttpMethod.GET, HttpMethod.POST, HttpMethod.PUT, HttpMethod.PATCH, HttpMethod.DELETE)) {
            for (var e : new ArrayList<>(mapping.getHandlerMethods().entrySet())) {
                Set<RequestMethod> verbs = e.getKey().getMethodsCondition().getMethods();
                if (!e.getValue().getBeanType().getName().startsWith("com.checkba.") || !verbs.contains(RequestMethod.valueOf(verb.name()))) continue;
                for (String pattern : e.getKey().getPatternValues()) {
                    if (pattern.startsWith("/api/auth/") || !touchesProjectData(pattern, e.getValue())) continue;
                    tried++;
                    Answer lawyers = call(verb, pattern, e.getValue(), ids, lawyer.session());
                    if (!lawyers.served()) notReached.add(verb + " " + pattern + " | " + lawyers.text().replaceAll("\\s+", " ").substring(0, Math.min(110, lawyers.text().replaceAll("\\s+", " ").length())));
                }
            }
        }
        System.out.println("WALK routes=" + walked + " as the lawyer: tried=" + tried + " notReached=" + notReached.size());
        notReached.forEach(line -> System.out.println("NOT-REACHED " + line));
        assertEquals(Set.of(), leaks, "answers with text that is not shared with the client");
        assertEquals(Set.of(), named, "answers with the name of the lawyer");
        assertTrue(walked > 600, "routes walked: " + walked);
        // without these the check above would prove nothing: the same calls do bring the text to the lawyer
        for (String route : List.of("/api/projects/{projectId}/tasks", "/api/projects/{projectId}/tasks/summary", "/api/calendar", "/api/calendar/summary",
                "/api/projects/{projectId}/profile", "/api/projects/my", "/api/projects/{projectId}/tags", "/api/projects/{projectId}/completion",
                "/api/projects/{projectId}/writing/settings", "/api/variables/project/{projectId}", "/api/dd/requests/{requestId}",
                "/api/dd/items/{itemId}/submissions", "/api/dd/items/{itemId}/comments", "/api/plugins/dev/status")) {
            assertTrue(shownToLawyer.contains(route), "not shown to the lawyer: " + route + " of " + shownToLawyer);
        }
        Set<String> decided = new TreeSet<>();
        for (String line : new ClassPathResource("security/client-member-routes.txt").getContentAsString(StandardCharsets.UTF_8).split("\n")) {
            String route = line.replaceFirst("#.*", "").strip();
            if (!route.isEmpty()) decided.add(route);
        }
        Set<String> undecided = new TreeSet<>(answered), stale = new TreeSet<>(decided);
        undecided.addAll(withoutRole);
        undecided.removeAll(decided);
        System.out.println("WITHOUT-ROLE " + String.join("\nWITHOUT-ROLE ", withoutRole));
        assertEquals(Set.of(), undecided, "decide whether a client member may call the new route, then update security/client-member-routes.txt");
        // reads run first and always the same way; whether a write answers depends on the writes before it
        stale.removeIf(route -> !route.startsWith("GET ") || answered.contains(route));
        assertEquals(Set.of(), stale, "no longer answers a client: remove the line");
    }

    /** Has an id or a project in the path or the parameters, takes a body (which may name one), or lists things across projects. */
    private static boolean touchesProjectData(String pattern, HandlerMethod method) {
        return pattern.contains("{") || pattern.matches("(?i).*(project|calendar|conversation|task|file).*")
                || Arrays.stream(method.getMethodParameters()).anyMatch(p -> p.hasParameterAnnotation(org.springframework.web.bind.annotation.RequestBody.class))
                || Arrays.stream(method.getMethodParameters()).filter(p -> p.hasParameterAnnotation(RequestParam.class))
                .anyMatch(p -> { p.initParameterNameDiscovery(new org.springframework.core.DefaultParameterNameDiscoverer());
                    return ID_NAMES.matcher(name(p)).matches(); });
    }

    /** Names of the JSON fields whose value contains the text. */
    private static Set<String> fieldsWith(String body, String text) {
        Set<String> fields = new TreeSet<>();
        var m = Pattern.compile("\"([^\"]+)\"\\s*:\\s*\"[^\"]*" + Pattern.quote(text)).matcher(body);
        while (m.find()) fields.add(m.group(1));
        return fields;
    }

    private static String name(org.springframework.core.MethodParameter p) {
        RequestParam r = p.getParameterAnnotation(RequestParam.class);
        return r != null && !r.value().isEmpty() ? r.value() : r != null && !r.name().isEmpty() ? r.name() : String.valueOf(p.getParameterName());
    }

    private static String valueFor(String name, String pattern, Map<String, String> ids) {
        String n = name.toLowerCase(Locale.ROOT);
        if (n.contains("project") || n.equals("matterid")) return ids.get("project");
        if (n.contains("file") || n.contains("doc")) return ids.get("file");
        if (n.contains("conversation")) return ids.get("conversation");
        if (n.contains("task")) return ids.get("task");
        if (n.contains("submission")) return ids.get("submission");
        if (n.contains("request")) return ids.get("request");
        if (n.contains("item")) return ids.get("item");
        if (n.equals("id") && pattern.startsWith("/api/projects/{id}")) return ids.get("project");
        if (n.equals("scope")) return "project";
        if (n.contains("date") || n.equals("from") || n.equals("to")) return "2026-12-23";
        return "1";
    }

    /** A body for this route: built from its request class where it has one, else a map with every id under its usual names. */
    private String bodyOf(HandlerMethod method, Map<String, String> ids) {
        boolean textOnly = false;
        try {
            for (var p : method.getMethodParameters()) {
                if (!p.hasParameterAnnotation(org.springframework.web.bind.annotation.RequestBody.class)) continue;
                Class<?> type = p.getParameterType();
                if (Map.class.isAssignableFrom(type) || type == Object.class || type == JsonNode.class || type == String.class) {
                    textOnly = String.valueOf(p.getGenericParameterType()).endsWith("java.lang.String>");
                    break;
                }
                if (Collection.class.isAssignableFrom(type)) return om.writeValueAsString(List.of(Long.valueOf(ids.get("file"))));
                return om.writeValueAsString(sample(om.constructType(p.getGenericParameterType()), ids, 0));
            }
            Map<String, Object> any = new LinkedHashMap<>();
            for (String name : List.of("projectId", "fileId", "docFileId", "sourceFileId", "itemId", "taskId", "requestId", "submissionId", "conversationId",
                    "title", "name", "content", "text", "query", "q", "question", "message", "reason", "path", "type", "dueDate", "action", "status")) {
                any.put(name, sampleValue(name, String.class, ids));
            }
            if (textOnly) return om.writeValueAsString(any);
            any.put("projectId", Long.valueOf(ids.get("project")));
            any.put("fileId", Long.valueOf(ids.get("file")));
            any.put("fileIds", List.of(Long.valueOf(ids.get("file"))));
            any.put("params", Map.of("projectId", Long.valueOf(ids.get("project")), "fileId", Long.valueOf(ids.get("file"))));
            any.put("args", Map.of("fileId", Long.valueOf(ids.get("file"))));
            return om.writeValueAsString(any);
        } catch (Exception e) {
            return "{}";
        }
    }

    private Object sample(com.fasterxml.jackson.databind.JavaType type, Map<String, String> ids, int depth) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (var property : om.getDeserializationConfig().introspect(type).findProperties()) {
            if (!property.couldDeserialize()) continue;
            var t = property.getPrimaryType();
            Object value = t.isCollectionLikeType() ? listOf(property.getName(), t.getContentType(), ids, depth)
                    : t.isMapLikeType() ? Map.of()
                    : t.isEnumType() ? t.getRawClass().getEnumConstants()[0]
                    : t.getRawClass().getName().startsWith("com.checkba.") ? depth > 2 ? null : sample(t, ids, depth + 1)
                    : sampleValue(property.getName(), t.getRawClass(), ids);
            out.put(property.getName(), value);
        }
        return out;
    }

    private List<?> listOf(String name, com.fasterxml.jackson.databind.JavaType type, Map<String, String> ids, int depth) {
        if (type != null && type.getRawClass().getName().startsWith("com.checkba.") && !type.isEnumType()) {
            return depth > 2 ? List.of() : List.of(sample(type, ids, depth + 1));
        }
        return List.of(sampleValue(name, type == null ? Object.class : type.getRawClass(), ids));
    }

    private static Object sampleValue(String name, Class<?> type, Map<String, String> ids) {
        String n = name.toLowerCase(Locale.ROOT);
        if (type == boolean.class || type == Boolean.class) return true;
        if (n.contains("parent") && !type.isPrimitive()) return null;   // the top folder of the project
        String id = valueFor(name, "", ids);
        if (Number.class.isAssignableFrom(type) || type.isPrimitive()) return id.matches("\\d+") ? Long.valueOf(id) : 1;
        if (n.contains("date") || type == java.time.LocalDate.class) return java.time.LocalDate.now().plusDays(3).toString();
        if (type == LocalDateTime.class) return LocalDateTime.now().toString();
        if (n.endsWith("id") || n.endsWith("ids") || n.endsWith("key") && id.length() > 1) return id;
        if (n.equals("query") || n.equals("q") || n.equals("keyword")) return PRIVATE.substring(0, 6);
        if (n.equals("path")) return "memo.docx";
        if (n.equals("filetype")) return "docx";
        return "sample";
    }

    /** served: an HTTP success that is not a {code, message} refusal (0 and 200 are both success). text: whatever came back, refusals included. */
    private record Answer(boolean served, String text) {}

    private Answer call(HttpMethod verb, String pattern, HandlerMethod method, Map<String, String> ids, String session) {
        String url = pattern.replace("/**", "/x");
        var m = Pattern.compile("\\{([^}:]+)(?::[^}]*(?:\\{[^}]*\\}[^}]*)*)?\\}").matcher(url);
        StringBuilder path = new StringBuilder();
        while (m.find()) m.appendReplacement(path, valueFor(m.group(1).replace("*", ""), pattern, ids));
        m.appendTail(path);
        List<String> uploads = new ArrayList<>();
        for (var p : method.getMethodParameters()) {
            if (!org.springframework.web.multipart.MultipartFile.class.isAssignableFrom(p.nestedIfOptional().getNestedParameterType())
                    && !String.valueOf(p.getGenericParameterType()).contains("MultipartFile")) continue;
            p.initParameterNameDiscovery(new org.springframework.core.DefaultParameterNameDiscoverer());
            var part = p.getParameterAnnotation(org.springframework.web.bind.annotation.RequestPart.class);
            uploads.add(part != null && !part.value().isEmpty() ? part.value() : name(p));
        }
        org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request;
        java.net.URI uri = java.net.URI.create(path.toString());
        if (uploads.isEmpty()) {
            request = MockMvcRequestBuilders.request(verb, uri);
            if (verb != HttpMethod.GET) request.contentType(MediaType.APPLICATION_JSON).content(bodyOf(method, ids));
        } else {
            var multipart = MockMvcRequestBuilders.multipart(verb, uri);
            for (String part : uploads) multipart.file(new org.springframework.mock.web.MockMultipartFile(part, "upload.docx", "application/octet-stream", new byte[]{1, 2, 3}));
            request = multipart;
        }
        request.header("X-Session-Id", session);
        for (var p : method.getMethodParameters()) {
            if (!p.hasParameterAnnotation(RequestParam.class)) continue;
            p.initParameterNameDiscovery(new org.springframework.core.DefaultParameterNameDiscoverer());
            RequestParam r = p.getParameterAnnotation(RequestParam.class);
            if (r.required() && org.springframework.web.bind.annotation.ValueConstants.DEFAULT_NONE.equals(r.defaultValue())
                    || name(p).toLowerCase(Locale.ROOT).matches(".*(project|conversationid).*")) request.param(name(p), valueFor(name(p), pattern, ids));
        }
        try {
            MvcResult result = mvc.perform(request).andReturn();
            int status = result.getResponse().getStatus();
            String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
            boolean served = status < 300;
            if (served && body.stripLeading().startsWith("{")) {
                JsonNode code = om.readTree(body).path("code");
                served = !code.isNumber() || code.asInt() == 0 || code.asInt() == 200;   // memory answers 200 where the others say 0
            }
            return new Answer(served, body);
        } catch (Exception refused) {
            return new Answer(false, String.valueOf(refused.getMessage()));
        }
    }
}
