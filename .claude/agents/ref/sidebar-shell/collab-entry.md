# sidebar-shell / 协作入口与客户门户导航

从 `.claude/agents/sidebar-shell.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 客户协作标签与账号边界（dev-board#1421）

`ddClientTab.js` 打开全局单例 `tabType:'dd-client'`；静态 rail 的 `dd-client` 与欢迎页 `open-client-workspace` 事件共用这一入口，无项目态也可见。客户在标签内输入邀请码，只建立独立项目连接，不写主会话或改变 `currentUser.role`。两侧编辑区挂 `DdClientWorkspace`，快照仅保存标签元数据，不保存连接凭据；`fileKind` 排除其文档上下文。工作台每 15 秒查询已连接项目通知（非活跃页面实例不查询），卸载停止；客户 rail 显示未读数，律师云端尽调 rail/侧栏显示提交与申诉通知。`panelSwitching` 对当前云端/CLIENT 的 `dd-files` 保留原 key，只有已不适用的旧偏好才迁回 files。

## 协作入口（PR-E，2026-08-06）

顶栏项目名区在 `.work-status-chip` 旁新增 `.collab-chip`（`collab-chip-green/-blue/-amber` 三态），底部 `.status-bar` 同源加一格，两处都 `v-if="collabLinked"`——**只有这份案卷真的放进过团队案件库才渲染任何协作元素**，没连案件库的律师在界面上看不到一个协作字样（「以自己工作为主」的定位要求零打扰）。点开的是页面级 `components/collab/CollabDialog.vue`（**两 tab**：这份案卷 / 案件参与人；第三个 tab「团队案件库」连同连库表单随 dev-board#440 撤掉），交稿、取回最新稿、放进案件库、加人全部收在这里，是**唯一**动作入口；版本面板的 `CloudSyncBar` 只剩一行只读状态 + 一个 `open-collab` 链接。admin 页的「团队案件库」分区同期整块撤掉（见本文件 admin 分区那一节）。
没有动 rail 配置、没有动 `leftPaneKey` 状态机、没有拆 `VersionPanel` 组件树——`LEFT_SIDEBAR_PLUGINS` 仍是纯静态数组，rail 上有哪些入口不依赖运行时状态。角色展示文案的唯一来源是 `frontend/src/config/memberRoles.js`（`ROLE_LABELS`/`ASSIGNABLE_ROLES`/`MEMBER_GROUP_LABELS`），`CloudSyncBar`/`InviteMemberDialog`/`groupedMembers` 三处各写各的历史已清；**枚举键名是后端 `ProjectMember.Role` 的值也是接口字段值，只改 label 不改 key**。协作状态口径与刷新机制见 `.claude/agents/version-control.md`。
**「加人」的两条轨（本机参与人表 / 团队案件库成员表）现在由 `InviteMemberDialog` 自己按环境选**（dev-board#527，2026-09-09）：自建多用户服务器走本机轨；桌面 local-mode 且案卷已入库走云端轨（与协作抽屉「案件参与人」同一张表）；桌面 local-mode 且未入库只给「放进团队案件库」按钮。原来常驻的「案卷进了案件库还要在顶栏协作里再加一次」那句只在本机轨且 `linked` 时显示。判定与查人规则见 `.claude/agents/ref/version-control/collab-ui.md` 的 `InviteMemberDialog.vue` 条目。**成员堆栈**（`loadProjectMembers`）在 `collabCloud.linked` 时并入 `getCloudMembers` 的名单（按 username 去重、id 加 `cloud-` 前缀、**userId 抹成 null**——云端 userId 与本机 `user.id` 是两个 id 空间，撞上会让 `canWriteProject` 把别人的角色当成自己的）。**uni 弹层层级修正**（style id `awd-uni-modal-zfix`，挂在 `App.vue` 模块级，所有页面生效）现在只覆盖 `uni-toast { z-index: 10001 !important }`——`uni-modal` 那半已经不需要了：`uni.showModal` 整个转发给 AwdDialog，`<uni-modal>` 不会再出现，详见「应用内对话框（AwdDialog，dev-board#849）」一节。
**邀请话术里的每一步都要指向收件人真看得见的入口**：`CollabDialog.inviteText` 是发给一个此刻手上还没有这份案卷的人的，他打开软件停在项目列表页——那里的协作入口只有「从团队案件库取一份案卷」（空项目态与有项目态都渲染）。dev-board#440 之后话术只剩官方那一版（同事用自己的 AI WorkDeck 账号登录桌面端就有这个库，不必连任何服务器），带「填地址」的两个键已删；「去连一个」那条路也没了（目的地是已撤的连库表单）。别写「打开左下角设置」：项目列表页左侧的「设置」面板里没有团队案件库。
