// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.repository;
import com.checkba.model.entity.MobileProjectManifest;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import java.util.List;
import java.util.Optional;
public interface MobileProjectManifestRepository extends JpaRepository<MobileProjectManifest, Long> {
    void deleteByUserId(Long userId);
    Optional<MobileProjectManifest> findByUserIdAndDeviceIdAndProjectKey(Long userId, String deviceId, String projectKey);
    /** The stored text itself, past the entity cache of a long request. */
    @Query("select m.payloadJson from MobileProjectManifest m where m.userId = ?1 and m.deviceId = ?2 and m.projectKey = ?3")
    List<String> payloads(Long userId, String deviceId, String projectKey);
}
