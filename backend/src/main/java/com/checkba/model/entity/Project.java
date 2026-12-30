// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.model.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;

import java.time.LocalDateTime;
import java.util.Objects;

/**
 * 项目实体
 *
 * 说明：
 * - 用于持久化“创建项目”时录入的基础信息；
 * - 目前只包含项目级元数据和公司基础信息 JSON，后续可以在本实体上继续扩展。
 */
@Entity
@jakarta.persistence.EntityListeners(com.checkba.storage.ProjectStoreQuarantineListener.class)
@Table(name = "project", uniqueConstraints = @jakarta.persistence.UniqueConstraint(name = "uk_project_create_request", columnNames = {"user_id", "create_request_id"}))
public class Project {

    public static final String LOOSE_FILES = "LOOSE_FILES";
    public static final String SCRATCH = "SCRATCH";
    /** 助理的自有工作区（dev-board#2588）：每个助理一个，只承载它的对话；对用户不可见，不同步到手机目录，不能转正。 */
    public static final String ASSISTANT = "ASSISTANT";

    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isLooseFileWorkspace() { return LOOSE_FILES.equals(projectType); }

    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isScratchWorkspace() { return SCRATCH.equals(projectType); }

    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isAssistantWorkspace() { return ASSISTANT.equals(projectType); }

    /** 不是用户的正式项目（独立文件 / 随手工作区 / 助理自有工作区）：不进项目列表，也不能作为案件被选中。 */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isHiddenWorkspace() { return isLooseFileWorkspace() || isScratchWorkspace() || isAssistantWorkspace(); }
    /** The same types, for queries. */
    public static final java.util.List<String> HIDDEN_TYPES = java.util.List.of(LOOSE_FILES, SCRATCH, ASSISTANT);

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /**
     * 项目名称
     */
    @Column(length = 256, nullable = false)
    private String name;

    /**
     * 项目类型，例如：MAJOR_ASSET_RESTRUCTURING
     */
    @Column(length = 64, nullable = false)
    private String projectType;

    /**
     * 上市公司名称
     */
    @Column(length = 256, nullable = false)
    private String listedCompanyName;

    /**
     * 标的公司名称
     */
    @Column(length = 256, nullable = false)
    private String targetCompanyName;

    /**
     * 上市公司从外部服务补全的基础信息 JSON
     */
    @Column(columnDefinition = "TEXT")
    private String listedCompanyInfoJson;

    /**
     * 标的公司从外部服务补全的基础信息 JSON
     */
    @Column(columnDefinition = "TEXT")
    private String targetCompanyInfoJson;

    /**
     * 项目创建者用户 ID
     */
    @Column(nullable = false)
    private Long userId;

    /** Explicit cloud billing responsibility; null legacy rows require review before cleanup. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private Long cloudBillingOwnerId;
    @com.fasterxml.jackson.annotation.JsonIgnore
    @Column(length = 24)
    private String cloudOwnership;
    public Long getCloudBillingOwnerId() { return cloudBillingOwnerId; }
    public void setCloudBillingOwnerId(Long value) { cloudBillingOwnerId = value; }
    public String getCloudOwnership() { return cloudOwnership; }
    public void setCloudOwnership(String value) { cloudOwnership = value; }

    public static final String OWNER_ACTIVE = "ACTIVE";
    /** The owner's account was closed and the project lives on: readable, not writable, waiting for a new owner. */
    public static final String OWNER_OWNERLESS = "OWNERLESS";
    /** The owner's account is gone and what happens to the project is not decided yet: readable, not writable, not claimable. */
    public static final String OWNER_UNVERIFIED = "UNVERIFIED";

    /** The law firm this matter belongs to. Written by the server only (dev-board#2715), never taken from a request. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    @Column(length = 128)
    private String firmId;
    /** ACTIVE / OWNERLESS / UNVERIFIED; null on rows from before dev-board#2715, see {@code ProjectOwnershipGuard}. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    @Column(length = 16)
    private String ownerState;
    /** Goes up by one every time the owner or the owner state changes; null counts as 0. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private Long ownerRevision;
    public String getFirmId() { return firmId; }
    public void setFirmId(String value) { firmId = value; }
    public String getOwnerState() { return ownerState; }
    public void setOwnerState(String value) { ownerState = value; }
    public Long getOwnerRevision() { return ownerRevision; }
    public void setOwnerRevision(Long value) { ownerRevision = value; }


    /**
     * IDE 化本地文件夹项目的物理根目录（绝对路径）。
     * 为空 = 存量托管项目，文件在 {globalRoot}/projects/{id} 下（见 ProjectStorageResolver）。
     */
    @Column(columnDefinition = "TEXT")
    private String localRoot;

    /**
     * 律师明确关掉过版本记录（dev-board#438）。为空 = 从没关过。
     * 关闭并删除历史之后，两个自动开启触发点都必须认这一列——否则下一次改动信号
     * 又把它开回来，「关掉」形同虚设。手动开启（POST /version/enable）会清掉它。
     */
    private Boolean versionOptOut;

    /**
     * 创建时间
     */
    private LocalDateTime createdAt;

    /**
     * 最近更新时间
     */
    private LocalDateTime updatedAt;

    /** Account catalogue identity, independent of the database's device-local numeric id. */
    @Column(length = 36)
    private String uid;

    /** 数据库 {@code create_request_id} 列宽上限，所有幂等键不得超长。 */
    public static final int MAX_CREATE_REQUEST_ID_LENGTH = 100;

    /** 客户端建项目幂等键（桌面端 shareToCloud 超时重试去重用）；可空，不对外序列化。 */
    @Column(name = "create_request_id", length = MAX_CREATE_REQUEST_ID_LENGTH)
    @com.fasterxml.jackson.annotation.JsonIgnore
    private String createRequestId;

    @com.fasterxml.jackson.annotation.JsonIgnore
    public String getCreateRequestId() { return createRequestId; }
    public void setCreateRequestId(String createRequestId) { this.createRequestId = createRequestId; }

    public String getUid() { return uid; }
    public void setUid(String uid) { this.uid = uid; }

    @jakarta.persistence.PrePersist
    void assignUid() {
        if (uid == null || uid.isBlank()) uid = java.util.UUID.randomUUID().toString();
    }

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getProjectType() {
        return projectType;
    }

    public void setProjectType(String projectType) {
        this.projectType = projectType;
    }

    public String getListedCompanyName() {
        return listedCompanyName;
    }

    public void setListedCompanyName(String listedCompanyName) {
        this.listedCompanyName = listedCompanyName;
    }

    public String getTargetCompanyName() {
        return targetCompanyName;
    }

    public void setTargetCompanyName(String targetCompanyName) {
        this.targetCompanyName = targetCompanyName;
    }

    public String getLocalRoot() {
        return localRoot;
    }

    public void setLocalRoot(String localRoot) {
        this.localRoot = localRoot;
    }

    public String getListedCompanyInfoJson() {
        return listedCompanyInfoJson;
    }

    public void setListedCompanyInfoJson(String listedCompanyInfoJson) {
        this.listedCompanyInfoJson = listedCompanyInfoJson;
    }

    public String getTargetCompanyInfoJson() {
        return targetCompanyInfoJson;
    }

    public void setTargetCompanyInfoJson(String targetCompanyInfoJson) {
        this.targetCompanyInfoJson = targetCompanyInfoJson;
    }

    public Long getUserId() {
        return userId;
    }

    public void setUserId(Long userId) {
        this.userId = userId;
    }

    public Boolean getVersionOptOut() {
        return versionOptOut;
    }

    public void setVersionOptOut(Boolean versionOptOut) {
        this.versionOptOut = versionOptOut;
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

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        Project project = (Project) o;
        return Objects.equals(id, project.id);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id);
    }
}
