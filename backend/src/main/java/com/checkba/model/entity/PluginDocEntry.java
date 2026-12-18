// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.model.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.LocalDateTime;

/**
 * 插件文档的一条条目（键 → JSON 值）。值在代码里限 16,000 字符以内：MySQL 的 TEXT 只有 64 KB，
 * 中文 UTF-8 每字 3 字节（同 ProjectFileTextCache 的教训）。列名避开 H2 保留字 key / value。
 */
@Entity
@Table(name = "plugin_doc_entry", uniqueConstraints = {
        @UniqueConstraint(name = "uk_plugin_doc_entry", columnNames = {"doc_id", "entry_key"})
}, indexes = {
        @Index(name = "idx_plugin_doc_entry_doc", columnList = "doc_id")
})
@Getter
@Setter
public class PluginDocEntry {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "doc_id", length = 26, nullable = false)
    private String docId;

    @Column(name = "entry_key", length = 160, nullable = false)
    private String entryKey;

    // 不用 @Lob：PG 方言下 @Lob String 走大对象（同 ProjectFileReview 的约定）
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "entry_value", columnDefinition = "TEXT")
    private String entryValue;

    @Column(nullable = false)
    private long version;

    @Column(name = "updated_by")
    private Long updatedBy;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;
}
