// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.aliyun.oss.OSS;
import com.aliyun.oss.model.*;
import java.io.InputStream;
import java.util.*;

/** One key can only read originals and add copies, the other can only list and delete copies; neither can do both. */
public final class OssBackupCopyStore implements BackupCopyStore, AutoCloseable {
    private static final String ROOT = "mobile-backup/";
    private final OSS copier, cleaner;
    private final String originals, copies;

    public OssBackupCopyStore(OSS copier, OSS cleaner, String originals, String copies) {
        this.copier = copier; this.cleaner = cleaner; this.originals = originals; this.copies = copies;
    }

    /** Inside Aliyun; the bytes do not pass through this server. */
    @Override public void copy(Long userId, String path, long size) {
        if (!path.startsWith(ROOT + userId + "/")) throw new IllegalArgumentException("not a persistent backup of this account");
        var request = new CopyObjectRequest(originals, path, copies, path);
        request.addHeader("x-oss-forbid-overwrite", "true");
        request.setServerSideEncryption(ObjectMetadata.AES_256_SERVER_SIDE_ENCRYPTION);
        copier.copyObject(request);
        long copied = copier.getObjectMetadata(copies, path).getContentLength();
        // It stays where it is: an incomplete copy may be all there is, and the daily comparison names it.
        if (copied != size) throw new IllegalStateException("copy has " + copied + " bytes instead of " + size);
    }
    /** The slash at the end keeps account 12 apart from 123. */
    @Override public List<Copy> of(Long userId) { return list(ROOT + userId + "/"); }
    @Override public List<Copy> all() { return list(ROOT); }

    private List<Copy> list(String prefix) {
        List<Copy> found = new ArrayList<>();
        String next = null;
        do {
            var page = new ListObjectsV2Request(copies, prefix);
            page.setMaxKeys(1000);
            page.setContinuationToken(next);
            ListObjectsV2Result result = cleaner.listObjectsV2(page);
            for (var o : result.getObjectSummaries())
                found.add(new Copy(owner(o.getKey()), o.getKey(), o.getSize(), o.getLastModified().toInstant()));
            next = result.isTruncated() ? result.getNextContinuationToken() : null;
        } while (next != null);
        return found;
    }
    /** Null for a name this app did not give; it then belongs to nobody and is only reported. */
    private static Long owner(String key) {
        String[] parts = key.split("/", -1);
        return parts.length == 3 && parts[1].matches("\\d{1,18}") && !parts[2].isEmpty() ? Long.valueOf(parts[1]) : null;
    }
    @Override public void delete(Copy copy) { cleaner.deleteObject(copies, copy.path()); }
    @Override public InputStream open(Copy copy) { return copier.getObject(copies, copy.path()).getObjectContent(); }
    @Override public void close() { copier.shutdown(); cleaner.shutdown(); }
}
