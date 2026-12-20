// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version;

import org.eclipse.jgit.lib.Config;
import org.eclipse.jgit.storage.file.FileBasedConfig;
import org.eclipse.jgit.util.FS;
import org.eclipse.jgit.util.SystemReader;

/**
 * Eliminates JGit's cold-start OS/DNS probes on macOS and Windows (dev-board#2549).
 *
 * <p>On first repository init, JGit's default {@link SystemReader} triggers two expensive OS/network probes:
 * <ol>
 *   <li>{@code getHostname()} calls {@code InetAddress.getLocalHost().getCanonicalHostName()},
 *       which hits macOS mDNS/reverse-DNS timeouts (5–15 s) whenever a commit falls back to a
 *       default committer identity.</li>
 *   <li>{@code openSystemConfig()} calls {@code FS.getGitSystemConfig()} ->
 *       {@code FS_POSIX.discoverGitExe()}, spawning {@code bash --login -c "which git"},
 *       {@code /usr/bin/git --version} (which can trigger Apple's xcrun shim), and
 *       {@code git config --system --show-origin --list -z}.</li>
 * </ol>
 *
 * <p>Note: we deliberately do NOT enable {@code FS.FileStoreAttributes.setBackground(true)} because
 * JGit's background probe thread writes temporary {@code probe-*} files into {@code gitDir} on
 * {@code ForkJoinPool.commonPool}, racing with synchronous {@link ProjectRepoService#deleteRepository}.
 *
 * <p>AI WorkDeck's internal version repositories are fully self-contained and never rely on
 * machine-wide {@code /etc/gitconfig} or a user's personal {@code ~/.gitconfig} (which could
 * otherwise inject GPG signing, hooks, autocrlf, or global excludes). Installing this reader
 * once per JVM keeps local folder open baselines fast and deterministic.
 */
public final class JGitFastEnvironment {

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
            @Override public boolean isOutdated() { return false; }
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
        public FileBasedConfig openUserConfig(Config parent, FS fs) {
            return emptyConfig(parent, fs);
        }
    }
}
