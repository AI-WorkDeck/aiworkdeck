// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.security;

import com.checkba.service.ai.tools.WebTools;
import com.checkba.storage.PendingOfficeDraftStore;
import com.checkba.storage.RetainedOriginalStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static com.checkba.testsupport.OfficeFixtures.docx;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/**
 * S9 (readiness/STATUS.md): every endpoint that takes a project id refuses a signed-in user who is not a member.
 *
 * <p>Instead of hand-picking endpoints (IdorAuthIntegrationTest), this walks every handler mapping at runtime.
 * For each pattern with a {projectId} variable, bob (signed in, not a member) calls it against alice's project
 * and the answer is sorted into:
 * <ul>
 *   <li>REFUSED: code=1 with a permission/membership message, code=4010, or HTTP 401/403/404;</li>
 *   <li>LEAK: a success answer (HTTP 2xx and code 0 or no code) — bob read or changed alice's project;</li>
 *   <li>OTHER: anything else (bad request, 415, 500, async start, timeout) — not proven either way, reported.</li>
 * </ul>
 * The test fails on any LEAK that is not in {@link #KNOWN_LEAKS}; each known leak gets its own fix PR and leaves
 * the list. Write probes use a fresh project each, so a leaking DELETE cannot hide later probes.
 *
 * <p>The Office recovery endpoints ({@link #OFFICE_RECOVERY}) are probed against a real file with a retained original and
 * a pending draft. Other endpoints with id variables ({id}, {fileId}, …) are not probed yet. They are pinned in
 * {@code security/s9-unprobed-id-endpoints.txt} (NOT a reviewed list): a new id-taking endpoint fails this test
 * until it is added there or covered by a probe, so the inventory cannot silently grow.
 *
 * <p>Report: target/s9-ownership-report.tsv (one row per probe).
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:s9-ownership;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        // multi-user (server) semantics; desktop local-mode resolves every request to one local user (see IdorAuthIntegrationTest)
        "security.local-mode=false"
})
@AutoConfigureMockMvc
@ActiveProfiles("desktop")
class ProjectOwnershipScanTest {

    /** Known leaks awaiting their own fix PR: "METHOD pattern". Empty means none known. */
    private static final Set<String> KNOWN_LEAKS = Set.of();

    /**
     * Success answers that are not a leak because the endpoint only ever touches the CALLER's own rows
     * (checked by reading the code; re-check if the handler changes). Key "METHOD pattern" -> reason.
     */
    private static final Map<String, String> CALLER_SCOPED = Map.of(
            "GET /api/projects/{projectId}/favorites",
            "WebFavoriteService.searchProjectFavorites filters by projectId AND the caller's userId: a non-member sees only his own (empty) list",
            "POST /api/projects/{projectId}/files/ocr/cancel",
            "FileOcrService.cancel keys on callerUserId:jobId, so a cancel only ever stops the caller's own batch");

    /** Valid inputs for handlers that validate the request before checking access, so the probe reaches the check. */
    private record Inputs(Map<String, String> params, String body, Map<String, String> headers, Map<String, String> vars) {}
    private static final Map<String, Inputs> INPUTS = Map.of(
            "GET /api/projects/{projectId}/evidence-links", new Inputs(Map.of("docFileId", "1"), null, Map.of(), Map.of()),
            "POST /api/projects/{projectId}/evidence-links/anchors/report", new Inputs(Map.of(), "{\"docFileId\":1,\"reports\":[]}", Map.of(), Map.of()),
            "POST /api/projects/{projectId}/evidence-links/verify", new Inputs(Map.of(), "{\"docFileId\":1}", Map.of(), Map.of()),
            "GET /api/projects/{projectId}/dd-exports/{kind}", new Inputs(Map.of(), null, Map.of(), Map.of("kind", "docket")),
            "PUT /api/projects/{projectId}/members/{userId}/role", new Inputs(Map.of(), "{\"role\":\"READ_ONLY\"}", Map.of(), Map.of()),
            "POST /api/projects/{projectId}/writing/suggestions", new Inputs(Map.of(), "{\"mode\":\"sentence\"}", Map.of(), Map.of()),
            "PUT /git/{projectId}.git/awd-objects/{sha256}/parts/{part}", new Inputs(Map.of(), null, Map.of("X-AWD-Part-Sha256", "0".repeat(64)), Map.of()),
            "POST /api/projects/{projectId}/favorites", new Inputs(Map.of(), "{\"content\":\"s9\"}", Map.of(), Map.of()));

    /** File-id endpoints probed by {@link #officeRecoveryEndpointsRefuseANonMember}, so they need no unprobed-list line. */
    private static final Set<String> OFFICE_RECOVERY = Set.of(
            "GET /api/files/{fileId}/original",
            "POST /api/files/{fileId}/original/restore",
            "GET /api/files/{fileId}/office-drafts",
            "GET /api/files/{fileId}/office-drafts/{draftId}");

    private static final Pattern PROJECT_VAR = Pattern.compile("\\{projectId[:}]");
    private static final Pattern ANY_VAR = Pattern.compile("\\{\\*?[a-zA-Z]+[:}]");
    private static final Pattern DENIED = Pattern.compile(
            "无权|权限|不是.*成员|非.*成员|不存在|not found|permission|denied|forbidden|not a member|access", Pattern.CASE_INSENSITIVE);
    private static final String UNPROBED_FILE = "security/s9-unprobed-id-endpoints.txt";

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper om;
    @Autowired @Qualifier("requestMappingHandlerMapping") private RequestMappingHandlerMapping mappings;
    @Autowired private com.checkba.repository.ProjectFileRepository projectFiles;
    @Autowired private com.checkba.storage.ProjectStorageResolver storage;

    /** Real WebTools warms Playwright in @PostConstruct. */
    @MockBean private WebTools webTools;

    private record Endpoint(String method, String pattern, boolean multipart, String handler, HandlerMethod hm) {
        String key() { return method + " " + pattern; }
    }

    @Test
    void everyProjectEndpointRefusesANonMember() throws Exception {
        List<Endpoint> projectEndpoints = new ArrayList<>();
        Set<String> unprobed = new TreeSet<>();
        for (Map.Entry<RequestMappingInfo, HandlerMethod> e : mappings.getHandlerMethods().entrySet()) {
            RequestMappingInfo info = e.getKey();
            boolean multipart = info.getConsumesCondition().getConsumableMediaTypes().stream()
                    .anyMatch(t -> t.isCompatibleWith(MediaType.MULTIPART_FORM_DATA))
                    || java.util.Arrays.stream(e.getValue().getMethodParameters())
                        .anyMatch(mp -> org.springframework.web.multipart.MultipartFile.class.isAssignableFrom(mp.getParameterType())
                                || mp.hasParameterAnnotation(org.springframework.web.bind.annotation.RequestPart.class));
            Set<RequestMethod> methods = info.getMethodsCondition().getMethods();
            List<String> verbs = methods.isEmpty() ? List.of("GET") : methods.stream().map(Enum::name).sorted().toList();
            String handler = e.getValue().getBeanType().getSimpleName() + "#" + e.getValue().getMethod().getName();
            for (String pattern : info.getPatternValues()) {
                if (!ANY_VAR.matcher(pattern).find()) continue;
                for (String verb : verbs) {
                    Endpoint ep = new Endpoint(verb, pattern, multipart, handler, e.getValue());
                    if (PROJECT_VAR.matcher(pattern).find()) projectEndpoints.add(ep);
                    else unprobed.add(ep.key());
                }
            }
        }
        projectEndpoints.sort((a, b) -> Boolean.compare(!"GET".equals(a.method), !"GET".equals(b.method)));

        String alice = register("alice_" + System.nanoTime());
        String bob = register("bob_" + System.nanoTime());
        long shared = createProject(alice);

        List<String> report = new ArrayList<>();
        report.add("verdict\tmethod\tpattern\thandler\thttp\tcode\tmessage");
        List<String> leaks = new ArrayList<>();
        int refused = 0, other = 0;
        ExecutorService pool = Executors.newCachedThreadPool(r -> { Thread t = new Thread(r, "s9-probe"); t.setDaemon(true); return t; });
        try {
            for (Endpoint ep : projectEndpoints) {
                long projectId = "GET".equals(ep.method) ? shared : createProject(alice);
                String url = expand(ep.pattern, projectId, INPUTS.getOrDefault(ep.key(), new Inputs(Map.of(), null, Map.of(), Map.of())).vars());
                String[] row = probe(pool, ep, url, bob);
                String verdict = "LEAK".equals(row[0]) && CALLER_SCOPED.containsKey(ep.key()) ? "CALLER_SCOPED" : row[0];
                if ("LEAK".equals(verdict) && !KNOWN_LEAKS.contains(ep.key())) leaks.add(ep.key() + "  (" + ep.handler + ") -> " + row[3]);
                if ("REFUSED".equals(verdict)) refused++;
                if ("OTHER".equals(verdict)) other++;
                report.add(String.join("\t", verdict, ep.method, ep.pattern, ep.handler, row[1], row[2], row[3]));
            }
        } finally {
            pool.shutdownNow();
        }
        Path out = Path.of("target", "s9-ownership-report.tsv");
        Files.createDirectories(out.getParent());
        Files.write(out, report, StandardCharsets.UTF_8);
        Files.write(out.resolveSibling("s9-unprobed-current.txt"), unprobed, StandardCharsets.UTF_8);
        System.out.printf("S9 ownership scan: %d project endpoints probed, %d refused, %d leaks, %d other; report %s%n",
                projectEndpoints.size(), refused, leaks.size(), other, out.toAbsolutePath());

        assertTrue(projectEndpoints.size() > 50, "the scan must find the project endpoints: " + projectEndpoints.size());
        assertTrue(leaks.isEmpty(), "a non-member got a success answer from another user's project:\n  " + String.join("\n  ", leaks));

        assertTrue(unprobed.containsAll(OFFICE_RECOVERY), "a probed recovery endpoint no longer exists");
        Set<String> pinned = readPinned();
        Set<String> added = new TreeSet<>(unprobed);
        added.removeAll(OFFICE_RECOVERY);
        added.removeAll(pinned);
        assertTrue(added.isEmpty(), "new id-taking endpoints are neither probed nor listed in " + UNPROBED_FILE
                + " (add a probe, or add the line after checking it enforces ownership):\n  " + String.join("\n  ", added));
    }

    /** Every id, hash and session name is genuine and alice then succeeds with the same requests, so only membership can refuse. */
    @Test
    void officeRecoveryEndpointsRefuseANonMember(@TempDir Path temporary) throws Exception {
        String alice = register("alice_" + System.nanoTime()), bob = register("bob_" + System.nanoTime());
        long project = createProject(alice), bobsProject = createProject(bob);
        MvcResult created = mvc.perform(post("/api/projects/" + project + "/files/file").header("X-Session-Id", alice)
                .contentType(APPLICATION_JSON).content("{\"name\":\"recovery.docx\",\"fileType\":\"docx\"}")).andReturn();
        long fileId = om.readTree(created.getResponse().getContentAsString()).path("id").asLong();
        var file = projectFiles.findById(fileId).orElseThrow();
        byte[] original = docx("alice original"), edited = docx("alice edited");
        Path current = storage.resolve(file.getFilePath());
        Files.createDirectories(current.getParent());
        Files.write(current, edited);
        var originals = RetainedOriginalStore.forProject(storage.globalRoot(), project);
        originals.retain(file.getUid(), Files.write(temporary.resolve("original.docx"), original));
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(edited));
        var draft = new PendingOfficeDraftStore(originals).write(
                new PendingOfficeDraftStore.Context(file.getUserId(), file.getUid(), "s9-session"), current, sha, List.of(), 1);

        // Restore last: it changes the file the other requests describe.
        Map<String, String> requests = new LinkedHashMap<>();
        requests.put("GET /api/files/{fileId}/original", "");
        requests.put("GET /api/files/{fileId}/office-drafts", "");
        requests.put("GET /api/files/{fileId}/office-drafts/{draftId}", "&documentSession=s9-session&sha256=" + draft.sha256());
        requests.put("POST /api/files/{fileId}/original/restore", "");
        assertEquals(OFFICE_RECOVERY, requests.keySet());
        String restore = om.writeValueAsString(Map.of("expectedSha256", sha, "fileUid", file.getUid()));

        for (var entry : requests.entrySet()) {
            String[] endpoint = entry.getKey().split(" ", 2);
            String path = endpoint[1].replace("{fileId}", String.valueOf(fileId)).replace("{draftId}", draft.id());
            record Caller(String name, String session, long projectId) {}
            for (var caller : List.of(new Caller("non-member", bob, project), new Caller("own-project", bob, bobsProject),
                    new Caller("anonymous", null, project))) {
                var response = recovery(endpoint[0], path + "?projectId=" + caller.projectId() + entry.getValue(), caller.session(), restore);
                System.out.printf("S9 office recovery: %s as %s -> %d%n", entry.getKey(), caller.name(), response.getStatus());
                assertTrue(Set.of(401, 403).contains(response.getStatus()), entry.getKey() + " as " + caller.name() + " -> "
                        + response.getStatus() + " " + response.getContentAsString());
                assertArrayEquals(edited, Files.readAllBytes(current), entry.getKey() + " changed the file for " + caller.name());
            }
            var owner = recovery(endpoint[0], path + "?projectId=" + project + entry.getValue(), alice, restore);
            System.out.printf("S9 office recovery: %s as owner -> %d%n", entry.getKey(), owner.getStatus());
            assertEquals(200, owner.getStatus(), entry.getKey() + " as owner: " + owner.getContentAsString());
        }
        assertArrayEquals(original, Files.readAllBytes(current));
    }

    private org.springframework.mock.web.MockHttpServletResponse recovery(String method, String url, String session, String body) throws Exception {
        var request = request(HttpMethod.valueOf(method), java.net.URI.create(url));
        if ("POST".equals(method)) request.contentType(APPLICATION_JSON).content(body);
        if (session != null) request.header("X-Session-Id", session);
        return mvc.perform(request).andReturn().getResponse();
    }

    /** @return verdict, http status, code, message */
    private String[] probe(ExecutorService pool, Endpoint ep, String url, String session) {
        MockHttpServletRequestBuilder rb;
        if (ep.multipart) {
            rb = multipart(HttpMethod.valueOf(ep.method), java.net.URI.create(url))
                    .file(new MockMultipartFile("file", "s9.txt", "text/plain", "s9".getBytes(StandardCharsets.UTF_8)));
        } else {
            rb = request(HttpMethod.valueOf(ep.method), java.net.URI.create(url));
            if (!"GET".equals(ep.method) && !"DELETE".equals(ep.method)) rb.contentType(APPLICATION_JSON).content(jsonBody(ep.hm));
        }
        // Required @RequestParam values, so binding passes and the handler (and its ownership check) runs.
        for (org.springframework.core.MethodParameter mp : ep.hm.getMethodParameters()) {
            org.springframework.web.bind.annotation.RequestParam rp = mp.getParameterAnnotation(org.springframework.web.bind.annotation.RequestParam.class);
            if (rp == null || !rp.required() || !org.springframework.web.bind.annotation.ValueConstants.DEFAULT_NONE.equals(rp.defaultValue())) continue;
            if (org.springframework.web.multipart.MultipartFile.class.isAssignableFrom(mp.getParameterType())) continue;
            mp.initParameterNameDiscovery(new org.springframework.core.DefaultParameterNameDiscoverer());
            String name = !rp.name().isEmpty() ? rp.name() : !rp.value().isEmpty() ? rp.value() : mp.getParameterName();
            if (name != null) rb.param(name, "1");
        }
        Inputs in = INPUTS.get(ep.key());
        if (in != null) {
            in.params().forEach(rb::param);
            in.headers().forEach(rb::header);
            if (in.body() != null) rb.contentType(APPLICATION_JSON).content(in.body());
        }
        rb.header("X-Session-Id", session);
        MockHttpServletRequestBuilder req = rb;
        Future<MvcResult> f = pool.submit(() -> mvc.perform(req).andReturn());
        MvcResult r;
        try {
            r = f.get(20, TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            f.cancel(true);
            return new String[]{"OTHER", "-", "-", "timeout"};
        } catch (Exception e) {
            Throwable c = e.getCause() != null ? e.getCause() : e;
            String m = String.valueOf(c.getMessage());
            return new String[]{DENIED.matcher(m).find() ? "REFUSED" : "OTHER", "exception", "-", oneLine(c.getClass().getSimpleName() + ": " + m)};
        }
        int status = r.getResponse().getStatus();
        if (r.getRequest().isAsyncStarted()) return new String[]{"OTHER", String.valueOf(status), "-", "async started"};
        String body;
        try { body = r.getResponse().getContentAsString(StandardCharsets.UTF_8); } catch (Exception e) { body = ""; }
        String code = "-", message = "";
        JsonNode json = null;
        try { json = om.readTree(body); } catch (Exception ignored) { /* not JSON */ }
        if (json != null && json.isObject()) {
            if (json.has("code")) code = json.get("code").asText();
            message = json.path("message").asText(json.path("error").asText(""));
        }
        if (status == 401 || status == 403 || status == 404 || "4010".equals(code)) return new String[]{"REFUSED", String.valueOf(status), code, oneLine(message)};
        if (status >= 200 && status < 300 && ("-".equals(code) || "0".equals(code) || "200".equals(code))) {
            return new String[]{"LEAK", String.valueOf(status), code, oneLine(body.length() > 160 ? body.substring(0, 160) : body)};
        }
        if (DENIED.matcher(message).find()) return new String[]{"REFUSED", String.valueOf(status), code, oneLine(message)};
        return new String[]{"OTHER", String.valueOf(status), code, oneLine(message.isEmpty() && body.length() > 0 ? body.substring(0, Math.min(160, body.length())) : message)};
    }

    /** {projectId} -> the id, any other variable (incl. regex ones like {sha:[a-f0-9]{64}} and {*rest}) -> a dummy value. */
    static String expand(String pattern, long projectId, Map<String, String> vars) {
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < pattern.length()) {
            char c = pattern.charAt(i);
            if (c != '{') { out.append(c); i++; continue; }
            int depth = 0, j = i;
            for (; j < pattern.length(); j++) {
                if (pattern.charAt(j) == '{') depth++;
                else if (pattern.charAt(j) == '}' && --depth == 0) break;
            }
            String name = pattern.substring(i + 1, j).split(":", 2)[0].replace("*", "");
            out.append("projectId".equals(name) ? String.valueOf(projectId) : vars.containsKey(name) ? vars.get(name) : name.toLowerCase().contains("sha") ? "0".repeat(64) : "1");
            i = j + 1;
        }
        return out.toString().replace("**", "x");
    }

    /** A list-typed @RequestBody gets [], anything else {}. */
    private static String jsonBody(HandlerMethod hm) {
        for (org.springframework.core.MethodParameter mp : hm.getMethodParameters()) {
            if (!mp.hasParameterAnnotation(org.springframework.web.bind.annotation.RequestBody.class)) continue;
            Class<?> t = mp.getParameterType();
            return java.util.Collection.class.isAssignableFrom(t) || t.isArray() ? "[]" : "{}";
        }
        return "{}";
    }

    private static String oneLine(String s) { return s == null ? "" : s.replaceAll("[\\t\\r\\n]+", " "); }

    private Set<String> readPinned() throws Exception {
        try (var in = getClass().getClassLoader().getResourceAsStream(UNPROBED_FILE)) {
            Set<String> out = new TreeSet<>();
            if (in == null) return out;
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                String l = line.strip();
                if (!l.isEmpty() && !l.startsWith("#")) out.add(l);
            }
            return out;
        }
    }

    private String register(String username) throws Exception {
        String body = om.writeValueAsString(Map.of("username", username, "password", "pw123456", "displayName", username));
        MvcResult r = mvc.perform(post("/api/auth/register").contentType(APPLICATION_JSON).content(body)).andReturn();
        String sid = om.readTree(r.getResponse().getContentAsString()).path("data").path("sessionId").asText();
        assertTrue(!sid.isEmpty(), "register should return a session: " + r.getResponse().getContentAsString());
        return sid;
    }

    private long createProject(String session) throws Exception {
        String body = om.writeValueAsString(Map.of("projectType", "BLANK", "name", "S9 " + System.nanoTime()));
        MvcResult r = mvc.perform(post("/api/projects").header("X-Session-Id", session).contentType(APPLICATION_JSON).content(body)).andReturn();
        long id = om.readTree(r.getResponse().getContentAsString()).path("id").asLong();
        assertTrue(id > 0, "create project should return an id: " + r.getResponse().getContentAsString());
        return id;
    }
}
