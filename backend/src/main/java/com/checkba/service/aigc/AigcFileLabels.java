// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.aigc;

import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.tools.ToolContext;
import com.checkba.service.ai.tools.ToolContextHolder;
import com.checkba.service.mobile.AigcLabel;
import com.checkba.service.site.AigcProvider;
import com.checkba.service.site.SiteProfileService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * When a file gets the implicit label of AI-generated content (dev-board#3049, GB 45438-2025). The record itself holds
 * the name of the service provider and a random number, nothing about the matter, the client or the lawyer.
 *
 * <ul>
 * <li>Only the desktop app of the mainland site ({@link AigcProvider}). A server never marks: with our brand and our
 *     account address a self-hosted one cannot be told from ours.</li>
 * <li>Only files the AI writes from scratch over the platform channel. With the user's own key or a model on this
 *     computer our provider did not make the content, and the record must not name a company that did not.</li>
 * <li>A file the user already has never gets a new record when the AI edits it. A record that is there is kept, also in
 *     what is made from the file (PDF, a redrawn picture): removing it is not allowed.</li>
 * </ul>
 * A new Word, PowerPoint or Excel file also gets the visible label "AI生成内容" (dev-board#3062) unless the user asked for
 * none; the record is there either way.
 *
 * Nothing here throws: a file that cannot be marked is delivered without a record.
 */
@Service
public class AigcFileLabels {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AigcFileLabels.class);

    /** Ledger sources of an answer the user exported or copied; every other one is a file the AI made. */
    static final String EXPORTED = "export-answer", COPIED = "copy-answer";

    private final boolean localMode;
    private final SiteProfileService sites;
    private final ChatModelFactory models;
    private final AigcLabelLedger ledger;
    /** Set by {@link VisibleLabelService}, which needs this class first. Nobody asked = the label is on. */
    private volatile BooleanSupplier noVisibleLabel = () -> false;

    public AigcFileLabels(@Value("${security.local-mode:false}") boolean localMode, SiteProfileService sites,
                          ChatModelFactory models, AigcLabelLedger ledger) {
        this.localMode = localMode;
        this.sites = sites;
        this.models = models;
        this.ledger = ledger;
    }

    /** A new file by the AI, inside a tool call. */
    public byte[] stamp(byte[] bytes, String ext, String source) {
        ToolContext ctx = ToolContextHolder.get();
        return stamp(bytes, ext, source, ctx == null ? null : ctx.userId(), ctx == null ? null : ctx.conversationId());
    }

    public byte[] stamp(byte[] bytes, String ext, String source, Long userId, String conversationId) {
        try {
            if (!AigcFileMark.supports(ext)) return bytes;
            String producer = generatedBy();
            if (producer == null) return bytes;
            // An exported answer has a rule of its own, exportAnswer().
            boolean may = AigcVisibleMark.supports(ext) && !EXPORTED.equals(source);
            byte[] shown = may && !visibleLabelOff() ? AigcVisibleMark.add(bytes, ext) : bytes;
            if (AigcFileMark.read(shown, ext) != null) return shown;
            String id = UUID.randomUUID().toString();
            byte[] marked = AigcFileMark.write(shown, ext, AigcLabel.content(producer, id));
            if (marked != shown) remember(id, source, userId, conversationId, may ? AigcVisibleMark.on(marked, ext) : null);
            return marked;
        } catch (RuntimeException e) {
            return unmarked(bytes, e);
        }
    }

    /**
     * An answer the user exports to Word, or sends out of the app: one line in the ledger either way, with the time and
     * whether the visible label was on it (dev-board#3062).
     *
     * @param record  every call of the conversation was the platform's, so the implicit record may name our provider
     * @param visible put "AI生成内容" on top; false = the user asked for no visible label
     */
    public byte[] exportAnswer(byte[] docx, Long userId, String conversationId, boolean record, boolean visible) {
        try {
            byte[] shown = visible ? AigcVisibleMark.docx(docx) : docx;
            String id = UUID.randomUUID().toString();
            String producer = record ? generatedBy() : null;
            byte[] marked = producer == null ? shown : AigcFileMark.write(shown, "docx", AigcLabel.content(producer, id));
            remember(id, EXPORTED, userId, conversationId, visible && AigcVisibleMark.onDocx(shown));
            return marked;
        } catch (RuntimeException e) {
            return unmarked(docx, e);
        }
    }

    /** An answer the user copied. Only the time, a number and the conversation, not the text. */
    public void copiedAnswer(Long userId, String conversationId, boolean visible) {
        remember(UUID.randomUUID().toString(), COPIED, userId, conversationId, visible);
    }

    public void stamp(Path file, String ext, String source) {
        ToolContext ctx = ToolContextHolder.get();
        stamp(file, ext, source, ctx == null ? null : ctx.userId(), ctx == null ? null : ctx.conversationId());
    }

    /** {@code file} is replaced in one step or left alone. */
    public void stamp(Path file, String ext, String source, Long userId, String conversationId) {
        if (AigcFileMark.supports(ext) && active()) rewriteFile(file, bytes -> stamp(bytes, ext, source, userId, conversationId));
    }

    /** {@code derived} with the record of the file it was made from, if that has one. */
    public byte[] carry(byte[] source, String sourceExt, byte[] derived, String ext) {
        try {
            if (!AigcFileMark.supports(ext) || !active()) return derived;
            String record = AigcFileMark.read(source, sourceExt);
            return AigcLabel.isContent(record) ? AigcFileMark.write(derived, ext, record) : derived;
        } catch (RuntimeException e) {
            return unmarked(derived, e);
        }
    }

    /** Same for a file on disk. */
    public void carry(byte[] source, String sourceExt, Path derived, String ext) {
        if (source != null && AigcFileMark.supports(ext) && active()) rewriteFile(derived, bytes -> carry(source, sourceExt, bytes, ext));
    }

    /** Same for two files on disk; a {@code source} that does not exist has no record. */
    public void carry(Path source, String sourceExt, Path derived, String ext) {
        if (!AigcFileMark.supports(sourceExt) || !AigcFileMark.supports(ext) || !active() || !Files.isRegularFile(source)) return;
        try {
            carry(Files.readAllBytes(source), sourceExt, derived, ext);
        } catch (java.io.IOException e) {
            log.warn("[AIGC] file left without a record: {}", e.getClass().getSimpleName());
        }
    }

    /** The AI writes a whole file again: the record of the old one stays, otherwise it is a new file. */
    public byte[] rewrite(byte[] old, byte[] next, String ext, String source) {
        return stamp(carry(old, ext, next, ext), ext, source);
    }

    public byte[] rewrite(byte[] old, byte[] next, String ext, String source, Long userId, String conversationId) {
        return stamp(carry(old, ext, next, ext), ext, source, userId, conversationId);
    }

    /** A generation that delivers its file later; {@code id} is the number the file will get. */
    public void reserve(String id, String source) {
        try {
            ToolContext ctx = ToolContextHolder.get();
            if (generatedBy() != null) remember(id, source, ctx == null ? null : ctx.userId(), ctx == null ? null : ctx.conversationId());
        } catch (RuntimeException e) {
            log.warn("[AIGC] could not prepare a record: {}", e.getClass().getSimpleName());
        }
    }

    /** Marks a file whose generation was {@link #reserve reserved}; the same input always gives the same bytes. */
    public byte[] stampReserved(String id, byte[] bytes, String ext) {
        try {
            String producer = localMode ? AigcProvider.nameFor(sites) : null;
            if (producer == null || ledger.find(id) == null) return bytes;
            return AigcFileMark.write(bytes, ext, AigcLabel.content(producer, id));
        } catch (RuntimeException e) {
            return unmarked(bytes, e);
        }
    }

    /** Files made here can carry the record; the settings page then explains it. */
    public boolean enabled() {
        return active();
    }

    private boolean active() {
        try {
            return localMode && AigcProvider.nameFor(sites) != null;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** The company to name for content made right now on this thread, null when it was not the platform's. */
    private String generatedBy() {
        return localMode && models.isDomesticPlatform() ? AigcProvider.nameFor(sites) : null;
    }

    void noVisibleLabelWhen(BooleanSupplier turnedOff) {
        noVisibleLabel = turnedOff;
    }

    /** A new Word, PowerPoint or Excel file made right now would get the visible label. */
    public boolean labelsNewFiles() {
        try {
            return generatedBy() != null && !visibleLabelOff();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private boolean visibleLabelOff() {
        try {
            return noVisibleLabel.getAsBoolean();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void remember(String id, String source, Long userId, String conversationId) {
        remember(id, source, userId, conversationId, null);
    }

    private void remember(String id, String source, Long userId, String conversationId, Boolean visible) {
        try {
            ledger.add(id, userId, conversationId, source, visible);
        } catch (java.io.IOException e) {
            // The label is what the standard asks for; without the line the number just cannot be looked up here.
            log.warn("[AIGC] label record not kept: {}", e.getClass().getSimpleName());
        }
    }

    private static void rewriteFile(Path file, java.util.function.UnaryOperator<byte[]> change) {
        Path tmp = null;
        try {
            byte[] bytes = Files.readAllBytes(file);
            byte[] marked = change.apply(bytes);
            if (marked == bytes) return;
            // "~$" names are ignored by the folder watcher, the version record and the search index
            tmp = file.resolveSibling("~$awd-aigc-" + UUID.randomUUID() + ".tmp");
            Files.write(tmp, marked);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (java.io.IOException | RuntimeException e) {
            log.warn("[AIGC] file left without a record: {}", e.getClass().getSimpleName());
            if (tmp != null) try { Files.deleteIfExists(tmp); } catch (java.io.IOException ignored) { /* a temp file */ }
        }
    }

    private static byte[] unmarked(byte[] bytes, Exception e) {
        log.warn("[AIGC] file left without a record: {}", e.getClass().getSimpleName());
        return bytes;
    }
}
