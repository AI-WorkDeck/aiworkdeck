// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.entitlement;

import com.checkba.service.LicenseService;
import com.checkba.service.account.AccountException;
import com.checkba.service.account.AccountService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.FactoryBean;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Lazy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * An expired sign-in must not hang backend startup (dev-board#2535).
 *
 * <p>The field hang (jstack, 0.96 jar, intl account with an expired key): the startup entitlement refresh ran on its
 * own thread while the context was still bootstrapping. The website answered 401, and building the "key invalid"
 * message read the app language from system settings, which lazily initialized a Spring Data repository on that
 * background thread (desktop repositories bootstrap LAZY since dev-board#2075). Spring 6.2 let that thread create the
 * bean outside the singleton lock; the main thread then asked for the same bean from
 * {@code StartupDataInitializer.afterSingletonsInstantiated}, waited for it while holding the singleton lock, and the
 * background thread needed that lock to finish. Neither moved again.
 *
 * <p>This test rebuilds the same lock order with the real {@link EntitlementService}: the account answers 401 and the
 * 401 path touches a lazy, FactoryBean-backed bean that a SmartInitializingSingleton also asks for. The waits only
 * line the threads up the way the field dump shows; they time out on their own when the refresh no longer runs
 * during bootstrap.
 */
class EntitlementStartupDeadlockTest {

    private static final long ALIGN_MILLIS = 1500;

    /** Static hooks for the test configuration; one test, so no cross-test sharing. */
    static volatile ConfigurableListableBeanFactory beanFactory;
    static volatile CountDownLatch lazyCreationStarted;
    static volatile CountDownLatch neighbourCreating;
    static final AtomicReference<Thread> bootstrapThread = new AtomicReference<>();
    static volatile boolean bootstrapAskedForLazyBean;

    @TempDir
    Path tempDir;

    @Test
    void expiredSessionDuringStartupDoesNotBlockContextStartup() throws Exception {
        lazyCreationStarted = new CountDownLatch(1);
        neighbourCreating = new CountDownLatch(1);
        bootstrapThread.set(null);
        bootstrapAskedForLazyBean = false;
        // A connected account with a fresh cached grant: the 401 must clear it once the refresh has run.
        Files.writeString(tempDir.resolve("entitlements.json"),
                "{\"syncedAt\":\"" + Instant.now() + "\",\"features\":[\"" + FeatureCatalog.PLAN_PRO + "\"]}",
                StandardCharsets.UTF_8);

        AtomicReference<ConfigurableApplicationContext> started = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread runner = new Thread(() -> {
            try {
                started.set(new SpringApplicationBuilder(Config.class)
                        .web(WebApplicationType.NONE)
                        .properties("security.license.dir=" + tempDir, "spring.main.banner-mode=off",
                                "logging.level.root=WARN")
                        .run());
            } catch (Throwable t) {
                failure.set(t);
            }
        }, "boot-runner");
        runner.setDaemon(true); // on a regression the context never finishes; do not keep the JVM alive for it
        runner.start();
        runner.join(TimeUnit.SECONDS.toMillis(30));

        assertFalse(runner.isAlive(), () -> "context startup hung: the startup entitlement refresh deadlocked with bean creation\n"
                + stacks("boot-runner", "entitlement-refresh"));
        assertNull(failure.get(), () -> "context startup failed: " + failure.get());
        ConfigurableApplicationContext context = started.get();
        try {
            AccountService account = context.getBean(AccountService.class);
            EntitlementService entitlements = context.getBean(EntitlementService.class);
            // The refresh still runs once startup is done, and the 401 still revokes the cached account grant.
            verify(account, timeout(10_000)).fetchEntitlements();
            long deadline = System.currentTimeMillis() + 10_000;
            while (entitlements.isEnabled(FeatureCatalog.PLAN_PRO) && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
            assertFalse(entitlements.isEnabled(FeatureCatalog.PLAN_PRO), "401 at startup clears account entitlements");
        } finally {
            context.close();
        }
    }

    // ------------------------------------------------------------------ test context

    /** Stands in for a Spring Data repository under LAZY bootstrap: created on first use, needs a FactoryBean. */
    static class LazySetting {
        LazySetting() {
            lazyCreationStarted.countDown();
            // Hold creation open until the bootstrap thread is parked waiting for this same bean.
            long deadline = System.currentTimeMillis() + ALIGN_MILLIS;
            while (System.currentTimeMillis() < deadline) {
                Thread boot = bootstrapThread.get();
                if (bootstrapAskedForLazyBean && boot != null && boot != Thread.currentThread()
                        && boot.getState() == Thread.State.WAITING) break;
                sleepQuietly(10);
            }
            // Like the JPA repository's dependencies: resolving a singleton FactoryBean product takes the singleton lock.
            beanFactory.getBean("transactionalDependency");
        }
    }

    /** Created while the bootstrap thread holds the singleton lock, right after the entitlement service. */
    static class SlowNeighbour {
        SlowNeighbour() {
            neighbourCreating.countDown();
            try {
                lazyCreationStarted.await(ALIGN_MILLIS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Plays {@code StartupDataInitializer}: reads a setting after all singletons are instantiated. */
    static class StartupReader implements SmartInitializingSingleton {
        @Override
        public void afterSingletonsInstantiated() {
            try {
                lazyCreationStarted.await(ALIGN_MILLIS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            bootstrapThread.set(Thread.currentThread());
            bootstrapAskedForLazyBean = true;
            beanFactory.getBean(LazySetting.class);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @Import(EntitlementService.class)
    static class Config {

        @Bean
        static FactoryBean<Object> transactionalDependency(ConfigurableListableBeanFactory factory) {
            beanFactory = factory;
            return new FactoryBean<>() {
                private final Object product = new Object();

                @Override
                public Object getObject() {
                    return product;
                }

                @Override
                public Class<?> getObjectType() {
                    return Object.class;
                }
            };
        }

        @Bean
        LicenseService licenseService() {
            LicenseService license = mock(LicenseService.class);
            when(license.status()).thenReturn(java.util.Map.of("unlocked", false, "mode", "none"));
            return license;
        }

        @Bean
        AccountService accountService() {
            AccountService account = mock(AccountService.class);
            when(account.isConnected()).thenReturn(true);
            when(account.keyBelongsToCurrentSite()).thenReturn(true);
            when(account.accountFingerprintOrNull()).thenReturn("fingerprint");
            // The website says 401; composing that message reads a lazily created bean, as LangText does in production.
            when(account.fetchEntitlements()).thenAnswer(inv -> {
                neighbourCreating.await(ALIGN_MILLIS, TimeUnit.MILLISECONDS);
                beanFactory.getBean(LazySetting.class);
                throw new AccountException(AccountException.Kind.UNAUTHORIZED, "expired");
            });
            return account;
        }

        @Bean
        @Lazy
        LazySetting lazySetting() {
            return new LazySetting();
        }

        @Bean
        SlowNeighbour slowNeighbour(EntitlementService entitlementService) {
            return new SlowNeighbour();
        }

        @Bean
        StartupReader startupReader() {
            return new StartupReader();
        }
    }

    private static String stacks(String... names) {
        StringBuilder out = new StringBuilder();
        Thread.getAllStackTraces().forEach((thread, frames) -> {
            if (!java.util.List.of(names).contains(thread.getName())) return;
            out.append('"').append(thread.getName()).append("\" ").append(thread.getState()).append('\n');
            for (StackTraceElement frame : frames) out.append("\tat ").append(frame).append('\n');
        });
        return out.toString();
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
