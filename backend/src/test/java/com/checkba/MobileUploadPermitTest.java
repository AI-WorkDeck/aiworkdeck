// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba;

import com.checkba.controller.AuthController;
import com.checkba.model.entity.MobileUploadCount;
import com.checkba.repository.MobileUploadCountRepository;
import com.checkba.service.AuthAbuseGuard;
import com.checkba.service.ai.tools.WebTools;
import com.checkba.service.mobile.MobileCaptureOrganizationEngine;
import com.checkba.service.mobile.MobileRelayStoreService;
import com.checkba.service.mobile.MobileRelayStoreService.DirEntry;
import com.checkba.service.mobile.MobileUploadPolicyService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Photos and recordings on their way through the cloud, over real HTTP (dev-board#484). Every refusal has an upload that goes through beside it. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:mobile-upload-permit;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "security.local-mode=false",
        "storage.local.root-path=${java.io.tmpdir}/mobile-upload-permit-store"
})
@ActiveProfiles("desktop")
class MobileUploadPermitTest {
    @LocalServerPort private int port;
    @Autowired private ObjectMapper json;
    @Autowired private MobileRelayStoreService relay;
    @Autowired private MobileUploadPolicyService policy;
    @Autowired private MobileUploadCountRepository counts;
    @MockBean private WebTools webTools;
    /** Every test signs up its own account from the same address, which is more than an hour allows. */
    @MockBean private AuthAbuseGuard signUps;
    @MockBean private MobileCaptureOrganizationEngine captureEngine;

    private final HttpClient http = HttpClient.newHttpClient();
    private String session;
    private Long user;

    @BeforeEach void signIn() throws Exception {
        session = register();
        user = AuthController.getUserIdFromSession(session);
        when(captureEngine.analyze(any(), any(), any(), any(), any(), any())).thenReturn(
                new MobileCaptureOrganizationEngine.Result("skipped", "a.bin", List.of(), Map.of()));
    }

    @AfterEach void switchOff() { permitRequired(false); }

    @Test void aRestrictedMatterTakesNothingFromNewOrOldPhonesAndOthersStillDo() throws Exception {
        relay.replaceDirectory(user, "mac", "Mac", List.of(entry("42", true), entry("43", false)));

        JsonNode refused = permit("mac", "42", "audio");
        assertEquals("UPLOAD_RESTRICTED", refused.path("kind").asText());
        assertRefused(refused, "只用本机 AI");
        assertRefused(upload("mac", "42", "audio", null), "仍保留在手机上");
        assertRefused(upload("mac", "42", "image", null), "只用本机 AI");
        verify(captureEngine, never()).analyze(any(), any(), any(), any(), any(), any());

        assertEquals(0, upload("mac", "43", "audio", permitFor("mac", "43", "audio")).path("code").asInt());
        assertEquals(0, upload("mac", "43", "image", null).path("code").asInt(), "an older phone, another matter");
        assertEquals(List.of("43", "43"), arrived("mac"));
    }

    @Test void aComputerThatHasNotSaidStopsNewPhonesOnly() throws Exception {
        relay.replaceDirectory(user, "mac", "Mac", List.of(new DirEntry("42", "Matter")));
        assertEquals("UPLOAD_POLICY_UNKNOWN", permit("mac", "42", "audio").path("kind").asText());
        assertEquals("UPLOAD_POLICY_UNKNOWN", permit("elsewhere", "42", "audio").path("kind").asText());
        assertEquals(0, upload("mac", "42", "audio", null).path("code").asInt(), "as before for an older phone");
        assertEquals(List.of("42"), arrived("mac"));
    }

    @Test void theLastAnswerHoldsWhileTheComputerIsAwayOrOfAnOlderVersion() throws Exception {
        relay.replaceDirectory(user, "mac", "Mac", List.of(entry("42", true)));
        relay.replaceDirectory(user, "mac", "Mac", List.of(new DirEntry("42", "Matter")));
        assertRefused(upload("mac", "42", "audio", null), "只用本机 AI");
        relay.replaceDirectory(user, "mac", "Mac", List.of(new DirEntry("7", "Other")));
        assertRefused(upload("mac", "42", "audio", null), "只用本机 AI");

        relay.replaceDirectory(user, "mac", "Mac", List.of(entry("42", false)));
        assertEquals(0, upload("mac", "42", "audio", null).path("code").asInt(), "only the computer can open it again");
    }

    @Test void aPermitIsCheckedBeforeTheFileIsTakenOutOfTheRequest() throws Exception {
        relay.replaceDirectory(user, "mac", "Mac", List.of(entry("42", false)));
        String permit = permitFor("mac", "42", "audio");
        String noForm = "this is no form";
        HttpResponse<String> open = send(session, permit, "multipart/form-data; boundary=x", noForm.getBytes());
        assertFalse(open.body().contains("UPLOAD_"), "an open matter: the form is read, and it is a broken one");

        relay.replaceDirectory(user, "mac", "Mac", List.of(entry("42", true)));
        HttpResponse<String> closed = send(session, permit, "multipart/form-data; boundary=x", noForm.getBytes());
        assertEquals(200, closed.statusCode());
        assertEquals("UPLOAD_RESTRICTED", json.readTree(closed.body()).path("kind").asText());

        relay.replaceDirectory(user, "mac", "Mac", List.of(entry("42", false)));
        assertEquals("UPLOAD_PERMIT_REQUIRED", upload("mac", "42", "audio", permit).path("kind").asText(), "the rule has changed since");
        assertTrue(arrived("mac").isEmpty());
        assertEquals(0, upload("mac", "42", "audio", permitFor("mac", "42", "audio")).path("code").asInt());
    }

    @Test void aPermitCountsOnlyForWhatItWasGivenFor() throws Exception {
        relay.replaceDirectory(user, "mac", "Mac", List.of(entry("42", false), entry("43", false)));
        String permit = permitFor("mac", "42", "audio");
        assertEquals("UPLOAD_PERMIT_REQUIRED", upload("mac", "43", "audio", permit).path("kind").asText());
        assertEquals("UPLOAD_PERMIT_REQUIRED", upload("mac", "42", "image", permit).path("kind").asText());
        assertEquals("UPLOAD_PERMIT_REQUIRED", upload("cloud", "42", "audio", permit).path("kind").asText());
        assertEquals("UPLOAD_PERMIT_REQUIRED", upload("mac", "42", "audio", "nonsense").path("kind").asText());

        String own = session;
        session = register();
        relay.replaceDirectory(AuthController.getUserIdFromSession(session), "mac", "Mac", List.of(entry("42", false)));
        assertEquals("UPLOAD_PERMIT_REQUIRED", upload("mac", "42", "audio", permit).path("kind").asText(), "another account");
        session = own;
        assertTrue(arrived("mac").isEmpty());
        assertEquals(0, upload("mac", "42", "audio", permit).path("code").asInt());
    }

    @Test void theCloudCopyOfARestrictedMatterIsClosedToo() throws Exception {
        String uid = UUID.randomUUID().toString();
        relay.replaceDirectory(user, "mac", "Mac", List.of(new DirEntry("42", "Matter", uid, 900001L, "BLANK", true, true)));
        assertEquals("UPLOAD_RESTRICTED", permit("cloud", "900001", "audio").path("kind").asText());
        assertRefused(upload("cloud", "900001", "audio", null), "只用本机 AI");
        relay.removeDirectoryEntry(user, "mac", "42");
        assertEquals("UPLOAD_RESTRICTED", permit("cloud", "900001", "audio").path("kind").asText(), "the copy in the cloud is still there");

        assertEquals(0, permit("cloud", "900002", "audio").path("code").asInt(), "on no computer, so nobody can have restricted it");
        relay.replaceDirectory(user, "old-mac", "Mac", List.of(new DirEntry("5", "Matter", null, 900003L)));
        assertEquals("UPLOAD_POLICY_UNKNOWN", permit("cloud", "900003", "audio").path("kind").asText());
        // The matter is back on the computer under another number and open there
        relay.replaceDirectory(user, "mac", "Mac", List.of(new DirEntry("50", "Matter", uid, 900001L, "BLANK", true, false)));
        assertEquals(0, permit("cloud", "900001", "audio").path("code").asInt());
    }

    @Test void anOlderPhoneThatNamesItselfIsStoppedByTheMatterNumber() throws Exception {
        relay.replaceDirectory(user, "mac", "Mac", List.of(entry("42", true)));
        assertRefused(upload("phone-install-id", "42", "audio", null), "只用本机 AI");
    }

    @Test void onceSwitchedOnNothingComesInWithoutAPermit() throws Exception {
        relay.replaceDirectory(user, "mac", "Mac", List.of(entry("42", false)));
        permitRequired(true);
        assertEquals("UPLOAD_PERMIT_REQUIRED", json.readTree(send(session, null, "multipart/form-data; boundary=x", "no form".getBytes()).body())
                .path("kind").asText());
        assertRefused(upload("mac", "42", "audio", null), "更新到最新版");
        assertTrue(arrived("mac").isEmpty());
        assertEquals(0, upload("mac", "42", "audio", permitFor("mac", "42", "audio")).path("code").asInt());
        assertEquals(0, upload("mac", "42", "document", permitFor("mac", "42", "document")).path("code").asInt());
    }

    @Test void theAddInsDocumentCopyIsNoCapture() throws Exception {
        relay.replaceDirectory(user, "mac", "Mac", List.of(entry("42", true)));
        assertEquals(0, upload("mac", "42", "document", null).path("code").asInt());
        assertEquals(0, upload("mac", "42", "document", permitFor("mac", "42", "document")).path("code").asInt());
    }

    @Test void uploadsAreCountedByNumbersOnly() throws Exception {
        relay.replaceDirectory(user, "mac", "Mac", List.of(entry("42", false)));
        long uploads = total(false, MobileUploadCount::getUploads), accounts = total(false, MobileUploadCount::getAccounts);
        long withPermit = total(true, MobileUploadCount::getUploads);
        upload("mac", "42", "audio", null);
        upload("mac", "42", "audio", null);
        upload("mac", "42", "audio", permitFor("mac", "42", "audio"));
        assertEquals(uploads + 2, total(false, MobileUploadCount::getUploads));
        assertEquals(accounts + 1, total(false, MobileUploadCount::getAccounts));
        assertEquals(withPermit + 1, total(true, MobileUploadCount::getUploads));
        send("no-such-session", null, "multipart/form-data; boundary=x", "x".getBytes());
        assertEquals(uploads + 2, total(false, MobileUploadCount::getUploads), "not signed in");
    }

    @Test void withoutASignInThereIsNoPermit() throws Exception {
        session = "no-such-session";
        assertEquals(4010, permit("mac", "42", "audio").path("code").asInt());
        assertEquals(4010, upload("mac", "42", "audio", null).path("code").asInt());
    }

    private long total(boolean withPermit, java.util.function.ToLongFunction<MobileUploadCount> number) {
        return counts.findByDate(LocalDate.now()).stream().filter(c -> c.isWithPermit() == withPermit).mapToLong(number).sum();
    }

    private void permitRequired(boolean on) {
        ReflectionTestUtils.setField(AopTestUtils.<Object>getUltimateTargetObject(policy), "permitRequired", on);
    }

    private static DirEntry entry(String key, boolean restricted) {
        return new DirEntry(key, "Matter " + key, null, null, "BLANK", true, restricted);
    }

    private static void assertRefused(JsonNode answer, String says) {
        assertEquals(1, answer.path("code").asInt(), answer.toString());
        assertTrue(answer.path("message").asText().contains(says), answer.toString());
    }

    private List<String> arrived(String device) throws Exception {
        List<String> keys = new java.util.ArrayList<>();
        json.readTree(http.send(request("/api/mobile/inbox?deviceId=" + device).GET().build(), HttpResponse.BodyHandlers.ofString()).body())
                .forEach(item -> keys.add(item.path("projectKey").asText()));
        return keys;
    }

    private String register() throws Exception {
        String body = json.writeValueAsString(Map.of("username", "permit_" + System.nanoTime(), "password", "pw123456", "displayName", "Permit"));
        String sid = json.readTree(http.send(request("/api/auth/register").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString()).body())
                .path("data").path("sessionId").asText();
        assertFalse(sid.isEmpty());
        return sid;
    }

    private HttpRequest.Builder request(String path) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).header("Accept-Language", "zh-CN");
        return session == null ? request : request.header("X-Session-Id", session);
    }

    private JsonNode permit(String device, String project, String media) throws Exception {
        HttpResponse<String> answer = http.send(request("/api/mobile/media/permits").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(
                        Map.of("deviceId", device, "projectKey", project, "mediaType", media)))).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, answer.statusCode(), answer.body());
        return json.readTree(answer.body());
    }

    private String permitFor(String device, String project, String media) throws Exception {
        JsonNode answer = permit(device, project, media);
        assertEquals(0, answer.path("code").asInt(), answer.toString());
        return answer.path("permit").asText();
    }

    private JsonNode upload(String device, String project, String media, String permit) throws Exception {
        String boundary = "----permit";
        StringBuilder form = new StringBuilder();
        Map.of("deviceId", device, "projectKey", project, "clientMediaId", UUID.randomUUID().toString(), "fileName", "a.bin",
                "mediaType", media, "organize", "document".equals(media) ? "false" : "true").forEach((name, value) ->
                form.append("--").append(boundary).append("\r\nContent-Disposition: form-data; name=\"").append(name).append("\"\r\n\r\n").append(value).append("\r\n"));
        form.append("--").append(boundary).append("\r\nContent-Disposition: form-data; name=\"file\"; filename=\"a.bin\"\r\n"
                + "Content-Type: application/octet-stream\r\n\r\nBYTES\r\n--").append(boundary).append("--\r\n");
        HttpResponse<String> answer = send(session, permit, "multipart/form-data; boundary=" + boundary, form.toString().getBytes());
        assertEquals(200, answer.statusCode(), answer.body());
        return json.readTree(answer.body());
    }

    private HttpResponse<String> send(String as, String permit, String type, byte[] body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/mobile/media"))
                .header("Accept-Language", "zh-CN").header("X-Session-Id", as).header("Content-Type", type)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if (permit != null) request.header("X-Upload-Permit", permit);
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
