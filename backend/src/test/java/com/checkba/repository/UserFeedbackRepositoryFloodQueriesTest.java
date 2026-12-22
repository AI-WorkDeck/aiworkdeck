// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.UserFeedback;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.domain.PageRequest;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * dev-board#2587 新增的三条查询在真实 JPA/H2 上的语义（服务层测试里它们是内存替身，证明不了 SQL 本身）。
 */
@DataJpaTest
class UserFeedbackRepositoryFloodQueriesTest {

    @Autowired
    private UserFeedbackRepository repository;

    private UserFeedback row(String source, String installId, String text, String version, String status,
                             boolean uploaded, LocalDateTime createdAt) {
        UserFeedback fb = new UserFeedback();
        fb.setSource(source);
        fb.setInstallId(installId);
        fb.setKind(UserFeedback.KIND_BUG);
        fb.setText(text);
        fb.setAppVersion(version);
        fb.setStatus(status);
        fb.setUploaded(uploaded);
        fb.setAttempts(0);
        fb.setCreatedAt(createdAt);
        return repository.save(fb);
    }

    @Test
    void uploadableQuerySkipsDevRowsInAnyCaseOrPaddingButKeepsNullAndReleaseRows() {
        LocalDateTime t = LocalDateTime.now();
        row(UserFeedback.SOURCE_LOCAL, null, "dev 1", "dev", UserFeedback.STATUS_NEW, false, t);
        row(UserFeedback.SOURCE_LOCAL, null, "dev 2", " DEV ", UserFeedback.STATUS_NEW, false, t);
        UserFeedback nullVersion = row(UserFeedback.SOURCE_LOCAL, null, "no version", null, UserFeedback.STATUS_NEW, false, t);
        UserFeedback release = row(UserFeedback.SOURCE_LOCAL, null, "release", "0.97.0", UserFeedback.STATUS_NEW, false, t);
        row(UserFeedback.SOURCE_LOCAL, null, "already up", "0.97.0", UserFeedback.STATUS_NEW, true, t);
        row(UserFeedback.SOURCE_CLOUD, "x", "cloud row", "0.97.0", UserFeedback.STATUS_NEW, false, t);

        // 批量只取 2 条：dev 行排在最前也不能把正式版的行挤出批次
        List<UserFeedback> batch = repository.findUploadableExcludingDevBuilds(UserFeedback.SOURCE_LOCAL, PageRequest.of(0, 2));
        assertEquals(List.of(nullVersion.getId(), release.getId()), batch.stream().map(UserFeedback::getId).toList());
    }

    @Test
    void otherReleaseInstallCountIgnoresDevRowsTheCallerAndOldRows() {
        LocalDateTime now = LocalDateTime.now();
        String text = "Repeated sentence that is long enough to count.";
        row(UserFeedback.SOURCE_CLOUD, "me", text, "0.95.0", UserFeedback.STATUS_NEW, true, now);
        row(UserFeedback.SOURCE_CLOUD, "a", text, "0.95.0", UserFeedback.STATUS_NEW, true, now);
        row(UserFeedback.SOURCE_CLOUD, "a", text, "0.95.0", UserFeedback.STATUS_SKIPPED, true, now);
        row(UserFeedback.SOURCE_CLOUD, "b", text, null, UserFeedback.STATUS_NEW, true, now);
        row(UserFeedback.SOURCE_CLOUD, "d", text, " Dev", UserFeedback.STATUS_SKIPPED, true, now);
        row(UserFeedback.SOURCE_CLOUD, "old", text, "0.90.0", UserFeedback.STATUS_NEW, true, now.minusDays(10));
        row(UserFeedback.SOURCE_CLOUD, "c", "different text entirely, also long enough", "0.95.0", UserFeedback.STATUS_NEW, true, now);

        assertEquals(2, repository.countOtherReleaseInstallsWithText(text, "me", now.minusDays(7)),
                "a、b 两个安装（a 两行只算一次）；dev、自己、7 天前、别的句子都不算");
    }

    @Test
    void pendingTwinLookupOnlyMatchesSameInstallSameTextStillNew() {
        LocalDateTime now = LocalDateTime.now();
        row(UserFeedback.SOURCE_CLOUD, "i", "打不开", "0.97.0", UserFeedback.STATUS_EMAILED, true, now);
        UserFeedback pending = row(UserFeedback.SOURCE_CLOUD, "i", "打不开", "0.97.0", UserFeedback.STATUS_NEW, true, now);
        row(UserFeedback.SOURCE_CLOUD, "j", "打不开", "0.97.0", UserFeedback.STATUS_NEW, true, now);

        var twin = repository.findFirstByInstallIdAndTextAndStatusAndCreatedAtAfterOrderByIdAsc(
                "i", "打不开", UserFeedback.STATUS_NEW, now.minusDays(1));
        assertTrue(twin.isPresent());
        assertEquals(pending.getId(), twin.get().getId());
        assertTrue(repository.findFirstByInstallIdAndTextAndStatusAndCreatedAtAfterOrderByIdAsc(
                "i", "打不开", UserFeedback.STATUS_NEW, now.plusMinutes(1)).isEmpty(), "窗口外的不算");
    }
}
