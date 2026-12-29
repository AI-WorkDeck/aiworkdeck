// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version;

import org.eclipse.jgit.lib.Config;
import org.eclipse.jgit.storage.file.FileBasedConfig;
import org.eclipse.jgit.util.FS;
import org.eclipse.jgit.util.SystemReader;

/**
 * Eliminates JGit's cold-start OS/DNS/filesystem probes on macOS and Windows (dev-board#2549).
 *
 * <p>On first repository init, JGit's default {@link SystemReader} triggers three expensive probes:
 * <ol>
 *   <li>{@code getHostname()} calls {@code InetAddress.getLocalHost().getCanonicalHostName()},
 *       which hits macOS mDNS/reverse-DNS timeouts (5–15 s) whenever a commit falls back to a
 *       default committer identity.</li>
 *   <li>{@code openSystemConfig()} calls {@code FS.getGitSystemConfig()} ->
 *       {@code FS_POSIX.discoverGitExe()}, spawning {@code bash --login -c "which git"},
 *       {@code /usr/bin/git --version} (which can trigger Apple's xcrun shim), and
 *       {@code git config --system --show-origin --list -z}.</li>
 *   <li>{@code FS.FileStoreAttributes.get(Path)} looks up {@code [filesystem "<store>"]}
 *       {@code timestampResolution} / {@code minRacyThreshold} in {@code getUserConfig()}; on a
 *       cache miss it runs {@code measureFsTimestampResolution()} + {@code measureMinimalRacyInterval()}
 *       by creating and stat-ing temporary {@code probe-*} files inside {@code gitDir} for 3+ seconds.
 *       Pre-seeding conservative fallback values ({@code 2 seconds} / {@code 0 microseconds}, matching
 *       JGit's own {@code FALLBACK_FILESTORE_ATTRIBUTES}) avoids both the 3+ s cold stall and any
 *       temporary {@code probe-*} files racing with {@link ProjectRepoService#deleteRepository}.</li>
 * </ol>
 *
 * <p>the product's internal version repositories are fully self-contained and never rely on
 * machine-wide {@code /etc/gitconfig}, {@code ~/.config/jgit/config}, or a user's personal
 * {@code ~/.gitconfig} (which could otherwise inject GPG signing, hooks, autocrlf, or global
 * excludes). Note: isolating {@code ~/.gitconfig} also excludes {@code [http]} proxy/TLS keys
 * from personal git config; JVM/OS proxy and truststore settings still apply normally.
 * Installing this reader once per JVM keeps local folder open baselines fast and deterministic.
 */
public final class JGitFastEnvironment {

    static final String FALLBACK_TIMESTAMP_RESOLUTION = "2 seconds";
    static final String FALLBACK_MIN_RACY_THRESHOLD = "0 microseconds";

    private static volatile boolean installed = false;

    private JGitFastEnvironment() { }

    public static synchronized void install() {
        SystemReader current = SystemReader.getInstance();
        if (current instanceof FastSystemReader) {
            installed = true;
            return;
        }
        SystemReader.setInstance(new FastSystemReader(current));
        installed = true;
    }

    static boolean isInstalled() {
        return installed && SystemReader.getInstance() instanceof FastSystemReader;
    }

    private static FileBasedConfig emptyConfig(Config parent, FS fs) {
        return new FileBasedConfig(parent, null, fs) {
            @Override public void load() { }
            @Override public void save() { }
            @Override public boolean isOutdated() { return false; }
        };
    }

    private static FileBasedConfig userConfigWithFilesystemDefaults(Config parent, FS fs) {
        return new FileBasedConfig(parent, null, fs) {
            @Override public void load() { }
            @Override public void save() { }
            @Override public boolean isOutdated() { return false; }

            @Override
            public String getString(String section, String subsection, String name) {
                if ("filesystem".equalsIgnoreCase(section)) {
                    if ("timestampResolution".equalsIgnoreCase(name)) {
                        return FALLBACK_TIMESTAMP_RESOLUTION;
                    }
                    if ("minRacyThreshold".equalsIgnoreCase(name)) {
                        return FALLBACK_MIN_RACY_THRESHOLD;
                    }
                }
                return super.getString(section, subsection, name);
            }
        };
    }

    private static final class FastSystemReader extends SystemReader.Delegate {
        FastSystemReader(SystemReader delegate) {
            super(delegate);
        }

        @Override
        public String getHostname() {
            return "localhost";
        }

        @Override
        public FileBasedConfig openSystemConfig(Config parent, FS fs) {
            return emptyConfig(parent, fs);
        }

        @Override
        public FileBasedConfig openJGitConfig(Config parent, FS fs) {
            return emptyConfig(parent, fs);
        }

        @Override
        public FileBasedConfig openUserConfig(Config parent, FS fs) {
            return userConfigWithFilesystemDefaults(parent, fs);
        }
    }
}
