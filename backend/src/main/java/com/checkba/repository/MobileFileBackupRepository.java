// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.repository;
import com.checkba.model.entity.MobileFileBackup;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import java.time.LocalDateTime;
import java.util.*;
public interface MobileFileBackupRepository extends JpaRepository<MobileFileBackup,Long> {
    List<MobileFileBackup> findByUserId(Long userId);
    List<MobileFileBackup> findByUserIdAndStoragePath(Long userId,String storagePath);
    List<MobileFileBackup> findByPendingDeletionFalse();
    List<MobileFileBackup> findByUserIdAndDeviceIdAndProjectKey(Long userId,String deviceId,String projectKey);
    /** Marked rows whose time has come, plus rows marked before {@code purgeAfter} existed. */
    @Query("select b from MobileFileBackup b where b.pendingDeletion=true and (b.purgeAfter is null or b.purgeAfter<=:now)")
    List<MobileFileBackup> findDueForDeletion(@Param("now") LocalDateTime now);
    Optional<MobileFileBackup> findByUserIdAndDeviceIdAndProjectKeyAndFileId(Long userId,String deviceId,String projectKey,String fileId);
}
