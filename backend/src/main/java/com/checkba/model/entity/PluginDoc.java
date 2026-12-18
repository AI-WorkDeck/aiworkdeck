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

import java.time.LocalDateTime;

/**
 * 插件文档库里的一份文档（dev-board#2506，PLUGIN_SPEC §8.4 docs.*）。按 (插件, 项目) 隔离；
 * 内容是若干条目 {@link PluginDocEntry}，每条带自己的乐观版本号。插件只能经宿主桥访问，
 * pluginId 由宿主按面板定，插件自己选不了。
 */
@Entity
@Table(name = "plugin_doc", indexes = {
        @Index(name = "idx_plugin_doc_scope", columnList = "plugin_id,project_id")
})
@Getter
@Setter
public class PluginDoc {

    @Id
    @Column(length = 26, nullable = false)
    private String id;

    @Column(name = "plugin_id", length = 64, nullable = false)
    private String pluginId;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    @Column(length = 32, nullable = false)
    private String kind;

    @Column(length = 120, nullable = false)
    private String name;

    /** 每次改条目或改名 +1。 */
    @Column(nullable = false)
    private long version;

    @Column(name = "entry_count", nullable = false)
    private int entryCount;

    /** 全部条目键与值的字符数之和（配额口径）。 */
    @Column(name = "size_chars", nullable = false)
    private long sizeChars;

    @Column(name = "created_by")
    private Long createdBy;

    @Column(name = "updated_by")
    private Long updatedBy;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;
}
