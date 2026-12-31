// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller;

import com.checkba.service.mobile.*;
import com.checkba.exception.UnauthorizedException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.http.*;
import org.springframework.core.io.InputStreamResource;
import java.io.*;
import java.util.*;

@RestController
@RequestMapping("/api/mobile")
public class MobileBackupController {
    @org.springframework.beans.factory.annotation.Autowired private com.checkba.service.mobile.CloudEgressService egress;
    private final MobileBackupService backups;
    private final ProjectCatalogService catalog;
    public MobileBackupController(MobileBackupService backups,ProjectCatalogService catalog) { this.backups=backups;this.catalog=catalog; }
    private Long user(String session) {
        Long id=AuthController.getUserIdFromSession(session);
        if(id==null) throw new UnauthorizedException(com.checkba.service.LangText.of("请先登录", "Please sign in first"));return id;
    }
    public record ConsentRequest(Boolean enabled,String consentVersion) {}
    /** Desktops since dev-board#2265 send backupRead; phones never use Java's HTTP client. */
    private static boolean earlierDesktop(String agent,String backupRead) {
        return backupRead==null && agent!=null && agent.startsWith("Java-http-client");
    }
    @GetMapping("/backup-consent") public Map<String,Object> consent(@RequestHeader(value="X-Session-Id",required=false) String session,
            @RequestHeader(value=org.springframework.http.HttpHeaders.USER_AGENT,required=false) String agent,@RequestParam(required=false) String backupRead) {
        Long id=user(session);
        return earlierDesktop(agent,backupRead) ? backups.consentForEarlierDesktop(id) : backups.consent(id);
    }
    @PutMapping("/backup-consent") public Map<String,Object> consent(@RequestHeader(value="X-Session-Id",required=false) String session,
            @RequestHeader(value=org.springframework.http.HttpHeaders.USER_AGENT,required=false) String agent,@RequestParam(required=false) String backupRead,
            @RequestBody ConsentRequest request) {
        if(request.enabled()==null) throw new IllegalArgumentException(com.checkba.service.LangText.of("缺少备份决定", "Missing backup decision"));
        Long id=user(session);
        var saved=backups.consent(id,request.enabled(),request.consentVersion());
        return earlierDesktop(agent,backupRead) ? backups.consentForEarlierDesktop(id) : saved;
    }
    @GetMapping("/backup/files") public Map<String,Object> list(@RequestHeader(value="X-Session-Id",required=false) String session,
            @RequestParam String deviceId,@RequestParam(required=false) String projectKey) {
        return Map.of("files",backups.list(user(session),deviceId,projectKey));
    }
    @PutMapping("/backup/files") public Map<String,Object> put(@RequestHeader(value="X-Session-Id",required=false) String session,
            @RequestParam String deviceId,@RequestParam String projectKey,@RequestParam String fileId,@RequestParam String uid,
            @RequestParam String name,@RequestParam String path,@RequestParam(required=false) String parentId,@RequestParam String sha256,
            @RequestParam(required=false) java.time.Instant sourceUpdatedAt,@RequestParam MultipartFile file) throws IOException {
        try(InputStream in=file.getInputStream()) {
            return backups.put(user(session),deviceId,projectKey,fileId,uid,name,path,parentId,sha256,in,file.getSize(),sourceUpdatedAt);
        }
    }
    @DeleteMapping("/backup/files") public Map<String,Object> delete(@RequestHeader(value="X-Session-Id",required=false) String session,
            @RequestParam String deviceId,@RequestParam String projectKey,@RequestParam String fileId,
            @RequestParam(required=false) java.time.Instant sourceUpdatedAt) {
        backups.delete(user(session),deviceId,projectKey,fileId,sourceUpdatedAt);return Map.of("code",0);
    }
    public record ManifestRequest(String deviceId,String projectKey,List<Map<String,Object>> files,Integer totalCount,
            java.time.Instant sourceUpdatedAt) {}
    @PutMapping("/backup/manifest") public Map<String,Object> manifest(@RequestHeader(value="X-Session-Id",required=false) String session,
            @RequestBody ManifestRequest request) {
        backups.manifest(user(session),request.deviceId(),request.projectKey(),request.files(),request.totalCount(),request.sourceUpdatedAt());return Map.of("code",0);
    }
    public record PullRequest(String deviceId,String projectKey,String remoteFileId,String requestId) {}
    @PostMapping("/preview/pull") public Map<String,Object> pull(@RequestHeader(value="X-Session-Id",required=false) String session,
            @RequestBody PullRequest request) {
        var transfer=backups.pull(user(session),request.deviceId(),request.projectKey(),request.remoteFileId(),request.requestId());
        return Map.of("code",0,"id",transfer.getId(),"credits",transfer.getChargedCredits());
    }
    @GetMapping("/preview/catalog/{uid}/files/{fileUid}/quote")
    public Map<String,Object> quote(@RequestHeader(value="X-Session-Id",required=false) String session,
            @PathVariable String uid,@PathVariable String fileUid) throws IOException {
        egress.requirePreview(user(session),uid,fileUid);
        return egress.quote(user(session),uid,fileUid);
    }
    @GetMapping("/preview/catalog/{uid}/files/{fileUid}/content")
    public void content(@RequestHeader(value="X-Session-Id",required=false) String session,
            @PathVariable String uid,@PathVariable String fileUid,
            @RequestParam(required=false) String requestId,@RequestParam(required=false) String expectedHash,jakarta.servlet.http.HttpServletResponse response) throws IOException {
        egress.requirePreview(user(session),uid,fileUid);
        var output=response.getOutputStream();
        var download=egress.prepare(user(session),uid,fileUid,requestId,expectedHash);
        response.setContentType("application/octet-stream");response.setContentLengthLong(download.size());
        response.setHeader("Cache-Control","no-store");
        egress.write(download,output);
    }
}
