// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version.objects;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** Lets tests of other packages choose how files are cloned. */
public final class TestCloner {
    public interface Clone { boolean clone(Path source, Path target) throws IOException; }

    private TestCloner() {}

    /** The real system call where it works; elsewhere a copy that brings the attributes along, as a clone does. */
    public static void on(LocalVersionObjectStore store, Path folder) throws IOException {
        if ("apfs".equals(Files.getFileStore(folder).type())) store.setClonerForTest(FileCloner.SYSTEM);
        else with(store, (source, target) -> {
            Files.copy(source, target, StandardCopyOption.COPY_ATTRIBUTES);
            return true;
        });
    }

    public static void with(LocalVersionObjectStore store, Clone clone) { store.setClonerForTest(clone::clone); }

    /** As on a disk that cannot clone. */
    public static void off(LocalVersionObjectStore store) {
        store.setClonerForTest(new FileCloner() {
            @Override public boolean canClone(Path source, Path targetDirectory) { return false; }
            @Override public boolean clone(Path source, Path target) { return false; }
        });
    }
}
