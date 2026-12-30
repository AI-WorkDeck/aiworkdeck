// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.checkba.util.LogSafe;
import com.checkba.model.entity.*;
import com.checkba.repository.*;
import com.checkba.service.ai.AgentInboxService;
import com.checkba.service.ai.AgentOrchestrator;
import com.checkba.service.mobile.CloudStorageQuotaService;
import com.checkba.storage.StorageServiceFactory;
import com.checkba.version.WorkSessionService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.*;
import java.io.*;
import java.security.MessageDigest;
import java.util.*;

/** Copy into a new target folder; originals and their historical references remain intact. */
@Service
@RequiredArgsConstructor
public class ScratchTransferService {
    private final ProjectRepository projects;
    private final ProjectFileRepository files;
    private final ProjectAiMessageRepository messages;
    private final ProjectAiMessageAttachmentRepository attachments;
    private final ProjectFileService fileService;
    private final ProjectMemberService members;
    private final StorageServiceFactory storageFactory;
    private final CloudStorageQuotaService quota;
    private final WorkSessionService workSessions;
    private final AgentInboxService inbox;
    private final AgentOrchestrator orchestrator;
    private final PlatformTransactionManager transactions;

    public record Request(Long sourceProjectId, Long targetProjectId, List<Long> selectedFileIds,
                          List<String> conversationIds) {}
    public record Result(String mode, boolean sourcePreserved, Long sourceProjectId, Long targetProjectId,
                         Long folderId, Map<Long,Long> fileIdMap, Map<String,String> conversationIdMap) {}

    public Result copy(Long userId, Request request) {
        if (userId == null || request == null || request.sourceProjectId() == null || request.targetProjectId() == null
                || request.sourceProjectId().equals(request.targetProjectId())) throw invalid();
        var conversations = new TreeSet<String>();
        if (request.conversationIds() != null) {
            for (String id : request.conversationIds()) {
                if (id == null || id.isBlank() || id.length() > 64) throw invalid();
                conversations.add(id);
            }
        }
        if (conversations.size() > 50 || (request.selectedFileIds() != null && request.selectedFileIds().size() > 500)) throw invalid();
        Result[] result = new Result[1];
        lockConversations(new ArrayList<>(conversations), 0, () -> {
            for (String id : conversations) {
                if (orchestrator.activeRunId(id) != null || inbox.nextPending(id).isPresent())
                    throw new IllegalArgumentException(LangText.of("请等待对话完成后再转存", "Wait for conversations to finish before copying"));
            }
            long first = Math.min(request.sourceProjectId(), request.targetProjectId());
            long second = Math.max(request.sourceProjectId(), request.targetProjectId());
            workSessions.runLocked(first, () -> workSessions.runLocked(second, () ->
                    result[0] = new TransactionTemplate(transactions).execute(status -> copyLocked(userId, request, conversations))));
        });
        return result[0];
    }

    /**
     * 把一份文件复制进另一个项目的根目录（助理写的文件由律师亲手存进案件，dev-board#2588）：原件不动，重名自动编号，
     * 失败时不留半份。能不能读原件、能不能写目标由调用方核对；author 是新文件行的作者，userId 是动手存的人（版本记录署他）。返回新文件。
     */
    public ProjectFile copyToRoot(Long fileId, Long targetProjectId, Long author, Long userId) {
        ProjectFile known = files.findById(fileId).orElseThrow(ScratchTransferService::invalid);
        long first = Math.min(known.getProjectId(), targetProjectId), second = Math.max(known.getProjectId(), targetProjectId);
        ProjectFile[] result = new ProjectFile[1];
        workSessions.runLocked(first, () -> workSessions.runLocked(second, () ->
                result[0] = new TransactionTemplate(transactions).execute(status -> {
                    quota.lockProjectForWrite(targetProjectId);
                    ProjectFile file = files.findById(fileId).orElseThrow(ScratchTransferService::invalid);
                    if (Boolean.TRUE.equals(file.getIsDeleted()) || Boolean.TRUE.equals(file.getIsFolder())) throw invalid();
                    include(fileId, Map.of(fileId, file), new HashSet<>());
                    String root = "projects/" + targetProjectId;
                    var storage = storageFactory.getStorageService();
                    int dot = file.getName().lastIndexOf('.');
                    String base = dot > 0 ? file.getName().substring(0, dot) : file.getName();
                    String ext = dot > 0 ? file.getName().substring(dot) : "";
                    String name = file.getName();
                    for (int n = 2; storage.exists(root + "/" + name)
                            || files.existsByProjectIdAndParentIdAndNameAndIdNot(targetProjectId, null, name, -1L); n++) {
                        if (n > 1000) throw invalid();
                        name = base + " (" + n + ")" + ext;
                    }
                    Integer last = files.maxSortOrder(targetProjectId, null);
                    ProjectFile copied = copyBytes(file, name, targetProjectId, null, root, root, author, removeOnRollback());
                    copied.setSortOrder((last == null ? -1 : last) + 1);
                    quota.requireCurrentProjectUsage(targetProjectId);
                    fileService.signalChange(targetProjectId, userId);
                    return copied;
                })));
        return result[0];
    }

    private void lockConversations(List<String> ids, int at, Runnable action) {
        if (at == ids.size()) { action.run(); return; }
        synchronized (inbox.conversationLock(ids.get(at))) { lockConversations(ids, at + 1, action); }
    }

    private Result copyLocked(Long user, Request request, Set<String> conversationIds) {
        Project source = projects.findById(request.sourceProjectId()).orElseThrow(ScratchTransferService::invalid);
        Project target = projects.findById(request.targetProjectId()).orElseThrow(ScratchTransferService::invalid);
        if (!source.isScratchWorkspace() || !user.equals(source.getUserId()) || !user.equals(target.getUserId())
                || target.isHiddenWorkspace()
                || !members.hasWritePermission(source.getId(), user) || !members.hasWritePermission(target.getId(), user)) throw invalid();
        quota.lockProjectForWrite(target.getId());
        Map<Long,ProjectFile> sourceFiles = new LinkedHashMap<>();
        for (ProjectFile file : files.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(source.getId())) sourceFiles.put(file.getId(), file);
        Set<Long> selected = new LinkedHashSet<>();
        if (request.selectedFileIds() != null) for (Long id : request.selectedFileIds()) include(id, sourceFiles, selected);
        Map<String,List<ProjectAiMessage>> histories = new LinkedHashMap<>();
        Map<Long,List<ProjectAiMessageAttachment>> attached = new HashMap<>();
        for (String id : conversationIds) {
            var rows = messages.findByConversationIdOrderByCreatedAtAsc(id);
            if (rows.isEmpty() || rows.stream().anyMatch(m -> !source.getId().equals(m.getProjectId()) || !user.equals(m.getUserId()))) throw invalid();
            histories.put(id, rows);
            for (var row : rows) {
                for (String text : Arrays.asList(row.getContent(), row.getDisplayContent())) {
                    if (text == null) continue;
                    var references = FILE_REFERENCE.matcher(text);
                    while (references.find()) {
                        try { include(Long.valueOf(references.group(2)), sourceFiles, selected); }
                        catch (NumberFormatException invalid) { throw invalid(); }
                    }
                }
            }
            for (var attachment : attachments.findByMessageIdInOrderByIdAsc(rows.stream().map(ProjectAiMessage::getId).toList())) {
                Long fileId;
                try { fileId = Long.valueOf(attachment.getFileId()); }
                catch (Exception unsupported) { throw new IllegalArgumentException(LangText.of("此对话含无法转存的临时附件，请先将附件保存为项目文件", "Save temporary attachments as project files before copying this conversation")); }
                include(fileId, sourceFiles, selected);
                attached.computeIfAbsent(attachment.getMessageId(), ignored -> new ArrayList<>()).add(attachment);
            }
        }
        if (selected.isEmpty() && histories.isEmpty()) throw invalid();
        // Preserve ancestor folders when files from different subfolders share a name.
        for (Long id : new ArrayList<>(selected)) {
            Set<Long> seen = new HashSet<>();
            ProjectFile current = sourceFiles.get(id);
            while (current != null && current.getParentId() != null) {
                if (!seen.add(current.getId())) throw invalid();
                current = sourceFiles.get(current.getParentId());
                if (current == null || !Boolean.TRUE.equals(current.getIsFolder())) throw invalid();
                selected.add(current.getId());
                if (selected.size() > 500) throw invalid();
            }
        }
        var storage = storageFactory.getStorageService();
        List<String> newPaths = removeOnRollback();
        Map<Long,Long> fileMap = new LinkedHashMap<>();
        Long folderId = null;
        String folderPath = null;
        if (!selected.isEmpty()) {
            // 可读、带时间、与界面「临时工作区」同名；不含冒号（Windows 文件名），重名加 " (n)"（patrol 20261205-1430）
            String baseName = LangText.of("从临时工作区复制 ", "Copied from temporary workspace ")
                    + java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH.mm"));
            String folderName = baseName;
            for (int n = 2; storage.exists("projects/" + target.getId() + "/" + folderName)
                    || files.existsByProjectIdAndParentIdAndNameAndIdNot(target.getId(), null, folderName, -1L); n++) {
                if (n > 1000) throw invalid();
                folderName = baseName + " (" + n + ")";
            }
            folderPath = "projects/" + target.getId() + "/" + folderName;
            newPaths.add(folderPath);
            folderId = fileService.createFolder(target.getId(), null, folderName, user).getId();
            for (Long id : selected) copyFile(id, sourceFiles, selected, fileMap, target.getId(), folderId, folderPath, user, newPaths);
        }
        Map<String,String> conversationMap = new LinkedHashMap<>();
        for (var history : histories.entrySet()) {
            String newId = "conv-" + UUID.randomUUID();
            conversationMap.put(history.getKey(), newId);
            for (ProjectAiMessage message : history.getValue()) {
                ProjectAiMessage copied = new ProjectAiMessage();
                copied.setProjectId(target.getId()); copied.setUserId(user); copied.setConversationId(newId);
                copied.setRole(message.getRole()); copied.setContent(remapReferences(message.getContent(), fileMap));
                copied.setDisplayContent(remapReferences(message.getDisplayContent(), fileMap)); copied.setReasoning(message.getReasoning());
                copied.setAmountNote(message.getAmountNote()); copied.setAnsweredModel(message.getAnsweredModel());
                copied.setLocalOnly(message.getLocalOnly());
                copied.setAigcLabel(message.getAigcLabel());
                copied.setConversationTitle(message.getConversationTitle()); copied.setConversationScope(message.getConversationScope());
                copied.setCreatedAt(message.getCreatedAt());
                ProjectAiMessage saved = messages.save(copied);
                for (var attachment : attached.getOrDefault(message.getId(), List.of())) {
                    var clone = new ProjectAiMessageAttachment();
                    clone.setMessageId(saved.getId()); clone.setFileId(fileMap.get(Long.valueOf(attachment.getFileId())).toString());
                    clone.setName(attachment.getName()); clone.setKind(attachment.getKind()); clone.setFileType(attachment.getFileType());
                    clone.setVisionUsed(attachment.getVisionUsed()); clone.setCreatedAt(attachment.getCreatedAt());
                    attachments.save(clone);
                }
            }
        }
        quota.requireCurrentProjectUsage(target.getId());
        return new Result("copy", true, source.getId(), target.getId(), folderId, fileMap, conversationMap);
    }

    /** 本事务没有提交时，登记在这个列表里的新路径会被删掉。 */
    private List<String> removeOnRollback() {
        var storage = storageFactory.getStorageService();
        List<String> newPaths = new ArrayList<>();
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCompletion(int status) {
                if (status == STATUS_COMMITTED) return;
                for (int i = newPaths.size() - 1; i >= 0; i--) {
                    try { storage.delete(newPaths.get(i)); }
                    catch (Exception e) { org.slf4j.LoggerFactory.getLogger(ScratchTransferService.class).error("Scratch copy rollback cleanup failed: {}", LogSafe.chars(newPaths.get(i)), LogSafe.trace(e)); }
                }
            }
        });
        return newPaths;
    }

    private void include(Long id, Map<Long,ProjectFile> files, Set<Long> selected) {
        ProjectFile file = files.get(id);
        if (file == null || file.getName() == null || file.getName().contains("/") || file.getName().contains("\\")
                || file.getName().equals(".") || file.getName().equals("..")) throw invalid();
        if (!selected.add(id)) return;
        if (selected.size() > 500) throw invalid();
        if (Boolean.TRUE.equals(file.getIsFolder()))
            for (var child : files.values()) if (id.equals(child.getParentId())) include(child.getId(), files, selected);
    }

    private void copyFile(Long id, Map<Long,ProjectFile> source, Set<Long> selected, Map<Long,Long> copied,
                          Long target, Long root, String rootPath, Long user, List<String> newPaths) {
        if (copied.containsKey(id)) return;
        ProjectFile file = source.get(id);
        Long parent = root;
        String parentPath = rootPath;
        if (file.getParentId() != null && selected.contains(file.getParentId())) {
            copyFile(file.getParentId(), source, selected, copied, target, root, rootPath, user, newPaths);
            parent = copied.get(file.getParentId());
            parentPath = pathFor(file.getParentId(), source, selected, rootPath);
        }
        String path = parentPath + "/" + file.getName();
        var storage = storageFactory.getStorageService();
        if (storage.exists(path)) throw invalid();
        if (Boolean.TRUE.equals(file.getIsFolder())) {
            newPaths.add(path);
            copied.put(id, fileService.createFolder(target, parent, file.getName(), user).getId());
        } else {
            copied.put(id, copyBytes(file, file.getName(), target, parent, parentPath, rootPath, user, newPaths).getId());
        }
    }

    /** 复制一份文件的内容并建好文件行：先写到 stagingFolder 下的临时名，核对无误再改成正式名。 */
    private ProjectFile copyBytes(ProjectFile file, String name, Long target, Long parent, String parentPath,
                                  String stagingFolder, Long user, List<String> newPaths) {
        String path = parentPath + "/" + name;
        var storage = storageFactory.getStorageService();
        // 列表里有、磁盘上没有（QA N14）：点名是哪个文件，不再落到兜底的「服务器内部错误」
        if (!storage.exists(file.getFilePath())) throw new IllegalArgumentException(LangText.of(
                "「" + file.getName() + "」在本机找不到了，这次没有转存任何内容；原件记录仍保留",
                "\"" + file.getName() + "\" is missing on this computer, so nothing was copied; the original entries are kept"));
        try {
            long size = storage.getSize(file.getFilePath());
            quota.requireProjectCapacity(target, size);
            String staging = stagingFolder + "/.copy-" + UUID.randomUUID() + ".tmp";
            newPaths.add(staging);
            MessageDigest original = MessageDigest.getInstance("SHA-256");
            try (InputStream input = new java.security.DigestInputStream(storage.load(file.getFilePath()).getInputStream(), original)) {
                storage.save(staging, input);
            }
            MessageDigest stored = MessageDigest.getInstance("SHA-256");
            try (InputStream input = new java.security.DigestInputStream(storage.load(staging).getInputStream(), stored)) { input.transferTo(OutputStream.nullOutputStream()); }
            if (storage.getSize(staging) != size || !Arrays.equals(original.digest(), stored.digest())) throw new IOException("Copy verification failed");
            fileService.reserveNewPath(path);
            storage.moveNew(staging, path);
            newPaths.add(path);
            ProjectFile newFile = new ProjectFile();
            newFile.setProjectId(target); newFile.setParentId(parent); newFile.setUserId(user);
            newFile.setName(name); newFile.setFileType(file.getFileType()); newFile.setFileSize(size);
            newFile.setFilePath(path); newFile.setUid(UUID.randomUUID().toString());
            newFile.setIsFolder(false); newFile.setSortOrder(file.getSortOrder());
            newFile.setCreatedAt(java.time.LocalDateTime.now()); newFile.setUpdatedAt(newFile.getCreatedAt());
            ProjectFileAccessService.inheritAiBlock(newFile, file);
            return files.save(newFile);
        } catch (IllegalArgumentException e) {
            throw e; // 空间不足、写入暂停等业务提示原样带给用户
        } catch (Exception e) {
            // IllegalArgumentException 走全局处理器的「回显 message」分支；ISE 会被兜底成「服务器内部错误」
            throw new IllegalArgumentException(LangText.of("转存「" + file.getName() + "」失败，原件仍保留",
                    "Copying \"" + file.getName() + "\" failed; originals are preserved"), e);
        }
    }

    private String pathFor(Long id, Map<Long,ProjectFile> files, Set<Long> selected, String root) {
        ProjectFile file = files.get(id);
        return (file.getParentId() != null && selected.contains(file.getParentId()) ? pathFor(file.getParentId(), files, selected, root) : root) + "/" + file.getName();
    }
    private static final java.util.regex.Pattern FILE_REFERENCE = java.util.regex.Pattern.compile(
            "(/api/files/|\"fileId\"\\s*:\\s*\"?)([0-9]+)(?=[/\",}\\s]|$)");

    private static String remapReferences(String text, Map<Long,Long> files) {
        if (text == null) return null;
        // Rewrite only structured file references; ordinary numbers in historic prose stay intact.
        var matcher = FILE_REFERENCE.matcher(text);
        StringBuffer result = new StringBuffer();
        while (matcher.find()) {
            Long replacement;
            try { replacement = files.get(Long.valueOf(matcher.group(2))); }
            catch (NumberFormatException invalid) { replacement = null; }
            matcher.appendReplacement(result, java.util.regex.Matcher.quoteReplacement(
                    replacement == null ? matcher.group() : matcher.group(1) + replacement));
        }
        matcher.appendTail(result);
        return result.toString();
    }
    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException(LangText.of("无法转存所选内容，请核对默认工作区、目标项目及权限", "Cannot copy this selection; check the default workspace, target project and permissions"));
    }
}
