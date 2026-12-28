// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.model.entity.AccountBinding;
import com.checkba.model.entity.User;
import com.checkba.model.entity.UserCrossBorderConsent;
import com.checkba.model.entity.UserCrossBorderConsentRecord;
import com.checkba.repository.AccountBindingRepository;
import com.checkba.repository.UserCrossBorderConsentRecordRepository;
import com.checkba.repository.UserCrossBorderConsentRepository;
import com.checkba.service.SystemSettingService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 云端跨境同意的留痕（dev-board#2650）：每次回答各记一行，注销后再留三年。
 * 写入与改动现状在同一个事务里：要么都成，要么都不成。
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class CrossBorderConsentRecordService {

    static final int KEEP_YEARS = 3;
    /**
     * 先不删的账户（投诉、监管问询、争议），逗号或换行分隔：官网账户编号，或 {@code user:<app_users.id>}；写一个，这个人的全部记录都留。
     * {@code *} 全部先不删。
     */
    public static final String KEY_HOLD = "ai.crossBorder.recordHold";

    private final UserCrossBorderConsentRecordRepository records;
    private final UserCrossBorderConsentRepository current;
    private final AccountBindingRepository bindings;
    private final SystemSettingService settings;
    private final EntityManager entityManager;
    private final PlatformTransactionManager transactionManager;

    /**
     * 改动现状之前调：锁住这个用户，并把有留痕之前的那次回答补记下来，免得被接下来的改动盖掉。
     *
     * @return 账户还在；已注销（或正在注销）时什么都不许再写
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean prepare(Long userId) {
        // 与注销、与同一个人的另一次点击排队：都先锁 app_users 这一行
        if (entityManager.find(User.class, userId, LockModeType.PESSIMISTIC_WRITE) == null) return false;
        // 在官网注销的人用户行还在：注销那一刻还在路上的点击不再记，否则没有注销时间，永远不删
        if (bindings.closedOnWebsite(userId)) return false;
        backfill(userId);
        return true;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void add(Long userId, boolean yes, String noticeVersion, Instant at) {
        records.save(new UserCrossBorderConsentRecord(userId, accountId(userId), yes ? "yes" : "no", at, at, noticeVersion, "live"));
    }

    /** 注销：留痕留下，从现在起算三年；现状那一行由调用方删。绑定关系删掉之前调。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public void close(Long userId, Instant closedAt) {
        backfill(userId);
        records.close(userId, accountId(userId), closedAt);
    }

    private void backfill(Long userId) {
        UserCrossBorderConsent was = current.findById(userId).orElse(null);
        if (was == null || Boolean.TRUE.equals(was.getRecorded())) return;
        // 锁住再读一次：注销的事务在拿到锁之前就读过库，MySQL 的可重复读会一直给它看那时的样子，别处刚补过的会再补一遍
        entityManager.refresh(was, LockModeType.PESSIMISTIC_WRITE);
        if (Boolean.TRUE.equals(was.getRecorded())) return;
        was.setRecorded(true);
        Instant now = Instant.now();
        String id = accountId(userId);
        if (was.getConsentAt() == null) return;   // 从来没有同意过
        records.save(new UserCrossBorderConsentRecord(userId, id, "yes", was.getConsentAt(), now, was.getNoticeVersion(), "backfill"));
        if (was.getWithdrawnAt() != null)
            records.save(new UserCrossBorderConsentRecord(userId, id, "no", was.getWithdrawnAt(), now, was.getNoticeVersion(), "backfill"));
    }

    private String accountId(Long userId) {
        return bindings.findByUserId(userId).map(AccountBinding::getExternalAccountId).orElse(null);
    }

    /** 每天：补记还没有留痕的旧回答，删掉注销已满三年的。 */
    @Scheduled(fixedDelay = 24 * 60 * 60 * 1000L, initialDelay = 5 * 60 * 1000L)
    public void daily() {
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        for (UserCrossBorderConsent row : current.findAll()) {
            try {
                transaction.executeWithoutResult(status -> prepare(row.getUserId()));
            } catch (RuntimeException e) {
                log.warn("跨境同意补记失败，明天再试: {}", e.getClass().getSimpleName());
            }
        }
        int removed = purge(Instant.now());
        if (removed > 0) log.info("跨境同意留痕：删除注销已满 {} 年的 {} 行", KEEP_YEARS, removed);
    }

    public int purge(Instant now) {
        Set<String> held = Arrays.stream(settings.get(KEY_HOLD, "").split("[,\\s]+")).filter(s -> !s.isEmpty()).collect(Collectors.toSet());
        if (held.contains("*")) return 0;
        Set<Long> heldUsers = held.isEmpty() ? Set.of() : records.findByAccountIdIn(held).stream().map(UserCrossBorderConsentRecord::getUserId).collect(Collectors.toSet());
        Instant cutoff = now.atOffset(ZoneOffset.UTC).minusYears(KEEP_YEARS).toInstant();
        Integer removed = new TransactionTemplate(transactionManager).execute(status ->
                records.closedBy(cutoff).stream().filter(id -> !heldUsers.contains(id) && !held.contains("user:" + id)).mapToInt(id -> records.purge(id, cutoff)).sum());
        return removed == null ? 0 : removed;
    }
}
