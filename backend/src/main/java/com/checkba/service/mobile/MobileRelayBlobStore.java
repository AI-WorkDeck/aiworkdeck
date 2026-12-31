// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.mobile;

import java.io.IOException;
import java.io.InputStream;

/**
 * 中转区 blob 的存取接缝（模式照抄 {@code MeetingOssClient}：接口的存在理由是测试用桩）。
 *
 * <p>locator 是 {@code MobileMediaInbox.storagePath} 里存的定位符：本地实现 = 绝对路径，
 * OSS 实现 = object key。它的第二重身份（非空 = 占配额）由 {@link MobileRelayStoreService}
 * 维护，本接口不感知。
 */
public interface MobileRelayBlobStore {

    /** put 的结果：写进 storagePath 的定位符 + 实际写入字节数（配额账本的口径）。 */
    record StoredBlob(String locator, long size) {}

    /**
     * 写入一件 blob。失败抛未检查异常，由调用方翻译成用户可见的「影像暂存失败」。
     *
     * @param declaredSize controller 传 MultipartFile.getSize()，即实际字节数；
     *                     OSS 实现用它做 Content-Length 避免全量缓冲
     */
    StoredBlob put(Long userId, String clientMediaId, InputStream content, long declaredSize);

    /** A partial persistent write must retain its locator for reliable cleanup retries. */
    final class PersistentWriteException extends RuntimeException {
        private final StoredBlob partial;
        public PersistentWriteException(StoredBlob partial, Throwable cause) { super(cause);this.partial=partial; }
        public StoredBlob partial() { return partial; }
    }

    /** Persistent backup namespace, excluded from relay lifecycle expiration. */
    default StoredBlob putPersistent(Long userId, String blobId, InputStream content, long declaredSize) {
        throw new UnsupportedOperationException("Persistent backups unavailable");
    }

    /** 一个短时有效的下载地址。地址本身就是凭证：不进日志、不进报错、不给前端。 */
    record SignedDownload(String url, java.time.Instant expiresAt) {
        @Override public String toString() { return "SignedDownload[expiresAt=" + expiresAt + "]"; }
    }

    /**
     * 给本账户名下的一件内容签一个直连下载地址（dev-board#2939）；空 = 这里不提供直连，走原来的下载口。
     * 归属与存在在这里核，签名本身不核。
     */
    default java.util.Optional<SignedDownload> signDownload(Long userId, String locator, long size) {
        return java.util.Optional.empty();
    }

    /** 打开内容流。调用方负责关闭。 */
    InputStream open(String locator) throws IOException;

    boolean exists(String locator);

    /** Lifecycle cleanup must independently prove the locator belongs to this cloud account. */
    default boolean ownedLocator(Long userId,String locator) { return false; }

    /** One stored object, whether or not a row still names it. */
    record StoredObject(String locator, java.time.Instant modifiedAt) {}

    /** Everything under one account's own number, in transit and backed up. Fails when it cannot be read completely. */
    default java.util.List<StoredObject> stored(Long userId) { throw new UnsupportedOperationException("Listing unavailable"); }

    /** Fails unless deleting an object here leaves no older version of it behind. */
    default void requireNoOldVersions() { throw new UnsupportedOperationException("Version state unavailable"); }

    /** Ends the uploads one account never finished; the parts already sent go with them. */
    default void abortUploads(Long userId) { throw new UnsupportedOperationException("Upload state unavailable"); }

    /** 删除失败只 warn 绝不抛——blob 删不掉不该挡住 ACK/TTL 的行级操作。 */
    void deleteQuietly(String locator);
}
