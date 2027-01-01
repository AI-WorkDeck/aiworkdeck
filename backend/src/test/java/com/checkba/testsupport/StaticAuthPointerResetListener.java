// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.testsupport;

import com.checkba.controller.AuthController;
import com.checkba.service.DeviceTokenService;
import com.checkba.service.LocalIdentityService;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.UserService;
import com.checkba.service.UserSessionService;
import com.checkba.service.vault.VaultLocalAiFolders;
import org.springframework.aop.support.AopUtils;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.core.Ordered;
import org.springframework.test.context.TestContext;
import org.springframework.test.context.support.AbstractTestExecutionListener;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.Predicate;

/**
 * 把 {@link AuthController} 的 JVM 级 static 服务指针钉回**当前测试上下文**的 bean。
 *
 * 背景：AuthController.getUserIdFromSession 是静态入口，依赖三个由服务构造器
 * 自注册的 static 指针。测试 JVM 里多个 Spring 上下文并存（TestContext 缓存），
 * 指针指向「最后创建的上下文」的 bean——于是任何测试的鉴权行为都随**类执行顺序**
 * 漂移：mac 与 Linux 的文件系统枚举顺序不同，就出现过本地全绿、CI 三连红
 * （IdorAuthIntegrationTest 被先起的 local-mode=true 上下文解析成同一个本机用户），
 * 修完又反向炸掉后跑的 local-mode 用例。
 *
 * 每个测试方法开跑前重新注册一次，Spring 系测试从此与顺序无关。
 * 非 Spring 的纯单元测试不经过 TestContext，触碰这些 static 时自行钉住
 * （见 DeviceTokenServiceTest）。
 *
 * 上下文关闭时（{@code @DirtiesContext}、缓存满了淘汰）把仍指着它的指针清掉：排在后面的纯单元测试
 * 要么没有会话服务，要么拿到活着的那个，不会用到已关闭上下文里的仓储（LocalIdentityServiceTest 曾因此
 * 随类执行顺序偶发失败）。
 *
 * 同理处理 {@link ProjectFileAccessService} 的静态 {@code localAiPlaces}：desktop 上下文测试前钉到
 * 当前上下文的 {@link VaultLocalAiFolders}，非 local-mode 上下文置空，测试类结束及上下文关闭时清回
 * {@code null}，避免后面的非 Spring 单测借用缓存上下文里的 JPA 仓储（dev-board#3083）。
 */
public class StaticAuthPointerResetListener extends AbstractTestExecutionListener {

    static final String[] POINTERS = {
            "staticUserService", "staticDeviceTokenService", "staticLocalIdentityService", "staticUserSessionService"};
    /** 已经挂上关闭监听的上下文，每个只挂一次。 */
    private static final Set<ApplicationContext> WATCHED = Collections.newSetFromMap(new WeakHashMap<>());

    @Override
    public int getOrder() {
        // 尽量晚执行：排在依赖注入、@MockBean 装配之后，拿到的才是最终 bean。
        return Ordered.LOWEST_PRECEDENCE;
    }

    @Override
    public void beforeTestMethod(TestContext testContext) {
        ApplicationContext ctx = testContext.getApplicationContext();
        clearWhenClosed(ctx);
        UserService user = ctx.getBeanProvider(UserService.class).getIfAvailable();
        if (user != null) {
            ReflectionTestUtils.setField(AuthController.class, "staticUserService", user); // 平时只有 AuthController 的构造器写它
        }
        LocalIdentityService localIdentity = ctx.getBeanProvider(LocalIdentityService.class).getIfAvailable();
        if (localIdentity != null) {
            AuthController.registerLocalIdentityService(localIdentity);
        }
        UserSessionService userSession = ctx.getBeanProvider(UserSessionService.class).getIfAvailable();
        if (userSession != null) {
            AuthController.registerUserSessionService(userSession);
        }
        DeviceTokenService deviceToken = ctx.getBeanProvider(DeviceTokenService.class).getIfAvailable();
        if (deviceToken != null) {
            AuthController.registerDeviceTokenService(deviceToken);
        }
        VaultLocalAiFolders localAiFolders = ctx.getBeanProvider(VaultLocalAiFolders.class).getIfAvailable();
        Object localAiTarget = localAiFolders != null ? AopTestUtils.getUltimateTargetObject(localAiFolders) : null;
        if (localAiFolders != null && Boolean.TRUE.equals(ReflectionTestUtils.getField(localAiTarget, "localMode"))) {
            ProjectFileAccessService.setLocalAiPlaces(localAiFolders);
        } else {
            ProjectFileAccessService.setLocalAiPlaces(null);
        }
    }

    @Override
    public void afterTestClass(TestContext testContext) {
        if (!testContext.hasApplicationContext()) return;
        clearLocalAiPlacesOwnedBy(testContext.getApplicationContext());
    }

    private static void clearLocalAiPlacesOwnedBy(ApplicationContext ctx) {
        for (VaultLocalAiFolders folders : ctx.getBeansOfType(VaultLocalAiFolders.class, false, false).values()) {
            ProjectFileAccessService.clearLocalAiPlaces(folders);
            Object target = AopTestUtils.getUltimateTargetObject(folders);
            if (target instanceof ProjectFileAccessService.LocalAiPlaces unwrapped && unwrapped != folders) {
                ProjectFileAccessService.clearLocalAiPlaces(unwrapped);
            }
        }
    }

    private static synchronized void clearWhenClosed(ApplicationContext ctx) {
        if (ctx instanceof ConfigurableApplicationContext closable && WATCHED.add(ctx)) closable.addApplicationListener(new ClearOnClose(ctx));
    }

    private record ClearOnClose(ApplicationContext ctx) implements ApplicationListener<ContextClosedEvent> {
        @Override
        public void onApplicationEvent(ContextClosedEvent closed) {
            if (closed.getApplicationContext() != ctx) return; // 子上下文的关闭事件也会传到这里
            // 事件在销毁 bean 之前发出，这时还查得到
            Predicate<Object> mine = service -> ctx.getBeansOfType(AopUtils.getTargetClass(service), false, false).containsValue(service);
            MockReleaseExtension.forget(mine);
            for (String pointer : POINTERS) {
                Object current = ReflectionTestUtils.getField(AuthController.class, pointer);
                if (current != null && mine.test(current)) {
                    ReflectionTestUtils.setField(AuthController.class, pointer, null);
                }
            }
            clearLocalAiPlacesOwnedBy(ctx);
        }
    }
}
