// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.MobileUploadCount;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.time.LocalDate;
import java.util.List;

public interface MobileUploadCountRepository extends JpaRepository<MobileUploadCount, Long> {
    List<MobileUploadCount> findByDate(LocalDate date);

    @Modifying
    @Query("update MobileUploadCount c set c.uploads = c.uploads + 1, c.accounts = c.accounts + :accounts"
            + " where c.date = :date and c.platform = :platform and c.withPermit = :withPermit")
    int add(LocalDate date, String platform, boolean withPermit, long accounts);
}
