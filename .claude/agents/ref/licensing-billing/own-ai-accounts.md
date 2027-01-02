# licensing-billing / 用户自己的 AI 账户：密钥存放与交接

从 `.claude/agents/licensing-billing.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 用户自己的 AI 账户：密钥存放与交接（dev-board#2863，2026-12-26）

- 只在桌面版。密钥由主进程 `desktop/main/own-ai/accounts.js` 管：`<dataDir>/credentials/own-ai-<provider>.enc`，Electron `safeStorage` 加密（解密钥匙在 macOS 钥匙串 / Windows DPAPI）。系统加密不可用（含 Linux `basic_text`）就拒绝保存，**没有明文分支**。存储代码移植自 Orca，见根 `UPSTREAM.md` 第 7 节。
- 密钥账户的 provider 固定五个（另有两家套餐 `chatgpt-plan`、`claude-plan`，没有密钥可存，见 `ref/ai-chat/plan-accounts.md`）：`deepseek` / `claude` / `openai` / `openrouter` / `custom`。前四个地址由后端写死；`custom` 的地址与密钥封在同一份密文里，换地址必须重填密钥。地址只收 https 或回环 http。
- 本机 Ollama 用的是它的 OpenAI 兼容接口，默认地址带 `/v1`：`http://127.0.0.1:11434/v1`。回环 + 11434 端口 + 没有路径的地址，后端发请求时补 `/v1`（`OwnAiProvider.completeOllamaBaseUrl`，旧存的照样能用，不改写密文），前端打开和保存时同一规则（`ownAiAccounts.js` 同名函数）；在「本机 Ollama」页签保存时，本机地址不管哪个端口、有没有改过都补（dev-board#3113；本机的别家服务真不带 `/v1`，在另一个页签保存就原样留着）。补 `/v1` 时密钥栏留空，桌面端保留旧密钥，换主机、端口或别的路径不保留。其他自定义地址一个字不动。本机地址连不上（含 404）时，后端载荷写 `AI_OWN_ACCOUNT:ollama:unreachable`，聊天页和 Office 加载项据此显示 `ownAiOllamaUnreachable`（写明地址结尾要有 `/v1`）；远程自定义服务仍是 `custom:unreachable`。`ai.ollama.baseUrl` 与 yml 里的 `http://localhost:11434` 走 Ollama 原生 `/api/*`，**不能**加 `/v1`。
- 渲染层只有 `checkbaDesktop.ownAi.{status,save,clear}`，**任何返回值都不含密钥**，三个都带 `delivered`（后端是否已收到当前这套密钥；没收到时每次 `status()` 会再送一次，界面据此收起提示，不能拿后端 `ready` 代替），失败只回代码，文案归前端。
- 后端只在内存里拿（`service/ai/own/OwnAiAccounts`），每次后端变健康、每次保存或移除后，由 `requestOwnedBackend` 用本次子进程的控制令牌整表推送 `POST /api/desktop/own-ai/accounts`。端口上不是自己的子进程时一个字节都不发。不得写进数据库、日志、设置接口或反馈包。
- 旧版明文存在 `system_setting` 的 `external.openrouter.apiKey`：后端就绪时迁入加密文件，**读回一致后**才经 `legacy-key/clear` 清掉；迁不了（系统加密不可用、地址不合格、已另存了不同的密钥）就原样保留，`status().legacy = 'kept'`。没登记过账户的用户全程不触碰系统钥匙串。
- 登记了还不等于在用：全局默认由 `ai.own.active` 决定（`OwnAiSelection`），单条对话可在「事务所」布局中按对话独立绑定（`conversation_ai_account` 表、`ConversationAiAccountService`、`OwnAiConversationScope`，`GET/PUT /api/ai/own-account/conversations/{id}`）。对话一旦绑定某自有账户即遵守 fail-closed（暂停/退出/缺密钥一律拒发，绝不静默回退官方）；`PlatformAiUserScope.wrap` 与 `AgentOrchestrator.runInTurn` 跨线程重放 `OwnAiConversationScope`，保证多对话并发与跨案件并排严格隔离。
- 自己账户下 `ensurePaidAccess` 不查官方余额，文字模型不计官方用量；知识库整理的估价渠道为 `own`，不显示金额。对话侧规则见 `ref/ai-chat/models-and-providers.md`「走用户自己的 AI 账户」。
- 前端设置与错误接线（PR 3）：`frontend/src/components/admin/OwnAiAccountsSection.vue` + `OwnAiAccountRow.vue`（挂在 `AdminPane.vue` 的 `ai` 分区；非桌面或 `/api/ai/own-account` 返回 404 时整块隐藏）、`frontend/src/utils/ownAiAccounts.js`（纯逻辑 + `AI_OWN_ACCOUNT:<provider>:<reason>` 解析 + 密钥脱敏）、`requireAccountCore.js` 放行 `OWN_ACCOUNT`、`useAgentStream.js` 与 `userMessage.js` **最先**识别 `AI_OWN_ACCOUNT`（排在官方余额不足之前，绝不弹官方充值或自动换账户）。密钥只在输入框存在，保存/取消/卸载立即清空，界面只显示「已保存」。
- 测试一律用假 secretStore：`cd desktop && node --test tests/own-ai-accounts.test.js`；后端 `mvn test -Dtest=DesktopOwnAiControllerTest`；前端 `cd frontend && node --test tests/account/own-ai-accounts.test.mjs`。

## ChatGPT 套餐与 Claude 套餐（桌面与前端，dev-board#2863，2026-12-26）

- 只在桌面版，由 `desktop/main/own-ai/plan-programs.js`（查找官方程序 Codex / Claude Code、版本校验、隔离目录）、`plan-sign-in.js`（浏览器登录/取消/退出/状态查询，三态 `signed_in`/`signed_out`/`unknown`，查不到时保留原状态 `status_check_failed`）与 `plans-bridge.js`（向本机后端 `PUT /api/desktop/own-ai/plans` 交付 `{ command, env, batch, home, version, state }`，绝不含邮箱/套餐名/令牌，登录成功即使内容未变也强制补送，未变重查跳过）组成；移植自 Orca 的部分见根 `UPSTREAM.md` 第 7 节（未搬监护进程和 Windows 登录控制台窗口）。
- 设置页 `OwnAiAccountsSection.vue` + `OwnAiAccountRow.vue` 有两行（ChatGPT 套餐、Claude 套餐）：国际站紧跟「官方 AI」，国内站或还不知道站点时排在密钥账户后面；品牌开关 `features.cnPlanAccounts` 设为 false 时国内站不列这两行，但正在用或还登录着的照旧显示，能换走、能退出。没装、版本偏旧、登录前和登录中的说明都写明不支持中国大陆、香港和澳门。只用平常话（禁止 `CLI`/`PATH`/`app-server`）。未装/版本低给官方安装/更新页白名单链接（`https://developers.openai.com/`、`https://code.claude.com/`）和「重新检查」（版本低附找到的位置）；登录先展开地区与去向/计费说明，登录中每 1 秒轮询 `ownAi.status()`，完成后不自动切换；退出正在使用的套餐须先选接替账户并切完再退出。
- 套餐激活时「模型」卡附「自动补全」开关（默认关，`frontend/src/utils/planAutocompletePreference.js` 独立于官方/API 密钥偏好存储在 `awd_writing_preferences_<userId>.planEnabled`，由 `writingAssistanceHost.js` 与 `LibreOfficeEditor.vue` 跟随切账户联动）。
- 套餐用量：`ownAi.planUsage()` → `{ok, usage:{'chatgpt-plan':[{usedPercent, minutes, resetsAt(毫秒)}]}}`，由官方 Codex 程序自己回答（`account/rateLimits/read`），我们不拿登录令牌去查，所以 Claude 没有这一项。只留在本机界面，不发后端、不进日志；读不到就是空对象，不改登录状态。登录、退出、重新检查开始前先停掉正在问的这一次（`stopUsageRead`），不能让用户点退出得到「忙」。
- 错误优先识别 `AI_OWN_ACCOUNT:<provider>:<reason>[@<unixSec>]`（新增 `signed_out`/`usage_limit[@unixSec]`/`not_installed`/`outdated`/`broken`），排在官方 `balanceLow`/402/429 之前，绝不弹官方充值，Office 插件 `office-addin/taskpane/lib/ownAiError.js` 同步覆盖；套餐渠道（后端 `priceDisplay` 报 `channel: 'byok'` 加 `plan: true`，`normalizePriceDisplay` 归成 `plan`）对话轮次显示「用你的套餐」并隐藏工具预选开关。
- 测试一律用假程序与假服务器，不触碰真实 `codex`/`claude` 与 `~/.codex`/`~/.claude`：`cd desktop && node --test tests/own-ai-plan-*.test.js tests/own-ai-plans-*.test.js`；前端 `cd frontend && node --test tests/account/own-ai-plans.test.mjs`；Office 插件 `cd office-addin && node --test taskpane/lib/ownAiError.test.js`。
