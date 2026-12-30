// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.model.entity;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * What a computer last said about one of its projects: whether phones may send photos and recordings to it
 * (dev-board#484). Kept apart from {@link MobileProjectDir}, whose rows are replaced as a whole: a computer that is
 * offline, was put back to an older version or left the project out says nothing new, and then this answer still holds.
 * No row means the computer has never said.
 */
@Entity
@Table(name = "mobile_upload_restriction",
        uniqueConstraints = @UniqueConstraint(columnNames = {"user_id", "device_id", "project_key"}))
@Data
public class MobileUploadRestriction {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long userId;

    @Column(nullable = false, length = 64)
    private String deviceId;

    @Column(nullable = false, length = 64)
    private String projectKey;

    @Column(length = 36)
    private String projectUid;

    /** As the computer reported it. It only ever makes this account's own uploads stricter, so it needs no proof. */
    private Long cloudProjectId;

    @Column(nullable = false)
    private boolean restricted;

    /** Goes up with every change of {@link #restricted}, so that a permit given before the change no longer counts. */
    @Column(nullable = false)
    private long version;

    /** The project was deleted on that computer; the answer holds until the computer reports the same matter again. */
    @Column(nullable = false)
    private boolean removed;

    @Column(nullable = false)
    private LocalDateTime updatedAt;
}
