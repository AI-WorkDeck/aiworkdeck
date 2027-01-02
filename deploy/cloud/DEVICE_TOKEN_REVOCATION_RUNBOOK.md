<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# 设备令牌撤销核对、历史存量软撤销闭环与预发联调手册（dev-board#3274）

适用对象：`application-cloud.yml`（`aiworkdeck_cloud`）与 `application-case.yml`（`aiworkdeck_case`），关联 PR：`AI-WorkDeck/aiworkdeck#3214`、官网 `AI-WorkDeck/aiworkdeck-website#431`（`zeweihan/dev-board#3242`）及满 10 把自动淘汰写 `sign_in_change` 前置 PR。

---

## 一、历史存量残留令牌一次性软撤销闭环方案

`SignInChangeService`（`sign-in-changes`）仅覆盖新写入的变更事件；官网 PR #431 与自动淘汰修复上线前已经吊销的官网密钥（含 `CN-ACCT-2` 及历史批次存量），通过本目录的零依赖脚本 `deploy/cloud/backfill-revoked-device-tokens.py` 做一次性、可审计、幂等的软撤销闭环。

### 1.1 匹配规则（不删行、不改 `last_used_at`、不误伤在线用户）
- **有指纹新令牌（`account_key_hash IS NOT NULL`）**：
  - `hash_revoked`：官网 `api_keys.keyHash` 命中且 `revokedAt IS NOT NULL` → 置 `device_token.revoked_at = website.revokedAt`（按服务器时区转换）。
  - `active_key`：官网 `revokedAt IS NULL` → 跳过（保持在线）。
  - `orphan_hash_not_in_website`：用户未注销但哈希不在官网 `api_keys` → 仅写入审计清单供人工复核，不盲踢。
- **无指纹老令牌（`account_key_hash IS NULL`）**：
  - `account_deleted`：官网用户已注销（`users.deletedAt IS NOT NULL` 或 `sign_in_change.deleted = 1`）→ 全量置 `revoked_at`。
  - `legacy_all_signout`：存在改密/全账户登出记录（`sign_in_change.keyId IS NULL`）且 `token.created_at <= at` → 置 `revoked_at`。
  - `legacy_time_window`：`token.created_at` 落在某条已撤销 `api_keys.createdAt` 的 `[-5s, +60s]` 窗口内（与 `SignInChangeService.issuedWith` 逐字一致），**且不与任何有效 `api_keys` 窗口重叠** → 置 `revoked_at`；若同时命中有效窗口则记为 `skipped_ambiguous_active_window` 跳过。
  - `legacy_no_active_keys`：用户官网有效 Key 数为 0 且存在已撤销 Key、`token.created_at <= max(revokedAt)` → 默认仅在 `--dry-run` 审计报告中列为 `candidate_no_active_keys`，人工核对确认无误后通过 `--include-no-active-keys` 一并闭环。
- **脱敏与保全红线**：脚本以 `mode=ro` 只读打开官网 SQLite；输出 JSON 与 SQL 绝不含明文令牌、`token_hash` 或 `account_key_hash`；SQL 仅包含事务内幂等 `UPDATE device_token SET revoked_at = ... WHERE id = ... AND revoked_at IS NULL;`。

### 1.2 执行步骤（`aiworkdeck_cloud` 与 `aiworkdeck_case` 分别执行）
```bash
# 1. 上线新 JAR 前先做动库前备份，并按 lock_timeout 预加可空列（必填，--apply 会强制校验备份文件非空）
pg_dump -d aiworkdeck_cloud -t device_token -Fc -f /var/backups/awd/device_token_cloud_pre_3274.dump
pg_dump -d aiworkdeck_case  -t device_token -Fc -f /var/backups/awd/device_token_case_pre_3274.dump
psql -d aiworkdeck_cloud -v ON_ERROR_STOP=1 -c "SET lock_timeout = '2s'; ALTER TABLE device_token ADD COLUMN IF NOT EXISTS revoked_at timestamp(6);"
psql -d aiworkdeck_case  -v ON_ERROR_STOP=1 -c "SET lock_timeout = '2s'; ALTER TABLE device_token ADD COLUMN IF NOT EXISTS revoked_at timestamp(6);"

# 2. 只读预演（--dry-run 为默认），产出审计报告与待审 SQL（不写库）
python3 deploy/cloud/backfill-revoked-device-tokens.py \
  --website-db /opt/aiworkdeck/website/data/aiworkdeck.db \
  --pg-db aiworkdeck_cloud \
  --server-tz Asia/Shanghai \
  --output-sql /var/backups/awd/backfill_cloud_3274.sql \
  --audit-out /var/backups/awd/backfill_cloud_3274_dryrun.json

# 3. 灰度单账号验证（如 CN-ACCT-2），核对无误后再放开全量
python3 deploy/cloud/backfill-revoked-device-tokens.py \
  --website-db /opt/aiworkdeck/website/data/aiworkdeck.db \
  --pg-db aiworkdeck_cloud \
  --server-tz Asia/Shanghai \
  --account-id CN-ACCT-2 \
  --backup-verified /var/backups/awd/device_token_cloud_pre_3274.dump \
  --audit-out /var/backups/awd/backfill_cloud_3274_canary.json \
  --apply

# 4. 全量执行（如审计确认需覆盖无活跃 Key 老令牌，加 --include-no-active-keys）
python3 deploy/cloud/backfill-revoked-device-tokens.py \
  --website-db /opt/aiworkdeck/website/data/aiworkdeck.db \
  --pg-db aiworkdeck_cloud \
  --server-tz Asia/Shanghai \
  --backup-verified /var/backups/awd/device_token_cloud_pre_3274.dump \
  --audit-out /var/backups/awd/backfill_cloud_3274_applied.json \
  --apply

# 5. 幂等复验：再次 --dry-run，softRevokeCount 应为 0
python3 deploy/cloud/backfill-revoked-device-tokens.py \
  --website-db /opt/aiworkdeck/website/data/aiworkdeck.db \
  --pg-db aiworkdeck_cloud \
  --server-tz Asia/Shanghai
```
> 对 `aiworkdeck_case` 重复步骤 2–5（把 `--pg-db` 换为 `aiworkdeck_case`，新加坡站 `--server-tz` 按实际系统时区如 `UTC` 传入）。

---

## 二、分钟级回滚与跨代迁移红线

### 2.1 首选回滚（30 秒内生效，保留 `revoked_at` 阻断与软撤销保全）
若需立即关闭认证热路径上的请求线程按需出站同步（例如排查官网出站延迟），**无需回退 JAR**：
- 在 `/opt/aiworkdeck/cloud/env` 与 `/opt/aiworkdeck/case/env` 设置：
  `ACCOUNT_SIGN_IN_CHANGES_RESOLVE_SYNC_ENABLED=false`（或 `ACCOUNT_SIGN_IN_CHANGES_RESOLVE_SYNC_INTERVAL_MS=-1`），
  并重启服务。请求线程将不再发起任何官网出站，仅保留后台每 15 秒 `poll()` 同步以及全部 `revoked_at` 阻断与软撤销取证行。
- 注意：**不要**设为 `0`（`0` 表示每次请求都同步，不关闭出站）。

### 2.2 跨代不可回退红线（`master` / `0.100.0` vs `cloud/0.99.0` `839ef188`）
- **`master`（`0.100.0`）上线后严禁退回 `839ef188`（`cloud/0.99.0`）**：两者之间存在 37 个实体表结构变更（含 `dev-board#2715` 注销登记与无主禁写，`.claude/agents/ref/licensing-billing/account-closure.md` 已明令上线后只向前修、不得退回旧 JAR）。若从 `master` 发版，应急降级只使用 §2.1 环境变量开关或向前发热修。
- **仅当本修复单独 cherry-pick 到 `839ef188`（`cloud/0.99.0`）同代热修线且确需回退至 `839ef188` 时**，才适用下方同代安全归档步骤：
  1. **必须先停服再动库**：执行 `systemctl stop aiworkdeck-cloud aiworkdeck-case` 并用 `ss -tlnp | grep -E '9696|9797'` 确认两个实例端口均已关闭，防止停服间隙新产生的软撤销行漏留在 `device_token` 中被旧 JAR 重新放行。
  2. 在 `aiworkdeck_cloud` 与 `aiworkdeck_case` 各执行以下单事务归档移出 SQL（先完整归档到临时取证表 `device_token_revoked_archive` 并校验计数一致，再从 `device_token` 移出，既 100% 阻断 `839ef188` 重新放行，又保留审计取证记录不毁痕）：

```sql
BEGIN;

CREATE TABLE IF NOT EXISTS device_token_revoked_archive (
  LIKE device_token INCLUDING DEFAULTS INCLUDING CONSTRAINTS,
  archived_at TIMESTAMP NOT NULL DEFAULT NOW(),
  archive_reason TEXT NOT NULL
);

INSERT INTO device_token_revoked_archive
SELECT t.*, NOW(), 'rollback-to-839ef188'
FROM device_token t
WHERE t.revoked_at IS NOT NULL
ON CONFLICT DO NOTHING;

-- 校验归档条数与待移出条数一致后移出活跃表（不丢任何取证字段）
DO $$
DECLARE
  pending_cnt BIGINT;
  archived_cnt BIGINT;
BEGIN
  SELECT COUNT(*) INTO pending_cnt FROM device_token WHERE revoked_at IS NOT NULL;
  SELECT COUNT(*) INTO archived_cnt
  FROM device_token_revoked_archive a
  JOIN device_token t ON t.id = a.id
  WHERE t.revoked_at IS NOT NULL;
  IF pending_cnt <> archived_cnt THEN
    RAISE EXCEPTION 'Archive count mismatch: pending=% archived=%', pending_cnt, archived_cnt;
  END IF;
END $$;

DELETE FROM device_token WHERE revoked_at IS NOT NULL;

COMMIT;
```

  3. **隐私与销户收尾义务**：`device_token_revoked_archive` 为同代应急回退临时取证表，包含个人设备名与凭据哈希且未纳入 `AccountDeletionService` 自动清理；仅在应急回退时创建，待重新升回新版本或取证窗口结束后，须按隐私策略核对并清理已注销用户的归档行（或导出加密留档后删除该临时表）。

---

## 三、预发环境联调实测清单（官网 PR #431 + 满 10 把淘汰 PR + 云端/案件 PR #3214）

在预发环境同时部署官网（含 PR #431 与 `issueLoginKey` 淘汰写 `sign_in_change`）和云端/案件后端（PR #3214），按序逐项签收：

| 序号 | 场景 | 操作步骤 | 预期结果（硬门槛） |
|---|---|---|---|
| 1 | 正常在线令牌不断线 | 测试账号 A 登录桌面端与插件/案件库，连续发起读写与 git 拉取请求 | 全部返回 200；`device_token.revoked_at IS NULL`；`last_used_at` 按 1 分钟节流正常推进；无误踢 |
| 2 | 桌面端主动退出（新令牌） | 账号 A 在设备 1 执行退出（触发官网 `POST /api/account/keys/self/revoke`），记录 `device_token.last_used_at`；2 秒内持设备 1 旧 `awdt_` 请求云端与案件服务 | 服务端 **立即拒认（401/403/4010）**；`device_token` 原行仍在且 `revoked_at IS NOT NULL`；**`last_used_at` 与退出前完全一致**；设备 2 仍正常在线 |
| 3 | 官网改密（全账户自动撤销） | 账号 A 在官网改密，随后用新 Key 登录设备 3；持改密前设备 2 旧 `awdt_` 请求云端与案件服务 | 设备 2 立即被拒且 `last_used_at` 不变、`revoked_at` 已置位；设备 3 正常通过；无关账号 B 不受影响 |
| 4 | 满 10 把 Key 自动淘汰 | 账号 A 连续登录至第 11 次触发最旧 Key 淘汰；持被淘汰 Key 对应的旧 `awdt_` 请求云端与案件服务 | 旧 `awdt_` 立即被拒、`revoked_at` 置位、`last_used_at` 不变；其余 10 把有效设备正常在线 |
| 5 | 无指纹老令牌（`account_key_hash IS NULL`） | 预发库构造 2 条 `account_key_hash = NULL` 老令牌（分别模拟单键退出时间窗内与改密前），记录 `last_used_at` 后触发对应官网退出/改密 | 两条老令牌 100% 拒认、`revoked_at` 置位、原行保留、**`last_used_at` 未更新**；同用户另一台有效设备不被误踢 |
| 6 | 历史存量残留一次性闭环 | 预发库预先制造「官网 `api_keys.revokedAt IS NOT NULL` 但未进 `sign_in_change`」的存量令牌（含有指纹与无指纹各 1 条），执行 `backfill-revoked-device-tokens.py`（`--dry-run` → `pg_dump` → `--apply` → 二次 `--dry-run`） | 首次 `--dry-run` 准确命中且审计 JSON 无哈希/明文；`--apply` 后旧令牌 100% 拒认且 `last_used_at` 未变；二次 `--dry-run` `softRevokeCount=0` |
| 7 | 官网短暂不可达 fail-open | 临时阻断预发后端到官网内部口，持有效 `awdt_` 发起请求 | 正常在线登录不断线、不卡顿（5 秒退避）；恢复连通 5 秒后新撤销立即生效 |
| 8 | 日志脱敏核查 | 检查 `cloud` 与 `case` 日志及 `backfill` 审计 JSON | 零 `awdt_` / `awdk_` 明文、零 64 位 token/key 哈希泄露 |
| 9 | 回退归档演练（可选） | 在预发库执行「二、2.2」归档事务并检查 `device_token` 与 `device_token_revoked_archive` | `device_token` 中 `revoked_at IS NOT NULL` 计数归零，`device_token_revoked_archive` 完整保留全字段 |
