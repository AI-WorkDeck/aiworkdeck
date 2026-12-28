<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# AI WorkDeck：Agent 入口

开始项目工作前读根目录 `CLAUDE.md`，按其中的领域路由读取相关 `.claude/agents/*.md`。
这些 Markdown 保存项目事实、文件地图、契约、已知问题与验证命令，供各宿主共用；不要复制另一套领域文档。
主文件带参考文件索引的领域，按索引再读 `.claude/agents/ref/<领域>/` 里对应的几份；新功能的说明写进参考文件，不写进主文件（规则见 `CLAUDE.md`「维护规则」）。
其中 Claude 专属的模型名、agent 类型与工具参数不适用于 Codex，调度使用当前宿主提供的能力。

可独立拆分的任务可交给原生子代理，任务书写清绝对工作目录、文件范围、验证方式和交付要求。
Codex 子代理共享文件系统；并行写入须明确隔离 worktree 或互不重叠的文件，不能假定自动隔离。
主任务核对 diff 和实际验证结果后整合交付。

旧任务的 `.remember/remember.md`、本地会话与记忆仅作线索，继续之前核对当前分支、未提交改动、PR 和测试产物。
保护旧工作树；提交与未提交补丁分别恢复到独立工作树。不要把原始会话、凭据或机器私有记忆提交进仓库。

合并与部署边界：维护者 Agent 以共享库 `RULES.md` 的当前授权为准，本文件不复制会过期的摘要；必要检查和实际分支保护不得绕过。没有该授权的外部贡献者或 Agent 只提交 PR，不自行合并、部署或发布。

多语种令牌化必检（dev-board#1477）：所有新增或改动的用户可见文案（前端、桌面端、Office/WPS 加载项、官方插件、后端接口与 AI 工具/Skill）一律采用多语种令牌，严禁硬编码写死。每次提交或合并 PR 前必须运行 `cd frontend && npm run check:locales` 并检查 diff，若发现未令牌化文案或漏译词条，先补齐令牌与多语言词条后再提交/合并。

漏洞与安全扫描合并前必检（dev-board#1661）：每次提交或合并 PR 前，必须自主执行安全与漏洞检查：① 涉及依赖或锁文件改动时，对受影响工作区跑 `npm audit`（确保 0 漏洞），核对 Maven `pom.xml`（含 `backend/` 与 `official-plugins/*/backend/pom.xml`）及 Python `requirements*.txt` / `uv.lock` 无已知高危/中危 CVE；② 合并 PR 前必须等待 `CodeQL` 检查完成，并通过 `gh api "repos/AI-WorkDeck/aiworkdeck/dependabot/alerts?state=open"` 与 `gh api "repos/AI-WorkDeck/aiworkdeck/code-scanning/alerts?state=open"` 核对是否存在未处理告警——凡能修复的漏洞与静态扫描问题必须先修完、验证通过后再合并 PR。

## 换品牌、自己部署

要把产品换成自己的名称和公司，或在自己的服务器上安装：**不要改仓库里的文件**，一切放进仓库外的品牌文件夹，构建时用 `AWD_BRAND_DIR`（绝对路径）指出来。
建文件夹 `node brand/tools/new-brand.mjs`，检查 `node brand/tools/validate.mjs --draft|--release <文件夹>`，桌面端构建 `desktop/scripts/build-app.sh <版本>`，
服务器 `deploy/self-host/awd-host.sh`，查残留 `node brand/tools/check-output.mjs --brand <文件夹> <产物>`。键的含义在 `brand/schema/brand-schema.json` 和 `brand/README.md`。
动手前先读 `docs/rebranding.zh-CN.md`、`docs/self-hosting.zh-CN.md`、`docs/own-skills.zh-CN.md`：只写看代码猜不到的事（要申请的账号、密钥、先后顺序、哪些值发布后不能再改）。
