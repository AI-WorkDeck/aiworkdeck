// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.office;

import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.poi.openxml4j.util.ZipEntrySource;
import java.io.*;
import java.nio.file.Path;
import java.util.*;
import java.util.zip.ZipFile;

/** Per-inspection byte limits, without changing POI's process-wide compression-ratio policy. */
final class OfficeInspectionZip implements ZipEntrySource {
    private final ZipFile zip;
    private final Map<String, ZipArchiveEntry> entries = new LinkedHashMap<>();
    private final Map<String, Long> consumed = new HashMap<>();
    private long total;
    private boolean closed;
    OfficeInspectionZip(Path path) throws IOException {
        zip = new ZipFile(path.toFile());
        try {
            var all = zip.entries();
            while (all.hasMoreElements()) {
                var entry = all.nextElement();
                if (entries.size() >= 10000 || entries.put(entry.getName(), new ZipArchiveEntry(entry)) != null)
                    throw new IOException("OFFICE_INSPECTION_LIMIT");
            }
        } catch (IOException | RuntimeException failure) { zip.close(); throw failure; }
    }
    public Enumeration<? extends ZipArchiveEntry> getEntries() { return Collections.enumeration(entries.values()); }
    public ZipArchiveEntry getEntry(String name) { return entries.get(name); }
    public InputStream getInputStream(ZipArchiveEntry entry) throws IOException {
        return new FilterInputStream(zip.getInputStream(zip.getEntry(entry.getName()))) {
            long count;
            private void used(int n) throws IOException {
                if (n <= 0) return;
                count += n;
                long previous = consumed.getOrDefault(entry.getName(), 0L);
                if (count > previous) { total += count - previous; consumed.put(entry.getName(), count); }
                if (count > 64L * 1024 * 1024 || total > 256L * 1024 * 1024)
                    throw new IOException("OFFICE_INSPECTION_LIMIT");
            }
            public int read() throws IOException { int value = in.read(); used(value < 0 ? 0 : 1); return value; }
            public int read(byte[] bytes, int offset, int length) throws IOException {
                int n = in.read(bytes, offset, length); used(n); return n;
            }
            public long skip(long n) throws IOException {
                long skipped = 0; byte[] bytes = new byte[8192];
                while (skipped < n) { int read = read(bytes, 0, (int)Math.min(bytes.length, n - skipped)); if (read < 0) break; skipped += read; }
                return skipped;
            }
        };
    }
    public boolean isClosed() { return closed; }
    public void close() throws IOException { if (!closed) { closed = true; zip.close(); } }
}
