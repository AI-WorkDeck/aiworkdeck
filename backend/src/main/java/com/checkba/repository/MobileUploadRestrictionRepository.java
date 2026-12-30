// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.MobileUploadRestriction;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface MobileUploadRestrictionRepository extends JpaRepository<MobileUploadRestriction, Long> {
    List<MobileUploadRestriction> findByUserId(Long userId);
    List<MobileUploadRestriction> findByUserIdAndDeviceId(Long userId, String deviceId);
    long deleteByUserId(Long userId);
}
