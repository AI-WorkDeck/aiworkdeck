// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * dev-board#2536: the first auto-enable of version recording races a reader.
 *
 * <p>A reader (the version panel's status read, a timeline read, a test's wait loop) that saw the
 * repository as "initialised" while the auto-enable thread was still inside {@code repo.create()}
 * opened it; the identity guard took the half-made repository for a legacy one and stamped its config,
 * colliding with create()'s own config save ({@code LockFailedException} on {@code config.lock}).
 * init failed, auto-enable swallowed it, and the project kept {@code objects/} with no branch: every
 * later attempt returned early on "already initialised", so recording silently never started.
 *
 * <p>Every round must end with the initial version on the main branch.
 */
class AutoEnableReaderRaceTest {

    private static final int ROUNDS = 40;

    @Test
    void readersDuringFirstAutoEnableNeverLeaveAHalfMadeRepository(@TempDir Path tmp) throws Exception {
        List<String> failures = new ArrayList<>();
        for (int round = 1; round <= ROUNDS; round++) {
            long id = 3000L + round;
            VersionTestRig rig = VersionTestRig.managed(tmp.resolve("r" + round), id, "uid-" + round);
            Files.createDirectories(rig.repo.workTree(id));
            Files.writeString(rig.repo.workTree(id).resolve("合同.txt"), "初稿 " + round);

            AtomicBoolean stop = new AtomicBoolean();
            CountDownLatch started = new CountDownLatch(1);
            Thread reader = new Thread(() -> {
                started.countDown();
                while (!stop.get()) {
                    // What the status / timeline endpoints do: check, then read.
                    try {
                        if (rig.repo.isInitialized(id)) rig.repo.log(id, "HEAD", 10);
                    } catch (RuntimeException ignored) {
                        // A failed read is fine; what matters is what it does to the repository.
                    }
                }
            }, "reader-" + round);
            reader.start();
            started.await();
            rig.lifecycle.autoEnableNow(id, 9100L, "陆知微");
            stop.set(true);
            reader.join();

            String main = rig.repo.mainBranch();
            if (!Files.exists(rig.repo.gitDir(id).resolve("refs/heads/" + main))) {
                failures.add("round " + round + ": no initial version on " + main);
            } else if (rig.repo.log(id, main, 10).size() != 1) {
                failures.add("round " + round + ": expected exactly the initial version");
            }
        }
        assertEquals(List.of(), failures);
    }
}
