# mobile-sync / 远程工作台：允许名单与请求核对（dev-board#1918）

协议、固定测试数据和各端实现要点在 `docs/superpowers/specs/2026-12-29-remote-device-protocol.md`，改之前先读。整个功能由 `mobile.relay.workbench-enabled` 控制，云端和电脑各自读，默认关。

## 文件

- 浏览器一侧：`shared/remote-device.mjs`；两端共用的固定数据 `shared/remote-device-vectors.json`。改了算法必须两边一起改，并换协议名里的版本号。
- 电脑一侧：`RemoteDeviceProof`（算什么、签什么）、`RemoteDeviceService`（开关、名单、新设备核对、每个请求的核对）、表 `remote_device` / `remote_device_nonce`（Hibernate 自动建，只在电脑上用）。
- 设置页：`RemoteAccessController`（`/api/remote-access`，只在 local-mode 注册）→ `RemoteAccessSetting.vue`，AdminPane 的 `remote_access` 一栏，后端回 `available=true` 才出现。
- 云端：`MobileWorkbenchController`（`POST /api/mobile/workbench/call`）→ `MobileWorkbenchRelayService` → `MobileAssignmentInboxService.relayWorkbench` → 原有的中转队列。云端只核形状、只转交，不存名单。
- 保持电脑唤醒：`RemoteDeviceService.keepAwake`（档位 off / auto / on，默认 off）→ `DesktopKeepAwakeController`（`GET /api/desktop/keep-awake`，只认桌面壳的控制令牌，回 `{mode, hold}`）→ `desktop/main/keep-awake.js`（定时来问、占住或放开）→ `desktop/main/power/*.js`。Windows 组件源码 `desktop/native/windows-power`，打 x64 包时由 `scripts/build-windows-power.js` 编出 x64 和 ARM64 两份，放进 `resources/windows-power/<架构>/`。
- 提示文字：`resources/i18n/remote-access.json`（按 kind）、前端 `locales/*/remoteAccess.js`。不出现「签名」「公钥」这类词，有测试守。

## 契约与地雷

- 取件参数 `workbench=on|off`：不报 = 旧版本，云端回 `UPDATE_REQUIRED`；`off` 回 `REMOTE_OFF`。只有 `on` 才发 `WB_*`。
- `mobile.relay.assignments-enabled=false` 时电脑整条不取件，远程访问也跟着停。
- 新动作加在 `RemoteDeviceService.execute`：走到那里的请求已核对过。写操作不需要自己防重复，同一个请求只会进来一次；浏览器重试是新的请求，要靠业务自己的 `requestId` 认。
- `/api/mobile/**` 连设备令牌（`awdt_`）都能到，所以允许、撤销放在 `/api/remote-access`，只认启动凭证。`LocalAccessTokenTest` 守着。
- 发起核对的次数上限（10 分钟 5 次、一天 20 次）是安全的一部分，不是限流优化：没有它，中转方可以反复发起直到碰上同一个 6 位数。
- 保持唤醒跟着远程访问走：关掉远程访问或换账户后回到 off，要主人再选。远程来的动作只能读，不能改。不改系统电源计划；占用都挂在应用进程上，应用被强制结束时系统自己解除。
- Windows 不能只靠 Electron 的 `powerSaveBlocker`：Win11 上实测它只有「执行」或「显示」请求，没有「系统」请求。组件缺失时才退回它。只有现代待机的电脑会连带保持屏幕亮。
- 撤销是删行；更新「最后使用」只用 `touch`，整行 `save` 会把刚撤销的写回来。
- 等电脑回应的接口必须在 `OpenEntityManagerInViewConfig` 的排除名单里。

## 验证

```
mvn -Dtest='RemoteDevice*Test,DesktopKeepAwakeControllerTest,MobileWorkbenchControllerTest,MobileRelayClientAssignmentTest,LocalAccessTokenTest,MobileAssistantOsivTest' test
node --test shared/tests/remote-device.test.mjs
cd frontend && npm run test:account && npm run check:locales
cd desktop && node --test tests/keep-awake.test.js tests/build-windows-power.test.js tests/quit-lifecycle.test.js
pmset -g assertions            # Mac：开着时有 caffeinate，退出或强制结束后没有
powercfg /requests             # Windows（管理员）：开着时 SYSTEM 和 EXECUTION 下有本应用，之后没有
```
