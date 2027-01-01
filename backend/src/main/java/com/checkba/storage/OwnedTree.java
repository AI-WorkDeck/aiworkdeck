// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.storage;

import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.DosFileAttributeView;
import java.util.ArrayList;
import java.util.List;

/**
 * 删掉应用自己建的一整个目录（dev-board#3137）。
 *
 * <p>JGit 把写好的对象和包都设成只读，Windows 不让删只读的文件和目录，版本库因此永远删不掉。这里只在系统拒绝删除、
 * 并且那一项确实是只读时，去掉那一项的只读再删，还是删不掉就改回只读，别的一概不改。
 *
 * <p>符号链接和 Windows 的目录联接只删链接本身，不进去。{@code Files.walk} 认不出目录联接（它不算符号链接，
 * 却算目录），会走进去删掉外面的东西，所以自己遍历。
 */
public final class OwnedTree {
    private OwnedTree() {}

    /** 和系统打交道的三步；测试换掉它，在 Mac 和 Linux 上模拟 Windows 的拒绝。 */
    interface Disk {
        void delete(Path path) throws IOException;
        boolean readOnly(Path path) throws IOException;
        void setReadOnly(Path path, boolean readOnly) throws IOException;
    }

    static final Disk SYSTEM = new Disk() {
        @Override public void delete(Path path) throws IOException { Files.deleteIfExists(path); }

        @Override public boolean readOnly(Path path) throws IOException {
            DosFileAttributeView view = dos(path);
            return view != null && view.readAttributes().isReadOnly();
        }

        @Override public void setReadOnly(Path path, boolean readOnly) throws IOException { dos(path).setReadOnly(readOnly); }

        private DosFileAttributeView dos(Path path) {
            return Files.getFileAttributeView(path, DosFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        }
    };

    static volatile Disk disk = SYSTEM;

    /** 删的同时还有人往里写时再来几遍；还不行就抛出，留给调用方。目录不在就什么都不做。 */
    public static void delete(Path root) throws IOException {
        for (int attempt = 1; Files.exists(root, LinkOption.NOFOLLOW_LINKS); attempt++) {
            try {
                List<Path> all = entries(root);
                for (int i = all.size() - 1; i >= 0; i--) deleteOne(all.get(i));
            } catch (IOException e) {
                if (attempt >= 5) throw e;
            }
        }
    }

    /** 目录本身和里面的每一项，上级在前；链接列出来但不进去。 */
    public static List<Path> entries(Path root) throws IOException {
        List<Path> all = new ArrayList<>();
        collect(root, all);
        return all;
    }

    /** 真正的目录，不是符号链接，也不是目录联接。 */
    public static boolean realDirectory(Path path) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        return attributes.isDirectory() && !attributes.isOther();
    }

    public static boolean readOnly(Path path) throws IOException { return disk.readOnly(path); }

    private static void collect(Path path, List<Path> all) throws IOException {
        boolean directory;
        try {
            directory = realDirectory(path);
        } catch (NoSuchFileException gone) {
            return;
        }
        all.add(path);
        if (!directory) return;
        List<Path> children = new ArrayList<>();
        try (var stream = Files.newDirectoryStream(path)) {
            stream.forEach(children::add);
        } catch (DirectoryIteratorException e) {
            throw e.getCause();
        }
        children.sort(null);
        for (Path child : children) collect(child, all);
    }

    private static void deleteOne(Path path) throws IOException {
        Disk disk = OwnedTree.disk;
        try {
            disk.delete(path);
        } catch (FileSystemException refused) {
            boolean readOnly;
            try {
                readOnly = disk.readOnly(path);
            } catch (IOException | RuntimeException unknown) {
                refused.addSuppressed(unknown);
                throw refused;
            }
            if (!readOnly) throw refused;
            disk.setReadOnly(path, false);
            try {
                disk.delete(path);
            } catch (IOException inUse) {
                // 没删成就改回去，留下的还是原来的样子
                try {
                    disk.setReadOnly(path, true);
                } catch (IOException | RuntimeException e) {
                    inUse.addSuppressed(e);
                }
                throw inUse;
            }
        }
    }
}
