// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.checkba.storage.StorageService;
import com.checkba.storage.StorageServiceFactory;
import com.checkba.version.WorkSessionService;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * 插件文档快照顶替项目里的那份文件：先把旧内容留一份，再顶替。
 *
 * <p>留底在应用数据目录 {@code mirror-previous/<项目号>/<路径哈希>.<扩展名>}（项目文件夹之外），每个文件只留最近一份，
 * 开没开版本记录都一样。这里不存版、不发变更信号：{@code commitNow} 与 {@code onChangeSignal} 都会开工作段并排上闲置结束，
 * 随后触发自动上传、挡住「取回最新稿」。
 *
 * <p>旧内容不是上一份快照写入的（有人在桌面改过，或程序刚启动无从得知）一定留；是上一份快照写入的，
 * 距上次留底满 {@link #KEEP_INTERVAL_MS} 才留，所以连续快照不会把刚留下的桌面改动冲掉。留不成就不顶替。
 */
@Component
public class DocumentMirrorWriter {

    /** 应用数据目录下的留底目录名；删项目时 ProjectService 连同项目号子目录一起清掉。 */
    public static final String KEPT_ROOT = "mirror-previous";
    static final long KEEP_INTERVAL_MS = 10 * 60_000L;

    /** 上一份快照写入的内容，与上次留底的时刻（null = 本次运行还没留过）。 */
    private record Written(String sha256, Long keptAt) {}

    private final StorageServiceFactory storageFactory;
    private final WorkSessionService sessions;
    private final Map<String, Written> written = new ConcurrentHashMap<>();
    /** 测试用：不必真等十分钟。 */
    LongSupplier clock = System::currentTimeMillis;

    public DocumentMirrorWriter(StorageServiceFactory storageFactory, WorkSessionService sessions) {
        this.storageFactory = storageFactory;
        this.sessions = sessions;
    }

    /**
     * 用已经落好的临时文件顶替 finalKey，再执行 register 更新文件登记；全程持项目的内容写入锁，与编辑器保存互斥。
     * 任何一步失败都抛出，调用方不得回执；等不到锁抛 {@code VERSION_BUSY}。
     */
    public void replace(long projectId, String pendingKey, String finalKey, Runnable register) {
        StorageService storage = storageFactory.getStorageService();
        sessions.withFileContentWriteLock(projectId, () -> {
            String incoming = sha256(storage, pendingKey);
            Written last = written.get(finalKey);
            Long keptAt = last == null ? null : last.keptAt();
            if (storage.exists(finalKey)) {
                String current = sha256(storage, finalKey);
                boolean fromLastSnapshot = last != null && last.sha256().equals(current);
                boolean keptRecently = keptAt != null && clock.getAsLong() - keptAt < KEEP_INTERVAL_MS;
                if (!current.equals(incoming) && !(fromLastSnapshot && keptRecently)) {
                    keep(storage, projectId, finalKey);
                    keptAt = clock.getAsLong();
                }
            }
            storage.move(pendingKey, finalKey);
            written.put(finalKey, new Written(incoming, keptAt));
            register.run();
            return null;
        });
    }

    /** storage.save 自带「临时文件 + 原子替换」，写到一半失败时上一份留底不变。 */
    private static void keep(StorageService storage, long projectId, String finalKey) {
        try (InputStream old = storage.load(finalKey).getInputStream()) {
            storage.save(keptKey(projectId, finalKey), old);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static String keptKey(long projectId, String finalKey) {
        String name = finalKey.substring(finalKey.lastIndexOf('/') + 1);
        int dot = name.lastIndexOf('.');
        String extension = dot > 0 && dot < name.length() - 1 ? name.substring(dot) : "";
        MessageDigest digest = newSha256();
        digest.update(finalKey.getBytes(StandardCharsets.UTF_8));
        return KEPT_ROOT + "/" + projectId + "/" + HexFormat.of().formatHex(digest.digest()) + extension;
    }

    private static String sha256(StorageService storage, String key) {
        MessageDigest digest = newSha256();
        try (InputStream in = storage.load(key).getInputStream();
             OutputStream out = new DigestOutputStream(OutputStream.nullOutputStream(), digest)) {
            in.transferTo(out);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
