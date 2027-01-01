// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** The country file on a server's disk (dev-board#2990): an answer, or null for everything that is not certain. */
class CountryDatabaseTest {
    @TempDir Path dir;
    private final Instant built = Instant.parse("2026-12-01T00:00:00Z");
    private Instant now = built.plus(Duration.ofDays(20));

    private CountryDatabase open(Path file) { return new CountryDatabase(file.toFile(), () -> now); }

    @Test
    @DisplayName("known addresses get their country; unknown ones, codes that mean unknown and anything that is not an address get none")
    void lookups() throws Exception {
        CountryDatabase db = open(CountryMmdb.write(dir.resolve("c.mmdb"), built));
        for (String c : new String[]{"US", "CN", "HK", "MO", "JP", "RU"}) assertEquals(c, db.country(CountryMmdb.ip(c)));
        assertEquals("CN", db.country("::ffff:203.0.113.9"));
        for (String none : new String[]{CountryMmdb.ip("ZZ"), CountryMmdb.ip("??"), "127.0.0.1", "10.0.0.4", "::1", "2001:db8::1", "", null,
                "localhost", "example.com", "198.51.100.7, 203.0.113.9", "999.1.1.1"}) assertNull(db.country(none), String.valueOf(none));
        assertEquals("US", db.country(CountryMmdb.ip("US")), "a refused address does not spoil the next one");
    }

    @Test
    @DisplayName("older than 45 days: not used any more; 40 days still is")
    void age() throws Exception {
        CountryDatabase db = open(CountryMmdb.write(dir.resolve("c.mmdb"), built));
        now = built.plus(Duration.ofDays(40));
        assertEquals("US", db.country(CountryMmdb.ip("US")));
        now = built.plus(Duration.ofDays(46));
        assertNull(db.country(CountryMmdb.ip("US")));
    }

    @Test
    @DisplayName("missing, empty and damaged files answer nothing; the monthly replacement is picked up without a restart")
    void files() throws Exception {
        Path file = dir.resolve("c.mmdb");
        CountryDatabase db = open(file);
        assertNull(db.country(CountryMmdb.ip("US")), "missing");
        Files.write(file, new byte[0]);
        assertNull(db.country(CountryMmdb.ip("US")), "empty");
        Files.write(file, new byte[500]);
        assertNull(db.country(CountryMmdb.ip("US")), "damaged");
        CountryMmdb.write(file, built, Map.of("198.51.100", "US"));
        assertEquals("US", db.country("198.51.100.7"));
        CountryMmdb.write(file, built, Map.of("198.51.100", "CN"));
        Files.setLastModifiedTime(file, FileTime.from(Instant.now().plusSeconds(60)));
        assertEquals("CN", db.country("198.51.100.7"), "same size, newer file");
        Files.delete(file);
        assertNull(db.country("198.51.100.7"), "deleted");
    }
}
