// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import com.checkba.model.entity.AccountBinding;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectMember;
import com.checkba.model.entity.User;
import com.checkba.repository.AccountBindingRepository;
import com.checkba.repository.ProjectMemberRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.UserSessionService;
import com.checkba.service.ai.memory.document.MemoryDocumentService;
import com.checkba.repository.MemoryDocumentRepository;
import com.checkba.service.collab.AccountDirectoryClient;
import com.checkba.service.mobile.CloudStorageMeterService;
import com.checkba.service.mobile.CloudStorageQuotaService;
import com.checkba.service.mobile.MobileBillingClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

/**
 * 加同事与云端写入的加锁顺序（dev-board#2701 复审第 5 轮 R5-1）。
 * 管理员 V 把 U（id 更小、尚未关联统一账户）加进自己计费的案卷 Q；同时 U 作为协作者往 V 的另一个案卷 P 写文件。
 * 写入要先给 U 补关联、锁 U 的账号行。两边都必须按 id 升序先锁账号行再锁案卷，都在时限内完成。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:cloud-write-admission-lock;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000",
        "security.local-mode=false", "security.admin.allow-all-users=false", "security.awdk-login-enabled=true",
        "security.platform-key-secret=synthetic-test-value",
        "storage.subscription-quota.enabled=true", "storage.postpaid.enabled=true"
})
@ActiveProfiles("desktop")
public class CloudWriteAdmissionLockTest {

    @Autowired ProjectMemberService members;
    @Autowired CloudStorageQuotaService quota;
    @Autowired UserSessionService sessions;
    @Autowired UserRepository users;
    @Autowired AccountBindingRepository bindings;
    @Autowired ProjectRepository projects;
    @Autowired ProjectMemberRepository projectMembers;
    @Autowired JdbcTemplate jdbc;
    @Autowired MemoryDocumentService memory;
    @Autowired MemoryDocumentRepository memoryDocuments;
    @MockBean AccountTransport transport;
    @MockBean AccountDirectoryClient directory;
    @MockBean MobileBillingClient billing;
    @MockBean CloudStorageMeterService meters;
    @SpyBean AccountBindingOwnership ownership;
    @SpyBean com.checkba.repository.MemoryDocumentSpaceRepository memorySpaces;
    @Autowired com.checkba.service.mobile.CloudProjectCleanupService cleanup;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactionManager;

    @TempDir static Path root;

    @DynamicPropertySource
    static void ownStorage(DynamicPropertyRegistry registry) {
        registry.add("storage.local.root-path", () -> root.toAbsolutePath().toString());
    }

    @Test
    void admissionAndUnboundCollaboratorWriteBothFinish() throws Exception {
        Long u = user("r6-u", null, "13900000061");
        Long v = user("r6-v", "acc-r6-v", null);
        assertTrue(u < v, "the collaborator has the lower id");
        Long projectP = project("r6-p", v);
        Long projectQ = project("r6-q", v);
        ProjectMember writer = new ProjectMember();
        writer.setProjectId(projectP);
        writer.setUserId(u);
        writer.setRole("PARTICIPANT");
        projectMembers.saveAndFlush(writer);
        String session = sessions.issue(u);

        Map<String, Object> state = Map.of("billing", Map.of("accepted", true),
                "cloudAccess", Map.of("canUse", true, "canRead", true, "canWrite", true, "epoch", 1));
        when(billing.cloudOperation(any(), eq("cloud-state"), any())).thenReturn(state);

        AtomicReference<Throwable> failAdmission = new AtomicReference<>();
        AtomicReference<Throwable> failWrite = new AtomicReference<>();
        Thread admission = new Thread(() -> {
            try {
                members.addMember(projectQ, "r6-u", "PARTICIPANT", v);
            } catch (Throwable e) {
                failAdmission.set(e);
            }
        }, "admit-u-into-q");

        // 写入在给 U 补关联、问官网的那一刻停下：此时它已持有自己在 U 的行锁之前拿到的全部锁。
        // 放出加同事，等它停在数据库锁上再让写入往下走（旧代码下写入接着去锁 U，而 U 已被加同事锁住）。
        AtomicBoolean writeReachedResolve = new AtomicBoolean();
        AtomicBoolean admissionReachedLock = new AtomicBoolean();
        // 复审第 6 轮起，补关联前的远端解析挪到了写入拿任何行锁之前：加同事这时不会被挡，直接做完，
        // 这比「停在锁上、之后两边都做完」更强，同样算前提成立
        AtomicBoolean admissionDoneDuringResolve = new AtomicBoolean();
        when(billing.resolveAccountId(eq("13900000061"), any(), anyBoolean())).thenAnswer(inv -> {
            if (writeReachedResolve.compareAndSet(false, true)) {
                admission.start();
                long until = System.nanoTime() + 10_000_000_000L;
                while (System.nanoTime() < until) {
                    if (waitingOnDbLock(admission) || blockedSessions() > 0) {
                        admissionReachedLock.set(true);
                        break;
                    }
                    if (!admission.isAlive()) {
                        admissionDoneDuringResolve.set(failAdmission.get() == null);
                        break;
                    }
                    Thread.sleep(20);
                }
            }
            return "acc-r6-u";
        });

        Thread write = new Thread(() -> {
            MockHttpServletRequest request = new MockHttpServletRequest();
            request.addHeader("X-Session-Id", session);
            request.addHeader("X-Cloud-Epoch", "1");
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
            try {
                quota.requireProjectCapacity(projectP, 1);
            } catch (Throwable e) {
                failWrite.set(e);
            } finally {
                RequestContextHolder.resetRequestAttributes();
            }
        }, "write-u-into-p");

        long started = System.nanoTime();
        write.start();
        write.join(15_000);
        long left = Math.max(1, 15_000 - (System.nanoTime() - started) / 1_000_000);
        if (writeReachedResolve.get()) admission.join(left);
        boolean bothDone = !write.isAlive() && (!writeReachedResolve.get() || !admission.isAlive());
        // 不管红绿都把两边收干净，免得锁等待拖到别的用例
        write.join(60_000);
        if (writeReachedResolve.get()) admission.join(60_000);

        assertTrue(writeReachedResolve.get(), "the write reached the lazy account link for the collaborator");
        assertTrue(admissionReachedLock.get() || admissionDoneDuringResolve.get(),
                "the admission was waiting on a row lock, or had already finished, while the write paused");
        assertTrue(bothDone, "the admission and the write both finish within 15 seconds");
        assertNull(failWrite.get(), () -> String.valueOf(failWrite.get()));
        assertNull(failAdmission.get(), () -> String.valueOf(failAdmission.get()));
        assertEquals(u, bindings.findByExternalAccountId("acc-r6-u").map(AccountBinding::getUserId).orElse(null));
        assertTrue(projectMembers.findByProjectIdAndUserId(projectQ, u).isPresent());
    }

    /**
     * 复审第 6 轮 R6-1：计费所有者 V 还没关联统一账户，协作者 U（id 更小）已关联。U 往 V 的案卷 P 写文件时，
     * 写入先给 V 补关联（锁住 V），之后才去锁 U；同时把 U 加进 V 的案卷 Q 的请求已锁住 U、在等 V。
     * 写入在给 V 补完关联、问官网云端状态的那一刻停下，放出加同事，再让写入往下走。
     */
    @Test
    void unboundOwnerWriteByBoundCollaboratorAndAdmissionBothFinish() throws Exception {
        Long u = user("r7a-u", "acc-r7a-u", null);
        Long v = user("r7a-v", null, "13900000071");
        assertTrue(u < v, "the collaborator has the lower id");
        Long projectP = project("r7a-p", v);
        Long projectQ = project("r7a-q", v);
        participant(projectP, u);
        String session = sessions.issue(u);

        Thread admission = admit(projectQ, "r7a-u", v);
        Pause pause = new Pause(admission);
        when(billing.resolveAccountId(eq("13900000071"), any(), anyBoolean())).thenReturn("acc-r7a-v");
        when(billing.cloudOperation(any(), eq("cloud-state"), any())).thenAnswer(inv -> {
            // 第一次带着 V 新关联的账户问官网：旧代码此刻已在 V 的账号行锁里
            if ("write-u-into-p".equals(Thread.currentThread().getName()) && "acc-r7a-v".equals(inv.getArgument(0))) pause.once();
            return STATE;
        });

        AtomicReference<Throwable> failWrite = new AtomicReference<>();
        Thread write = asActor("write-u-into-p", session, failWrite, () -> quota.requireProjectCapacity(projectP, 1));

        pause.run(write);
        assertNull(failWrite.get(), () -> String.valueOf(failWrite.get()));
        assertNull(pause.failAdmission.get(), () -> String.valueOf(pause.failAdmission.get()));
        assertEquals(v, bindings.findByExternalAccountId("acc-r7a-v").map(AccountBinding::getUserId).orElse(null));
        assertTrue(projectMembers.findByProjectIdAndUserId(projectQ, u).isPresent());
    }

    /**
     * 复审第 6 轮 R6-2：U 与 V 都已关联。协作者 U（id 更小）删除 V 的案卷 P 的项目记忆；删除先锁住计费所有者 V，
     * 之后核对云端代次时才去锁 U。同时把 U 加进 V 的案卷 Q 的请求已锁住 U、在等 V。
     * 删除在锁住 V 之后第二次问官网云端状态时停下，放出加同事，再让删除往下走。
     */
    @Test
    void projectMemoryDeletionByBoundCollaboratorAndAdmissionBothFinish() throws Exception {
        Long u = user("r7b-u", "acc-r7b-u", null);
        Long v = user("r7b-v", "acc-r7b-v", null);
        assertTrue(u < v, "the collaborator has the lower id");
        Long projectP = project("r7b-p", v);
        Long projectQ = project("r7b-q", v);
        participant(projectP, u);
        String session = sessions.issue(u);
        when(billing.cloudOperation(any(), eq("cloud-state"), any())).thenReturn(STATE);
        MockHttpServletRequest setup = new MockHttpServletRequest();
        setup.addHeader("X-Session-Id", sessions.issue(v));
        setup.addHeader("X-Cloud-Epoch", "1");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(setup));
        String spaceId;
        com.checkba.service.ai.memory.document.MemoryFileView file;
        try {
            spaceId = memory.listSpaces(v, projectP).stream()
                    .filter(s -> "project".equals(s.scope())).findFirst().orElseThrow().id();
            file = memory.write(v, spaceId, "facts.md", "# Facts\nto be removed", 0);
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }

        Thread admission = admit(projectQ, "r7b-u", v);
        Pause pause = new Pause(admission);
        when(billing.cloudOperation(any(), eq("cloud-state"), any())).thenAnswer(inv -> {
            // 删除在锁住 V 之后取 V 的云端状态（beginReduction 里的 cloudAccess）：旧代码此刻已在 V 的账号行锁里
            if ("delete-u-memory".equals(Thread.currentThread().getName()) && "acc-r7b-v".equals(inv.getArgument(0))
                    && calledFrom("cloudAccess") && calledFrom("beginReduction")) pause.once();
            return STATE;
        });

        AtomicReference<Throwable> failDelete = new AtomicReference<>();
        Thread delete = asActor("delete-u-memory", session, failDelete,
                () -> memory.delete(u, spaceId, file.path(), file.revision()));

        pause.run(delete);
        assertNull(failDelete.get(), () -> String.valueOf(failDelete.get()));
        assertNull(pause.failAdmission.get(), () -> String.valueOf(pause.failAdmission.get()));
        assertTrue(memoryDocuments.findBySpaceIdAndPath(spaceId, "facts.md").orElseThrow().isDeleted());
        assertTrue(projectMembers.findByProjectIdAndUserId(projectQ, u).isPresent());
    }

    /**
     * 第 7 轮扫描补的同类路径：计费所有者 V 还没关联统一账户，协作者 U（id 更小）已关联。U 往 V 的案卷 P 写项目记忆时，
     * 旧代码在核对写权限那一步就问官网云端状态，顺带给 V 补关联（锁住 V），之后 beginMutation 才去锁 U。
     * 同时把 U 加进 V 的案卷 Q 的请求已锁住 U、在等 V。写入第一次带着 V 新关联的账户问官网时停下，放出加同事。
     */
    @Test
    void projectMemoryWriteToUnboundOwnerByBoundCollaboratorAndAdmissionBothFinish() throws Exception {
        Long u = user("r7c-u", "acc-r7c-u", null);
        Long v = user("r7c-v", null, "13900000072");
        assertTrue(u < v, "the collaborator has the lower id");
        Long projectP = project("r7c-p", v);
        Long projectQ = project("r7c-q", v);
        participant(projectP, u);
        String session = sessions.issue(u);
        when(billing.resolveAccountId(eq("13900000072"), any(), anyBoolean())).thenReturn("acc-r7c-v");
        when(billing.cloudOperation(any(), eq("cloud-state"), any())).thenReturn(STATE);
        MockHttpServletRequest setup = new MockHttpServletRequest();
        setup.addHeader("X-Session-Id", session);
        setup.addHeader("X-Cloud-Epoch", "1");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(setup));
        String spaceId;
        try {
            spaceId = memory.listSpaces(u, projectP).stream()
                    .filter(s -> "project".equals(s.scope())).findFirst().orElseThrow().id();
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
        // 取空间时读权限核对已给 V 补了关联；拆掉它，回到「所有者尚未关联」的起点
        bindings.findByUserId(v).ifPresent(bindings::delete);
        assertTrue(bindings.findByUserId(v).isEmpty(), "the owner starts without an account link");

        Thread admission = admit(projectQ, "r7c-u", v);
        Pause pause = new Pause(admission);
        when(billing.cloudOperation(any(), eq("cloud-state"), any())).thenAnswer(inv -> {
            // 第一次带着 V 新关联的账户问官网：旧代码此刻已在 V 的账号行锁里、还没锁 U
            if ("write-u-memory".equals(Thread.currentThread().getName()) && "acc-r7c-v".equals(inv.getArgument(0))) pause.once();
            return STATE;
        });

        AtomicReference<Throwable> failWrite = new AtomicReference<>();
        Thread write = asActor("write-u-memory", session, failWrite,
                () -> memory.write(u, spaceId, "facts.md", "# Facts\nfrom the collaborator", 0));

        pause.run(write);
        assertNull(failWrite.get(), () -> String.valueOf(failWrite.get()));
        assertNull(pause.failAdmission.get(), () -> String.valueOf(pause.failAdmission.get()));
        assertEquals(v, bindings.findByExternalAccountId("acc-r7c-v").map(AccountBinding::getUserId).orElse(null));
        assertTrue(memoryDocuments.findBySpaceIdAndPath(spaceId, "facts.md").isPresent());
        assertTrue(projectMembers.findByProjectIdAndUserId(projectQ, u).isPresent());
    }

    /**
     * 复审第 7 轮 R7-1：U 与 V 都已关联、都没开通后付费；协作者 V（id 更大）在所有者 U 的案卷 P 上第一次取记忆空间，
     * 个人空间与案卷空间都还没建。旧代码在一个事务里先建 V 的个人空间（锁住 V），再建案卷空间才去锁 U；
     * 同时把 V 加进 U 的案卷 Q 的请求已锁住 U、在等 V。取空间在锁住 V 之后问 V 的云端状态时停下，放出加同事。
     */
    @Test
    void firstSpaceInitByHigherCollaboratorAndAdmissionBothFinish() throws Exception {
        Long u = user("r8d-u", "acc-r8d-u", null);
        Long v = user("r8d-v", "acc-r8d-v", null);
        assertTrue(u < v, "the owner has the lower id");
        Long projectP = project("r8d-p", u);
        Long projectQ = project("r8d-q", u);
        participant(projectP, v);
        String session = sessions.issue(v);

        Thread admission = admit(projectQ, "r8d-v", u);
        Pause pause = new Pause(admission);
        when(billing.cloudOperation(any(), eq("cloud-state"), any())).thenAnswer(inv -> {
            // 建 V 的个人空间时问 V 的云端状态：旧代码此刻已在 V 的账号行锁里、还没锁 U
            if ("init-v-spaces".equals(Thread.currentThread().getName()) && "acc-r8d-v".equals(inv.getArgument(0))) pause.once();
            return NOT_POSTPAID;
        });

        AtomicReference<Throwable> failInit = new AtomicReference<>();
        AtomicReference<java.util.List<com.checkba.service.ai.memory.document.MemorySpaceView>> listed = new AtomicReference<>();
        Thread init = asActor("init-v-spaces", session, failInit, () -> listed.set(memory.listSpaces(v, projectP)));

        pause.run(init);
        assertNull(failInit.get(), () -> String.valueOf(failInit.get()));
        assertNull(pause.failAdmission.get(), () -> String.valueOf(pause.failAdmission.get()));
        assertTrue(listed.get().stream().anyMatch(s -> "user".equals(s.scope()) && s.id() != null));
        assertTrue(listed.get().stream().anyMatch(s -> "project".equals(s.scope()) && s.id() != null));
        assertTrue(projectMembers.findByProjectIdAndUserId(projectQ, v).isPresent());
    }

    /**
     * 复审第 7 轮 R7-2：协作者 U（id 更小、尚未关联）往所有者 V 的案卷 P 写文件。写入在锁外为 U 解析出统一账户之后、
     * 加锁之前，U 的登录会话被撤销。旧代码加锁时重新取一遍操作人，只锁了 V，随后仍为 U 写绑定、去锁 U；
     * 同时把 U 加进 V 的案卷 Q 的请求已锁住 U、在等 V。现在加锁后发现身份已变就拒绝这次写入，不为 U 写绑定。
     */
    @Test
    void sessionRevokedBetweenResolutionAndLockingRejectsTheWrite() throws Exception {
        Long u = user("r8e-u", null, "13900000081");
        Long v = user("r8e-v", "acc-r8e-v", null);
        assertTrue(u < v, "the collaborator has the lower id");
        Long projectP = project("r8e-p", v);
        Long projectQ = project("r8e-q", v);
        participant(projectP, u);
        String session = sessions.issue(u);
        when(billing.cloudOperation(any(), eq("cloud-state"), any())).thenReturn(STATE);
        when(billing.resolveAccountId(eq("13900000081"), any(), anyBoolean())).thenAnswer(inv -> {
            if ("write-u-into-p".equals(Thread.currentThread().getName())) sessions.revoke(session);
            return "acc-r8e-u";
        });

        Thread admission = admit(projectQ, "r8e-u", v);
        Pause pause = new Pause(admission);
        AtomicBoolean writeBoundU = new AtomicBoolean();
        doAnswer(inv -> {
            if ("write-u-into-p".equals(Thread.currentThread().getName()) && u.equals(inv.getArgument(0))) {
                writeBoundU.set(true);
                pause.once();
            }
            return inv.callRealMethod();
        }).when(ownership).underUserLock(any(), any());

        AtomicReference<Throwable> failWrite = new AtomicReference<>();
        Thread write = asActor("write-u-into-p", session, failWrite, () -> quota.requireProjectCapacity(projectP, 1));
        long started = System.nanoTime();
        write.start();
        write.join(15_000);
        if (!pause.reached.get()) admission.start();
        long left = Math.max(1, 15_000 - (System.nanoTime() - started) / 1_000_000);
        admission.join(left);
        boolean bothDone = !write.isAlive() && !admission.isAlive();
        write.join(60_000);
        admission.join(60_000);

        assertTrue(bothDone, "the admission and the write both finish within 15 seconds");
        assertNull(pause.failAdmission.get(), () -> String.valueOf(pause.failAdmission.get()));
        assertInstanceOf(IllegalArgumentException.class, failWrite.get(), () -> String.valueOf(failWrite.get()));
        assertFalse(writeBoundU.get(), "the write does not bind a user outside the set it locked");
        assertTrue(projectMembers.findByProjectIdAndUserId(projectQ, u).isPresent());
    }

    /**
     * 复审第 7 轮表中的同类读路径：所有者 V 还没关联，协作者 U（id 更小）已关联，案卷 P 的记忆空间在、索引还没建。
     * U 列出 P 的记忆文件：旧代码核对读权限时先问云端状态（给 V 补关联、锁住 V），之后补建索引才去锁 U；
     * 同时把 U 加进 V 的案卷 Q 的请求已锁住 U、在等 V。列目录第一次带着 V 新关联的账户问官网时停下，放出加同事。
     */
    @Test
    void indexCreationOnReadForUnboundOwnerAndAdmissionBothFinish() throws Exception {
        Long u = user("r8f-u", "acc-r8f-u", null);
        Long v = user("r8f-v", null, "13900000082");
        assertTrue(u < v, "the collaborator has the lower id");
        Long projectP = project("r8f-p", v);
        Long projectQ = project("r8f-q", v);
        participant(projectP, u);
        String session = sessions.issue(u);
        when(billing.resolveAccountId(eq("13900000082"), any(), anyBoolean())).thenReturn("acc-r8f-v");
        when(billing.cloudOperation(any(), eq("cloud-state"), any())).thenReturn(STATE);
        MockHttpServletRequest setup = new MockHttpServletRequest();
        setup.addHeader("X-Session-Id", session);
        setup.addHeader("X-Cloud-Epoch", "1");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(setup));
        String spaceId;
        try {
            spaceId = memory.listSpaces(u, projectP).stream()
                    .filter(s -> "project".equals(s.scope())).findFirst().orElseThrow().id();
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
        assertTrue(memoryDocuments.findBySpaceIdAndPath(spaceId, MemoryDocumentService.INDEX_PATH).isEmpty(), "the index is not created yet");
        bindings.findByUserId(v).ifPresent(bindings::delete);
        assertTrue(bindings.findByUserId(v).isEmpty(), "the owner starts without an account link");

        Thread admission = admit(projectQ, "r8f-u", v);
        Pause pause = new Pause(admission);
        when(billing.cloudOperation(any(), eq("cloud-state"), any())).thenAnswer(inv -> {
            if ("list-u-memory".equals(Thread.currentThread().getName()) && "acc-r8f-v".equals(inv.getArgument(0))) pause.once();
            return STATE;
        });

        AtomicReference<Throwable> failList = new AtomicReference<>();
        Thread list = asActor("list-u-memory", session, failList, () -> memory.listFiles(u, spaceId));

        pause.run(list);
        assertNull(failList.get(), () -> String.valueOf(failList.get()));
        assertNull(pause.failAdmission.get(), () -> String.valueOf(pause.failAdmission.get()));
        assertEquals(v, bindings.findByExternalAccountId("acc-r8f-v").map(AccountBinding::getUserId).orElse(null));
        assertTrue(memoryDocuments.findBySpaceIdAndPath(spaceId, MemoryDocumentService.INDEX_PATH).isPresent());
        assertTrue(projectMembers.findByProjectIdAndUserId(projectQ, u).isPresent());
    }

    /**
     * 复审第 8 轮 R8-1：异步组装上下文（没有 servlet 请求、取不到操作人）时，协作者 U（id 更小）取所有者 V 的案卷 P 的记忆索引。
     * U 的个人空间已在，P 的案卷空间还没建，所以开头只整组锁了 {V}。锁住 V 之后、再查 U 的个人空间之前，清理把 U 的个人记忆
     * 整个删掉并提交；同时把 U 加进 V 的案卷 Q 的请求已锁住 U、在等 V。旧代码接着为 U 重建个人空间，持着 V 去锁 U；
     * 现在发现要锁已锁集合之外的人，就整笔回滚重来，按新的缺失情况一次锁住 {U, V}。
     */
    @Test
    void personalSpaceDeletedAfterPlanOnAsyncContextAndAdmissionBothFinish() throws Exception {
        Long u = user("r9g-u", "acc-r9g-u", null);
        Long v = user("r9g-v", "acc-r9g-v", null);
        assertTrue(u < v, "the collaborator has the lower id");
        Long projectP = project("r9g-p", v);
        Long projectQ = project("r9g-q", v);
        participant(projectP, u);
        when(billing.cloudOperation(any(), eq("cloud-state"), any())).thenReturn(NOT_POSTPAID);
        // 测试主线程带着测试框架给的模拟请求；准备与组装都放在新线程上跑，那里没有 servlet 请求
        AtomicReference<Throwable> failSetup = new AtomicReference<>();
        Thread setup = new Thread(() -> {
            try {
                assertNull(RequestContextHolder.getRequestAttributes(), "no servlet request on this thread");
                memory.listSpaces(u, null);
            } catch (Throwable e) {
                failSetup.set(e);
            }
        }, "setup-u-space");
        setup.start();
        setup.join(15_000);
        assertNull(failSetup.get(), () -> String.valueOf(failSetup.get()));
        String uKey = String.valueOf(u);
        assertTrue(memorySpaces.findByScopeAndOwnerKey("user", uKey).isPresent(), "the personal space exists");
        assertTrue(memorySpaces.findByScopeAndOwnerKey("project", String.valueOf(projectP)).isEmpty(), "the project space is not created yet");

        Thread admission = admit(projectQ, "r9g-u", v);
        Pause pause = new Pause(admission);
        java.util.concurrent.atomic.AtomicInteger personalLookups = new java.util.concurrent.atomic.AtomicInteger();
        AtomicReference<Throwable> failCleanup = new AtomicReference<>();
        doAnswer(inv -> {
            if ("context-u".equals(Thread.currentThread().getName()) && "user".equals(inv.getArgument(0))
                    && uKey.equals(inv.getArgument(1)) && personalLookups.incrementAndGet() == 2) {
                // 第 1 次是开头的缺失探查（此时已锁住 V），第 2 次是 ensureSpace：之间清理把 U 的个人记忆删掉并提交
                Thread purge = new Thread(() -> {
                    try {
                        new org.springframework.transaction.support.TransactionTemplate(transactionManager)
                                .executeWithoutResult(status -> cleanup.deleteUserMemory(u, false));
                    } catch (Throwable e) {
                        failCleanup.set(e);
                    }
                }, "cleanup-u-memory");
                purge.start();
                purge.join(15_000);
                pause.once();
            }
            // 仓库是接口，没有可调的真实方法；按同样的条件现查一遍（未打桩的 findAll 照常走数据库）
            String scope = inv.getArgument(0), key = inv.getArgument(1);
            return memorySpaces.findAll().stream()
                    .filter(sp -> scope.equals(sp.getScope()) && key.equals(sp.getOwnerKey())).findFirst();
        }).when(memorySpaces).findByScopeAndOwnerKey(any(), any());

        AtomicReference<Throwable> failContext = new AtomicReference<>();
        Thread context = new Thread(() -> {
            try {
                assertNull(RequestContextHolder.getRequestAttributes(), "no servlet request on this thread");
                memory.contextIndexes(u, projectP, 4000);
            } catch (Throwable e) {
                failContext.set(e);
            }
        }, "context-u");

        pause.run(context);
        assertNull(failCleanup.get(), () -> String.valueOf(failCleanup.get()));
        assertNull(failContext.get(), () -> String.valueOf(failContext.get()));
        assertNull(pause.failAdmission.get(), () -> String.valueOf(pause.failAdmission.get()));
        assertTrue(personalLookups.get() >= 3, "the step planned again after the personal space was removed");
        assertTrue(memorySpaces.findByScopeAndOwnerKey("user", uKey).isPresent(), "the personal space is created again");
        assertTrue(memorySpaces.findByScopeAndOwnerKey("project", String.valueOf(projectP)).isPresent());
        assertTrue(projectMembers.findByProjectIdAndUserId(projectQ, u).isPresent());
    }

    private static final Map<String, Object> NOT_POSTPAID = Map.of("billing", Map.of("accepted", false),
            "cloudAccess", Map.of("canUse", true, "canRead", true, "canWrite", true, "epoch", 1));

    private static final Map<String, Object> STATE = Map.of("billing", Map.of("accepted", true),
            "cloudAccess", Map.of("canUse", true, "canRead", true, "canWrite", true, "epoch", 1));

    private void participant(Long projectId, Long userId) {
        ProjectMember writer = new ProjectMember();
        writer.setProjectId(projectId);
        writer.setUserId(userId);
        writer.setRole("PARTICIPANT");
        projectMembers.saveAndFlush(writer);
    }

    private final AtomicReference<Throwable> admissionFailure = new AtomicReference<>();

    private Thread admit(Long projectId, String candidate, Long requester) {
        admissionFailure.set(null);
        return new Thread(() -> {
            try {
                members.addMember(projectId, candidate, "PARTICIPANT", requester);
            } catch (Throwable e) {
                admissionFailure.set(e);
            }
        }, "admit-u-into-q");
    }

    private static boolean calledFrom(String method) {
        return StackWalker.getInstance().walk(frames -> frames.anyMatch(f -> f.getMethodName().equals(method)));
    }

    private static Thread asActor(String name, String session, AtomicReference<Throwable> failure, Runnable work) {
        return new Thread(() -> {
            MockHttpServletRequest request = new MockHttpServletRequest();
            request.addHeader("X-Session-Id", session);
            request.addHeader("X-Cloud-Epoch", "1");
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
            try {
                work.run();
            } catch (Throwable e) {
                failure.set(e);
            } finally {
                RequestContextHolder.resetRequestAttributes();
            }
        }, name);
    }

    /** 在写入/删除持锁的那一刻放出加同事，等它停在数据库锁上再放行；随后两边都必须在 15 秒内完成。 */
    private final class Pause {
        final Thread admission;
        final AtomicBoolean reached = new AtomicBoolean();
        final AtomicBoolean admissionReachedLock = new AtomicBoolean();
        final AtomicReference<Throwable> failAdmission = admissionFailure;

        Pause(Thread admission) { this.admission = admission; }

        void once() throws InterruptedException {
            if (!reached.compareAndSet(false, true)) return;
            admission.start();
            long until = System.nanoTime() + 10_000_000_000L;
            while (System.nanoTime() < until) {
                if (waitingOnDbLock(admission) || blockedSessions() > 0) {
                    admissionReachedLock.set(true);
                    return;
                }
                if (!admission.isAlive()) return;
                Thread.sleep(20);
            }
        }

        void run(Thread work) throws InterruptedException {
            long started = System.nanoTime();
            work.start();
            work.join(15_000);
            long left = Math.max(1, 15_000 - (System.nanoTime() - started) / 1_000_000);
            if (reached.get()) admission.join(left);
            boolean bothDone = !work.isAlive() && (!reached.get() || !admission.isAlive());
            // 不管红绿都把两边收干净，免得锁等待拖到别的用例
            work.join(60_000);
            if (reached.get()) admission.join(60_000);
            assertTrue(reached.get(), "the work reached the pause while holding its first user lock");
            assertTrue(admissionReachedLock.get(), "the admission was waiting on a row lock while the work paused");
            assertTrue(bothDone, "the admission and the work both finish within 15 seconds");
        }
    }

    private Long user(String name, String accountId, String phone) {
        User user = new User();
        user.setUsername(name);
        user.setPassword("x");
        user.setDisplayName(name);
        user.setRole("USER");
        user.setPhone(phone);
        Long id = users.saveAndFlush(user).getId();
        if (accountId != null) {
            AccountBinding binding = new AccountBinding();
            binding.setExternalAccountId(accountId);
            binding.setUserId(id);
            binding.setCreatedAt(LocalDateTime.now());
            bindings.saveAndFlush(binding);
        }
        return id;
    }

    private Long project(String name, Long ownerId) {
        Project project = new Project();
        project.setName(name);
        project.setProjectType("GENERAL");
        project.setListedCompanyName("-");
        project.setTargetCompanyName("-");
        project.setUserId(ownerId);
        project.setCloudBillingOwnerId(ownerId);
        project.setCloudOwnership("PERSONAL");
        return projects.saveAndFlush(project).getId();
    }

    /** H2 的行锁等待不一定反映在 sessions.blocker_id 上，再看线程是否停在 H2 的锁等待里。 */
    private static boolean waitingOnDbLock(Thread t) {
        Thread.State state = t.getState();
        if (state != Thread.State.WAITING && state != Thread.State.TIMED_WAITING) return false;
        for (StackTraceElement frame : t.getStackTrace()) {
            if (frame.getClassName().startsWith("org.h2.mvstore.tx.")) return true;
        }
        return false;
    }

    private long blockedSessions() {
        return jdbc.queryForObject("select count(*) from information_schema.sessions where blocker_id is not null", Long.class);
    }
}
