// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.Project;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface ProjectRepository extends JpaRepository<Project, Long> {
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @org.springframework.data.jpa.repository.Query("SELECT p FROM Project p WHERE p.id = :id")
    java.util.Optional<Project> lockForImWrite(Long id);

    @org.springframework.data.jpa.repository.Modifying
    @org.springframework.data.jpa.repository.Query("UPDATE Project p SET p.uid = :uid WHERE p.id = :id AND ((:previous IS NULL AND p.uid IS NULL) OR p.uid = :previous)")
    int assignCatalogUidIfUnchanged(Long id, String previous, String uid);

    @org.springframework.data.jpa.repository.Query("SELECT p.uid FROM Project p WHERE p.id = :id")
    String readCatalogUid(Long id);

    /** 库里当前的项目所有者（标量，不经持久化上下文里的旧实体）。 */
    @org.springframework.data.jpa.repository.Query("SELECT p.userId FROM Project p WHERE p.id = :id")
    Long readOwnerId(Long id);

    @org.springframework.data.jpa.repository.Query("SELECT p.ownerState FROM Project p WHERE p.id = :id")
    String readOwnerState(Long id);

    @org.springframework.data.jpa.repository.Query("SELECT p.firmId FROM Project p WHERE p.id = :id")
    String readFirmId(Long id);

    @org.springframework.data.jpa.repository.Query("SELECT p FROM Project p WHERE p.firmId = :firm AND p.ownerState = 'OWNERLESS' ORDER BY p.id")
    java.util.List<Project> findOwnerlessOfFirm(String firm);

    @org.springframework.data.jpa.repository.Query("SELECT p FROM Project p WHERE p.userId = :owner AND (p.projectType IS NULL OR p.projectType NOT IN :hidden) ORDER BY p.id")
    org.springframework.data.domain.Page<Project> findListedOfOwner(Long owner, java.util.Collection<String> hidden, org.springframework.data.domain.Pageable page);

    /**
     * 1 when nobody currently owns the project: the state says so, or the owner's account no longer exists
     * (dev-board#2715). A scalar, so an entity loaded earlier in the request can't hide a closure that has committed.
     */
    @org.springframework.data.jpa.repository.Query("SELECT COUNT(p) FROM Project p WHERE p.id = :id AND ("
            + "(p.ownerState IS NOT NULL AND p.ownerState <> 'ACTIVE') "
            + "OR NOT EXISTS (SELECT u.id FROM User u WHERE u.id = p.userId))")
    long countWithoutOwner(Long id);

    /** 库里当前的云计费所有者（标量）。 */
    @org.springframework.data.jpa.repository.Query("SELECT p.cloudBillingOwnerId FROM Project p WHERE p.id = :id")
    Long readCloudBillingOwnerId(Long id);

    /**
     * 根据用户 ID 查询项目列表，按创建时间倒序
     */
    List<Project> findByUserIdOrderByCreatedAtDesc(Long userId);

    java.util.Optional<Project> findFirstByUserIdAndCreateRequestId(Long userId, String createRequestId);

    java.util.Optional<Project> findFirstByUserIdAndProjectTypeOrderByIdAsc(Long userId, String projectType);

    /**
     * 查询所有 userId 为 null 的项目
     */
    List<Project> findByUserIdIsNull();

    /**
     * 某用户名下的项目数（本机身份候选的「数据量」信号之一，见 LocalIdentityService）
     */
    long countByUserId(Long userId);

    /**
     * 按本地文件夹根目录查项目（IDE 化本地文件夹项目，路径存入前已 normalize）
     */
    java.util.Optional<Project> findByLocalRoot(String localRoot);

    /**
     * 所有已绑定本地文件夹的项目（用于嵌套校验）
     */
    List<Project> findByLocalRootIsNotNull();
}


