// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.LangText;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.vault.VaultDocumentConverter;
import com.checkba.service.vault.VaultEventService;
import com.checkba.service.vault.VaultOnboardingService;
import com.checkba.service.vault.VaultPaths;
import com.checkba.service.vault.VaultService;
import com.checkba.service.vault.sync.VaultSyncApi;
import com.checkba.service.vault.sync.VaultSyncService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.MediaTypeFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 团队 vault（本机 Markdown 文件夹）的 REST 入口，仅桌面单机模式开放。
 * 失败时回 {@code {code:-1, error:<机器码>, message}}，前端按机器码显示本地化文案。
 */
@RestController
@RequestMapping("/api/vault")
public class VaultController {

    private final VaultService vault;
    private final VaultEventService events;
    private final VaultDocumentConverter converter;
    private final ProjectFileRepository files;
    private final ProjectFileAccessService fileAccess;
    private final VaultSyncService sync;
    private final VaultOnboardingService onboarding;

    @Value("${security.local-mode:false}")
    private boolean localMode;

    public VaultController(VaultService vault, VaultEventService events, VaultDocumentConverter converter,
                           ProjectFileRepository files, ProjectFileAccessService fileAccess, VaultSyncService sync,
                           VaultOnboardingService onboarding) {
        this.vault = vault;
        this.events = events;
        this.converter = converter;
        this.files = files;
        this.fileAccess = fileAccess;
        this.sync = sync;
        this.onboarding = onboarding;
    }

    @FunctionalInterface
    interface Action {
        Object run(Long userId) throws Exception;
    }

    private ResponseEntity<Map<String, Object>> handle(String sessionId, Action action) {
        if (!localMode) return error(HttpStatus.NOT_FOUND, "unavailable", LangText.of("仅桌面端可用", "Desktop only"));
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) return error(HttpStatus.UNAUTHORIZED, "unauthorized", LangText.of("请先登录", "Please sign in first"));
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("code", 0);
            body.put("data", action.run(userId));
            return ResponseEntity.ok(body);
        } catch (VaultService.ConflictException e) {
            ResponseEntity<Map<String, Object>> r = error(HttpStatus.CONFLICT, e.code(),
                    LangText.of("文件已在别处被修改", "The file was changed elsewhere"));
            r.getBody().put("revision", e.currentRevision());
            r.getBody().put("exists", e.currentRevision() != null);
            return r;
        } catch (VaultService.VaultException e) {
            HttpStatus status = switch (e.code()) {
                case "not_found" -> HttpStatus.NOT_FOUND;
                case "exists", "confirm_non_empty", "busy" -> HttpStatus.CONFLICT;
                case "forbidden" -> HttpStatus.FORBIDDEN;
                default -> HttpStatus.BAD_REQUEST;
            };
            return error(status, e.code(), e.getMessage());
        } catch (VaultSyncApi.ApiException e) {
            HttpStatus status = HttpStatus.resolve(e.status());
            ResponseEntity<Map<String, Object>> r = error(status == null ? HttpStatus.BAD_GATEWAY : status,
                    e.code(), LangText.of("同步服务拒绝了请求", "The sync service rejected the request"));
            if (e.folder() != null) r.getBody().put("folder", e.folder());
            return r;
        } catch (VaultSyncApi.OfflineException e) {
            return error(HttpStatus.SERVICE_UNAVAILABLE, "offline", LangText.of("暂时连不上同步服务", "The sync service is unreachable"));
        } catch (VaultPaths.InvalidPathException e) {
            return error(HttpStatus.BAD_REQUEST, "invalid_path", LangText.of("路径不合法", "Invalid path"));
        } catch (Exception e) {
            return error(HttpStatus.INTERNAL_SERVER_ERROR, "io_error",
                    LangText.of("操作失败：", "Operation failed: ") + e.getMessage());
        }
    }

    private static ResponseEntity<Map<String, Object>> error(HttpStatus status, String code, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", -1);
        body.put("error", code);
        body.put("message", message);
        return ResponseEntity.status(status).body(body);
    }

    /** 请求里的数字字段：格式不对回 400 invalid_request，而不是落进 500。 */
    static Long parseLong(String raw) {
        try {
            return Long.valueOf(raw == null ? "" : raw.trim());
        } catch (NumberFormatException e) {
            throw new VaultService.VaultException("invalid_request", "bad number");
        }
    }

    private static String str(Map<String, Object> body, String key) {
        Object v = body == null ? null : body.get(key);
        return v == null ? null : String.valueOf(v);
    }

    @GetMapping("/info")
    public ResponseEntity<Map<String, Object>> info(@RequestHeader(value = "X-Session-Id", required = false) String sid,
                                                    @RequestParam(value = "refresh", defaultValue = "false") boolean refresh) {
        return handle(sid, u -> vault.info(refresh));
    }

    @PutMapping("/location")
    public ResponseEntity<Map<String, Object>> location(@RequestHeader(value = "X-Session-Id", required = false) String sid,
                                                        @RequestBody Map<String, Object> body) {
        return handle(sid, u -> vault.setLocation(str(body, "path"), Boolean.TRUE.equals(body.get("confirmed"))));
    }

    @GetMapping("/tree")
    public ResponseEntity<Map<String, Object>> tree(@RequestHeader(value = "X-Session-Id", required = false) String sid) {
        return handle(sid, u -> vault.tree());
    }

    @GetMapping("/note")
    public ResponseEntity<Map<String, Object>> read(@RequestHeader(value = "X-Session-Id", required = false) String sid,
                                                    @RequestParam("path") String path) {
        return handle(sid, u -> vault.read(path));
    }

    @PutMapping("/note")
    public ResponseEntity<Map<String, Object>> write(@RequestHeader(value = "X-Session-Id", required = false) String sid,
                                                     @RequestBody Map<String, Object> body) {
        return handle(sid, u -> {
            return Map.of("revision", vault.write(str(body, "path"), str(body, "content"), str(body, "expectedRevision")));
        });
    }

    @PostMapping("/create")
    public ResponseEntity<Map<String, Object>> create(@RequestHeader(value = "X-Session-Id", required = false) String sid,
                                                      @RequestBody Map<String, Object> body) {
        return handle(sid, u -> vault.create(str(body, "path"), str(body, "content"), Boolean.TRUE.equals(body.get("dir"))));
    }

    @PostMapping("/rename")
    public ResponseEntity<Map<String, Object>> rename(@RequestHeader(value = "X-Session-Id", required = false) String sid,
                                                      @RequestBody Map<String, Object> body) {
        return handle(sid, u -> vault.rename(str(body, "from"), str(body, "to"),
                !Boolean.FALSE.equals(body.get("updateLinks"))));
    }

    @PostMapping("/delete")
    public ResponseEntity<Map<String, Object>> delete(@RequestHeader(value = "X-Session-Id", required = false) String sid,
                                                      @RequestBody Map<String, Object> body) {
        return handle(sid, u -> Map.of("trashedTo", vault.delete(str(body, "path"))));
    }

    @GetMapping("/backlinks")
    public ResponseEntity<Map<String, Object>> backlinks(@RequestHeader(value = "X-Session-Id", required = false) String sid,
                                                         @RequestParam("path") String path) {
        return handle(sid, u -> vault.backlinks(path));
    }

    @GetMapping("/unresolved")
    public ResponseEntity<Map<String, Object>> unresolved(@RequestHeader(value = "X-Session-Id", required = false) String sid) {
        return handle(sid, u -> vault.unresolved());
    }

    @GetMapping("/tags")
    public ResponseEntity<Map<String, Object>> tags(@RequestHeader(value = "X-Session-Id", required = false) String sid) {
        return handle(sid, u -> vault.tags());
    }

    @GetMapping("/resolve")
    public ResponseEntity<Map<String, Object>> resolve(@RequestHeader(value = "X-Session-Id", required = false) String sid,
                                                       @RequestParam("target") String target,
                                                       @RequestParam(value = "from", required = false) String from) {
        return handle(sid, u -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("path", vault.resolve(target, from));
            return m;
        });
    }

    @GetMapping("/suggest")
    public ResponseEntity<Map<String, Object>> suggest(@RequestHeader(value = "X-Session-Id", required = false) String sid,
                                                       @RequestParam(value = "q", defaultValue = "") String q,
                                                       @RequestParam(value = "limit", defaultValue = "20") int limit) {
        return handle(sid, u -> vault.suggest(q, limit));
    }

    @GetMapping("/search")
    public ResponseEntity<Map<String, Object>> search(@RequestHeader(value = "X-Session-Id", required = false) String sid,
                                                      @RequestParam(value = "q", defaultValue = "") String q,
                                                      @RequestParam(value = "limit", defaultValue = "50") int limit) {
        return handle(sid, u -> vault.search(q, limit));
    }

    /** 「存入 vault」：AI 回答等现成 Markdown。重名自动加序号，返回实际路径。 */
    @PostMapping("/save")
    public ResponseEntity<Map<String, Object>> save(@RequestHeader(value = "X-Session-Id", required = false) String sid,
                                                    @RequestBody Map<String, Object> body) {
        return handle(sid, u -> vault.createUnique(str(body, "folder"), str(body, "name"), str(body, "markdown")));
    }

    /** 「存入 vault」：项目里的文档，转成 Markdown 后存入。需对该文件有读权限。 */
    @PostMapping("/import-file")
    public ResponseEntity<Map<String, Object>> importFile(@RequestHeader(value = "X-Session-Id", required = false) String sid,
                                                          @RequestBody Map<String, Object> body) {
        return handle(sid, u -> {
            Long fileId = parseLong(str(body, "fileId"));
            ProjectFile file = files.findById(fileId).orElse(null);
            if (file == null || !fileAccess.canRead(file, u)) {
                throw new VaultService.VaultException("forbidden", LangText.of("无权读取该文件", "No access to this file"));
            }
            // dev-board#2084: 知识库会被搭进客户问答助手（案件库），AI 助手文件不许存进去。
            if (com.checkba.service.AiAssistantFiles.contains(file, files)) {
                throw new VaultService.VaultException("forbidden", com.checkba.service.AiAssistantFiles.refusal());
            }
            String markdown = converter.toMarkdown(file);
            return vault.createUnique(str(body, "folder"), str(body, "name"), markdown);
        });
    }

    // ---------------------------------------------------------------- 首次引导（dev-board#2007）

    /** 浏览资料文件夹：可整理的文件、按类型计数、不能整理的及原因、AI 费用估算。只读。 */
    @PostMapping("/onboarding/scan")
    public ResponseEntity<Map<String, Object>> onboardingScan(@RequestHeader(value = "X-Session-Id", required = false) String sid,
                                                              @RequestBody Map<String, Object> body) {
        return handle(sid, u -> onboarding.scan(str(body, "path")));
    }

    @PostMapping("/onboarding/start")
    public ResponseEntity<Map<String, Object>> onboardingStart(@RequestHeader(value = "X-Session-Id", required = false) String sid,
                                                               @RequestBody Map<String, Object> body) {
        return handle(sid, u -> onboarding.start(u, str(body, "path")));
    }

    @PostMapping("/onboarding/resume")
    public ResponseEntity<Map<String, Object>> onboardingResume(@RequestHeader(value = "X-Session-Id", required = false) String sid) {
        return handle(sid, u -> onboarding.resume(u));
    }

    @PostMapping("/onboarding/pause")
    public ResponseEntity<Map<String, Object>> onboardingPause(@RequestHeader(value = "X-Session-Id", required = false) String sid) {
        return handle(sid, u -> onboarding.pause());
    }

    @GetMapping("/onboarding/status")
    public ResponseEntity<Map<String, Object>> onboardingStatus(@RequestHeader(value = "X-Session-Id", required = false) String sid) {
        return handle(sid, u -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("job", onboarding.status());
            return m;
        });
    }

    @PostMapping("/onboarding/dismiss")
    public ResponseEntity<Map<String, Object>> onboardingDismiss(@RequestHeader(value = "X-Session-Id", required = false) String sid) {
        return handle(sid, u -> {
            onboarding.dismiss();
            return Map.of("dismissed", true);
        });
    }

    // ---------------------------------------------------------------- 团队同步（A2）

    @GetMapping("/sync/status")
    public ResponseEntity<Map<String, Object>> syncStatus(@RequestHeader(value = "X-Session-Id", required = false) String sid) {
        return handle(sid, u -> sync.status());
    }

    @PostMapping("/sync/now")
    public ResponseEntity<Map<String, Object>> syncNow(@RequestHeader(value = "X-Session-Id", required = false) String sid) {
        return handle(sid, u -> sync.syncNow());
    }

    @PostMapping("/sync/pause")
    public ResponseEntity<Map<String, Object>> syncPause(@RequestHeader(value = "X-Session-Id", required = false) String sid,
                                                         @RequestBody Map<String, Object> body) {
        return handle(sid, u -> sync.setPaused(Boolean.TRUE.equals(body.get("paused"))));
    }

    @GetMapping("/sync/history")
    public ResponseEntity<Map<String, Object>> history(@RequestHeader(value = "X-Session-Id", required = false) String sid,
                                                       @RequestParam("path") String path,
                                                       @RequestParam(value = "before", required = false) String before,
                                                       @RequestParam(value = "limit", defaultValue = "50") int limit) {
        return handle(sid, u -> sync.history(path, before == null || before.isBlank() ? null : parseLong(before), limit));
    }

    @PostMapping("/sync/revert")
    public ResponseEntity<Map<String, Object>> revert(@RequestHeader(value = "X-Session-Id", required = false) String sid,
                                                      @RequestBody Map<String, Object> body) {
        return handle(sid, u -> sync.revert(str(body, "path"), parseLong(str(body, "revision"))));
    }

    /** 管理员锁定/解锁文件夹（服务器按角色裁决，非管理员回 403）。 */
    @PostMapping("/sync/lock")
    public ResponseEntity<Map<String, Object>> lockFolder(@RequestHeader(value = "X-Session-Id", required = false) String sid,
                                                          @RequestBody Map<String, Object> body) {
        return handle(sid, u -> sync.lockFolder(str(body, "folder"), !Boolean.FALSE.equals(body.get("locked"))));
    }

    /** 附件原始字节（图片嵌入预览）。 */
    @GetMapping("/raw")
    public ResponseEntity<?> raw(@RequestHeader(value = "X-Session-Id", required = false) String sid,
                                 @RequestParam("path") String path) {
        ResponseEntity<Map<String, Object>> r = handle(sid, u -> vault.raw(path));
        if (r.getStatusCode() != HttpStatus.OK) return r;
        Path file = (Path) r.getBody().get("data");
        MediaType type = MediaTypeFactory.getMediaType(file.getFileName().toString())
                .orElse(MediaType.APPLICATION_OCTET_STREAM);
        return ResponseEntity.ok()
                .contentType(type)
                .header("X-Content-Type-Options", "nosniff")
                .header("Content-Security-Policy", "sandbox")
                .body(new FileSystemResource(file));
    }

    @GetMapping(value = "/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> events(@RequestHeader(value = "X-Session-Id", required = false) String sid) {
        if (!localMode) return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        if (AuthController.getUserIdFromSession(sid) == null) return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "no-cache, no-store")
                .header("X-Accel-Buffering", "no")
                .body(events.connect());
    }
}
