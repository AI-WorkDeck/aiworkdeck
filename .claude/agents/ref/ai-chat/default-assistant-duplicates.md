# 默认助理重复：检查和保留内容（dev-board#3035）

## 创建入口和锁

`AssistantService.ensureDefault` 是唯一把 `UserAssistant.isDefault` 设为 true 的创建入口，显式创建助理始终为 false。以下路径最终进入同一方法：

- 首次打开助理页：`AssistantController.list` → `listView`。
- 启动恢复：`StartupDataInitializer` → `AssistantMigration.onStartup`，只为尚未归属助理的旧交办补默认助理；仅 local-mode，接收请求之前执行。
- 手机访问桌面助理：`DesktopAssistantRelayService` 的助理列表命令 → `listView`。
- 未指定助理的交办：`AssignmentService.create` → `resolveForMatter`。
- 删除其他助理后的交办转交：`AssistantService.delete` → `ensureDefault`，加入已有用户锁事务。

手机云摘要的 `MobileAssistantService`、消息中心的 IM 助理使用各自的数据模型，不创建这张表的默认助理。页面、迁移或转交不各自维护一把 Java 锁；它们共用数据库的用户行锁，事务提交后才释放。尚无助理行时也必须锁用户，单独锁助理查询无法保护空集合。

H2 2.3.232 的结果缓存存在提交窗口：A 已插入但尚未提交；B 的普通查询返回空并缓存。A 的存储事务提交、释放用户行锁之后，表的缓存失效标记尚未更新，B 拿到用户锁后再次执行同一普通查询仍可能取回空结果，继而再建一份。上游机制见 [H2 #4208](https://github.com/h2database/h2database/issues/4208)。正式桌面已关闭结果复用；测试配置仍开启，修复同时让锁后查询自身不复用结果，不靠放宽测试或重试。

## 只输出一个数字的只读 SQL

以下数字表示“有多于一个未删除默认助理的用户数”，不输出用户 id、姓名或聊天内容。仅提供给获授权的运维执行；本任务不连接线上。

```sql
SELECT COUNT(*)
FROM (
    SELECT user_id
    FROM user_assistant
    WHERE is_default = TRUE AND deleted = FALSE
    GROUP BY user_id
    HAVING COUNT(*) > 1
) duplicate_users;
```

## 已有重复时

本次不自动修改存量重复记录，也不删除或合并任何助理、工作区、记忆、文件、聊天和交办。重复存在不会触发新增唯一约束失败；现有选择规则仍取最小 id，其他助理继续通过原 id 访问。启动恢复可重复运行，已归属的交办不搬家。

若确需恢复“只有一个默认标记”，由运维在获得相应用户数据变更授权后处理：先备份受影响用户的助理元数据及当前默认标记，核对两个助理的内容均可从原入口访问；在一个事务里锁定该用户的 `app_users` 行，重新读取该用户未删除的默认助理，保留最小 id（与服务现有选择相同），仅把其余行的 `is_default` 改为 false。提交前核对仍恰有一个默认标记、助理和工作区数量不变、全部内容及关联 id 不变。其他助理成为普通助理，内容保持原位。第二次执行没有多余默认标记时不做任何更新。

不通过“删除多出来的助理”处理：产品删除入口会连同工作区内容一起删除。也不把全部聊天或交办迁到一个工作区，以免改变原来的归属。

## 回退

代码修复不改表结构、不升级数据库、不加迁移标记，旧版无需反向迁移即可读取。上述可选运维整理只使用旧版已有的 `is_default` 字段，旧版仍可访问所有助理；若要撤销整理，凭操作前记录在同一用户锁事务内恢复对应标记即可，不能重建或覆盖内容。回退到旧代码仍应保留桌面已有的 `OPTIMIZE_REUSE_RESULTS=FALSE` 配置。
