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

import java.time.LocalDateTime;
import java.util.Objects;

/**
 * 项目文件/文件夹实体
 * 
 * 说明：
 * - 用于存储项目中的文件和文件夹结构
 * - 支持树形结构（通过 parentId 实现）
 * - 文件和文件夹共用一张表，通过 isFolder 字段区分
 */
@Entity
@Table(name = "project_file", indexes = {
        @Index(name = "idx_pf_project_parent", columnList = "project_id, parent_id"),
        @Index(name = "idx_pf_project_deleted_sort", columnList = "project_id, is_deleted, sort_order"),
        @Index(name = "idx_pf_parent", columnList = "parent_id"),
        @Index(name = "idx_pf_file_path", columnList = "file_path")
})
public class ProjectFile {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /**
     * 所属项目 ID
     */
    @Column(nullable = false)
    private Long projectId;

    /**
     * 父文件夹 ID（null 表示根目录）
     */
    @Column
    private Long parentId;

    /**
     * 是否为文件夹（true=文件夹，false=文件）
     */
    @Column(nullable = false)
    private Boolean isFolder;

    /**
     * 文件名或文件夹名
     */
    @Column(length = 256, nullable = false)
    private String name;

    /**
     * 文件类型（仅文件有效，如 docx, pdf, xlsx 等）
     */
    @Column(length = 32)
    private String fileType;

    /**
     * 文件大小（字节，仅文件有效）
     */
    @Column
    private Long fileSize;

    /**
     * 文件存储路径（仅文件有效，相对于存储根目录）
     * 例如：project_1/doc_1.docx
     */
    @Column(length = 512)
    private String filePath;

    /** Exact file selected on this computer; never a directory grant or cloud metadata. */
    @Column(columnDefinition = "TEXT")
    @com.fasterxml.jackson.annotation.JsonIgnore
    private String externalPath;

    @com.fasterxml.jackson.annotation.JsonIgnore
    public String getExternalPath() { return externalPath; }
    public void setExternalPath(String externalPath) { this.externalPath = externalPath; }

    /** Encrypted recovery material associated with this generated document, independent of its name. */
    @Column
    @com.fasterxml.jackson.annotation.JsonIgnore
    private Long sensitiveRecoveryFileId;

    @com.fasterxml.jackson.annotation.JsonIgnore
    public Long getSensitiveRecoveryFileId() { return sensitiveRecoveryFileId; }
    public void setSensitiveRecoveryFileId(Long id) { this.sensitiveRecoveryFileId = id; }

    /**
     * Server-registered project de-identification mapping (dev-board#1897). Only files the server
     * created and flagged count as the mapping; a planted file with the same content prefix does not.
     */
    @Column
    @com.fasterxml.jackson.annotation.JsonIgnore
    private Boolean sensitiveMapping;

    @com.fasterxml.jackson.annotation.JsonIgnore
    public Boolean getSensitiveMapping() { return sensitiveMapping; }
    public void setSensitiveMapping(Boolean value) { this.sensitiveMapping = value; }

    /**
     * Not for the AI (dev-board#2801). Null: never set; FALSE: a lawyer switched it back, so an older
     * project manifest may not set it again. Never decide on this field alone: ask
     * {@link com.checkba.service.ProjectFileAccessService#canAiRead}.
     *
     * <p>This field and the three below are written with a new row and after that only by
     * {@link com.checkba.repository.ProjectFileRepository#updateAiBlock}: a save of the whole row that was read
     * before the mark was set would otherwise put the old value back.
     */
    @Column(updatable = false)
    @com.fasterxml.jackson.annotation.JsonProperty(access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
    private Boolean aiBlocked;

    public Boolean getAiBlocked() { return aiBlocked; }
    public void setAiBlocked(Boolean aiBlocked) { this.aiBlocked = aiBlocked; }

    /** When the mark was last set; what a conversation read before then is not sent again. Null if it never was readable. */
    @Column(updatable = false)
    @com.fasterxml.jackson.annotation.JsonIgnore
    private java.time.LocalDateTime aiBlockedAt;

    public java.time.LocalDateTime getAiBlockedAt() { return aiBlockedAt; }
    public void setAiBlockedAt(java.time.LocalDateTime aiBlockedAt) { this.aiBlockedAt = aiBlockedAt; }

    /** The redacted copy to offer when the AI is refused this file. */
    @Column(updatable = false)
    @com.fasterxml.jackson.annotation.JsonProperty(access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
    private Long aiRedactedFileId;

    public Long getAiRedactedFileId() { return aiRedactedFileId; }
    public void setAiRedactedFileId(Long aiRedactedFileId) { this.aiRedactedFileId = aiRedactedFileId; }

    /**
     * Transcription attempts whose names may be in this file, comma separated (dev-board#484): exports and everything made
     * from them. Null when there are none. Not in any response; changes only through updateTranscriptSources.
     */
    @Column(columnDefinition = "TEXT", updatable = false)
    @com.fasterxml.jackson.annotation.JsonIgnore
    private String transcriptSources;

    public String getTranscriptSources() { return transcriptSources; }
    public void setTranscriptSources(String transcriptSources) { this.transcriptSources = transcriptSources; }

    /**
     * File ids of the recordings this file was written from, comma separated (dev-board#484), kept by the same rules as
     * transcriptSources. Only the AI rule looks at it: a lawyer may share the text without the recording.
     */
    @Column(columnDefinition = "TEXT", updatable = false)
    @com.fasterxml.jackson.annotation.JsonIgnore
    private String transcriptRecordings;

    public String getTranscriptRecordings() { return transcriptRecordings; }
    public void setTranscriptRecordings(String transcriptRecordings) { this.transcriptRecordings = transcriptRecordings; }

    /** TRUE: marked because it may be a marked file that was renamed and edited outside the app; nobody has confirmed it yet. */
    @Column(updatable = false)
    @com.fasterxml.jackson.annotation.JsonProperty(access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
    private Boolean aiBlockGuessed;

    public Boolean getAiBlockGuessed() { return aiBlockGuessed; }
    public void setAiBlockGuessed(Boolean aiBlockGuessed) { this.aiBlockGuessed = aiBlockGuessed; }

    /**
     * TRUE: the mark came from restoring a redacted file (复敏), or from such a file to a copy (dev-board#2801). Only the
     * words of the refusal depend on it; set with the mark and after that only by
     * {@link com.checkba.repository.ProjectFileRepository#markAiBlockRestored}. Not in tree.json.
     */
    @Column(updatable = false)
    @com.fasterxml.jackson.annotation.JsonProperty(access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
    private Boolean aiBlockRestored;

    public Boolean getAiBlockRestored() { return aiBlockRestored; }
    public void setAiBlockRestored(Boolean aiBlockRestored) { this.aiBlockRestored = aiBlockRestored; }

    /**
     * WPS 文件 ID（仅文件有效，用于 WPS 在线编辑）
     * 例如：project_1_doc_1_v1234567890
     */
    @Column(length = 256)
    private String wpsFileId;

    /**
     * 排序序号（用于拖拽排序）
     */
    @Column(nullable = false)
    private Integer sortOrder;

    /**
     * 创建者用户 ID
     */
    @Column(nullable = false)
    private Long userId;

    /** Explicit customer access; old rows with null remain private. */
    @Column(columnDefinition = "boolean default false")
    private Boolean clientVisible = false;

    public Boolean getClientVisible() { return Boolean.TRUE.equals(clientVisible); }
    public void setClientVisible(Boolean clientVisible) { this.clientVisible = clientVisible; }

    /**
     * 创建时间
     */
    private LocalDateTime createdAt;

    /**
     * 最近更新时间
     */
    private LocalDateTime updatedAt;
    /**
     * 是否已删除（软删除标记）
     */
    @Column(nullable = false, columnDefinition = "boolean default false")
    private Boolean isDeleted = false;

    /** 跨机器稳定身份（清单 v2）。本机新建行由 capture 回填，克隆行来自云端清单。 */
    @Column(length = 36)
    private String uid;

    @jakarta.persistence.PrePersist
    void assignUid() {
        if (uid == null || uid.isBlank()) uid = java.util.UUID.randomUUID().toString();
    }

    public String getUid() { return uid; }
    public void setUid(String uid) { this.uid = uid; }

    /** 用户在工作台里新建的空白 Word（dev-board#1910）：编辑器据此对创建者本人不开修订记录。 */
    public static final String BLANK_DRAFT_META = "{\"origin\":\"blank\"}";

    /** 来源元数据（JSON）：网核截图 {sourceUrl, capturedAt, provider}；P1 起 {docketNo}；空白新建稿 {origin:"blank"}。无则 null。 */
    @Column(name = "meta_json", columnDefinition = "TEXT")
    private String metaJson;

    public String getMetaJson() { return metaJson; }
    public void setMetaJson(String metaJson) { this.metaJson = metaJson; }

    /**
     * 删除时间
     */
    private LocalDateTime deletedAt;

    /**
     * 文件关联的标签（非持久化字段）
     */
    @jakarta.persistence.Transient
    private java.util.List<Tag> tags;

    /**
     * 只在新建接口的回执里出现（非持久化）：这一条的存储路径在建行时没有别的文件，包括回收站里的和没登记的。
     * 客户端据此判断能不能撤掉它而不伤到别人的内容。
     */
    @jakarta.persistence.Transient
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private Boolean uniquePath;

    public Boolean getUniquePath() { return uniquePath; }
    public void setUniquePath(Boolean uniquePath) { this.uniquePath = uniquePath; }

    // Getters and Setters

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getProjectId() {
        return projectId;
    }

    public void setProjectId(Long projectId) {
        this.projectId = projectId;
    }

    public Long getParentId() {
        return parentId;
    }

    public void setParentId(Long parentId) {
        this.parentId = parentId;
    }

    public Boolean getIsFolder() {
        return isFolder;
    }

    public void setIsFolder(Boolean isFolder) {
        this.isFolder = isFolder;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getFileType() {
        return fileType;
    }

    public void setFileType(String fileType) {
        this.fileType = fileType;
    }

    public Long getFileSize() {
        return fileSize;
    }

    public void setFileSize(Long fileSize) {
        this.fileSize = fileSize;
    }

    public String getFilePath() {
        return filePath;
    }

    public void setFilePath(String filePath) {
        this.filePath = filePath;
    }

    public String getWpsFileId() {
        return wpsFileId;
    }

    public void setWpsFileId(String wpsFileId) {
        this.wpsFileId = wpsFileId;
    }

    public Integer getSortOrder() {
        return sortOrder;
    }

    public void setSortOrder(Integer sortOrder) {
        this.sortOrder = sortOrder;
    }

    public Long getUserId() {
        return userId;
    }

    public void setUserId(Long userId) {
        this.userId = userId;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }

    public Boolean getIsDeleted() {
        return isDeleted;
    }

    public void setIsDeleted(Boolean isDeleted) {
        this.isDeleted = isDeleted;
    }

    public LocalDateTime getDeletedAt() {
        return deletedAt;
    }

    public void setDeletedAt(LocalDateTime deletedAt) {
        this.deletedAt = deletedAt;
    }

    public java.util.List<Tag> getTags() {
        return tags;
    }

    public void setTags(java.util.List<Tag> tags) {
        this.tags = tags;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        ProjectFile that = (ProjectFile) o;
        return Objects.equals(id, that.id);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id);
    }
}
