// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.LangText;
import com.checkba.service.ai.LocalModelCheck;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.model.entity.Project;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.mobile.ProjectCatalogService;
import com.checkba.service.vault.VaultAiMarks;
import com.checkba.service.vault.VaultAskService;
import com.checkba.service.vault.VaultClientNames;
import com.checkba.service.vault.VaultDocumentConverter;
import com.checkba.service.vault.VaultReview;
import com.checkba.service.vault.VaultReviewService;
import com.checkba.service.vault.VaultEventService;
import com.checkba.service.vault.VaultLocalAiFolders;
import com.checkba.service.vault.VaultOnboardingService;
import com.checkba.service.vault.VaultPaths;
import com.checkba.service.vault.VaultService;
import com.checkba.service.vault.VaultStarterTemplatesService;
import com.checkba.service.vault.sync.VaultSyncApi;
import com.checkba.service.vault.sync.VaultSyncService;
import org.springframework.beans.factory.annotation.Autowired;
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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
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
    private final VaultReviewService review;
    private final VaultAskService asker;
    private final ProjectRepository projects;
    private final VaultStarterTemplatesService starterTemplates;
    private final VaultAiMarks aiMarks;
    private final ProjectCatalogService catalog;

    @Autowired(required = false)
    private VaultLocalAiFolders localAiFolders;
    @Autowired(required = false)
    private LocalModelCheck localModel;

    @Value("${security.local-mode:false}")
    private boolean localMode;

    public VaultController(VaultService vault, VaultEventService events, VaultDocumentConverter converter,
                           ProjectFileRepository files, ProjectFileAccessService fileAccess, VaultSyncService sync,
                           VaultOnboardingService onboarding, VaultReviewService review, VaultAskService asker,
                           ProjectRepository projects, VaultStarterTemplatesService starterTemplates,
                           VaultAiMarks aiMarks, ProjectCatalogService catalog) {
        this.vault = vault;
        this.aiMarks = aiMarks;
        this.catalog = catalog;
        this.events = events;
        this.converter = converter;
        this.files = files;
        this.fileAccess = fileAccess;
        this.sync = sync;
        this.onboarding = onboarding;
        this.review = review;
        this.asker = asker;
        this.projects = projects;
        this.starterTemplates = starterTemplates;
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
                case "forbidden", "self_check" -> HttpStatus.FORBIDDEN;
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

    /** 「存入 vault」：AI 回答等现成 Markdown。重名自动加序号，返回实际路径。存入即为「待核」（dev-board#2472）。 */
    @PostMapping("/save")
    public ResponseEntity<Map<String, Object>> save(@RequestHeader(value = "X-Session-Id", required = false) String sid,
                                                    @RequestBody Map<String, Object> body) {
        return handle(sid, u -> {
            String category = category(body);
            String cleaned = VaultReview.stripLeadingBlankLines(str(body, "markdown"));
            String markdown = VaultReview.withProps(cleaned, review.savedProps(category, null, null, null, null, false));
            return vault.createUnique(folderFor(body, category), str(body, "name"), markdown);
        });
    }

    /**
     * 存入前的预览（dev-board#2472）：来源（项目 / 文件夹 / 文件名）与文件里出现的当事人名称，
     * 对话框据此写「来自：…」并要求存到团队时先替换客户名称。只读。
     */
    @PostMapping("/import-file/preview")
    public ResponseEntity<Map<String, Object>> importPreview(@RequestHeader(value = "X-Session-Id", required = false) String sid,
                                                             @RequestBody Map<String, Object> body) {
        return handle(sid, u -> {
            ProjectFile file = readableFile(body, u);
            String markdown = converter.toMarkdown(file);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("source", sourceLabel(file));
            out.put("fromProject", file.getProjectId() != null);
            List<VaultClientNames.Party> parties = VaultClientNames.detect(markdown, projectNames(file));
            out.put("names", partyNames(parties));
            // 替换后的建议名称：文件名里的客户简称也换掉，免得名称把客户带进团队知识库
            String base = file.getName() == null ? "" : file.getName().replaceFirst("\\.[^.]+$", "");
            out.put("suggestedName", VaultClientNames.replace(base, VaultClientNames.withShortForms(
                    VaultClientNames.withProjectCompanies(parties, projectNames(file))), LangText.isEnglish()));
            out.put("team", review.team());
            return out;
        });
    }

    /**
     * 「存入 vault」：项目里的文档，转成 Markdown 后存入。需对该文件有读权限。
     * replaceNames 时把文件里出现的当事人名称换成〔甲方名称〕等；AI 摘要放在最前面（失败就不带摘要）；
     * 存入即为「待核」，记下存入人与来源（dev-board#2472）。
     */
    @PostMapping("/import-file")
    public ResponseEntity<Map<String, Object>> importFile(@RequestHeader(value = "X-Session-Id", required = false) String sid,
                                                          @RequestBody Map<String, Object> body) {
        return handle(sid, u -> {
            long chosen = vault.selectionNumber(); // 下面按「是不是团队」决定要不要替换客户名称，写入时必须还是同一个知识库
            ProjectFile file = readableFile(body, u);
            String markdown = converter.toMarkdown(file);
            boolean replace = Boolean.TRUE.equals(body.get("replaceNames"));
            List<VaultClientNames.Party> parties = VaultClientNames.detect(markdown, projectNames(file));
            boolean english = LangText.isEnglish();
            // 团队知识库里，来自客户项目且文件里有当事人名称的，必须先替换（GM 2026-12-17：团队库没有「只给自己」）
            if (!replace && review.team().team() && file.getProjectId() != null && !parties.isEmpty()) {
                throw new VaultService.VaultException("names_not_replaced",
                        LangText.of("存到团队前要先替换客户名称", "Replace client names before saving to the team"));
            }
            boolean team = review.team().team();
            VaultClientNames.Scrubbed clean = VaultClientNames.scrub(markdown, str(body, "name"), file.getName(),
                    sourceLabel(file), parties, projectNames(file), team, replace, english);
            String category = category(body);
            String folder = folderFor(body, category);
            String summary = asker.summary(u, clean.markdown(), folder);
            if (clean.replaced() && summary != null) summary = VaultClientNames.replace(summary, clean.bodyParties(), english);
            String summaryLine = summary == null || summary.isBlank() ? null
                    : "> " + LangText.of("**AI 摘要**：", "**AI summary**: ") + summary.replace("\n", " ").replace("\r", " ");
            // 先加属性再把摘要插到 front-matter 之后：源文件是带 front-matter 的 .md 时，摘要不会把它挤进正文
            String content = VaultReview.withProps(clean.markdown(),
                    review.savedProps(category, clean.source(), file.getId(), file.getProjectId(),
                            catalog.ensureFileUid(file), clean.replaced()));
            if (summaryLine != null) content = VaultReview.insertAfterProps(content, summaryLine);
            String finalContent = content;
            return vault.whileSelected(chosen, () -> vault.createUnique(folder, clean.name(), finalContent));
        });
    }

    /** Copies of a file the lawyer has just kept from the AI (dev-board#2801): the certain ones and the ones that look alike. */
    @GetMapping("/copies")
    public ResponseEntity<Map<String, Object>> copies(@RequestHeader(value = "X-Session-Id", required = false) String sid,
                                                      @RequestParam("fileId") Long fileId) {
        return handle(sid, u -> {
            ProjectFile file = files.findById(fileId).orElse(null);
            if (file == null || !fileAccess.canRead(file, u)) {
                throw new VaultService.VaultException("forbidden", LangText.of("无权读取该文件", "No access to this file"));
            }
            return aiMarks.copiesOf(file);
        });
    }

    // ---------------------------------------------------------------- 首页、问知识库、已核（dev-board#2472）

    @GetMapping("/home")
    public ResponseEntity<Map<String, Object>> home(@RequestHeader(value = "X-Session-Id", required = false) String sid) {
        return handle(sid, u -> review.home());
    }

    @GetMapping("/review")
    public ResponseEntity<Map<String, Object>> noteReview(@RequestHeader(value = "X-Session-Id", required = false) String sid,
                                                          @RequestParam("path") String path) {
        return handle(sid, u -> review.meta(path));
    }

    @PostMapping("/review/check")
    public ResponseEntity<Map<String, Object>> markChecked(@RequestHeader(value = "X-Session-Id", required = false) String sid,
                                                           @RequestBody Map<String, Object> body) {
        return handle(sid, u -> review.markChecked(str(body, "path")));
    }

    @PostMapping("/ask")
    public ResponseEntity<Map<String, Object>> ask(@RequestHeader(value = "X-Session-Id", required = false) String sid,
                                                   @RequestBody Map<String, Object> body) {
        return handle(sid, u -> {
            try {
                return asker.ask(u, str(body, "question"));
            } catch (VaultService.VaultException e) {
                throw e;
            } catch (Exception e) {
                // 模型不可用（未登录、额度、网络）：原因原样给界面，问题留在框里可以再问
                throw new VaultService.VaultException("ai_unavailable", e.getMessage() == null ? e.toString() : e.getMessage());
            }
        });
    }

    private ProjectFile readableFile(Map<String, Object> body, Long u) {
        Long fileId = parseLong(str(body, "fileId"));
        ProjectFile file = files.findById(fileId).orElse(null);
        if (file == null || !fileAccess.canRead(file, u)) {
            throw new VaultService.VaultException("forbidden", LangText.of("无权读取该文件", "No access to this file"));
        }
        // dev-board#2084: 知识库会被搭进客户问答助手（案件库），AI 助手文件不许存进去。
        if (com.checkba.service.AiAssistantFiles.contains(file, files)) {
            throw new VaultService.VaultException("forbidden", com.checkba.service.AiAssistantFiles.refusal());
        }
        return file;
    }

    private static String category(Map<String, Object> body) {
        String c = str(body, "category");
        return VaultReview.TEMPLATE.equals(c) || VaultReview.GUIDE.equals(c) || VaultReview.MEMO.equals(c) ? c : null;
    }

    /** 选了分类就放进对应的分类文件夹（按当前界面语言命名）；没选分类沿用旧的 folder 参数。 */
    private static String folderFor(Map<String, Object> body, String category) {
        String f = VaultReview.folderFor(category, LangText.isEnglish());
        return f.isEmpty() ? str(body, "folder") : f;
    }

    /** 「项目名 / 文件夹 / 文件名」。 */
    private String sourceLabel(ProjectFile file) {
        List<String> parts = new ArrayList<>();
        parts.add(file.getName());
        Long parent = file.getParentId();
        for (int i = 0; parent != null && i < 12; i++) {
            ProjectFile p = files.findById(parent).orElse(null);
            if (p == null) break;
            parts.add(0, p.getName());
            parent = p.getParentId();
        }
        if (file.getProjectId() != null) {
            // 助理的隐藏工作区不是案件，它的名字不给人看（dev-board#2588）
            projects.findById(file.getProjectId()).filter(p -> !p.isAssistantWorkspace())
                    .map(Project::getName).ifPresent(n -> parts.add(0, n));
        }
        return String.join(" / ", parts);
    }

    private List<String> projectNames(ProjectFile file) {
        List<String> out = new ArrayList<>();
        if (file.getProjectId() == null) return out;
        projects.findById(file.getProjectId()).ifPresent(p -> {
            if (p.getListedCompanyName() != null) out.add(p.getListedCompanyName());
            if (p.getTargetCompanyName() != null) out.add(p.getTargetCompanyName());
        });
        return out;
    }

    private static List<String> partyNames(List<VaultClientNames.Party> parties) {
        List<String> out = new ArrayList<>();
        for (VaultClientNames.Party p : parties) out.add(p.aliases().isEmpty() ? p.name() : p.name() + "（" + String.join("、", p.aliases()) + "）");
        return out;
    }

    // ---------------------------------------------------------------- 首次引导（dev-board#2007）

    /** 浏览资料文件夹：可整理的文件、按类型计数、不能整理的及原因、AI 费用估算。只读。 */
    @PostMapping("/onboarding/scan")
    public ResponseEntity<Map<String, Object>> onboardingScan(@RequestHeader(value = "X-Session-Id", required = false) String sid,
                                                              @RequestBody Map<String, Object> body) {
        return handle(sid, u -> onboarding.scan(u, str(body, "path")));
    }

    @PostMapping("/onboarding/start")
    public ResponseEntity<Map<String, Object>> onboardingStart(@RequestHeader(value = "X-Session-Id", required = false) String sid,
                                                               @RequestBody Map<String, Object> body) {
        return handle(sid, u -> onboarding.start(u, str(body, "path"), longOrNull(str(body, "destination"))));
    }

    @PostMapping("/onboarding/resume")
    public ResponseEntity<Map<String, Object>> onboardingResume(@RequestHeader(value = "X-Session-Id", required = false) String sid,
                                                                @RequestBody(required = false) Map<String, Object> body) {
        return handle(sid, u -> onboarding.resume(u, longOrNull(str(body, "destination"))));
    }

    private static Long longOrNull(String v) {
        return v == null || v.isBlank() ? null : parseLong(v);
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

    // ---------------------------------------------------------------- 只用本机 AI 的文件夹（dev-board#3009）

    private Map<String, Object> localAi(VaultLocalAiFolders.State state) {
        VaultReviewService.Team team = review.team();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("folders", state.folders());
        out.put("unlisted", state.unlisted());
        out.put("missing", state.missing());
        out.put("unreadable", state.unreadable());
        out.put("team", team.team());
        out.put("canChange", mayChangeLocalAi(team));
        out.put("canRewrite", !state.listDamaged() || mayChangeLocalAi(team)); // only this computer's memory: no one else's business
        return out;
    }

    private static boolean mayChangeLocalAi(VaultReviewService.Team team) {
        return !team.team() || "admin".equals(team.myRole());
    }

    @GetMapping("/local-ai-folders")
    public ResponseEntity<Map<String, Object>> localAiFolders(@RequestHeader(value = "X-Session-Id", required = false) String sid) {
        return handle(sid, u -> localAi(localAiFolders.state()));
    }

    /** {folder, on} closes or opens one folder; {rewrite:true} replaces a list that cannot be read. */
    @PostMapping("/local-ai-folders")
    public ResponseEntity<Map<String, Object>> setLocalAiFolder(@RequestHeader(value = "X-Session-Id", required = false) String sid,
                                                                @RequestBody Map<String, Object> body) {
        return handle(sid, u -> {
            boolean may = mayChangeLocalAi(review.team());
            boolean rewrite = Boolean.TRUE.equals(body.get("rewrite"));
            if (!may && !(rewrite && !localAiFolders.state().listDamaged())) {
                throw new VaultService.VaultException("forbidden",
                        LangText.of("只有团队管理员能更改这项设置", "Only a team administrator can change this setting"));
            }
            if (rewrite) return localAi(localAiFolders.rewrite(may));
            if (!(body.get("on") instanceof Boolean on)) throw new VaultService.VaultException("invalid_request", "on");
            return localAi(localAiFolders.set(str(body, "folder"), on));
        });
    }

    /** What the lawyer still has to do before the AI on this computer can answer. */
    @GetMapping("/local-ai")
    public ResponseEntity<Map<String, Object>> localAiSetup(@RequestHeader(value = "X-Session-Id", required = false) String sid) {
        return handle(sid, u -> Map.of("state", localModel.setup().name().toLowerCase(java.util.Locale.ROOT)));
    }

    // ---------------------------------------------------------------- 内置公开合同模板库（dev-board#2563）

    @GetMapping("/starter-templates")
    public ResponseEntity<Map<String, Object>> starterTemplates(@RequestHeader(value = "X-Session-Id", required = false) String sid) {
        return handle(sid, u -> starterTemplates.catalog());
    }

    @GetMapping("/starter-templates/preview")
    public ResponseEntity<Map<String, Object>> starterTemplatePreview(@RequestHeader(value = "X-Session-Id", required = false) String sid,
                                                                      @RequestParam("id") String id) {
        return handle(sid, u -> starterTemplates.preview(id));
    }

    @PostMapping("/starter-templates/import")
    public ResponseEntity<Map<String, Object>> importStarterTemplates(@RequestHeader(value = "X-Session-Id", required = false) String sid,
                                                                      @RequestBody Map<String, Object> body) {
        return handle(sid, u -> {
            List<String> ids = new ArrayList<>();
            Object raw = body == null ? null : body.get("ids");
            if (raw instanceof List<?> list) {
                for (Object item : list) {
                    if (item != null) ids.add(String.valueOf(item));
                }
            }
            return starterTemplates.importTemplates(ids, str(body, "targetFolder"));
        });
    }

    /** 将 vault 相对路径安全解析为本机绝对路径（经 VaultPaths 校验），供前端直接用内置 Word/PDF 编辑器打开。 */
    @GetMapping("/disk-path")
    public ResponseEntity<Map<String, Object>> diskPath(@RequestHeader(value = "X-Session-Id", required = false) String sid,
                                                        @RequestParam("path") String path) {
        return handle(sid, u -> {
            Path abs = vault.raw(path);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("path", path);
            out.put("absPath", abs.toString());
            return out;
        });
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
