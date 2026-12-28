// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.ClipboardItem;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface ClipboardItemRepository extends JpaRepository<ClipboardItem, Long> {

    List<ClipboardItem> findByUserIdOrderByCreatedAtDesc(Long userId, Pageable pageable);

    // 「全部清空」用（dev-board#1713）：用户主动清空，不受列表分页限制
    List<ClipboardItem> findByUserId(Long userId);

    @Query("select c from ClipboardItem c where c.userId = :userId and (c.text like concat('%', :q, '%') or c.meta like concat('%', :q, '%')) order by c.createdAt desc")
    List<ClipboardItem> search(@Param("userId") Long userId, @Param("q") String q, Pageable pageable);
}
