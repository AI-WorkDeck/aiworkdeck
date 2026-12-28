<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
# 腾讯会议 Marketplace 插件

独立安装的 Web 面板和 Java 后端插件，通过腾讯会议官方 `tmeet` CLI 读取会议、录制逐字稿和智能纪要。默认不自动同步（可按项目开启，见下文「自动同步」），不创建、修改或取消会议，也不申请录制权限。

## 使用

1. 在 AI WorkDeck 的「插件广场 / Marketplace → 插件」搜索「腾讯会议」，安装后启用。
2. 在本机安装腾讯会议官方 `tmeet` CLI，并确认终端运行 `tmeet --version` 成功。可在已安装 Node.js 的终端执行 `npm install -g @tencentcloud/tmeet`。插件不会替你下载安装可执行程序。
3. 选择项目，打开插件，点「检查连接」。尚未授权时点「登录」，在浏览器中打开授权链接。
4. 设置回溯天数（1–90 天）及排除关键词，点「同步」。同步仅拉取列表；打开一场会议时才读取其逐字稿和智能纪要。搜索只筛选已同步的本地列表。
5. 可归档到当前项目，或选择生成纪要、提取待办；这两项会先归档，再以文件引用交给 AI。读取不完整时明确提示，并阻止将其作为完整材料归档。

Mac 与 Windows 的「检查连接」每次都会重新查找 CLI，安装完成后可直接再次检查。Windows 的 npm `.cmd` 入口通过同包 `package.json` 的 `bin` 定位脚本，再由 Node.js 运行，不启动命令解释器；支持 PATH 自定义 npm 前缀和默认 AppData npm 目录。Mac 支持 PATH、常见 Homebrew 与 `~/.local/bin` 的 npm 链接。自定义位置可用 `TMEET_PATH` 和 `TMEET_NODE_PATH`，修改应用进程环境后需重新启动应用。缺少 Node.js、包入口损坏和请求超时会分别提示；不会自动安装或登录。

## 自动同步（1.1.0，默认关闭）

左栏「会议结束后自动同步到本项目」按用户和项目记住。打开开关即授权插件定时调用本机 `tmeet`：1.1.5 起插件经宿主 `PluginHost.background()` 登记周期调用，AI WorkDeck 运行期间宿主约每 5 分钟调一次（面板关着也运行）；面板开着时仍每分钟问一次插件后端；后端按项目节流为每 5 分钟最多一轮。每轮作为插件后台任务运行，与手动同步、归档共用同一段代码、同一把项目锁，CLI 调用仍经进程级命令锁串行；只查最近 24 小时已结束的会议和录制，合并进已同步列表（不删除旧列表）。有权限且已完成转码的录制会归档为「<标题>-逐字稿.md」（含腾讯会议智能纪要与待办），再经宿主 LLM 通道生成「<标题>-会议纪要.md」「<标题>-待办.md」（费用从用户账户余额扣除；失败时保留归档并在状态行提示，可在会议详情里手动生成）。智能纪要里的待办（手动「导出到项目」与自动同步都算）经 `PluginHost.tasks()` 建为项目事项，关联逐字稿文件，截止日取归档当天并在备注写明「会议未明确期限，请确认」；每条待办按会议+内容+负责人记在归档标记里去重，重复导出或下轮同步不会重复建；建事项失败（旧宿主、随手工作区、无写权限）不影响归档，下次导出时重试。已归档的会议（含手动「导出到项目」过的）不会重复归档；材料尚未就绪的下轮重试。`tmeet` 未安装、未授权或正在等待浏览器授权时不启动同步命令，只在开关下方显示一行状态，不弹窗；插件不会安装任何程序。

宿主不支持 `background()`（早于 dev-board#1888 的版本）时退回旧行为：只在插件面板开着时同步，状态行会注明。退出应用期间结束的会议，会在下次启动后的轮次补同步（仍限最近 24 小时）。

准备面板里的宿主 CLI 检测不代替本插件的「检查连接」：本插件通过公开 SPI 独立运行，插件实际状态以自身检查为准。此改动是源码修复，需后续重建、签名和发布插件包才会到达已安装客户端；本轮未发布。验证包含 Mac 合成进程与 Windows 路径/文件系统模拟，尚未在 Windows 实机运行或连接真实会议账号。

依赖账号对腾讯会议云录制与转写的权限，插件不会绕过权限、替会议生成云端转写，或把尚未结束转码的录制视为已完成。真实账号授权和会议数据需由使用者验收。

授权等待期间，插件只检查已有登录进程是否结束，不并发启动其他 CLI 命令，避免与 CLI 的凭据锁冲突。登录进程结束后再读取连接状态；临时检查失败会继续重试，返回窗口时也会重新检查。复制授权链接在隔离插件框架内同步执行，只有实际复制成功才显示成功；复制失败时保留已选链接供手动复制。此修复尚需发布插件包后才能更新已安装版本。

同一宿主进程内的插件重扫也会识别旧授权进程；跨实例只共享 PID 与启动时间，不共享或持久化授权链接。重新打开页面或切换项目后可检查连接并继续原授权；若插件已重载，须在原浏览器页完成授权，或等待此次授权结束后重新发起。此保护不覆盖其他应用或终端自行启动的 CLI 命令。

登录账号属于本机操作系统用户的 CLI，共享该 CLI 的程序使用同一授权。退出需确认，并会影响其他程序。插件缓存按 AI WorkDeck 用户和项目区分；这不是独立的腾讯会议租户账号。用户仍应只同步当前项目相关材料。

0.54 系列客户端还可能显示旧的内置腾讯会议入口。此插件使用独立的面板和技能 ID；如出现两个入口，可在技能设置中停用旧内置入口。插件要求 AI WorkDeck 0.53.1 或以上；0.53.1 已通过真实宿主安装器的隔离验签、安装和工具加载测试，无需为此升级客户端。

## 数据流

本机 CLI 直连腾讯会议；凭据留在官方 CLI，会议列表、设置及逐字稿任务结果留在本机，归档落在当前项目。插件广场只分发安装文件，不接收会议材料。主动生成纪要或待办时，归档内容按宿主对话流程发送给所选模型。参见根目录 `legal/PRIVACY.md`。

## 构建与验证

需要 JDK 21、Maven、Python 3。仓库根目录执行：

```sh
./official-plugins/tencent-meeting/build.sh
NODE_PATH="$PWD/frontend/node_modules" node --test official-plugins/tencent-meeting/tests/web-*.mjs
# 本机装有 Chrome 时，实跑 opaque iframe 与隔离浏览器剪贴板读回：
node official-plugins/tencent-meeting/tests/auth-copy-browser.mjs
```

输出 `dist/tencent-meeting-<manifest 版本>.zip`，包含真实 JAR、Web 资源和独立技能。JAR 仅使用公开 PluginHost API，宿主依赖不打包进插件。发布使用官网现有 `publish-plugin.mts` 的受理、扫描、审核、签名流程；本构建脚本不会发布。

## English

Install **Tencent Meeting** from **Marketplace → Plugins**, enable it, select a project, and check the connection. The official `tmeet` CLI must already be installed locally. Open the supplied authorization link in your browser, then manually sync the meeting list. Transcripts and smart minutes load on demand. Archive a meeting to the project, or generate minutes/action items from the archived file using your selected AI model.

Optional per-project auto-sync (off by default) runs the local `tmeet` every 5 minutes while AI WorkDeck is running, through the host background schedule (`PluginHost.background()`, panel not required; hosts without it fall back to running only while the panel is open). It archives meetings that ended in the last 24 hours, drafts minutes and action items through the host AI channel, and adds smart-minutes action items as project tasks (deduplicated per meeting and item); a missing or unauthorized CLI is skipped silently. There is no recording permission bypass, meeting mutation, or automatic CLI installation. The CLI login is shared by programs under the same OS user; signing out affects them too. Plugin caches are scoped to the WorkDeck user and project. Marketplace servers distribute the plugin and do not receive meeting content. Real-account authorization and recording availability require user verification.
