// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.repository;

import com.checkba.model.entity.CloudBackupDeletion;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import java.time.LocalDateTime;
import java.util.*;

public interface CloudBackupDeletionRepository extends JpaRepository<CloudBackupDeletion,Long> {
    List<CloudBackupDeletion> findByUserIdAndCancelledAtIsNull(Long userId);
    List<CloudBackupDeletion> findByUserIdAndStoragePathAndCancelledAtIsNull(Long userId,String storagePath);
    List<CloudBackupDeletion> findByCancelledAtIsNull();
    List<CloudBackupDeletion> findByCreatedAtBefore(LocalDateTime before);
    /** Records whose copy may go now, oldest first. */
    @Query("select d.id from CloudBackupDeletion d where d.copyDeleteAfter<=:now and d.cancelledAt is null and d.copyDeletedAt is null order by d.id")
    List<Long> findDue(@Param("now") LocalDateTime now);
    /** Without loading the record: it is to be read only once the owner's row is locked. */
    @Query("select d.userId from CloudBackupDeletion d where d.id=:id")
    Optional<Long> ownerOf(@Param("id") Long id);
}
