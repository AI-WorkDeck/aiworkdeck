// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.mobile;

import com.aliyun.oss.OSS;
import com.aliyun.oss.model.AbortMultipartUploadRequest;
import com.aliyun.oss.model.BucketVersioningConfiguration;
import com.aliyun.oss.model.ListMultipartUploadsRequest;
import com.aliyun.oss.model.ListObjectsV2Request;
import com.aliyun.oss.model.ListObjectsV2Result;
import com.aliyun.oss.model.MultipartUpload;
import com.aliyun.oss.model.MultipartUploadListing;
import com.aliyun.oss.model.ObjectMetadata;
import lombok.extern.slf4j.Slf4j;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * OSS 实现（dev-board#236）：中转 blob 落平台自己的私有桶，locator = object key
 * （{keyPrefix}{userId}/{clientMediaId}）。
 *
 * <p>与 {@code MeetingOssClientImpl} 的刻意分歧：那边按调用建客户端（低频转写），
 * 这边上传/下载/删除是持续流量，客户端做成单例、由配置类负责 shutdown。
 *
 * <p>迁移期双读：存量行的 storagePath 是老的本地绝对路径（以 {@code /} 开头），
 * 读/删原样走文件系统；这些行最迟 30 天被 ACK 或 TTL 消化掉，之后这个分支就是死代码，
 * 但删它不值得冒险。
 */
@Slf4j
public final class MobileRelayOssBlobStore implements MobileRelayBlobStore, AutoCloseable {

    private final OSS oss;
    private final String bucket;
    private final String keyPrefix;
    /** null = 直连下载没有开。 */
    private final MobileRelayDirectSigner signer;
    private final long directMinBytes;

    public MobileRelayOssBlobStore(OSS oss, String bucket, String keyPrefix) {
        this(oss, bucket, keyPrefix, null, 0);
    }

    MobileRelayOssBlobStore(OSS oss, String bucket, String keyPrefix, MobileRelayDirectSigner signer, long directMinBytes) {
        this.oss = oss;
        this.bucket = bucket;
        this.keyPrefix = keyPrefix;
        this.signer = signer;
        this.directMinBytes = directMinBytes;
    }

    @Override
    public StoredBlob put(Long userId, String clientMediaId, InputStream content, long declaredSize) {
        String key = keyPrefix + userId + "/" + clientMediaId;
        CountingInputStream counted = new CountingInputStream(content);
        ObjectMetadata meta = new ObjectMetadata();
        if (declaredSize > 0) {
            // 有 Content-Length SDK 才流式直传；不设会全量缓冲进堆（nginx 单请求 200MB，缓冲不起）
            meta.setContentLength(declaredSize);
        }
        oss.putObject(bucket, key, counted, meta);
        return new StoredBlob(key, counted.count);
    }

    @Override
    public StoredBlob putPersistent(Long userId, String blobId, InputStream content, long declaredSize) {
        // Fail closed if bucket lifecycle policy would silently expire persistent backups.
        var rules = oss.getBucketLifecycle(bucket);
        if (rules != null) for (var rule : rules) {
            String prefix = rule.getPrefix() == null ? "" : rule.getPrefix();
            if (rule.getStatus() == com.aliyun.oss.model.LifecycleRule.RuleStatus.Enabled
                    && ("mobile-backup/".startsWith(prefix) || prefix.startsWith("mobile-backup/"))
                    && (rule.getExpirationDays() != 0 || rule.getExpirationTime() != null)) {
                throw new IllegalStateException("Backup storage lifecycle must exclude mobile-backup/");
            }
        }
        String key = "mobile-backup/" + userId + "/" + blobId;
        CountingInputStream counted = new CountingInputStream(content);
        ObjectMetadata meta = new ObjectMetadata();meta.setContentLength(declaredSize);
        try {
            oss.putObject(bucket, key, counted, meta);
            return new StoredBlob(key,counted.count);
        } catch (RuntimeException e) { throw new PersistentWriteException(new StoredBlob(key,counted.count),e); }
    }

    @Override
    public boolean ownedLocator(Long userId,String locator) {
        if(userId==null || locator==null || locator.startsWith("/") || locator.contains("\\")) return false;
        for(String prefix:java.util.List.of(keyPrefix+userId+"/","mobile-backup/"+userId+"/")) {
            if(locator.startsWith(prefix)) {
                String name=locator.substring(prefix.length());
                if(!name.isBlank() && !name.contains("/") && !name.equals(".") && !name.equals("..")) return true;
            }
        }
        return false;
    }

    /** The slash at the end keeps account 12 apart from 123. */
    private List<String> prefixes(Long userId) { return List.of(keyPrefix + userId + "/", "mobile-backup/" + userId + "/"); }

    @Override
    public List<StoredObject> stored(Long userId) {
        List<StoredObject> found = new ArrayList<>();
        for (String prefix : prefixes(userId)) {
            String next = null;
            do {
                ListObjectsV2Request page = new ListObjectsV2Request(bucket, prefix);
                page.setMaxKeys(1000);
                page.setContinuationToken(next);
                ListObjectsV2Result result = oss.listObjectsV2(page);
                result.getObjectSummaries().forEach(o -> found.add(new StoredObject(o.getKey(), o.getLastModified().toInstant())));
                next = result.isTruncated() ? result.getNextContinuationToken() : null;
            } while (next != null);
        }
        return found;
    }

    /** A bucket that never kept versions answers without a status; one that stopped keeping them still has the old ones. */
    @Override
    public void requireNoOldVersions() {
        String status = oss.getBucketVersioning(bucket).getStatus();
        if (status != null && !BucketVersioningConfiguration.OFF.equals(status)) throw new IllegalStateException("the bucket keeps old versions");
    }

    @Override
    public void abortUploads(Long userId) {
        for (String prefix : prefixes(userId)) {
            for (MultipartUpload upload : unfinished(prefix))
                oss.abortMultipartUpload(new AbortMultipartUploadRequest(bucket, upload.getKey(), upload.getUploadId()));
            if (!unfinished(prefix).isEmpty()) throw new IllegalStateException("unfinished uploads are still there");
        }
    }

    private List<MultipartUpload> unfinished(String prefix) {
        List<MultipartUpload> found = new ArrayList<>();
        ListMultipartUploadsRequest page = new ListMultipartUploadsRequest(bucket);
        page.setPrefix(prefix);
        MultipartUploadListing result;
        do {
            result = oss.listMultipartUploads(page);
            found.addAll(result.getMultipartUploads());
            page.setKeyMarker(result.getNextKeyMarker());
            page.setUploadIdMarker(result.getNextUploadIdMarker());
        } while (result.isTruncated());
        return found;
    }

    /** 太小的不值得多一次往返；ownedLocator 已排除存量的本地路径。 */
    @Override
    public java.util.Optional<SignedDownload> signDownload(Long userId, String locator, long size) {
        if (signer == null || size < directMinBytes || !ownedLocator(userId, locator) || !exists(locator)) {
            return java.util.Optional.empty();
        }
        return java.util.Optional.of(signer.sign(locator));
    }

    @Override
    public InputStream open(String locator) throws IOException {
        if (isLegacyLocalPath(locator)) {
            return Files.newInputStream(Path.of(locator));
        }
        return oss.getObject(bucket, locator).getObjectContent();
    }

    @Override
    public boolean exists(String locator) {
        if (isLegacyLocalPath(locator)) {
            return Files.exists(Path.of(locator));
        }
        return oss.doesObjectExist(bucket, locator);
    }

    @Override
    public void deleteQuietly(String locator) {
        try {
            if (isLegacyLocalPath(locator)) {
                Files.deleteIfExists(Path.of(locator));
            } else {
                oss.deleteObject(bucket, locator);
            }
        } catch (Exception e) {
            // OSSException/ClientException 是 RuntimeException：catch-all 才保得住
            // 「删不掉不挡 ACK」的语义（形状照抄 MeetingOssClientImpl.deleteQuietly）
            // 只记异常类名：对象键与异常文字里可能带账号标识（dev-board#2701 复审第 4 轮 F5）
            log.warn("删除中转 blob 失败，留给桶生命周期兜底: {}", e.getClass().getSimpleName());
        }
    }

    private static boolean isLegacyLocalPath(String locator) {
        return locator.startsWith("/");
    }

    @Override
    public void close() {
        oss.shutdown();
    }

    /** put 需要真实写入字节数做配额账本，SDK 不回传，只能自己数。 */
    private static final class CountingInputStream extends FilterInputStream {
        long count;

        CountingInputStream(InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b >= 0) count++;
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n > 0) count += n;
            return n;
        }
    }
}
