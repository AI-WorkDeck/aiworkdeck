# eng-infra / 本地后端：启动令牌、绑定就绪与运行期自检

从 `.claude/agents/eng-infra.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## Local backend admission (dev-board2446)

Desktop launches own a fresh 256-bit credential; an occupied listener is never reused or stopped. `desktop/main/services/backend-access-token.js` attaches the header only to the owned application frames and narrowly scoped plugin/PDF resources. Local core uses the same admission filter. Naked Java test/build launchers must supply a synthetic `AWD_BACKEND_ACCESS_TOKEN` and authenticate their probes; `scripts/testing/local-backend.mjs` is the shared harness helper. Do not introduce anonymous health/API exceptions. Native regressions are `backend-access-token.electron.cjs` and `backend-access-token.java.electron.cjs`.

The Puppeteer helper must also authenticate direct sandbox plugin document loads and GET/HEAD assets within that same plugin's `/api/plugin-web/{id}/` path; main-frame-only injection leaves plugin panels blank. Business calls still use the parent SDK, and nested frames, redirects and unidentified workers receive no plugin admission. `node --test scripts/testing/*.test.mjs` covers the driver and launcher contracts in CI.
An iframe inserted with `src` already set initially has an empty Puppeteer frame URL, without a prior `about:blank` commit; test this through the full workbench and retain the same initial-document/parent/method guards.

The authenticated `./scripts/quickstart.sh` uses an isolated PostgreSQL volume and ordinary server account/session, with private credential files and an owned Chrome/Edge profile over a debugging pipe. It automatically opens the seeded demo; its dev profile does not grant admin access to every user. `.github/workflows/demo.yml` tests the actual command from a clean checkout. The anonymous Docker demo is retired without deleting existing volumes; see `docs/demo.md` and `docs/local-backend-access.md` for the client matrix and outstanding native platform gates.

Landmine (0.95.0 RC, 2026-12-17): every main-process HTTP call to the local backend must send `X-AWD-Local-Token` (use `requestBackendJson` in `backend-service.js` or the `backend-access-token.js` exports). A call without it gets 403, and callers that read a missing field as a safe default fail silently: `pptx-service.js` `backendSaysInUse` read the 403 as busy forever, so a PPT pack upgrade never restarted the service. Tests that fake the backend must refuse requests without the header, as `service-manager.test.js` does.

## 端口体系（2026-08 起）（节选）

- **子进程绑定就绪（dev-board#2446）**：`BackendBindReady` 在实际公共连接器绑定后，通过父壳持有的 stdout 管道发送非秘密的启动代号、PID、端口；早期网关由 `LocalCoreGateway` 绑定后发送。`backend-bind-readiness.js` 核对当前 child、generation 和端口，确认前禁止认证健康探测及渲染请求附加令牌。退出、停止、重启前清除状态；迟到或不匹配的消息不能恢复旧状态。没有通知的旧 JAR 启动失败，不回退匿名访问。这证明本次启动已绑定，不提供逐连接的密码学服务器身份保证。

## 本地后端运行期自检（dev-board#1216）（节选）

`desktop/main/services/backend-supervisor.js` 在服务启动完成后每 10s 检查后端，连续三次失败后按 5/15/45s 退避尝试恢复，最多三次；连续健康 5min 才重置预算。只恢复 `ServiceManager` 创建的 child，复用外部后端同样检查 `/api/desktop/health`，503/超时不能退回 wizard 假报健康；仅明确404且wizard识别成功时标记 `degraded/external-health-unverified`（旧版健康未知），不接管。原来按端口杀陈旧后端的路径已移除。后端初启 HTTP 就绪宽限 120s（Windows ARM 转译延长），运行期使用 `/api/desktop/health`（DB 检查+本次 child 的 build），不以 TCP 通等价健康。dev prod profile 兼容 `/api/admin/wizard`。健康检查固定本次 spawn 指纹，后台下载激活 overlay 不会触发运行中的旧版本被误判并自动换件。

start/stop/restart 共用按服务串行队列。后端端口分配后固定，恢复不能改渲染层已注入的地址。本次 spawn 随机注入 `AWD_BACKEND_CONTROL_TOKEN`，优雅停止请求为 loopback POST `/api/desktop/shutdown` + `X-AWD-Backend-Control-Token`；令牌只在进程内存/env，不写日志。停止先等待 Spring graceful 关闭，45s 后才强杀，且确认 child exit 后才能起新 JVM；尤其 Windows 不能直接把 Node `SIGTERM` 当优雅退出。应用退出总等待55s；睡眠暂停检测，唤醒30s宽限，退出移除监测。恢复不刷新窗口，保留编辑器内未保存内容。后端另收 `AWD_PARENT_PID`（壳 pid），`ParentProcessWatchdog` 在壳进程退出时让后端自行退出（壳崩溃残留的 JVM 不再无人停）；未设该变量（开发态/服务器）则不监视。

preload `host.backend.getHealth()` / `onHealthChanged(callback)`；主进程 IPC `checkba:backend-health` / `checkba:backend-health-changed`。快照 `{state, ok, owned, attempts, reason, updatedAt}`；state 为 starting/healthy/degraded/restarting/failed/suspended/stopped。启动链异常也保留 failed/startup-failed 快照；只有已有本壳 child 所有权时才启动监督器允许恢复，端口分配失败不能永久显示 starting。回归 `desktop/tests/backend-supervisor.test.js`、`service-manager.test.js`、`quit-lifecycle.test.js` 用随机回环端口/合成 child；端口链测试同样注入随机端口，不占用户默认5269。mac/Windows正式包的数据库耗尽与真实文件写入恢复仍须隔离验收，不得在用户未保存文稿的客户端直接强杀演练。
