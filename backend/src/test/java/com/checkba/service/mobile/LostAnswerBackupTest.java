// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.checkba.model.entity.MobileFileBackup;
import com.checkba.model.entity.ProjectFile;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingResponseWrapper;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.atomic.*;

import static org.junit.jupiter.api.Assertions.*;

/** dev-board#3198: the cloud stored the copy, only its answer was lost (502). The next run must not make a second one. */
class LostAnswerBackupTest extends DesktopBackupFixture {
    static final AtomicBoolean LOSE_NEXT = new AtomicBoolean();
    static final AtomicInteger PUTS = new AtomicInteger();

    @TestConfiguration(proxyBeanMethods = false)
    static class LostAnswers {
        @Bean Filter loseAnAnswer() {
            return new OncePerRequestFilter() {
                @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                        throws ServletException, IOException {
                    if (!"PUT".equals(request.getMethod()) || !request.getRequestURI().endsWith("/api/mobile/backup/files")) {
                        chain.doFilter(request, response);
                        return;
                    }
                    PUTS.incrementAndGet();
                    if (!LOSE_NEXT.compareAndSet(true, false)) { chain.doFilter(request, response); return; }
                    var handled = new ContentCachingResponseWrapper(response);
                    chain.doFilter(request, handled);
                    assertEquals(200, handled.getStatus());
                    response.reset();
                    response.setStatus(502);
                }
            };
        }
    }

    private void change(Desktop desktop, ProjectFile file, String content) throws Exception {
        Files.writeString(desktop.home.resolve(file.getFilePath()), content);
        file.setFileSize(Files.size(desktop.home.resolve(file.getFilePath())));
    }

    private static List<MobileFileBackup> current(Desktop desktop) {
        return desktop.rows().stream().filter(row -> !row.isPendingDeletion()).toList();
    }

    @Test void aStoredCopyWhoseAnswerWasLostIsNotSentOrKeptTwice() throws Exception {
        Desktop desktop = new Desktop(1);
        ProjectFile file = desktop.tree.get(0);
        change(desktop, file, "synthetic, second version");
        PUTS.set(0); LOSE_NEXT.set(true);
        desktop.worker.syncFileBackups();
        assertFalse(LOSE_NEXT.get(), "the answer really was lost");
        assertEquals(1, PUTS.get());
        desktop.worker.syncFileBackups();
        assertEquals(1, PUTS.get(), "the next run finds the copy in the cloud");
        service.cleanDeleted();
        assertEquals(1, desktop.rows().size());
        assertEquals(1, current(desktop).size());
        assertEquals(Map.of("exhibit-1.pdf", "synthetic, second version"), desktop.onPhone());
        assertEquals((long) file.getFileSize(), quota.usedBytes(desktop.userId));
    }

    @Test void aChangeMadeAfterTheLostAnswerWins() throws Exception {
        Desktop desktop = new Desktop(1);
        ProjectFile file = desktop.tree.get(0);
        change(desktop, file, "second");
        LOSE_NEXT.set(true);
        desktop.worker.syncFileBackups();
        change(desktop, file, "the third version");
        desktop.worker.syncFileBackups();
        service.cleanDeleted();
        assertEquals(1, current(desktop).size());
        assertEquals(Map.of("exhibit-1.pdf", "the third version"), desktop.onPhone());
        assertEquals((long) file.getFileSize(), quota.usedBytes(desktop.userId));
    }

    @Test void theSameBytesSentTwiceCountOnce() throws Exception {
        Desktop desktop = new Desktop(1);
        ProjectFile file = desktop.tree.get(0);
        byte[] content = "sent twice".getBytes(StandardCharsets.UTF_8);
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        for (int i = 0; i < 2; i++) service.put(desktop.userId, desktop.device, "42", file.getId().toString(), file.getUid(),
                file.getName(), file.getName(), null, sha, new ByteArrayInputStream(content), content.length);
        assertEquals(1, current(desktop).size());
        service.cleanDeleted();
        assertEquals(1, desktop.rows().size());
        assertEquals((long) content.length, quota.usedBytes(desktop.userId));
    }
}
