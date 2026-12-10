// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.pack;

import com.checkba.service.ai.skill.SkillDefinition;
import com.checkba.service.ai.skill.SkillRegistry;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 升级后的资源缺口自动补下载（规范 docs/NATIVE_PACK_DISTRIBUTION.md §5 / §13-2）。
 *
 * <p>解决的是这个场景：老用户升级到「资源已从安装包里摘除」的大版本，Resources 里的
 * 随包资源随 .app 替换消失，而本地还没有 pack——于是「skill 已启用」与「资源缺失」并存。
 * 用户当初打开这个功能就是在表达要它，升级不该让它变哑。
 *
 * <p>判据是 {@link NativePackService#resourceReady}（pack 已装 <b>或</b> 随包内置在场），
 * 所以随包资源还在的老版本一个字节都不会下。
 */
@Component
@Slf4j
public class PackAutoInstaller {

    /** 启动后延迟多久开始检查：别和后端启动抢 CPU 与网络 */
    private static final long DELAY_SECONDS = 10;

    private final PackProperties props;
    private final NativePackService packService;
    private final SkillRegistry skillRegistry;

    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "native-pack-auto-install");
                t.setDaemon(true);
                return t;
            });

    public PackAutoInstaller(PackProperties props, NativePackService packService, SkillRegistry skillRegistry) {
        this.props = props;
        this.packService = packService;
        this.skillRegistry = skillRegistry;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void scheduleCheck() {
        if (!props.isEnabled()) return;
        scheduler.schedule(this::checkAndInstall, DELAY_SECONDS, TimeUnit.SECONDS);
    }

    /**
     * 自动补装管辖的「插件随带资源包」：已启用、声明了 requires_pack、且不是可选组件的 skill。
     * 设置 › 组件的「随插件安装」一栏与 {@link #checkAndInstall} 共用这一个判据（1202-0650），
     * 用户在那里看到的正是这里会去补下的东西。
     */
    public List<SkillDefinition> pluginPackSkills() {
        List<SkillDefinition> out = new ArrayList<>();
        for (SkillDefinition skill : skillRegistry.getSkills()) {
            String packId = skill.getRequiresPack();
            if (packId == null || packId.isBlank()) continue;
            if (!skillRegistry.isPackAutoInstallEnabled(skill.getId())) continue;
            // 四个 Python 服务运行时是**可选组件**，走的是「先问用户再下」那条路（设计 §3.2 / §4）：
            // 一个 2GB 级的下载不能因为某个 skill 默认启用（text-to-speech 就是
            // enabled_by_default: true）就在后端启动 10 秒后无声开跑。
            // 它们的入口是首次登录的「可选组件」面板与各功能触发点的提示。
            if (OptionalComponents.isOptionalRuntime(packId)) continue;
            out.add(skill);
        }
        return out;
    }

    /**
     * 设置 › 组件「随插件安装」一栏：{@link #pluginPackSkills()} 之外，再加上插件已启用、资源包已经
     * 在下载 / 失败过 / 装好了的 skill（dev-board#2137，NB-2137）。默认关闭的 seed 不在自动补装之列
     * （#1299），用户在图表面板里点了「安装」之后，这一栏也要能看到进度、失败原因与重试。
     * 只影响显示，自动补装的判据与隐藏偏好都不动。
     */
    public List<SkillDefinition> componentsPackSkills() {
        List<SkillDefinition> out = new ArrayList<>(pluginPackSkills());
        java.util.Set<String> listed = new java.util.HashSet<>();
        for (SkillDefinition s : out) listed.add(s.getId());
        for (SkillDefinition skill : skillRegistry.getSkills()) {
            String packId = skill.getRequiresPack();
            if (packId == null || packId.isBlank() || listed.contains(skill.getId())) continue;
            if (OptionalComponents.isOptionalRuntime(packId)) continue;
            if (!skillRegistry.isEnabled(skill.getId())) continue;
            if (NativePackService.STATE_NOT_INSTALLED.equals(packService.status(packId).getState())) continue;
            out.add(skill);
        }
        return out;
    }

    /** 对每个「声明了 requires_pack 且已启用、但资源不在场」的 skill 触发一次安装。 */
    public List<String> checkAndInstall() {
        if (!props.isEnabled()) return List.of();
        List<String> triggered = new ArrayList<>();
        for (SkillDefinition skill : pluginPackSkills()) {
            String packId = skill.getRequiresPack();
            if (packService.resourceReady(packId)) continue;
            try {
                packService.installAsync(packId, () -> skillRegistry.isPackAutoInstallEnabled(skill.getId()));
                triggered.add(packId);
                log.info("Skill '{}' is enabled but pack '{}' is missing; auto-install triggered",
                        skill.getId(), packId);
            } catch (Exception e) {
                log.warn("资源包 {} 自动补下载未能启动: {}", packId, e.getMessage());
            }
        }
        return triggered;
    }

    @PreDestroy
    public void shutdown() {
        scheduler.shutdownNow();
    }
}
