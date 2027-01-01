// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.testsupport;

import com.checkba.version.ProjectRepoService;
import com.checkba.version.objects.LocalVersionObjectStore;
import com.checkba.version.objects.VersionObjectFilters;
import org.mockito.Mockito;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.core.Ordered;
import org.springframework.core.env.Environment;
import org.springframework.test.context.TestContext;
import org.springframework.test.context.support.AbstractTestExecutionListener;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.util.ClassUtils;
import org.springframework.util.ReflectionUtils;

import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;

/**
 * 让已经关闭的测试上下文能被回收。
 *
 * 上下文缓存（src/test/resources/spring.properties）淘汰时只是关闭上下文；关闭之后它仍会被四样东西抓着，
 * 整个上下文留在堆里：服务自建、没有随上下文停掉的线程池（线程 → 拒绝策略 → 服务 → 仓储），
 * Mockito inline 模式登记在 JVM 级表里的 mock，以及 {@link VersionObjectFilters} 按仓库路径登记的
 * 静态表（对象库 → 存储解析 → 整个上下文；打开仓库时会重新登记），以及 Spring Boot 端点条件按 Environment
 * 记的两张静态表（软引用，堆快满时才放）。这里在关闭时记下这四样，等销毁流程走完、
 * 下一个 Spring 测试方法开跑前再停掉和清掉，不影响各服务自己的 {@code @PreDestroy}。
 */
public class ClosedContextReleaseListener extends AbstractTestExecutionListener {

    /** 已经挂上关闭监听的上下文，每个只挂一次。 */
    private static final Set<ApplicationContext> WATCHED = Collections.newSetFromMap(new WeakHashMap<>());
    private static final List<Runnable> PENDING = new ArrayList<>();

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }

    @Override
    public void beforeTestMethod(TestContext testContext) {
        ApplicationContext ctx = testContext.getApplicationContext();
        synchronized (PENDING) {
            PENDING.forEach(Runnable::run);
            PENDING.clear();
            if (ctx instanceof ConfigurableApplicationContext closable && WATCHED.add(ctx)) {
                closable.addApplicationListener(new CollectOnClose(closable));
            }
        }
    }

    private record CollectOnClose(ConfigurableApplicationContext ctx) implements ApplicationListener<ContextClosedEvent> {
        @Override
        public void onApplicationEvent(ContextClosedEvent closed) {
            if (closed.getApplicationContext() != ctx) return; // 子上下文的关闭事件也会传到这里
            ConfigurableListableBeanFactory beans = ctx.getBeanFactory();
            synchronized (PENDING) {
                PENDING.add(() -> forgetEndpointConditions(ctx.getEnvironment()));
                for (String name : beans.getSingletonNames()) {
                    Object bean = beans.getSingleton(name);
                    if (bean != null) collect(AopTestUtils.getUltimateTargetObject(bean));
                }
            }
        }
    }

    private static void collect(Object bean) {
        if (Mockito.mockingDetails(bean).isMock()) {
            PENDING.add(() -> Mockito.framework().clearInlineMock(bean));
        }
        if (!bean.getClass().getName().startsWith("com.checkba.")) return;
        if (bean instanceof ProjectRepoService repos) {
            LocalVersionObjectStore store = repos.objects();
            PENDING.add(() -> forgetRepositories(store));
        }
        ReflectionUtils.doWithFields(bean.getClass(), field -> {
            field.setAccessible(true);
            if (field.get(bean) instanceof ExecutorService pool) PENDING.add(pool::shutdown);
        }, field -> ExecutorService.class.isAssignableFrom(field.getType())
                && !Modifier.isStatic(field.getModifiers()));
    }

    /** 只删这个上下文自己的对象库登记的仓库，同一路径已被新上下文重新登记的不动。 */
    private static void forgetRepositories(LocalVersionObjectStore store) {
        Map<?, ?> contexts = (Map<?, ?>) ReflectionTestUtils.getField(VersionObjectFilters.class, "CONTEXTS");
        contexts.values().removeIf(entry -> ReflectionTestUtils.getField(entry, "store") == store);
    }

    private static void forgetEndpointConditions(Environment environment) {
        Class<?> condition = ClassUtils.resolveClassName("org.springframework.boot.actuate.autoconfigure.endpoint"
                + ".condition.OnAvailableEndpointCondition", null);
        for (String cache : List.of("accessResolversCache", "exposureOutcomeContributorsCache")) {
            ((Map<?, ?>) ReflectionTestUtils.getField(condition, cache)).remove(environment);
        }
    }
}
