# 「助理」接口契约（dev-board#2588）

桌面本机后端（`security.local-mode=true` 才注册），鉴权同 `AssignmentController`（`X-Session-Id`，未登录 4010）。回包外壳沿用项目惯例（`{code:0,data}`）。只能加字段，不能改名或删字段；前端（S3）与手机中转（S4）按本文件实现。

## 对象

Assistant（列表与详情通用）
```
{ id, name, avatar, templateKey, isDefault, coversAll,
  homeProjectId,            // 隐藏工作区；对话组件用它当 projectId
  matterCount,              // coversAll 时为本人可用案件数
  pendingCount,             // 待你决定（decision=PENDING 的已结束回报）
  runningCount,             // 正在跑或排队的交办运行
  activeAssignmentCount,    // 进行中的交办（state=ACTIVE）
  monthSpent: { cents, currency, pending, estimate, unknown },   // 本月该助理全部交办花费之和，口径同 AssignmentCost.Money
  createdAt, updatedAt }
```
详情另带 `persona`（纯文本，≤4000 字）。
`avatar`：`"<tone>:<glyph>"`，tone ∈ pine|slate|sand|plum|ink，glyph 为 1 个字（缺省取名字首字）。

Memory：`{ id, text (≤500), createdAt, updatedAt, fromChat: boolean }`

Matter：`{ projectId, name, covered: boolean, writable: boolean }`（`writable`：本人能不能往这个案件里写）

Template：`{ key: "blank"|"litigation"|"nonlitigation"|"contract", name, persona }`（文案只有中、英两版，其余语言回英文；桌面前端按 `key` 从词条取当前语言的名字，`name` 只作兜底）

## 路由

| 方法 路径 | 请求 | 回包 data |
|---|---|---|
| GET `/api/assistants` | — | `{ assistants: Assistant[], pendingTotal }`；首次调用时建默认助理并完成迁移 |
| GET `/api/assistants/templates` | — | `Template[]` |
| POST `/api/assistants` | `{ name, avatar?, templateKey?, persona?, coversAll?, projectIds? }` | Assistant（详情） |
| GET `/api/assistants/{id}` | — | Assistant（详情） |
| PUT `/api/assistants/{id}` | `{ name?, avatar?, persona? }` | Assistant（详情） |
| DELETE `/api/assistants/{id}` | — | `{ movedAssignments }`；默认助理不可删（409）；先停掉它正在跑的对话，15 秒内停不下来回 409、什么都不删；交办转给此刻负责该案件的助理，没有恰好一个负责的归默认助理；然后真删：助理本身（含设定）、负责范围、记忆、隐藏工作区里的对话与文件（含磁盘）。不可恢复 |
| GET `/api/assistants/{id}/matters` | — | `{ coversAll, matters: Matter[] }`（列出本人全部可用案件，`covered` 标出在不在范围内） |
| PUT `/api/assistants/{id}/matters` | `{ coversAll, projectIds }` | 同上，另加 `movedAssignments`（因此转走的交办数）、`movedTo`（接手的助理名，字符串数组）、`movedToDefault`（其中有没有默认助理）|
| GET `/api/assistants/{id}/memories` | — | `Memory[]`（新的在前） |
| POST `/api/assistants/{id}/memories` | `{ text }` | Memory |
| PUT `/api/assistants/{id}/memories/{memoryId}` | `{ text }` | Memory |
| DELETE `/api/assistants/{id}/memories/{memoryId}` | — | `{}`；真删，撤销是重新记一条 |
| GET `/api/assistants/{id}/assignments` | — | `AssignmentView[]`：现有 `assignmentView` 全部字段 + `projectName`、`assistantId` |
| POST `/api/assistants/{id}/files/{fileId}/save-to-matter` | `{ projectId }` | `{ fileId, name, projectId, projectName }`（新文件）；把助理写在自己工作区里的一份文件复制进它负责、本人能写的案件的根目录（同名自动编号，作为律师的改动计入版本记录）。文件不属于该助理 404；案件不在范围内或只读时报错 |
| GET `/api/assistants/{id}/entries?status=pending\|handled\|all&limit=` | — | `{ pendingCount, entries: Entry[] }`；Entry 与 `MobileAssignmentInboxService` 的 `entry` 同形，另加 `assistantId` |

沿用不变：`PUT|DELETE /api/assignments/{id}`（PUT 新增可选 `assistantId`：把交办转给另一个助理，目标助理须负责该案件）、`GET /api/assignment-entries/{id}`、`POST …/{id}/decision`、`POST …/{id}/retry`、`GET /api/projects/{pid}/assignments`（每行加 `assistantId`、`assistantName`、`assistantIsDefault`）。

权限：一切以「助理属于当前用户」为前提；非本人 404。案件可用口径同 `AssignmentService.canUse`，并排除 `SCRATCH` / `LOOSE_FILES` / `ASSISTANT` 类型的项目。
