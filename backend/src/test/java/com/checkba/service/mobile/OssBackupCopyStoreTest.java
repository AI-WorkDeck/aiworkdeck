// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.aliyun.oss.OSS;
import com.aliyun.oss.model.*;
import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** dev-board#3176: what is asked of the bucket, and which of the two keys asks. */
class OssBackupCopyStoreTest {
    final OSS copier = mock(OSS.class), cleaner = mock(OSS.class);
    final OssBackupCopyStore store = new OssBackupCopyStore(copier, cleaner, "originals", "copies");
    static final String KEY = "mobile-backup/12/a";

    private static ObjectMetadata size(long bytes) { var m = new ObjectMetadata(); m.setContentLength(bytes); return m; }
    private static OSSObjectSummary object(String key) {
        var o = new OSSObjectSummary(); o.setKey(key); o.setSize(3); o.setLastModified(new Date(1_000)); return o;
    }

    @Test void copiesUnderTheSameNameWithoutOverwriting() {
        when(copier.getObjectMetadata("copies", KEY)).thenReturn(size(3));
        store.copy(12L, KEY, 3);
        verify(copier).copyObject(argThat((CopyObjectRequest r) -> r.getSourceBucketName().equals("originals") && r.getDestinationBucketName().equals("copies")
                && r.getSourceKey().equals(KEY) && r.getDestinationKey().equals(KEY) && "true".equals(r.getHeaders().get("x-oss-forbid-overwrite"))));
        verifyNoInteractions(cleaner);
    }
    @Test void anIncompleteCopyIsAFailure() {
        when(copier.getObjectMetadata("copies", KEY)).thenReturn(size(2));
        assertThrows(IllegalStateException.class, () -> store.copy(12L, KEY, 3));
    }
    @Test void onlyPersistentBackupsOfThatAccountAreCopied() {
        for (String path : List.of("mobile-backup/123/a", "mobile-relay/12/a", "mobile-backup/12"))
            assertThrows(IllegalArgumentException.class, () -> store.copy(12L, path, 3));
        verifyNoInteractions(copier);
    }
    @Test void listsEveryPageAndDeletesWithTheOtherKey() {
        var first = new ListObjectsV2Result(); first.setTruncated(true); first.setNextContinuationToken("next");
        first.addObjectSummary(object(KEY));
        var last = new ListObjectsV2Result(); last.addObjectSummary(object("mobile-backup/12/b")); last.addObjectSummary(object("mobile-backup/odd"));
        when(cleaner.listObjectsV2(any(ListObjectsV2Request.class))).thenReturn(first, last);
        var found = store.of(12L);
        assertEquals(Arrays.asList(12L, 12L, null), found.stream().map(BackupCopyStore.Copy::userId).toList());
        verify(cleaner, times(2)).listObjectsV2(argThat((ListObjectsV2Request r) -> r.getPrefix().equals("mobile-backup/12/") && r.getBucketName().equals("copies")));
        store.delete(found.get(0));
        verify(cleaner).deleteObject("copies", KEY);
        verifyNoInteractions(copier);
    }

    // ---------- settings ----------

    private static final String[] ALL = { "mobile.backup-copy.enabled=true", "mobile.relay.oss.enabled=true", "mobile.relay.oss.bucket=originals", "mobile.relay.oss.access-key-id=app",
            "mobile.backup-copy.endpoint=oss-cn-beijing-internal.aliyuncs.com", "mobile.backup-copy.bucket=copies", "mobile.backup-copy.copy-key-id=copy", "mobile.backup-copy.copy-key-secret=x",
            "mobile.backup-copy.clean-key-id=clean", "mobile.backup-copy.clean-key-secret=y" };
    private static ApplicationContextRunner server(String... more) {
        return new ApplicationContextRunner().withUserConfiguration(BackupCopyStorageConfig.class).withPropertyValues(more);
    }
    @Test void offUnlessSwitchedOn() { server().run(c -> assertFalse(c.containsBean("backupCopyStore"))); }
    @Test void onWithEverySetting() { server(ALL).run(c -> { assertNull(c.getStartupFailure()); assertNotNull(c.getBean(BackupCopyStore.class)); }); }
    @Test void halfOrMixedUpSettingsStopTheStart() {
        for (String wrong : List.of("mobile.relay.oss.enabled=false", "mobile.backup-copy.bucket=", "mobile.backup-copy.clean-key-secret=", "mobile.backup-copy.bucket=originals",
                "mobile.backup-copy.clean-key-id=copy", "mobile.backup-copy.copy-key-id=app"))
            server(ALL).withPropertyValues(wrong).run(c -> assertNotNull(c.getStartupFailure(), wrong));
    }
}
