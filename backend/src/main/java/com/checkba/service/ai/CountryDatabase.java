// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.maxmind.db.CHMCache;
import com.maxmind.db.Reader;
import lombok.extern.slf4j.Slf4j;

import java.io.File;
import java.net.InetAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Country of an IP address from an mmdb file on this machine (DB-IP "IP to Country Lite"), dev-board#2990. The same rules as
 * the website's {@code lib/platform-ai/geoip.ts}: anything missing, unreadable, unknown or older than {@link #MAX_AGE} is null.
 * No request leaves the machine, and no address or country is logged.
 */
@Slf4j
class CountryDatabase {

    /** The file is published monthly; an older one would put too many addresses in the wrong country. */
    static final Duration MAX_AGE = Duration.ofDays(45), WARN_AGE = Duration.ofDays(35);

    /** Address literals only, so that {@link InetAddress#getByName} never asks a name server. */
    private static final Pattern LITERAL = Pattern.compile("\\d{1,3}(\\.\\d{1,3}){3}|[0-9A-Fa-f:.]*:[0-9A-Fa-f:.]*");

    private final File file;
    private final Supplier<Instant> clock;
    private Reader reader;
    private long modified = -1, size = -1;
    private String problem;

    CountryDatabase(File file, Supplier<Instant> clock) {
        this.file = file;
        this.clock = clock;
    }

    /** ISO 3166-1 alpha-2, or null. Never throws. */
    synchronized String country(String address) {
        if (address == null || !LITERAL.matcher(address).matches()) return null;
        try {
            Reader db = open();
            if (db == null) return null;
            Map<?, ?> row = db.get(InetAddress.getByName(address), Map.class);
            String code = row != null && row.get("country") instanceof Map<?, ?> c && c.get("iso_code") instanceof String s
                    ? s.trim().toUpperCase(Locale.ROOT) : "";
            return code.matches("[A-Z]{2}") && !code.equals("ZZ") && !code.equals("XX") ? code : null;
        } catch (Exception e) {
            report("cannot be read (" + e.getClass().getSimpleName() + ")");
            return null;
        }
    }

    private Reader open() throws Exception {
        long nowModified = file.lastModified(), nowSize = file.length();
        if (nowSize == 0) {
            close();
            report("is missing or empty");
            return null;
        }
        if (reader == null || nowModified != modified || nowSize != size) {
            close();
            // In memory: the monthly update may replace the file at any moment.
            reader = new Reader(file, Reader.FileMode.MEMORY, new CHMCache());
            modified = nowModified;
            size = nowSize;
        }
        Duration age = Duration.between(reader.getMetadata().buildTime(), clock.get());
        if (age.compareTo(MAX_AGE) > 0) {
            report("is older than " + MAX_AGE.toDays() + " days and is not used");
            return null;
        }
        report(age.compareTo(WARN_AGE) > 0 ? "is older than " + WARN_AGE.toDays() + " days, update it soon" : null);
        return reader;
    }

    private void close() throws Exception {
        Reader old = reader;
        reader = null;
        if (old != null) old.close();
    }

    /** One line per distinct problem of the file, never about a person. */
    private void report(String now) {
        if (now != null && !now.equals(problem)) log.error("Country database {}: closed-weight models depend on it", now);
        problem = now;
    }
}
