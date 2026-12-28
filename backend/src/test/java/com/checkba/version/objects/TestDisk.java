// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version.objects;

import org.mockito.Mockito;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** Lets tests of other packages see, or refuse, what is forced to the disk. */
public final class TestDisk {
    public interface Forced { void force(Path path) throws IOException; }

    public static final long RESERVE_BYTES = VersionObjectSharing.RESERVE_BYTES;

    private TestDisk() {}

    /** {@code forced} is called when the content really is forced, not when the file is only opened. */
    public static void on(VersionObjectSharing sharing, Forced forced) {
        sharing.setOpenerForTest(path -> {
            FileChannel real = FileChannel.open(path, StandardOpenOption.READ);
            FileChannel seen = Mockito.mock(FileChannel.class);
            Mockito.doAnswer(call -> {
                try (real) {
                    forced.force(path);
                    real.force(call.getArgument(0));
                }
                return null;
            }).when(seen).force(Mockito.anyBoolean());
            return seen;
        });
    }
}
