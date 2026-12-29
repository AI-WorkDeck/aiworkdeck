// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import com.checkba.model.entity.User;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * 账户绑定的归属边界（dev-board#2701 复审第 3 轮）：写 {@code account_binding}、自愈删绑定并留底、
 * 官网注销通知决定删不删人，都先锁住这个人的账号行，并在锁里重新读一遍当前绑定再做决定。
 * 账号行锁是数据库锁，多个实例之间也排得上队（{@code AwdkLoginService.exclusively} 只在一个进程里有效）。
 *
 * <p>已在事务里的调用方加入那个事务（锁随它提交才释放）；不在事务里的另起一个。
 */
@Component
public class AccountBindingOwnership {

    @PersistenceContext
    private EntityManager entityManager;
    private final TransactionTemplate transaction;

    public AccountBindingOwnership(PlatformTransactionManager transactions) {
        this.transaction = new TransactionTemplate(transactions);
    }

    /** 锁住账号行后执行 {@code action}，参数是账号行是否还在。 */
    public <T> T underUserLock(Long userId, Function<Boolean, T> action) {
        return transaction.execute(status -> action.apply(lock(entityManager, userId)));
    }

    /** 在当前事务里锁账号行；返回账号行是否还在。 */
    static boolean lock(EntityManager entityManager, Long userId) {
        return entityManager.find(User.class, userId, LockModeType.PESSIMISTIC_WRITE) != null;
    }

    /**
     * 这个官网账户<b>此刻在库里</b>归谁，并锁住那条绑定行（复审第 4 轮 F3）。走原生标量查询，
     * 不经持久化上下文：已托管的实体再查一遍拿回的还是旧字段，看不见别人刚提交的改绑。
     * 改绑、自愈删行都要改这条行，锁住它两边才真正排上队（账号行可能已不在，锁它排不住任何人）。
     * 加锁顺序：先账号行，后绑定行，再留底行。
     */
    public Optional<Long> currentOwner(String accountId) {
        return currentOwner(entityManager, accountId);
    }

    static Optional<Long> currentOwner(EntityManager entityManager, String accountId) {
        return owner(entityManager, "account_binding", accountId, true);
    }

    /** 同上，读自愈留下的底。 */
    static Optional<Long> copyOwner(EntityManager entityManager, String accountId) {
        return owner(entityManager, "dropped_account_binding", accountId, true);
    }

    /** 只读库里当前值、不加锁：拿到账号行锁之前用（不能先锁绑定行再锁账号行）。 */
    static Optional<Long> peekOwner(EntityManager entityManager, String accountId) {
        return owner(entityManager, "account_binding", accountId, false)
                .or(() -> owner(entityManager, "dropped_account_binding", accountId, false));
    }

    private static Optional<Long> owner(EntityManager entityManager, String table, String accountId, boolean lock) {
        List<?> rows = entityManager.createNativeQuery(
                        "select user_id from " + table + " where external_account_id = :account" + (lock ? " for update" : ""))
                .setParameter("account", accountId)
                .getResultList();
        return rows.isEmpty() || rows.get(0) == null ? Optional.empty()
                : Optional.of(((Number) rows.get(0)).longValue());
    }

    /** 等锁超时或被判死锁（数据库 / JPA / Spring 各层的包装都认），沿 cause 链找。 */
    public static boolean isLockFailure(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof org.springframework.dao.PessimisticLockingFailureException
                    || t instanceof jakarta.persistence.PessimisticLockException
                    || t instanceof jakarta.persistence.LockTimeoutException
                    || t instanceof org.hibernate.exception.LockAcquisitionException
                    || t instanceof org.hibernate.PessimisticLockException) {
                return true;
            }
            // 没被翻译的驱动异常：锁等待超时 / 死锁 / 序列化失败 / PG 的 lock_not_available
            if (t instanceof java.sql.SQLException sql && sql.getSQLState() != null
                    && List.of("HYT00", "40001", "40P01", "55P03").contains(sql.getSQLState())) {
                return true;
            }
        }
        return false;
    }
}
