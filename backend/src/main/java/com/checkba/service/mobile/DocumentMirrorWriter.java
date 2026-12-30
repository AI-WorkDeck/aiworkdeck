// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.checkba.storage.StorageService;
import com.checkba.storage.StorageServiceFactory;
import com.checkba.version.WorkSessionService;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.HexFormat;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 插件文档快照顶替项目里的那份文件：先把旧内容留一份，再顶替。
 *
 * <p>留底在应用数据目录 {@code mirror-previous/<项目号>/<路径哈希>.<扩展名>}（项目文件夹之外），每个文件只留最近一份，
 * 开没开版本记录都一样。这里不存版、不发变更信号：{@code commitNow} 与 {@code onChangeSignal} 都会开工作段并排上闲置结束，
 * 随后触发自动上传、挡住「取回最新稿」。
 *
 * <p>旧内容不是上一份快照写入的（有人在桌面改过）一定留；是上一份快照写入的，距上次留底满
 * {@link #KEEP_INTERVAL_MS} 才留。所以已有的留底只在两种情形下被换掉：桌面又改了一次；或来了一份距上次留底
 * 已满十分钟的快照（窗口从上次留底算起，不因连续快照顺延）。留不成就不顶替。
 *
 * <p>绝不落一份不比已落盘的更新的快照（{@link #superseded}）：前一份因锁忙、下载失败或回执没送到而重来时，后一份可能已经落了。
 *
 * <p>上一份快照的哈希、上次留底时刻、已落盘最新一份的编号、创建时间与来源（云端地址加账号）的哈希，记在留底旁边的 {@code <路径哈希>-state}，
 * 重启后照样有效。读不到或读不懂时：旧内容当作桌面改过的，一定留；收到的快照照常落盘。
 */
@Component
public class DocumentMirrorWriter {

    /** 应用数据目录下的留底目录名；删项目时 ProjectService 连同项目号子目录一起清掉。 */
    public static final String KEPT_ROOT = "mirror-previous";
    static final long KEEP_INTERVAL_MS = 10 * 60_000L;

    /** 上一份快照写入的（或刚留过底的）内容，与上次留底的时刻（null = 还没留过）。 */
    private record Written(String sha256, Long keptAt, Snapshot landed) {}
    private static final Pattern STATE = Pattern.compile("([0-9a-f]{64}) (-|[0-9]{1,18}) (?:-|([0-9]{1,18}) ([0-9T:.-]{16,29}) ([0-9a-f]{64}))");

    /** 云端收件箱里的一份：下发按 createdAt 升序；id 是同一张表的自增编号；origin 是云端地址与账号合起来的哈希。 */
    public record Snapshot(long id, LocalDateTime createdAt, String origin) {
        /** 没有编号、没有创建时间或读不懂时返回 null：无从比较，照常落盘。 */
        static Snapshot of(long id, String createdAt, String origin) {
            if (id <= 0) return null;
            try { return new Snapshot(id, LocalDateTime.parse(createdAt), origin); }
            catch (DateTimeParseException e) { return null; }
        }

        /**
         * 同一个云端的同一个账号、时间与编号都不更新才算。创建时间不带时区、编号各云端自己数，换了云端无从比较；
         * 换了账号不是同一条收件箱（本机的项目与设备编号不随账号变，状态文件会留下来）。
         * 同一云端时钟回拨也不该丢掉较新的，宁可多落一次。
         */
        boolean notNewerThan(Snapshot other) {
            return origin.equals(other.origin) && !createdAt.isAfter(other.createdAt) && id <= other.id;
        }
    }

    private final StorageServiceFactory storageFactory;
    private final WorkSessionService sessions;
    /** 测试用：不必真等十分钟。 */
    LongSupplier clock = System::currentTimeMillis;

    public DocumentMirrorWriter(StorageServiceFactory storageFactory, WorkSessionService sessions) {
        this.storageFactory = storageFactory;
        this.sessions = sessions;
    }

    /** 这一份（或更新的一份）是否已经落盘；是的话只回执。取件只有一个线程，不必持锁。 */
    boolean superseded(long projectId, String finalKey, Snapshot snapshot) {
        if (snapshot == null) return false;
        Written last = readState(storageFactory.getStorageService(), stateKey(projectId, finalKey));
        return last != null && last.landed() != null && snapshot.notNewerThan(last.landed());
    }

    /**
     * 用已经落好的临时文件顶替 finalKey，再执行 register 更新文件登记；全程持项目的内容写入锁，与编辑器保存互斥。
     * 任何一步失败都抛出，调用方不得回执；等不到锁抛 {@code VERSION_BUSY}。
     */
    public void replace(long projectId, String pendingKey, String finalKey, Snapshot snapshot, Runnable register) {
        StorageService storage = storageFactory.getStorageService();
        // 在锁外算：临时文件是调用方刚写的、名字带 UUID，没有别人会改它
        String incoming = sha256(storage, pendingKey);
        String keptKey = keptKey(projectId, finalKey);
        String stateKey = stateKey(projectId, finalKey);
        sessions.withFileContentWriteLock(projectId, () -> {
            Written last = readState(storage, stateKey);
            Long keptAt = last == null ? null : last.keptAt();
            Snapshot landed = last == null ? null : last.landed();
            if (storage.exists(finalKey)) {
                String current = sha256(storage, finalKey);
                boolean fromLastSnapshot = last != null && last.sha256().equals(current);
                long now = clock.getAsLong();
                // 时刻在将来（系统时间调回去了）不算刚留过
                boolean keptRecently = keptAt != null && keptAt <= now && now - keptAt < KEEP_INTERVAL_MS && storage.exists(keptKey);
                if (!current.equals(incoming) && !(fromLastSnapshot && keptRecently)) {
                    keep(storage, finalKey, keptKey);
                    keptAt = now;
                    // 先记下「这份已经留过」：后面没做成或程序中断，重来时不会忘了刚留的是什么
                    writeState(storage, stateKey, new Written(current, keptAt, landed));
                }
            }
            storage.move(pendingKey, finalKey);
            // 换完就记下盘上是哪份快照的内容：登记没做成时，下一份快照不会把它当成桌面改过的去换掉留底
            writeState(storage, stateKey, new Written(incoming, keptAt, landed));
            register.run();
            // 登记之后才算落盘。写不成就抛出、不回执：同一份会重来，那时新旧内容相同，不会动留底
            writeState(storage, stateKey, new Written(incoming, keptAt, snapshot == null ? landed : snapshot));
            return null;
        });
    }

    /** storage.save 自带「临时文件 + 原子替换」，写到一半失败时上一份留底不变。 */
    private static void keep(StorageService storage, String finalKey, String keptKey) {
        try (InputStream old = storage.load(finalKey).getInputStream()) {
            storage.save(keptKey, old);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void writeState(StorageService storage, String stateKey, Written state) {
        String landed = state.landed() == null ? "-" : state.landed().id() + " " + state.landed().createdAt() + " " + state.landed().origin();
        storage.save(stateKey, new ByteArrayInputStream((state.sha256() + " "
                + (state.keptAt() == null ? "-" : state.keptAt()) + " " + landed).getBytes(StandardCharsets.US_ASCII)));
    }

    private static Written readState(StorageService storage, String stateKey) {
        if (!storage.exists(stateKey)) return null;
        try (InputStream in = storage.load(stateKey).getInputStream()) {
            Matcher m = STATE.matcher(new String(in.readNBytes(256), StandardCharsets.US_ASCII));
            if (!m.matches()) return null;
            return new Written(m.group(1), "-".equals(m.group(2)) ? null : Long.valueOf(m.group(2)),
                    m.group(3) == null ? null : new Snapshot(Long.parseLong(m.group(3)), LocalDateTime.parse(m.group(4)), m.group(5)));
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    public static String keptKey(long projectId, String finalKey) {
        String name = finalKey.substring(finalKey.lastIndexOf('/') + 1);
        int dot = name.lastIndexOf('.');
        String extension = dot > 0 && dot < name.length() - 1 ? name.substring(dot) : "";
        return pathHashKey(projectId, finalKey) + extension;
    }

    /** 哈希后面不是点，不会与任何扩展名的留底重名。 */
    public static String stateKey(long projectId, String finalKey) { return pathHashKey(projectId, finalKey) + "-state"; }

    private static String pathHashKey(long projectId, String finalKey) {
        return KEPT_ROOT + "/" + projectId + "/"
                + HexFormat.of().formatHex(newSha256().digest(finalKey.getBytes(StandardCharsets.UTF_8)));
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
