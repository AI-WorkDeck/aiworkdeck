// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.storage;

import com.checkba.util.LogSafe;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Locale;

/**
 * 本地文件系统存储服务实现
 */
@Service
public class LocalFileStorageService implements StorageService {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(LocalFileStorageService.class);

    private final ProjectStorageResolver storageResolver;
    private final Path templateDoc;
    @Autowired(required = false)
    private com.checkba.service.DdOriginalGuard ddOriginalGuard;

    /** 桌面单机版才把操作系统地区当作用户地区；云端进程的地区是服务器的，不能用。 */
    @org.springframework.beans.factory.annotation.Value("${security.local-mode:false}")
    private boolean localMode;
    private java.util.function.Supplier<NewDocumentTemplates.Paper> paperSource = this::paperFromEnvironment;
    private java.util.function.Supplier<String> languageSource = com.checkba.service.LangText::localeCode;

    @Autowired
    public LocalFileStorageService(ProjectStorageResolver storageResolver) {
        this.storageResolver = storageResolver;
        this.templateDoc = storageResolver.templateDoc();
        log.info("本地存储服务初始化完成，全局存储根: {}", LogSafe.chars(storageResolver.globalRoot()));
    }

    @Override
    public String save(String fileId, InputStream inputStream) throws StorageException {
        refuseDeletedProject(fileId);
        Path filePath = resolveFilePath(fileId);
        requireMutable(fileId, filePath);
        
        try {
            if (storageResolver.isExternalFileKey(fileId)) {
                saveExternal(fileId, filePath, inputStream, false);
                return fileId;
            }
            // 确保父目录存在
            Files.createDirectories(filePath.getParent());
            
            // 先写同目录临时文件再原子替换：写入中途失败/崩溃时原文件保持不变。
            // 用 createFile 而非 createTempFile：后者在 POSIX 上建成 0600，替换后会改掉文件权限
            Path pending = Files.createFile(filePath.getParent().resolve(
                    "~$awd-save-" + java.util.UUID.randomUUID() + ".tmp"));
            try {
                try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(pending, StandardOpenOption.WRITE);
                     OutputStream out = java.nio.channels.Channels.newOutputStream(ch)) {
                    inputStream.transferTo(out);
                    ch.force(true);
                }
                try {
                    Files.move(pending, filePath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                    Files.move(pending, filePath, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(pending);
            }
            
            undoIfProjectDeleted(fileId, filePath);
            log.info("文件保存成功: fileId={}, path={}", LogSafe.chars(fileId), LogSafe.chars(filePath));

            // 返回存储 key 本身（调用方把返回值继续当 key 用：getSize/RAG/打标签。
            // 旧实现 relativize(storageDir) 对托管项目等价于 key；localRoot 项目
            // 会退化成绝对路径、再当 key 解析必然越界，故改为原样返回）
            return fileId;
        } catch (IOException e) {
            log.error("文件保存失败: fileId={}, path={}", LogSafe.chars(fileId), LogSafe.chars(filePath), e);
            throw new StorageException("文件保存失败: " + e.getMessage(), e);
        }
    }

    /**
     * 纯读。文件不存在就抛，<b>绝不就地造一个出来</b>。
     *
     * <p>此前这里会「文件不存在就从模板复制一份」并当成正常结果返回：一份正文丢失的合同
     * （换存储位置、同步失败、只恢复了数据库、localRoot 项目里被外部删掉）被读成一份空白模板，
     * 用户打开看到空文档、AI 读到模板内容，全程零报错；自动保存再把空白盖回去，原件就真没了。
     * 而且这与接口契约不一致（已删除的 OSS 实现在这里一直是抛）。
     * 新建文档的模板物化改由 {@link #createFromTemplate(String)} 明确表达。
     */
    @Override
    public Resource load(String fileId) throws StorageException {
        Path filePath = resolveFilePath(fileId);

        FileSystemResource resource = new FileSystemResource(filePath);
        if (!resource.exists()) {
            log.error("文件不存在: fileId={}, path={}", LogSafe.chars(fileId), LogSafe.chars(filePath));
            throw new StorageException("文件不存在: " + fileId);
        }

        return resource;
    }

    /** 新建文档时物化模板文件；已存在则原样不动（幂等）。 */
    @Override
    public void createFromTemplate(String fileId) throws StorageException {
        refuseDeletedProject(fileId);
        Path filePath = resolveFilePath(fileId);
        if (Files.exists(filePath)) {
            return;
        }
        requireMutable(fileId, filePath);
        if (storageResolver.isExternalFileKey(fileId)) throw new StorageException("原文件已不存在，请重新打开文件");
        try {
            Files.createDirectories(filePath.getParent());
            String fileName = filePath.getFileName().toString().toLowerCase(Locale.ROOT);
            if (fileName.endsWith(".md") || fileName.endsWith(".txt")) {
                Files.createFile(filePath);
            } else if (fileName.endsWith(".docx") && Files.exists(templateDoc)) {
                // 管理员显式配置的 Word 模板（服务器部署）优先；桌面安装包里没有它，走下面的随包模板。
                Files.copy(templateDoc, filePath, StandardCopyOption.REPLACE_EXISTING);
                log.info("从模板创建新文件: fileId={}, path={}", LogSafe.chars(fileId), LogSafe.chars(filePath));
            } else {
                // 随包模板（dev-board#2022）：纸张按用户地区 A4/Letter，演示文稿 16:9 带标题占位；
                // Word 默认字号按界面语言：中文 10.5 磅，其余 11 磅（dev-board#2357）。
                // 不再用裸 POI 对象——没有页面尺寸的 docx 会被编辑器按 Letter 落盘。
                String ext = fileName.endsWith(".xlsx") ? "xlsx" : fileName.endsWith(".pptx") ? "pptx" : "docx";
                String resource = NewDocumentTemplates.resourceFor(ext, currentPaper(), languageSource.get());
                try (InputStream in = NewDocumentTemplates.open(resource)) {
                    Files.copy(in, filePath, StandardCopyOption.REPLACE_EXISTING);
                }
                log.info("从随包模板创建新文件: fileId={}, template={}", LogSafe.chars(fileId), resource);
            }
            undoIfProjectDeleted(fileId, filePath);
        } catch (IOException e) {
            log.error("创建文件失败: fileId={}, path={}", LogSafe.chars(fileId), LogSafe.chars(filePath), e);
            throw new StorageException("创建文件失败: " + e.getMessage(), e);
        }
    }

    @Override
    public boolean isUntouchedTemplate(String fileId) throws StorageException {
        Path filePath = resolveFilePath(fileId);
        String fileName = filePath.getFileName().toString().toLowerCase(Locale.ROOT);
        try {
            if (fileName.endsWith(".docx") && Files.exists(templateDoc) && Files.mismatch(templateDoc, filePath) < 0) return true;
            // 建和传之间界面语言、地区可能变，所以比对这种格式的每一份随包模板
            for (String resource : NewDocumentTemplates.resourcesFor(fileName.substring(fileName.lastIndexOf('.') + 1))) {
                try (InputStream blank = NewDocumentTemplates.open(resource)) {
                    byte[] bytes = blank.readAllBytes();
                    if (bytes.length == Files.size(filePath) && java.util.Arrays.equals(bytes, Files.readAllBytes(filePath))) return true;
                }
            }
        } catch (IOException e) {
            log.warn("无法比对空白模板，按已有内容处理: fileId={}", LogSafe.chars(fileId), e);
        }
        return false;
    }

    private NewDocumentTemplates.Paper currentPaper() {
        return paperSource.get();
    }

    private NewDocumentTemplates.Paper paperFromEnvironment() {
        String region = localMode ? Locale.getDefault(Locale.Category.FORMAT).getCountry() : null;
        return NewDocumentTemplates.paperFor(region, com.checkba.service.LangText.localeCode());
    }

    /** 测试用：指定新建文档的纸张。 */
    void setPaperSource(java.util.function.Supplier<NewDocumentTemplates.Paper> source) {
        this.paperSource = source;
    }

    /** 测试用：指定新建文档时的界面语言（决定 Word 默认字号，dev-board#2357）。 */
    void setLanguageSource(java.util.function.Supplier<String> source) {
        this.languageSource = source;
    }

    @Override
    public void delete(String fileId) throws StorageException {
        rejectExternalStructureChange(fileId);
        Path filePath = resolveFilePath(fileId);
        requireMutable(fileId, filePath);
        
        try {
            if (Files.exists(filePath)) {
                Files.delete(filePath);
                log.info("文件删除成功: fileId={}, path={}", LogSafe.chars(fileId), LogSafe.chars(filePath));
            } else {
                log.warn("文件不存在，跳过删除: fileId={}, path={}", LogSafe.chars(fileId), LogSafe.chars(filePath));
            }
        } catch (IOException e) {
            log.error("文件删除失败: fileId={}, path={}", LogSafe.chars(fileId), LogSafe.chars(filePath), e);
            throw new StorageException("文件删除失败: " + e.getMessage(), e);
        }
    }

    @Override
    public void moveNew(String fromId, String toId) throws StorageException {
        refuseDeletedProject(toId);
        rejectExternalStructureChange(fromId);
        rejectExternalStructureChange(toId);
        requireMutable(fromId, resolveFilePath(fromId));
        requireMutable(toId, resolveFilePath(toId));
        try {
            Path target = resolveFilePath(toId);
            Files.createDirectories(target.getParent());
            // 不用 ATOMIC_MOVE：该选项对已存在目标的行为由 provider 决定，可能覆盖。
            Files.move(resolveFilePath(fromId), target);
            undoIfProjectDeleted(toId, target);
        } catch (IOException e) {
            throw new StorageException("Failed to publish new file", e);
        }
    }

    @Override
    public boolean isSameFile(String a, String b) {
        if (a.equals(b)) return true;
        Path pa = resolveFilePath(a), pb = resolveFilePath(b);
        try {
            return Files.exists(pa) && Files.exists(pb) && Files.isSameFile(pa, pb);
        } catch (IOException e) {
            throw new StorageException("Could not compare two storage paths", e);
        }
    }

    @Override
    public boolean exists(String fileId) {
        Path filePath = resolveFilePath(fileId);
        return Files.exists(filePath);
    }

    /** 原子 move（同卷）：覆盖式落盘的收尾步。ATOMIC_MOVE 不支持时退化为普通 REPLACE move。 */
    @Override
    public void move(String fromId, String toId) throws StorageException {
        refuseDeletedProject(toId);
        rejectExternalStructureChange(fromId);
        rejectExternalStructureChange(toId);
        Path from = resolveFilePath(fromId);
        Path to = resolveFilePath(toId);
        requireMutable(fromId, from);
        requireMutable(toId, to);
        try {
            Files.createDirectories(to.getParent());
            try {
                Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
            }
            undoIfProjectDeleted(toId, to);
        } catch (IOException e) {
            log.error("文件移动失败: {} -> {}", LogSafe.chars(from), LogSafe.chars(to), e);
            throw new StorageException("文件移动失败: " + e.getMessage(), e);
        }
    }

    /**
     * 解析文件路径
     * 如果 fileId 包含路径分隔符，则直接使用；否则兼容旧逻辑添加 .docx。
     * 逻辑路径 → 物理路径（含越界围栏）统一委托 ProjectStorageResolver。
     */
    private Path resolveFilePath(String fileId) {
        String relative = (fileId.contains("/") || fileId.contains("\\")) ? fileId : fileId + ".docx";
        return storageResolver.resolve(relative);
    }

    /** 案卷删掉以后，晚到的写入不能把它的目录建回来（dev-board#3020）。 */
    private void refuseDeletedProject(String key) {
        if (storageResolver.belongsToDeletedProject(key)) {
            var gone = new com.checkba.exception.ProjectDeletedException();
            throw new StorageException(gone.getMessage(), gone);
        }
    }

    /**
     * 写的过程中案卷被删：清目录的那一遍可能已经走过，自己把刚写的收走。
     * 只动应用自己的 {@code projects/<编号>}；写进用户本机文件夹的留在原处。
     */
    private void undoIfProjectDeleted(String key, Path written) {
        if (!storageResolver.belongsToDeletedProject(key)) return;
        Path projects = storageResolver.globalRoot().resolve("projects").normalize();
        if (written.startsWith(projects)) {
            try {
                Files.deleteIfExists(written);
                for (Path dir = written.getParent(); dir != null && !dir.equals(projects); dir = dir.getParent()) Files.deleteIfExists(dir);
            } catch (IOException e) {
                log.debug("已删除案卷的目录还有别的内容，留给清扫: {}", e.toString());
            }
        }
        refuseDeletedProject(key);
    }

    private void requireMutable(String key, Path path) {
        if (ddOriginalGuard != null) ddOriginalGuard.requireMutablePath(key, path);
    }

    private void rejectExternalStructureChange(String key) {
        if (storageResolver.isExternalFileKey(key)) throw new StorageException(
                "独立文件请在 Finder 或资源管理器中移动、改名或删除");
    }

    /** Finish reading the upload before replacing the original; failed input leaves it untouched. */
    private void saveExternal(String key, Path original, InputStream input, boolean append) throws IOException {
        if (!Files.isRegularFile(original) || !Files.isWritable(original)) {
            throw new IOException("原文件已不存在或不可写");
        }
        // Existing watcher and Git rules both exclude Office's ~$ prefix.
        Path pending = Files.createTempFile(original.getParent(), "~$awd-save-", ".tmp");
        try {
            var posix = Files.getFileAttributeView(original, java.nio.file.attribute.PosixFileAttributeView.class);
            if (posix != null) Files.setPosixFilePermissions(pending, posix.readAttributes().permissions());
            try (OutputStream out = Files.newOutputStream(pending)) {
                if (append) Files.copy(original, out);
                input.transferTo(out);
            }
            storageResolver.retainExternalOriginal(key, original);
            // An external rename/deletion while uploading must not resurrect the old path.
            if (!resolveFilePath(key).equals(original) || !Files.isRegularFile(original)) {
                throw new IOException("原文件位置已变化，请重新打开文件");
            }
            try {
                Files.move(pending, original, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(pending, original, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    @Override
    public String append(String fileId, InputStream inputStream) throws StorageException {
        refuseDeletedProject(fileId);
        Path filePath = resolveFilePath(fileId);
        requireMutable(fileId, filePath);

        try {
            if (storageResolver.isExternalFileKey(fileId)) {
                saveExternal(fileId, filePath, inputStream, true);
                return fileId;
            }
            // 确保父目录存在
            if (!Files.exists(filePath.getParent())) {
                Files.createDirectories(filePath.getParent());
            }

            // 如果文件不存在，先创建
            if (!Files.exists(filePath)) {
                Files.createFile(filePath);
            }

            // 追加内容
            try (var outputStream = Files.newOutputStream(filePath, StandardOpenOption.APPEND)) {
                inputStream.transferTo(outputStream);
            }

            undoIfProjectDeleted(fileId, filePath);
            log.debug("文件追加成功: fileId={}, path={}", LogSafe.chars(fileId), LogSafe.chars(filePath));

            // 同 save()：原样返回存储 key
            return fileId;
        } catch (IOException e) {
            log.error("文件追加失败: fileId={}, path={}", LogSafe.chars(fileId), LogSafe.chars(filePath), e);
            throw new StorageException("文件追加失败: " + e.getMessage(), e);
        }
    }

    @Override
    public long getSize(String fileId) {
        Path filePath = resolveFilePath(fileId);
        try {
            if (Files.exists(filePath)) {
                return Files.size(filePath);
            }
        } catch (IOException e) {
            log.warn("获取文件大小失败: {}", LogSafe.chars(fileId), e);
        }
        return 0;
    }

    @Override
    public java.util.List<String> list(String folder) {
        Path dir = storageResolver.resolve(folder);
        if (!Files.isDirectory(dir)) return java.util.List.of();
        try (var files = Files.list(dir)) {
            return files.filter(Files::isRegularFile).map(f -> f.getFileName().toString()).toList();
        } catch (IOException e) {
            throw new StorageException("Could not list a folder", e);
        }
    }
}
