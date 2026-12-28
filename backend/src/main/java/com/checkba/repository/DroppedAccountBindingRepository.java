// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.DroppedAccountBinding;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

/** 只给官网注销通知找人用，不做身份解析，见 {@link DroppedAccountBinding}。 */
public interface DroppedAccountBindingRepository extends JpaRepository<DroppedAccountBinding, Long> {
    Optional<DroppedAccountBinding> findByExternalAccountId(String externalAccountId);

    long deleteByUserId(Long userId);
}
