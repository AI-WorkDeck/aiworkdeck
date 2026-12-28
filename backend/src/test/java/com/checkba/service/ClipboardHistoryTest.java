// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.model.dto.ClipboardListResult;
import com.checkba.model.entity.ClipboardItem;
import com.checkba.repository.ClipboardItemRepository;
import com.checkba.storage.StorageServiceFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Pageable;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** 剪贴板对所有人免费不限量（dev-board#2827）：没有条数上限、没有保留天数，登录与否一样。 */
class ClipboardHistoryTest {

    private static final Long USER = 7L;

    private ClipboardItemRepository repository;
    private ClipboardService service;

    @BeforeEach
    void setUp() {
        repository = mock(ClipboardItemRepository.class);
        // 桌面单机版、没有任何权益：未登录的人就是这个状态
        service = new ClipboardService(repository, mock(StorageServiceFactory.class));
    }

    /** n 条记录，每条比前一条早一天。 */
    private static List<ClipboardItem> oneADay(int n) {
        List<ClipboardItem> list = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            ClipboardItem it = new ClipboardItem();
            it.setId((long) (i + 1));
            it.setUserId(USER);
            it.setType("TEXT");
            it.setText("t" + i);
            it.setCreatedAt(LocalDateTime.now().minusDays(i));
            list.add(it);
        }
        return list;
    }

    private static List<ClipboardItem> page(List<ClipboardItem> all, Pageable p) {
        return all.subList(0, Math.min(all.size(), p.getPageSize()));
    }

    private static void assertNothingHeldBack(ClipboardListResult res) {
        assertFalse(res.limited());
        assertEquals(0, res.hiddenCount());
        assertNull(res.maxItems());
        assertNull(res.retentionDays());
    }

    @Test
    @DisplayName("没有权益时，50 天里的 50 条全部可见")
    void everythingIsListedWithoutAnyEntitlement() {
        List<ClipboardItem> all = oneADay(50);
        when(repository.findByUserIdOrderByCreatedAtDesc(eq(USER), any(Pageable.class)))
                .thenAnswer(inv -> page(all, inv.getArgument(1)));

        ClipboardListResult res = service.list(USER, null, 80);

        assertEquals(50, res.items().size());
        assertNothingHeldBack(res);
    }

    @Test
    @DisplayName("搜索同样不截断")
    void searchIsNotCutEither() {
        List<ClipboardItem> all = oneADay(50);
        when(repository.search(eq(USER), eq("合同"), any(Pageable.class)))
                .thenAnswer(inv -> page(all, inv.getArgument(2)));

        ClipboardListResult res = service.list(USER, "合同", 80);

        assertEquals(50, res.items().size());
        assertNothingHeldBack(res);
    }

    @Test
    @DisplayName("分页 limit 仍然有效")
    void pageSizeStillApplies() {
        List<ClipboardItem> all = oneADay(50);
        when(repository.findByUserIdOrderByCreatedAtDesc(eq(USER), any(Pageable.class)))
                .thenAnswer(inv -> page(all, inv.getArgument(1)));

        assertEquals(5, service.list(USER, null, 5).items().size());
    }
}
