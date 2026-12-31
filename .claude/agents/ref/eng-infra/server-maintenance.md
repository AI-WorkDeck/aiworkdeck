# eng-infra / 服务器维护时各端显示「正在维护」（dev-board#3198）

## 契约

- 维护 = **HTTP 503，并且响应体里 `maintenance` 是对象**：
  `{"code":503,"maintenance":{"until":"2027-01-03T01:40:00+08:00" 或 null},"message":"…"}`，
  头 `Retry-After: 60`、`Cache-Control: no-store`。`until` 必须带时区，没有就 `null`。不看 `message`，不看响应头。
  没有 `maintenance` 的 503 是一般服务出错。手机端同一份约定写在 `openapi/mobile-v1.yaml` 的 `Maintenance`。
- 判断顺序：维护 → 401 / 4010 → 其他 5xx → 没网。**维护绝不回 401、403**：客户端会清登录，官网对平台 AI 答 401、403 时云端会删凭证。
  也不回 200（插件会把没送出的消息当成已送出）和 404（会被当成旧服务器）。
- 状态按服务器地址分开，只在内存。每台只留一个探测 `GET <同一地址>/api/health/ready`，不带登录；间隔取 `Retry-After`，30–300 秒，默认 60，±20%。
- 同一地址答了不带 `maintenance` 的内容就结束维护，**502、504 除外**（那是前面的代理答的）。没网、超时不算恢复。
- 维护期间不清登录；已显示的列表和对话留在原处；没拉到的显示维护句，不能显示成空；草稿和待传文件保留。
  AI 提问、付款、删除不自动重发。用现有的状态行和提示，不弹窗。
- 文案只有三句（`maintenance` / `maintenanceAt` / `maintenanceOn`）：有预计时间就写时间，没有、读不懂或已过去写「正在维护，稍后恢复」。
  不写停机原因，不写「数据不受影响」「不用重新登录」这类话。AI 气泡里的提示不带时间（会落库），状态栏和 toast 带。

## 文件

| 端 | 位置 |
|---|---|
| 共用规则 | `shared/maintenance.mjs`（认回答、选句子、算间隔、单一探测），测试 `shared/tests/maintenance.test.mjs` |
| 网页、桌面前端 | `frontend/src/services/maintenance.js`、`components/MaintenanceStatus.vue`（工作台状态栏与登录页）；词条 `locales/*/errors.js` |
| Office / WPS 插件 | `office-addin/taskpane/lib/maintenance.js`；词条 `taskpane/locales/*.js` |
| 后端 | `service/ServerMaintenance.java`、`GET /api/desktop/maintenance`；AI 气泡提示 `i18n/ai-failure-notices.json` 的 `maintenance`；`config/RestoreIsolation.java` 恢复隔离期间回同一种 503 |

## 桌面与网页的区别

- 网页和插件直连云端，每个回答都算数。桌面界面只连本机后端，由本机后端访问官网、案件库、插件云时记下维护，
  界面读 `/api/desktop/maintenance`；探测由这个读取触发，没人看的窗口不发请求。
- 桌面把远端合成一个键 `remote`。**本机后端的普通回答不能结束维护**，只有 `/api/desktop/maintenance` 说没有了才算恢复。
- 本机后端自己的失败信封带 `reason:"maintenance"`（可附 `maintenanceUntil`），前端据此显示维护句，不当成登录失效。
- Git 只会报「失败」，`ServerMaintenance.check(url)` 补问一次同一台服务器，每台 30 秒内最多一次。

## 改动时注意

- 新增直接 `fetch` / XHR 到服务器的地方，拿到回答后先过 `noteResponse` / `noteXhr`（插件用 `maintenanceFetch`），再走原来的判断。
- 新增「连不上」「没联网」「联网后会自动…」一类的句子要包 `unreachableText(...)`，否则维护时会错说用户没网。
- 列表没拉到时要重新拉的，用 `onServerRecovered` 订阅，并在卸载时退订。
- 很多前端测试从源码抽函数用 `new Function` 执行，组件新增上述引用后要在测试的依赖里补上。
- `/api/health/ready` 只在带 `ops` 配置的服务器上有；没有时回 404，不影响判断恢复。前面的代理不能自己替它答 200。

验证：`node --test shared/tests/maintenance.test.mjs`；`cd frontend && node --test tests/maintenance/*.test.mjs`；
`cd office-addin && node --test taskpane/lib/maintenance.test.js`；`mvn test -Dtest='ServerMaintenanceTest,RestoreIsolationTest,LlmErrorClassifierTest'`。
