// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.storage;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** 在 Mac 和 Linux 上模拟 Windows：没有写权限的文件和目录不让删，占用着的也不让删。用完要 close。 */
public final class WindowsLikeDisk implements OwnedTree.Disk, AutoCloseable {
    /** 被别的程序占着的。 */
    public final Set<Path> inUse = ConcurrentHashMap.newKeySet();
    /** 去掉过只读的。 */
    public final Set<Path> cleared = ConcurrentHashMap.newKeySet();
    /** 删占用着的文件的次数。 */
    public final AtomicInteger refused = new AtomicInteger();

    public WindowsLikeDisk() { OwnedTree.disk = this; }

    @Override public void delete(Path path) throws IOException {
        if (inUse.contains(path)) {
            refused.incrementAndGet();
            throw new FileSystemException(path.toString(), null, "in use");
        }
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS) && readOnly(path)) throw new AccessDeniedException(path.toString());
        Files.deleteIfExists(path);
    }

    @Override public boolean readOnly(Path path) throws IOException {
        return !Files.isSymbolicLink(path) && !Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS).contains(PosixFilePermission.OWNER_WRITE);
    }

    @Override public void setReadOnly(Path path, boolean readOnly) throws IOException {
        if (!readOnly) cleared.add(path);
        var permissions = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS);
        if (readOnly) permissions.remove(PosixFilePermission.OWNER_WRITE);
        else permissions.add(PosixFilePermission.OWNER_WRITE);
        Files.setPosixFilePermissions(path, permissions);
    }

    @Override public void close() { OwnedTree.disk = OwnedTree.SYSTEM; }
}
