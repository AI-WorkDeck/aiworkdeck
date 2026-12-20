// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.model.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.LocalDateTime;

/**
 * Opt-in, revocable, scoped external read-only share for a single Tabular Review table (dev-board#2558).
 * Stores only SHA-256 hash of the high-entropy share token and BCrypt hash of optional passcode.
 */
@Entity
@Table(name = "tabular_table_share", indexes = {
        @Index(name = "idx_tabular_share_token_hash", columnList = "token_hash", unique = true),
        @Index(name = "idx_tabular_share_table", columnList = "plugin_id,project_id,table_ref,created_at")
})
@Getter
@Setter
public class TabularTableShare {

    public static final String MODE_SNAPSHOT = "SNAPSHOT";
    public static final String MODE_LIVE_APPROVED_ONLY = "LIVE_APPROVED_ONLY";

    @Id
    @Column(length = 26)
    private String id;

    @Column(name = "plugin_id", length = 64, nullable = false)
    private String pluginId;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    @Column(name = "table_ref", length = 64, nullable = false)
    private String tableRef;

    @Column(length = 200, nullable = false)
    private String title;

    /** SHA-256 hex digest of the raw 256-bit random share token (plaintext never persisted). */
    @Column(name = "token_hash", length = 64, nullable = false, unique = true)
    private String tokenHash;

    /** First 8 chars of the raw token for admin reference only; never sufficient to reconstruct the token. */
    @Column(name = "token_prefix", length = 12, nullable = false)
    private String tokenPrefix;

    /** JSON array of explicitly allowed column IDs. */
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "selected_columns_json", columnDefinition = "TEXT", nullable = false)
    private String selectedColumnsJson;

    @Column(name = "include_quotes", nullable = false)
    private boolean includeQuotes;

    @Column(name = "allow_export", nullable = false)
    private boolean allowExport;

    /** SNAPSHOT | LIVE_APPROVED_ONLY */
    @Column(name = "view_mode", length = 32, nullable = false)
    private String viewMode = MODE_SNAPSHOT;

    /** Pre-sanitized, strictly projected public JSON snapshot (only for SNAPSHOT mode). */
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "snapshot_json", columnDefinition = "TEXT")
    private String snapshotJson;

    @Column(name = "has_passcode", nullable = false)
    private boolean hasPasscode;

    /** BCrypt hash of optional access passcode (null when no passcode required). */
    @Column(name = "passcode_hash", length = 100)
    private String passcodeHash;

    @Column(name = "expires_at", nullable = false)
    private LocalDateTime expiresAt;

    @Column(name = "revoked_at")
    private LocalDateTime revokedAt;

    @Column(name = "revoked_by")
    private Long revokedBy;

    @Column(name = "created_by", nullable = false)
    private Long createdBy;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "access_count", nullable = false)
    private long accessCount;

    @Column(name = "last_accessed_at")
    private LocalDateTime lastAccessedAt;
}
