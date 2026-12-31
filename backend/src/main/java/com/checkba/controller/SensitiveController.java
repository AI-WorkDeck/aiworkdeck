// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.model.SensitiveType;
import com.checkba.model.entity.ProjectFile;
import com.checkba.service.*;
import com.checkba.service.sensitive.SensitiveMapping;
import com.checkba.service.sensitive.SensitiveRecoveryKit;
import com.checkba.storage.StorageServiceFactory;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.File;
import java.nio.file.*;
import java.util.*;

@RestController
@RequestMapping("/api/sensitive")
@RequiredArgsConstructor
@Slf4j
public class SensitiveController {
    private final SensitiveService sensitiveService;
    private final StorageServiceFactory storageServiceFactory;
    private final ProjectFileService projectFileService;
    private final ProjectMemberService projectMemberService;
    private final ProjectFileAccessService fileAccess;
    private com.checkba.repository.ProjectRepository projectRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setProjectRepository(com.checkba.repository.ProjectRepository projectRepository) {
        this.projectRepository = projectRepository;
    }

    private org.springframework.transaction.PlatformTransactionManager transactionManager;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setTransactionManager(org.springframework.transaction.PlatformTransactionManager transactionManager) {
        this.transactionManager = transactionManager;
    }

    /**
     * 占住路径、定名落盘、登记（含「不给 AI 看」）放在同一个事务里（dev-board#3044）：文件夹对账在提交之前不会把刚写好的
     * 文件另外登记成没有标记的行；登记不成，写好的文件一并删掉。
     */
    private <T> T together(java.util.concurrent.Callable<T> body) throws Exception {
        if (transactionManager == null) return body.call();
        var status = transactionManager.getTransaction(null);
        T result;
        try {
            result = body.call();
        } catch (Exception | Error e) {
            transactionManager.rollback(status);
            throw e;
        }
        transactionManager.commit(status);
        return result;
    }

    /** 回滚连登记一起撤；没有事务时登记已经落库，要自己删。 */
    private void unregister(Exception failure, ProjectFile saved, Long userId) {
        if (transactionManager == null) cleanup(failure, () -> projectFileService.permDelete(saved.getId(), userId));
    }

    /** 事务回滚后删掉写好的文件；排在释放路径占用之前，不会误删之后别人写到同一位置的文件。 */
    private void onRollback(Cleanup cleanup) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) return;
        org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                new org.springframework.transaction.support.TransactionSynchronization() {
                    @Override public int getOrder() { return LOWEST_PRECEDENCE - 1; }
                    @Override public void afterCompletion(int status) {
                        if (status == STATUS_COMMITTED) return;
                        try {
                            cleanup.run();
                        } catch (Exception e) {
                            log.error("Sensitive output could not be removed after rollback: {}", e.getClass().getSimpleName());
                        }
                    }
                });
    }

    public record Request(Long fileId, List<String> strategies, String mode, @com.fasterxml.jackson.annotation.JsonAlias("customWords") List<String> customTerms,
                          List<String> excludedTerms, String password, String recoveryKit) {
        SensitiveService.Options options() {
            return new SensitiveService.Options(strategies, mode, customTerms, excludedTerms, password);
        }
    }

    /** Panel-only mapping list (dev-board#1897). Never registered as a host service: originals must not reach a model. */
    public record MergeOp(String keep, List<String> absorb) {}
    /**
     * save: {@code add} terms, {@code merge} entries (future rounds only; every token keeps restoring to
     * its own text), {@code newPassword} re-encrypts (needs the current password), {@code reset} stops
     * using the current mapping so the next round starts a new one ("lost password"; no password needed).
     */
    public record MappingRequest(Long fileId, String password, List<String> add, List<MergeOp> merge,
                                 String newPassword, Boolean reset) {}

    /** One read-modify-write of a project's mapping at a time (redaction rounds and list edits). */
    private static final java.util.concurrent.ConcurrentHashMap<Long, Object> MAPPING_LOCKS = new java.util.concurrent.ConcurrentHashMap<>();
    private record LoadedMapping(ProjectFile file, SensitiveMapping mapping) {}

    @GetMapping("/options")
    public ResponseEntity<List<Map<String, String>>> getSensitiveOptions() {
        List<Map<String, String>> options = new ArrayList<>();
        for (SensitiveType type : SensitiveType.autoDetectTypes()) {
            options.add(Map.of("value", type.getCode(), "label", type.getLocalizedLabel(),
                    "example", type.getExample(), "description", type.getLocalizedDescription()));
        }
        return ResponseEntity.ok(options);
    }

    @PostMapping("/preview")
    public ResponseEntity<?> preview(@RequestBody Request request,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return execute(request, sessionId, "preview");
    }

    @PostMapping("/desensitize")
    public ResponseEntity<?> desensitizeFile(@RequestBody Request request,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return execute(request, sessionId, "desensitize");
    }

    @PostMapping("/restore")
    public ResponseEntity<?> restore(@RequestBody Request request,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return execute(request, sessionId, "restore");
    }

    @PostMapping("/recovery")
    public ResponseEntity<?> recovery(@RequestBody Request request,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return execute(request, sessionId, "recovery");
    }

    /** Without a password: whether the project has a mapping. With one: its entries (originals, local panel only). */
    @PostMapping("/mapping")
    public ResponseEntity<?> mapping(@RequestBody MappingRequest request,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return mappingAs(request, AuthController.getUserIdFromSession(sessionId), false);
    }

    /** Replace the entry list (edit originals, merge duplicates, add terms); creates the mapping if absent. */
    @PostMapping("/mapping/save")
    public ResponseEntity<?> saveMapping(@RequestBody MappingRequest request,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return mappingAs(request, AuthController.getUserIdFromSession(sessionId), true);
    }

    ResponseEntity<?> mappingAs(MappingRequest request, Long userId, boolean save) {
        if (userId == null) return response(401, Map.of("error", "Unauthorized"));
        if (request.fileId() == null) return response(400, Map.of("error", "fileId is required"));
        try {
            ProjectFile anchor = projectFileService.getFile(request.fileId());
            fileAccess.requireRead(anchor, userId);
            Long projectId = anchor.getProjectId();
            if (!projectMemberService.hasReadPermission(projectId, userId)
                    || (save && !projectMemberService.hasWritePermission(projectId, userId))) {
                return response(403, Map.of("error", LangText.of("无权读取或修改本项目的脱敏映射表", "No permission to read or change this project's mapping list")));
            }
            synchronized (MAPPING_LOCKS.computeIfAbsent(projectId, k -> new Object())) {
                ProjectFile file = findMapping(projectId, userId);
                if (save && Boolean.TRUE.equals(request.reset())) {
                    // The old file stays (its tokens restore with its old password via per-file kits
                    // or if the password turns up); it just stops being this project's mapping.
                    if (file != null) projectFileService.markSensitiveMapping(file, false);
                    return response(200, Map.of("exists", false, "reset", true));
                }
                if (!save && (request.password() == null || request.password().isEmpty())) {
                    return response(200, file == null ? Map.of("exists", false) : Map.of("exists", true, "name", file.getName()));
                }
                SensitiveRecoveryKit.validatePassword(request.password());
                Map<String, Object> body = new LinkedHashMap<>();
                SensitiveMapping mapping;
                if (file != null) mapping = SensitiveMapping.decrypt(readText(file, userId), request.password());
                else if (!save) return response(200, Map.of("exists", false));
                else mapping = createMapping(projectId, request.password(), userId, body);
                if (save) {
                    if (request.add() != null) {
                        if (request.add().size() > 500) throw new IllegalArgumentException(LangText.of("词表最多500项", "Up to 500 terms allowed"));
                        for (String term : request.add()) mapping.addTerm(term);
                    }
                    if (request.merge() != null) for (MergeOp op : request.merge()) {
                        if (op == null) throw new IllegalArgumentException(LangText.of("请求无效", "Invalid request"));
                        mapping.merge(op.keep(), op.absorb());
                    }
                    String password = request.password();
                    if (request.newPassword() != null && !request.newPassword().isEmpty()) {
                        SensitiveRecoveryKit.validatePassword(request.newPassword());
                        password = request.newPassword();
                        body.put("passwordChanged", true);
                    }
                    file = writeMapping(anchor, file, mapping, password, userId);
                }
                body.put("exists", true);
                body.put("name", file.getName());
                body.put("entries", mapping.entries);
                return response(200, body);
            }
        } catch (ProjectFileAccessService.FileAccessDeniedException e) {
            return response(403, Map.of("error", e.getMessage()));
        } catch (IllegalArgumentException e) {
            return response(400, Map.of("error", e.getMessage() == null ? LangText.of("请求无效", "Invalid request") : e.getMessage()));
        } catch (Exception e) {
            log.warn("Sensitive mapping operation failed: fileId={}, exception={}", request.fileId(), e.getClass().getSimpleName());
            return response(500, Map.of("error", LangText.of("映射表处理失败", "Failed to process the mapping list")));
        }
    }

    /**
     * The project's mapping file: the oldest readable, non-deleted file the server registered as the
     * mapping (flag set on creation). Content is never trusted on its own: a planted file carrying the
     * envelope prefix is not the mapping (CEO review #1880 item 7).
     */
    private ProjectFile findMapping(Long projectId, Long userId) throws Exception {
        var storage = storageServiceFactory.getStorageService();
        for (ProjectFile candidate : projectFileService.getFileTree(projectId).stream()
                .filter(f -> Boolean.TRUE.equals(f.getSensitiveMapping()) && !Boolean.TRUE.equals(f.getIsDeleted())
                        && !Boolean.TRUE.equals(f.getIsFolder()) && SensitiveRecoveryKit.isRecoveryFile(f.getName()))
                .sorted(Comparator.comparing(ProjectFile::getId)).toList()) {
            if (!fileAccess.canRead(candidate, userId) || !storage.exists(candidate.getFilePath())) continue;
            try (var stream = storage.load(candidate.getFilePath()).getInputStream()) {
                byte[] head = stream.readNBytes(SensitiveMapping.PREFIX.length());
                if (SensitiveMapping.PREFIX.equals(new String(head, java.nio.charset.StandardCharsets.US_ASCII))) return candidate;
            }
        }
        return null;
    }

    private LoadedMapping loadMapping(Long projectId, String password, Long userId) throws Exception {
        ProjectFile file = findMapping(projectId, userId);
        return file == null ? null : new LoadedMapping(file, SensitiveMapping.decrypt(readText(file, userId), password));
    }

    /**
     * New mapping. Earlier rounds' per-file kits that open with the same password are folded in, so
     * their originals keep their codes and their documents restore from the mapping too.
     */
    private SensitiveMapping createMapping(Long projectId, String password, Long userId, Map<String, Object> report) throws Exception {
        SensitiveMapping mapping = SensitiveMapping.create();
        int imported = 0, skipped = 0;
        for (ProjectFile kit : projectFileService.getFileTree(projectId)) {
            if (Boolean.TRUE.equals(kit.getIsDeleted()) || Boolean.TRUE.equals(kit.getIsFolder())
                    || !SensitiveRecoveryKit.isRecoveryFile(kit.getName()) || !fileAccess.canRead(kit, userId)) continue;
            String content;
            try { content = readText(kit, userId); } catch (Exception e) { continue; }
            if (!content.startsWith("AWD-RECOVERY-1:")) continue;
            try {
                mapping.importKit(SensitiveRecoveryKit.decrypt(content, password));
                imported++;
            } catch (IllegalArgumentException e) {
                skipped++;
            }
        }
        report.put("importedKits", imported);
        report.put("skippedKits", skipped);
        return mapping;
    }

    /** Overwrites the existing mapping file, or creates one next to {@code anchor} (same naming/storage path as outputs). */
    private ProjectFile writeMapping(ProjectFile anchor, ProjectFile existing, SensitiveMapping mapping, String password, Long userId) throws Exception {
        String content = mapping.encrypt(password);
        if (existing != null) return projectFileService.overwriteTextContent(existing.getProjectId(), existing.getId(), content, userId);
        Path folder = storageServiceFactory.getStorageService().load(anchor.getFilePath()).getFile().toPath().toAbsolutePath().getParent();
        // 点号开头：处理到一半时文件夹对账不登记它
        Path temp = Files.createTempFile(folder, ".[mapping]-", ".awd-recovery");
        Files.writeString(temp, content, java.nio.charset.StandardCharsets.UTF_8);
        return together(() -> registerMapping(anchor, temp, userId));
    }

    private ProjectFile registerMapping(ProjectFile anchor, Path temp, Long userId) throws Exception {
        Path named;
        try {
            named = rename(anchor, temp, LangText.of("脱敏映射表（勿删）", "De-identification mapping (do not delete)") + ".awd-recovery");
        } catch (Exception e) {
            cleanup(e, () -> Files.deleteIfExists(temp));
            throw e;
        }
        ProjectFile saved;
        try {
            saved = register(anchor, named, userId, false);
        } catch (Exception e) {
            cleanup(e, () -> Files.deleteIfExists(named));
            throw e;
        }
        try {
            projectFileService.markSensitiveMapping(saved, true);
        } catch (Exception e) {
            unregister(e, saved, userId);
            throw e;
        }
        return saved;
    }

    private ResponseEntity<?> execute(Request request, String sessionId, String action) {
        return executeAs(request, AuthController.getUserIdFromSession(sessionId), action);
    }

    /** 与 HTTP 端点同一条路径（含读/写权限闸），供宿主服务表（HostServiceRegistry）以已鉴权的用户身份调用。 */
    public ResponseEntity<?> executeAs(Request request, Long userId, String action) {
        if (userId == null) return response(401, Map.of("error", "Unauthorized"));
        if (request.fileId() == null) return response(400, Map.of("error", "fileId is required"));
        try {
            ProjectFile source = projectFileService.getFile(request.fileId());
            fileAccess.requireRead(source, userId);
            if (!projectMemberService.hasReadPermission(source.getProjectId(), userId)
                    || (!Set.of("preview", "recovery").contains(action) && !projectMemberService.hasWritePermission(source.getProjectId(), userId))) {
                return response(403, Map.of("error", LangText.of("无权读取文件或在该项目生成文件", "No permission to read the file or create files in this project")));
            }
            if (action.equals("recovery")) {
                ProjectFile kit = findRecovery(source);
                boolean projectMapping = findMapping(source.getProjectId(), userId) != null;
                if (kit == null) return response(200, Map.of("recoveryKit", "", "name", "", "projectMapping", projectMapping));
                String content = readRecovery(kit, userId);
                return response(200, Map.of("recoveryKit", content, "name", content.isEmpty() ? "" : kit.getName(), "projectMapping", projectMapping));
            }
            File file = storageServiceFactory.getStorageService().load(source.getFilePath()).getFile();
            // Mapping terms apply in every mode (CEO review #1880 item 5). Outside a token round the mapping
            // is read-only and needs its password; without one the response says the terms were not applied.
            boolean tokenRound = !action.equals("restore") && !action.equals("preview") && "TOKEN".equals(request.options().mode());
            List<String> extraWarnings = new ArrayList<>();
            boolean mappingTermsNotApplied = false;
            SensitiveMapping readOnly = null;
            if (!action.equals("restore") && !tokenRound) {
                if (request.password() != null && !request.password().isEmpty()) {
                    LoadedMapping loaded = loadMapping(source.getProjectId(), request.password(), userId);
                    if (loaded != null) readOnly = loaded.mapping();
                } else if (findMapping(source.getProjectId(), userId) != null) {
                    // Decision (CEO re-review #1880): terms stay only inside the encrypted mapping; a
                    // password-less round (incl. the AI tool) reports it instead of reading them.
                    mappingTermsNotApplied = true;
                    extraWarnings.add(LangText.of("本项目有脱敏映射表，但未输入映射表密码：其中登记的词条本次未套用，请核查预览。",
                            "This project has a mapping list, but no mapping password was entered: its terms were not applied this time. Check the preview."));
                }
            }
            if (action.equals("preview")) {
                var preview = sensitiveService.previewFile(file.getAbsolutePath(), request.options(), readOnly);
                List<String> warnings = new ArrayList<>(extraWarnings);
                warnings.addAll(preview.warnings());
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("text", preview.text());
                body.put("counts", preview.counts());
                body.put("suspects", preview.suspects());
                body.put("warnings", warnings);
                body.put("suspectItems", preview.suspectItems());
                if (mappingTermsNotApplied) body.put("mappingTermsNotApplied", true);
                return response(200, body);
            }
            SensitiveService.Result result;
            List<String> containerNames = action.equals("restore") ? List.of() : containerNamesOf(source);
            if (action.equals("restore")) {
                result = sensitiveService.restoreFile(file.getAbsolutePath(), recoveryForRestore(source, request, userId), source.getName());
            } else if ("TOKEN".equals(request.options().mode())) {
                // Reversible rounds share the project's mapping (dev-board#1897). The mapping is saved
                // before the outputs are registered: a code handed out must never be handed out again.
                synchronized (MAPPING_LOCKS.computeIfAbsent(source.getProjectId(), k -> new Object())) {
                    SensitiveRecoveryKit.validatePassword(request.password());
                    LoadedMapping loaded = loadMapping(source.getProjectId(), request.password(), userId);
                    SensitiveMapping mapping = loaded != null ? loaded.mapping()
                            : createMapping(source.getProjectId(), request.password(), userId, new HashMap<>());
                    int before = mapping.entries.size();
                    SensitiveService.Result processed = sensitiveService.processFile(file.getAbsolutePath(), request.options(), source.getName(), mapping, containerNames);
                    if (loaded == null || mapping.entries.size() != before) {
                        try {
                            writeMapping(source, loaded == null ? null : loaded.file(), mapping, request.password(), userId);
                        } catch (Exception e) {
                            cleanup(e, () -> Files.deleteIfExists(Path.of(processed.path())));
                            throw e;
                        }
                    }
                    result = processed;
                }
            } else {
                result = sensitiveService.processFile(file.getAbsolutePath(), request.options(), source.getName(), readOnly, containerNames);
            }
            ProjectFile saved = together(() -> registerOutput(source, result, userId, action.equals("restore")));
            // Preserve the original endpoint contract for clients which do not yet send a mode.
            if (action.equals("desensitize") && request.mode() == null) return response(200, saved);
            List<String> warnings = new ArrayList<>(extraWarnings);
            warnings.addAll(result.warnings());
            Map<String, Object> body = new LinkedHashMap<>(Map.of("file", saved, "recoveryKit", result.recoveryKit(),
                    "counts", result.counts(), "suspects", result.suspects(), "warnings", warnings,
                    "unresolved", result.unresolved()));
            if (mappingTermsNotApplied) body.put("mappingTermsNotApplied", true);
            if (!result.exposedNames().isEmpty()) body.put("exposedNames", result.exposedNames());
            return response(200, body);
        } catch (ProjectFileAccessService.FileAccessDeniedException e) {
            return response(403, Map.of("error", e.getMessage()));
        } catch (IllegalArgumentException e) {
            return response(400, Map.of("error", e.getMessage() == null ? LangText.of("请求无效", "Invalid request") : e.getMessage()));
        } catch (Exception e) {
            // Paths, original words, passwords and mapping content must not reach diagnostic logs.
            log.warn("Sensitive operation failed: action={}, fileId={}, exception={}", action, request.fileId(), e.getClass().getSimpleName());
            return response(500, Map.of("error", LangText.of("文件处理失败，请检查文件格式、编码或是否加密", "Failed to process file. Please check file format, encoding, or encryption status.")));
        }
    }

    /** 结果（和恢复材料）定名、落盘、登记。 */
    private ProjectFile registerOutput(ProjectFile source, SensitiveService.Result result, Long userId, boolean aiBlocked) throws Exception {
        ProjectFile saved = null;
        Path neutral = Path.of(result.path()), renamed;
        try {
            renamed = rename(source, neutral, result.name());
        } catch (Exception e) {
            cleanup(e, () -> Files.deleteIfExists(neutral));
            throw e;
        }
        Path output = renamed;
        Path kitPath = output.resolveSibling(output.getFileName() + ".awd-recovery");
        ProjectFile recoveryFile = null;
        boolean kitCreated = false;
        try {
            if (!result.recoveryKit().isEmpty()) {
                Files.writeString(kitPath, result.recoveryKit(), java.nio.charset.StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE_NEW);
                kitCreated = true;
                onRollback(() -> Files.deleteIfExists(kitPath));
                recoveryFile = register(source, kitPath, userId, false);
            }
            saved = register(source, output, userId, aiBlocked);
            if (recoveryFile != null) projectFileService.linkSensitiveRecovery(saved, recoveryFile);
        } catch (Exception e) {
            cleanup(e, () -> Files.deleteIfExists(output));
            ProjectFile documentToRemove = saved, recoveryToRemove = recoveryFile;
            if (documentToRemove != null) unregister(e, documentToRemove, userId);
            if (recoveryToRemove != null) unregister(e, recoveryToRemove, userId);
            if (kitCreated) cleanup(e, () -> Files.deleteIfExists(kitPath));
            throw e;
        }
        return saved;
    }

    /**
     * 中性临时文件改成建议名（dev-board#1713 #98）。同一文件夹已有同名项（含回收站、磁盘残留）
     * 或其恢复材料名被占用时加「 (n)」序号，与项目文件的重名规则一致。
     */
    private Path rename(ProjectFile source, Path output, String desired) throws Exception {
        if (desired == null || desired.isBlank()) return output;
        int dot = desired.lastIndexOf('.');
        String stem = dot > 0 ? desired.substring(0, dot) : desired, ext = dot > 0 ? desired.substring(dot) : "";
        var storage = storageServiceFactory.getStorageService();
        for (int i = 0; i <= 1000; i++) {
            String candidate = i == 0 ? desired : stem + " (" + i + ")" + ext;
            String kit = candidate + ".awd-recovery";
            Path target = output.resolveSibling(candidate);
            if (Files.exists(target) || Files.exists(output.resolveSibling(kit))
                    || storage.exists(relativePath(source, candidate)) || storage.exists(relativePath(source, kit))
                    || projectFileService.isNameTaken(source.getProjectId(), source.getParentId(), candidate)
                    || projectFileService.isNameTaken(source.getProjectId(), source.getParentId(), kit)) continue;
            projectFileService.reserveNewPath(relativePath(source, candidate));
            projectFileService.reserveNewPath(relativePath(source, kit));
            if (Files.exists(target) || Files.exists(output.resolveSibling(kit))) continue; // taken while waiting for the path
            try {
                Files.move(output, target);
                onRollback(() -> Files.deleteIfExists(target));
                return target;
            } catch (FileAlreadyExistsException ignored) {
                // Another request took this name between the check and the move.
            }
        }
        throw new IllegalArgumentException(LangText.of("该文件夹下同名文件过多，请手动改名", "Too many files with this name in this folder; please rename manually"));
    }

    /** Matter name and ancestor folder names for this file, checked in memory against replaced terms (dev-board#2801). */
    private List<String> containerNamesOf(ProjectFile source) {
        List<String> names = new ArrayList<>();
        if (projectRepository != null && source.getProjectId() != null) {
            projectRepository.findById(source.getProjectId()).map(com.checkba.model.entity.Project::getName)
                    .filter(n -> n != null && !n.isBlank()).ifPresent(names::add);
        }
        Set<Long> seen = new HashSet<>();
        Long parentId = source.getParentId();
        while (parentId != null && seen.add(parentId) && seen.size() <= 32) {
            try {
                ProjectFile folder = projectFileService.getFile(parentId);
                if (folder == null) break;
                if (folder.getName() != null && !folder.getName().isBlank()) names.add(folder.getName());
                parentId = folder.getParentId();
            } catch (RuntimeException missing) {
                break;
            }
        }
        return names;
    }

    private static String relativePath(ProjectFile source, String name) {
        Path parent = source.getExternalPath() == null || source.getExternalPath().isBlank()
                ? Path.of(source.getFilePath()).getParent() : Path.of("projects", source.getProjectId().toString());
        return (parent == null ? Path.of(name) : parent.resolve(name)).toString().replace('\\', '/');
    }

    private ProjectFile register(ProjectFile source, Path output, Long userId, boolean aiBlocked) throws Exception {
        String name = output.getFileName().toString();
        String relative = relativePath(source, name);
        var storage = storageServiceFactory.getStorageService();
        // Processing may use an external/local temporary file. Registration alone only creates a template.
        boolean alreadyStored = storage.exists(relative);
        if (alreadyStored && !Files.isSameFile(output, storage.load(relative).getFile().toPath())) {
            throw new IllegalArgumentException(LangText.of("生成文件已存在，请重试", "The generated file already exists; please retry"));
        }
        String type = cn.hutool.core.io.FileUtil.extName(name);
        String wpsFileId = "project_" + source.getProjectId() + "_doc_" + UUID.randomUUID().toString().replace("-", "");
        ProjectFile saved = aiBlocked
                ? projectFileService.createAiBlockedFile(source.getProjectId(), source.getParentId(), name, type, Files.size(output), relative, wpsFileId, userId)
                : projectFileService.createFile(source.getProjectId(), source.getParentId(), name, type, Files.size(output), relative, wpsFileId, userId);
        if (!alreadyStored) onRollback(() -> storage.delete(saved.getFilePath()));
        try {
            if (!alreadyStored) {
                try (var input = Files.newInputStream(output)) { storage.save(saved.getFilePath(), input); }
                Files.delete(output);
            }
            return saved;
        } catch (Exception e) {
            unregister(e, saved, userId);
            throw e;
        }
    }

    private ProjectFile findRecovery(ProjectFile source) {
        ProjectFile kit;
        if (source.getSensitiveRecoveryFileId() != null) {
            kit = projectFileService.findFile(source.getSensitiveRecoveryFileId()).orElse(null);
        } else if (source.getFilePath().endsWith(".awd-recovery")) {
            kit = source;
        } else {
            String kitPath = source.getFilePath() + ".awd-recovery";
            kit = projectFileService.getFilesByParent(source.getProjectId(), source.getParentId()).stream()
                    .filter(candidate -> kitPath.equals(candidate.getFilePath())).findFirst().orElse(null);
        }
        if (kit == null || Boolean.TRUE.equals(kit.getIsDeleted())) return null;
        if (!Objects.equals(source.getProjectId(), kit.getProjectId()) || Boolean.TRUE.equals(kit.getIsFolder()))
            throw new ProjectFileAccessService.FileAccessDeniedException();
        return kit;
    }

    /**
     * token → original for a restore: the file's own kit (explicit or linked) plus the project mapping,
     * so any round restores, including a counterparty's returned copy with no kit of its own. Edits made
     * in the mapping list win over the older per-file kit. Each source is used only if the password opens it.
     */
    private Map<String, String> recoveryForRestore(ProjectFile source, Request request, Long userId) throws Exception {
        String content = request.recoveryKit();
        if (content == null || content.isBlank()) {
            ProjectFile kit = findRecovery(source);
            content = kit == null ? "" : readRecovery(kit, userId);
        }
        LoadedMapping mapping = null;
        IllegalArgumentException failure = null;
        try {
            mapping = loadMapping(source.getProjectId(), request.password(), userId);
        } catch (IllegalArgumentException e) {
            failure = e;
        }
        if (content.isEmpty() && mapping == null) {
            if (failure != null) throw failure;
            throw new IllegalArgumentException(LangText.of(
                    "该文件没有可用的恢复材料，本项目也没有脱敏映射表，无法复敏；请从原文件重新生成可复敏副本",
                    "No recovery material is available for this file and the project has no mapping list. Generate a new reversible copy from the original."));
        }
        Map<String, String> recovery = new LinkedHashMap<>();
        if (!content.isEmpty()) {
            try {
                recovery.putAll(SensitiveRecoveryKit.decrypt(content, request.password()));
            } catch (IllegalArgumentException e) {
                if (mapping == null) throw e;
            }
        }
        if (mapping != null) recovery.putAll(mapping.mapping().restoreMap());
        return recovery;
    }

    private String readText(ProjectFile file, Long userId) throws Exception {
        fileAccess.requireRead(file, userId);
        try (var stream = storageServiceFactory.getStorageService().load(file.getFilePath()).getInputStream()) {
            byte[] bytes = stream.readNBytes(8_000_001);
            if (bytes.length > 8_000_000) throw new IllegalArgumentException(LangText.of("映射表超过8MB", "The mapping list exceeds 8 MB"));
            return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    private String readRecovery(ProjectFile kit, Long userId) throws Exception {
        fileAccess.requireRead(kit, userId);
        if (!storageServiceFactory.getStorageService().exists(kit.getFilePath())) return "";
        try (var stream = storageServiceFactory.getStorageService().load(kit.getFilePath()).getInputStream()) {
            byte[] bytes = stream.readNBytes(8_000_001);
            String content = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
            if (bytes.length > 8_000_000 || !content.startsWith("AWD-RECOVERY-1:"))
                throw new IllegalArgumentException(LangText.of("恢复材料不可用，无法复敏", "Recovery material is unavailable; the file cannot be restored"));
            return content;
        }
    }

    @FunctionalInterface
    private interface Cleanup { void run() throws Exception; }

    private void cleanup(Exception failure, Cleanup action) {
        try { action.run(); } catch (Exception cleanupFailure) { failure.addSuppressed(cleanupFailure); }
    }

    private ResponseEntity<?> response(int status, Object body) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(body);
    }
}
