# licensing-billing / 本机免登身份

从 `.claude/agents/licensing-billing.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 关键文件地图（节选）

**本机免登身份（PR-A + #250）**
- `backend/src/main/java/com/checkba/service/LocalIdentityService.java` — local-mode 下「本机用户」的解析：
  已持久化的选择 → `username=local` → 按数据量判定（唯一有数据的直接选中；多个有数据则待选定；全空库复用空 admin）。
  选择结果落 `SystemSetting` 的 `local.identity.selectedUserId`。
- `backend/src/main/java/com/checkba/controller/LocalIdentityController.java` — `/api/local-identity/{status,candidates,select}`，同为匿名端点。
- `backend/src/main/java/com/checkba/config/LocalModeAccessFilter.java` — 免登模式的每请求准入闸（回环校验 + 反代痕迹拒绝 + 跨站 Origin 硬拦截）。
- `backend/src/main/java/com/checkba/config/LocalModeLoopbackGuard.java` — 启动强不变式：local-mode 必须绑回环地址，否则拒绝启动。
- `AuthController.getUserIdFromSession()` 在 local-mode 下把任何请求解析为本机用户（90 余处调用方一行未改）。
- **`LocalIdentityService` 从不给真实账号改名，但展示名会随官网刷新**（spec 2026-09-10 §5）：
  `commit()` 那处改名只收窄到 `username=admin`（系统默认账号，「管理员」不是用户自己起的名字）；
  真实账号的 `displayName` 由 `AccountIdentitySync` 按**官网这个唯一权威源**刷新，
  不是「一个字都不动」而是「不被本机改名，只随权威源刷新」。两者不冲突：一个是本机替用户做主，一个是随权威源同步。
- **「本机用户」是库里恒存的中文哨兵，界面语言只在读出来时替换**（`LocalIdentityService.displayNameOf`，
  v0.30.0 + dev-board#351）。库里存的值一个字都不动——改写入侧会让同一个人在中英文界面下留下两种身份。
  出口全集（新增读出口要跟着补，别再漏）：`/api/auth/me`、`/api/local-identity/{status,candidates}`、
  项目成员与 owner（`ProjectMemberController`）、项目列表 `managerName`（`ProjectService`）、
  变量库创建者（`ProjectVariableController.VariableView`）、版本时间线署名（`ProjectRepoService.toEntry`）。
  后两处是**快照**——名字被抄进了 project_variables / Git 提交对象，读时本地化是唯一够得着的修法。
  **不许就地改实体的 `creatorName`**：实体在 OSIV 会话里受管，一旦被脏检查刷回库，库里就成了
  「Local user」，中文界面反过来看到英文，且不可逆——所以那条路走的是只读视图 `VariableView`。

## 已知地雷（节选）

4. **身份解析在多候选时不猜，交给用户选**。老安装的库里常有多个历史账号，且 `admin` 往往是空壳
   （真机实测：admin 1 项目 0 文件，用户数据 6 项目 21 文件在 `luzhiwei` 名下）。回落 admin 会让老用户
   解锁后看到一个近乎空的工作区——**数据没丢，只是全部不可见**，比报错更难排查。
   `localUserId()` 恒返回非 null（90 余处调用方，返回 null 等于全站 500），待选定时临时落在数据量最大的候选上
   但**不写持久化**；真正的门在前端 launch 页读 `needsSelection` 分流到选择页。
   选择结果存 `SystemSetting` 而不是 `~/.aiworkdeck/identity.json`：存的是指向同一个库里 user 表的外键，
   放进被指向的库才能与数据同生共死（还原旧库时指针跟着回退）；license/account 描述的是机器授权，独立于库是刻意的。
   测试账号前缀白名单（`qa_bot_` / `claude-e2e` / `e2e_keepalive`）**保守到只排除脚手架自造账号**，
   真实账号一个都不许被误排。`displayName` 改名收窄到 `username=admin`——本机替用户改名会让他在选择页里认不出自己。
   注意口径（2026-09-10 改写）：真实账号的展示名**不被 `LocalIdentityService` 改名，但会随官网刷新**
   （`AccountIdentitySync`，官网是唯一权威源）。这条不是「一个字都不动」。
