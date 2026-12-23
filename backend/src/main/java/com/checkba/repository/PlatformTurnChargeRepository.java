// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.PlatformTurnCharge;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface PlatformTurnChargeRepository extends JpaRepository<PlatformTurnCharge, String> {

    /** Charged, but without a usage row: for example an answer that was stopped before the provider sent its usage. */
    @Query("select c from PlatformTurnCharge c where c.settled = true and c.micros > 0 and c.billedTo = :payer"
            + " and not exists (select 1 from TokenUsage t where t.turnTag = c.turnTag)")
    List<PlatformTurnCharge> findWithoutUsage(@Param("payer") String payer);
}
