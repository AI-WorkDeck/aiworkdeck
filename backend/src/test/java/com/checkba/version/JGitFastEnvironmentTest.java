// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version;

import org.eclipse.jgit.storage.file.FileBasedConfig;
import org.eclipse.jgit.util.FS;
import org.eclipse.jgit.util.SystemReader;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * dev-board#2549: Local folder open baseline commit took 16.3 s on macOS because JGit's default
 * SystemReader calls InetAddress.getLocalHost().getCanonicalHostName() (5-15 s mDNS timeout) and
 * FS_POSIX.discoverGitExe() spawns bash --login / /usr/bin/git --version / git config --system,
 * while FS.FileStoreAttributes probes filesystem timestamp resolution synchronously.
 */
class JGitFastEnvironmentTest {

    @Test
    void installShortCircuitsHostnameSystemConfigUserConfigAndSetsBackgroundProbe() {
        JGitFastEnvironment.install();
        SystemReader reader = SystemReader.getInstance();

        assertEquals("localhost", reader.getHostname(),
                "getHostname must return localhost immediately without DNS/mDNS lookup");

        AtomicBoolean discoveredGit = new AtomicBoolean(false);
        FS spyFs = new FS(FS.DETECTED) {
            @Override public FS newInstance() { return this; }
            @Override public boolean supportsExecute() { return false; }
            @Override public boolean canExecute(java.io.File f) { return false; }
            @Override public boolean setExecute(java.io.File f, boolean canExec) { return false; }
            @Override public ProcessBuilder runInShell(String cmd, String[] args) { throw new AssertionError("no shell"); }
            @Override public boolean isCaseSensitive() { return true; }
            @Override public boolean retryFailedLockFileCommit() { return false; }
            @Override protected java.io.File discoverGitExe() {
                discoveredGit.set(true);
                throw new AssertionError("must not discover external git executable");
            }
            @Override public java.io.File getGitSystemConfig() {
                discoveredGit.set(true);
                throw new AssertionError("must not probe system git config");
            }
        };

        FileBasedConfig sysCfg = reader.openSystemConfig(null, spyFs);
        assertNull(sysCfg.getFile(), "system config must be an empty in-memory no-op config");
        assertFalse(sysCfg.isOutdated());
        assertFalse(discoveredGit.get(), "opening system config must never touch FS.getGitSystemConfig or discoverGitExe");

        FileBasedConfig userCfg = reader.openUserConfig(null, spyFs);
        assertNull(userCfg.getFile(), "user config must be an empty in-memory no-op config so personal ~/.gitconfig cannot break or stall internal repos");
        assertFalse(userCfg.isOutdated());
        assertTrue(JGitFastEnvironment.isInstalled());
    }
}
