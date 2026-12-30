// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.mobile;

import com.aliyun.oss.OSS;
import com.aliyun.oss.OSSException;
import com.aliyun.oss.model.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * OSS 实现的契约测试（mock OSS，模式同 MeetingTranscriptionServiceTest）：
 * key 组装、真实字节计数、legacy 本地路径双读、删除失败不抛。
 */
class MobileRelayOssBlobStoreTest {

    private final OSS oss = mock(OSS.class);
    private final MobileRelayOssBlobStore store =
            new MobileRelayOssBlobStore(oss, "awd-mobile-relay", "mobile-relay/");

    @Test
    void persistentNamespaceRejectsWholeBucketExpirationAndAllowsRelayOnlyRule() throws Exception {
        var rule=new com.aliyun.oss.model.LifecycleRule("expire", "", com.aliyun.oss.model.LifecycleRule.RuleStatus.Enabled, 35);
        when(oss.getBucketLifecycle("awd-mobile-relay")).thenReturn(java.util.List.of(rule));
        assertThrows(IllegalStateException.class,()->store.putPersistent(1L,"id",new ByteArrayInputStream(new byte[1]),1));
        verify(oss,never()).putObject(anyString(),anyString(),any(InputStream.class),any(ObjectMetadata.class));
        rule.setPrefix("mobile-relay/");
        when(oss.putObject(anyString(),anyString(),any(InputStream.class),any(ObjectMetadata.class))).thenAnswer(inv -> {
            inv.getArgument(2,InputStream.class).readAllBytes();return new PutObjectResult();
        });
        var result=store.putPersistent(1L,"id",new ByteArrayInputStream(new byte[1]),1);
        assertEquals("mobile-backup/1/id",result.locator());assertEquals(1,result.size());
    }

    @Test
    void putComposesKeyAndCountsRealBytes() {
        when(oss.putObject(anyString(), anyString(), any(InputStream.class), any(ObjectMetadata.class)))
                .thenAnswer(inv -> {
                    // 模拟 SDK 消费整个流
                    inv.getArgument(2, InputStream.class).readAllBytes();
                    return new PutObjectResult();
                });

        byte[] payload = "JPEG-BYTES".getBytes(StandardCharsets.UTF_8);
        MobileRelayBlobStore.StoredBlob stored =
                store.put(42L, "abc-def", new ByteArrayInputStream(payload), payload.length);

        assertEquals("mobile-relay/42/abc-def", stored.locator());
        assertEquals(payload.length, stored.size(), "size 必须是真实读到的字节数");

        ArgumentCaptor<ObjectMetadata> meta = ArgumentCaptor.forClass(ObjectMetadata.class);
        verify(oss).putObject(eq("awd-mobile-relay"), eq("mobile-relay/42/abc-def"),
                any(InputStream.class), meta.capture());
        assertEquals(payload.length, meta.getValue().getContentLength(),
                "必须带 Content-Length，否则 SDK 全量缓冲进堆");
    }

    @Test
    void openAndExistsRouteKeysToOss() throws Exception {
        OSSObject obj = new OSSObject();
        obj.setObjectContent(new ByteArrayInputStream("x".getBytes(StandardCharsets.UTF_8)));
        when(oss.getObject("awd-mobile-relay", "mobile-relay/1/k")).thenReturn(obj);
        when(oss.doesObjectExist("awd-mobile-relay", "mobile-relay/1/k")).thenReturn(true);

        assertTrue(store.exists("mobile-relay/1/k"));
        assertEquals("x", new String(store.open("mobile-relay/1/k").readAllBytes(), StandardCharsets.UTF_8));
    }

    @Test
    void legacyAbsolutePathsBypassOss(@TempDir Path dir) throws Exception {
        Path legacy = dir.resolve("blob");
        Files.writeString(legacy, "legacy-bytes");

        assertTrue(store.exists(legacy.toString()));
        assertEquals("legacy-bytes",
                new String(store.open(legacy.toString()).readAllBytes(), StandardCharsets.UTF_8));

        store.deleteQuietly(legacy.toString());
        assertFalse(Files.exists(legacy), "legacy 路径的删除仍走文件系统");
        verifyNoInteractions(oss);
    }

    @Test
    void deleteQuietlyNeverThrows() {
        doThrow(new OSSException("boom")).when(oss).deleteObject(anyString(), anyString());
        assertDoesNotThrow(() -> store.deleteQuietly("mobile-relay/1/k"),
                "删不掉不该挡住 ACK/TTL 的行级操作");
    }

    /** dev-board#2701 第 4 轮：删除失败的日志只记异常类名，不写对象键与异常文字。 */
    @Test
    void deleteFailureLogKeepsOnlyExceptionClass() {
        String key = "mobile-relay/13800000000/awdk_synthetic_test_value";
        doThrow(new OSSException("cannot delete " + key)).when(oss).deleteObject(anyString(), anyString());
        try (var logs = new com.checkba.util.CapturedLogs(MobileRelayOssBlobStore.class.getName())) {
            store.deleteQuietly(key);
            String out = logs.text();
            assertFalse(out.contains("13800000000"), out);
            assertFalse(out.contains("awdk_synthetic_test_value"), out);
            assertTrue(out.contains("OSSException"), out);
        }
    }

    /** dev-board#2715: a bucket that never kept versions answers without a status. */
    @Test
    void onlyABucketThatNeverKeptVersionsCountsAsHavingNone() {
        when(oss.getBucketVersioning("awd-mobile-relay")).thenReturn(new BucketVersioningConfiguration(null));
        assertDoesNotThrow(store::requireNoOldVersions);
        for (String status : List.of(BucketVersioningConfiguration.ENABLED, BucketVersioningConfiguration.SUSPENDED)) {
            when(oss.getBucketVersioning("awd-mobile-relay")).thenReturn(new BucketVersioningConfiguration(status));
            assertThrows(IllegalStateException.class, store::requireNoOldVersions, status);
        }
        when(oss.getBucketVersioning("awd-mobile-relay")).thenThrow(new OSSException("no permission"));
        assertThrows(OSSException.class, store::requireNoOldVersions);
    }

    @Test
    void oneAccountsObjectsAreListedToTheLastPageAndNoOtherAccounts() {
        when(oss.listObjectsV2(any(ListObjectsV2Request.class))).thenAnswer(inv -> {
            ListObjectsV2Request asked = inv.getArgument(0);
            assertEquals("awd-mobile-relay", asked.getBucketName());
            ListObjectsV2Result page = new ListObjectsV2Result();
            boolean first = asked.getContinuationToken() == null;
            OSSObjectSummary found = new OSSObjectSummary();
            found.setKey(asked.getPrefix() + (first ? "a" : "b"));
            found.setLastModified(new Date(5000));
            page.addObjectSummary(found);
            page.setTruncated(first);
            page.setNextContinuationToken(first ? "more" : null);
            return page;
        });
        assertEquals(List.of("mobile-relay/12/a", "mobile-relay/12/b", "mobile-backup/12/a", "mobile-backup/12/b"),
                store.stored(12L).stream().map(MobileRelayBlobStore.StoredObject::locator).toList());
        assertEquals(java.time.Instant.ofEpochMilli(5000), store.stored(12L).get(0).modifiedAt());
    }

    @Test
    void uploadsNeverFinishedAreEndedAndCheckedAgain() {
        List<MultipartUpload> open = new ArrayList<>();
        for (String key : List.of("mobile-relay/12/a", "mobile-backup/12/b", "mobile-backup/123/c")) {
            MultipartUpload upload = new MultipartUpload();
            upload.setKey(key);
            upload.setUploadId("upload-" + key);
            open.add(upload);
        }
        when(oss.listMultipartUploads(any())).thenAnswer(inv -> {
            MultipartUploadListing page = new MultipartUploadListing("awd-mobile-relay");
            open.stream().filter(u -> u.getKey().startsWith(inv.getArgument(0, ListMultipartUploadsRequest.class).getPrefix())).forEach(page::addMultipartUpload);
            return page;
        });
        assertThrows(IllegalStateException.class, () -> store.abortUploads(12L), "still listed afterwards");
        when(oss.abortMultipartUpload(any())).thenAnswer(inv -> {
            AbortMultipartUploadRequest asked = inv.getArgument(0);
            open.removeIf(u -> u.getKey().equals(asked.getKey()) && u.getUploadId().equals(asked.getUploadId()));
            return null;
        });
        store.abortUploads(12L);
        assertEquals(List.of("mobile-backup/123/c"), open.stream().map(MultipartUpload::getKey).toList());
    }
}
