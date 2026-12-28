// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.model.entity;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * A file kept from the AI that is gone from a local folder, or whose redacted copy is (dev-board#2801). Its row is
 * forgotten; when a file turns up at the same path again it gets the mark, the time and the copy back.
 * With a {@link #fileUid} it is about a row removed for good, and only going back to an earlier version uses it.
 */
@Entity
@Data
@Table(name = "remembered_ai_mark", indexes = @Index(name = "idx_remembered_ai_mark_project", columnList = "project_id"))
public class RememberedAiMark {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(name = "project_id", nullable = false)
    private Long projectId;
    /** Storage paths as the rows had them. */
    @Column(nullable = false, length = 512)
    private String filePath;
    @Column(length = 512)
    private String redactedPath;
    private Long redactedFileId;
    /** Which file it was in the versions' file lists; empty when no version ever listed it, null for a local folder's own notes. */
    @Column(length = 64)
    private String fileUid;
    /** Byte size of the file when it left a local folder, to recognise it if moved and renamed unchanged. */
    private Long fileSize;
    private LocalDateTime blockedAt;
}
