// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version.archive;

import com.checkba.controller.AuthController;
import com.checkba.service.LangText;
import com.checkba.service.ProjectMemberService;
import com.checkba.version.VersionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * REST endpoints for Tamper-Evident Matter Archive export, local Ed25519 signing key management,
 * and archive verification.
 *
 * <p>Permission boundary:
 * <ul>
 *   <li>Export &amp; signing status require project membership and reject {@code CLIENT} users
 *       (same boundary as {@code VersionController}, because archives carry internal version history).</li>
 *   <li>Signing key generation/rotation is scoped strictly to the target project and requires
 *       project admin permission ({@code OWNER} or {@code ADMIN}), preventing ordinary writers or
 *       members of another matter from creating or replacing signing keys.</li>
 *   <li>Verification requires an authenticated user and operates solely on the uploaded ZIP stream.</li>
 * </ul>
 */
@RestController
public class MatterArchiveController {

    private static final Logger log = LoggerFactory.getLogger(MatterArchiveController.class);

    private final MatterArchiveExportService exportService;
    private final MatterArchiveVerifyService verifyService;
    private final ArchiveSigningKeyService signingKeyService;
    private final ProjectMemberService projectMemberService;

    public MatterArchiveController(
            MatterArchiveExportService exportService,
            MatterArchiveVerifyService verifyService,
            ArchiveSigningKeyService signingKeyService,
            ProjectMemberService projectMemberService) {
        this.exportService = exportService;
        this.verifyService = verifyService;
        this.signingKeyService = signingKeyService;
        this.projectMemberService = projectMemberService;
    }

    @GetMapping("/api/projects/{projectId}/archive/signing-status")
    public ResponseEntity<Map<String, Object>> signingStatus(
            @PathVariable Long projectId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        requireNonClientMember(projectId, sessionId);
        return ResponseEntity.ok(Map.of("code", 0, "data", signingKeyService.getStatus(projectId).toMap()));
    }

    @PostMapping("/api/projects/{projectId}/archive/signing-key/generate")
    public ResponseEntity<Map<String, Object>> generateSigningKey(
            @PathVariable Long projectId,
            @RequestParam(value = "overwrite", defaultValue = "false") boolean overwrite,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = requireNonClientMember(projectId, sessionId);
        projectMemberService.checkAdminPermission(projectId, userId);
        projectMemberService.requireActiveOwner(projectId);
        ArchiveSigningKeyService.SigningKeyStatus status = signingKeyService.generateProjectKey(projectId, overwrite);
        return ResponseEntity.ok(Map.of("code", 0, "data", status.toMap()));
    }

    @PostMapping("/api/projects/{projectId}/archive/export")
    public ResponseEntity<StreamingResponseBody> exportArchive(
            @PathVariable Long projectId,
            @RequestParam(value = "sign", required = false) Boolean sign,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        requireNonClientMember(projectId, sessionId);

        MatterArchiveExportService.ExportResult result = exportService.exportToTempFile(projectId, sign);
        long contentLength;
        try {
            contentLength = Files.size(result.archiveFile());
        } catch (IOException e) {
            safeDelete(result.archiveFile());
            throw new IllegalStateException("Failed to read exported archive size", e);
        }

        StreamingResponseBody body = outputStream -> {
            try (InputStream in = Files.newInputStream(result.archiveFile())) {
                in.transferTo(outputStream);
                outputStream.flush();
            } finally {
                safeDelete(result.archiveFile());
            }
        };

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType("application/zip"));
        headers.setContentLength(contentLength);
        headers.setContentDisposition(ContentDisposition.attachment()
                .filename(result.suggestedFileName(), StandardCharsets.UTF_8)
                .build());
        headers.set("X-Suggested-Filename", result.suggestedFileName());
        headers.set("X-AWD-Manifest-Digest", result.manifestDigest());
        headers.set("X-AWD-Archive-Signed", String.valueOf(result.signed()));
        headers.set("X-AWD-Archive-File-Count", String.valueOf(result.activeFileCount()));
        if (result.keyId() != null) {
            headers.set("X-AWD-Archive-Key-Id", result.keyId());
        }

        return ResponseEntity.ok().headers(headers).body(body);
    }

    @PostMapping({"/api/archive/verify", "/api/projects/{projectId}/archive/verify"})
    public ResponseEntity<Map<String, Object>> verifyArchive(
            @PathVariable(value = "projectId", required = false) Long projectId,
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "publicKeyPem", required = false) String publicKeyPem,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) throws IOException {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new IllegalArgumentException(LangText.of("请先登录", "Please sign in first"));
        }
        if (projectId != null) {
            requireNonClientMember(projectId, sessionId);
        }
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException(LangText.of("请选择要核验的归档文件（.zip）", "Please select an archive file (.zip) to verify"));
        }
        try (InputStream in = file.getInputStream()) {
            MatterArchiveVerifyService.VerificationReport report = verifyService.verify(in, publicKeyPem);
            return ResponseEntity.ok(Map.of("code", 0, "data", report.toMap()));
        }
    }

    @ExceptionHandler(VersionException.class)
    public ResponseEntity<Map<String, Object>> onVersionException(VersionException e) {
        log.warn("Matter archive operation failed: {}", e.getMessage());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", 1);
        body.put("message", e.isUserFacing()
                ? e.getMessage()
                : LangText.of("案卷归档操作失败，请稍后重试", "Matter archive operation failed — please try again"));
        return ResponseEntity.ok(body);
    }

    private Long requireNonClientMember(Long projectId, String sessionId) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new IllegalArgumentException(LangText.of("请先登录", "Please sign in first"));
        }
        if (!projectMemberService.hasReadPermission(projectId, userId)
                || projectMemberService.isClient(projectId, userId)) {
            throw new IllegalArgumentException(LangText.of("无权访问该项目", "You don't have access to this project"));
        }
        return userId;
    }

    private static void safeDelete(java.nio.file.Path path) {
        if (path == null) return;
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // ignore
        }
    }
}
