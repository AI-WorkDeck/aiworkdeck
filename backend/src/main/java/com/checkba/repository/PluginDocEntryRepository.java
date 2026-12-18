// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.PluginDocEntry;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;

@Repository
public interface PluginDocEntryRepository extends JpaRepository<PluginDocEntry, Long> {
    List<PluginDocEntry> findByDocIdAndEntryKeyIn(String docId, Collection<String> keys);

    /** 按键升序分页（after 为空串时从头）。前缀用 like 的转义由调用方做。 */
    @Query("select e from PluginDocEntry e where e.docId = :docId and e.entryKey > :after "
            + "and e.entryKey like :prefix escape '!' order by e.entryKey asc")
    List<PluginDocEntry> page(@Param("docId") String docId, @Param("after") String after,
                              @Param("prefix") String prefixLike, Pageable pageable);

    @Modifying
    @org.springframework.transaction.annotation.Transactional
    @Query("delete from PluginDocEntry e where e.docId = :docId")
    int deleteByDocId(@Param("docId") String docId);
}
