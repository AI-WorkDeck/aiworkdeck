// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.model.entity;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * A file the user deleted in the app (dev-board#3025). Only this lets its cloud backup go: a file that is merely not on
 * the disk may be on an unplugged drive, in iCloud, or left out of a copy. Gone again once the file is restored or the
 * backup has been deleted.
 */
@Entity
@Data
@Table(name = "hand_deleted_file", indexes = @Index(name = "idx_hand_deleted_file_project", columnList = "project_id"))
public class HandDeletedFile {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(name = "project_id", nullable = false)
    private Long projectId;
    @Column(nullable = false, length = 64)
    private String fileUid;
    @Column(nullable = false)
    private LocalDateTime deletedAt;
}
