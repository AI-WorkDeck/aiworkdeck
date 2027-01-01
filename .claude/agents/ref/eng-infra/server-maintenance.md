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
- 平台代付服务（听写、转写、识别、企业查询等）经 `PlatformGatewayClient`：官网回维护 503 时是 `GatewayException.maintenance()`，信封带 `reason:"maintenance"` 和时间；
  **不带 `maintenance` 的 503（`service_unavailable`、`not_configured` 等）仍是「该服务暂未开放」**。维护时请求没被受理，不提示「可能再次计费」。
- Git 只会报「失败」，`ServerMaintenance.check(url)` 补问一次同一台服务器，每台 30 秒内最多一次。

## 改动时注意

- 新增直接 `fetch` / XHR 到服务器的地方，拿到回答后先过 `noteResponse` / `noteXhr`（插件用 `maintenanceFetch`），再走原来的判断。
- 新增「连不上」「没联网」「联网后会自动…」一类的句子要包 `unreachableText(...)`，否则维护时会错说用户没网。
- 列表没拉到时要重新拉的，用 `onServerRecovered` 订阅，并在卸载时退订。
- 很多前端测试从源码抽函数用 `new Function` 执行，组件新增上述引用后要在测试的依赖里补上。
- `/api/health/ready` 只在带 `ops` 配置的服务器上有；没有时回 404，不影响判断恢复。前面的代理不能自己替它答 200。

## 502：请求可能已经处理

- 502 = 请求已经交给后端、处理到一半断开。不算维护、不带重试时间，也不结束维护状态。网页认 `MaybeProcessedError`（`errors.maybeProcessed`），
  本机后端信封带 `reason:"maybe_processed"`，AI 气泡用 `AiFailureNotices` 的 `maybeProcessed`。后端自己带 `message` 的 502 显示原句，
  但同样算「可能已经处理」：会改东西的请求一律抛带 `maybeProcessed` 的错误（`data` 是原响应体），`message` 是 `Bad Gateway` 或技术性文字时换成我们自己的句子。
- 代理的 502 若是 JSON，必须带 `"reason":"maybe_processed"`：这个标记只决定显示哪句：带它时用各端自己的译文，不显示代理那句双语；
  只读请求碰到它照平常的 502 处理。**做没做完只看状态码 502**，不看响应体里有没有标记（`maintenance.js` 的 `maybeProcessedError`、插件的 `maintenanceFetch`）。
- 会新建、改动或扣费的请求收到 502 **不自动重发，AI 也不换备用模型再问**，提示用户先刷新确认。只读请求照平常的出错提示；
  只读却用 POST 的地址列在两处 `READ_ONLY_POST`（网页、插件），新增这类接口要补进去。
- 后端直连模型的客户端一律 `maxRetries(0)`，由 `service/ai/RetryingChatModel` 决定要不要再试：断线、超时、429 和 502 以外的 5xx 最多 3 次、间隔逐次拉长；
  502 与其他 4xx 只发一次。新建 langchain4j 模型不要用库里自带的重试，它不分状态码。拆小重发、换模型、分段合并前先问 `LlmErrorClassifier.isMaybeProcessed`。
  「维护中」只认状态 503、整个响应体是有效 JSON、`maintenance` 对象在最外层（`isMaintenance` 交给 `ServerMaintenance.in` 判），网页夹带、嵌在里层、残缺的都不算。pptx 服务同一规则在 `services/ai_providers/image_policy.py`（`stop_resend_after_502`、`may_resend`）。
- 插件面板从桥上收到 `maybe_processed` / `maintenance` 两个错误码（`PluginPane.vue` 的 `stopCode`、`pluginDocsApi.js`），新增桥方法也要给；面板见到就停，不自动再发。
- 编辑器「另存副本」（带密码的旧格式 Word、Excel、PPT）：建文件得 502 就停，不找、不再建、不上传，提示到文件夹里看一下，内容仍是未保存（`LibreOfficeEditor.vue` `createCopyFile`）。
  **不要按文件名认领**：同名或名字相近的可能是别人同时建的，写进去会盖掉别人的内容。只有拿到过 id 的那一份（建成了、上传没成）再点时才接着用。
- 编辑器指令「做成了」的回报得 502 或维护时，同一条不再补报「没做成」，否则 AI 会再写一遍（`api.js` `sendEditorResult`）。
- 只有下面两类例外，因为重复发一次结果仍只有一份：
  1. **编辑器自动再存、录音分段补传**：见 ref/doc-editor/saving.md 与 ref/utility-tools/recording.md 的 #3198 条。
  2. **后台补报**：靠编号、校验值或整份覆盖认重复。花费编号（官网按编号）、反馈（安装编号 + `clientRef`）、统计日汇总与团队用量（按日期覆盖）、
     同意留痕与可见标识留痕（编号）、文件备份（先取回校验值，相同就跳过）、大文件版本与案件库大文件（按内容校验值）、知识库（编号落盘，另有 `baseRevision`）。
     **日汇总与团队用量是谁后到算谁的**（官网不比先后，照样回 200）：同一时间只跑一轮；上一次没等到明确回答（超时、502、504、中途退出）就 10 分钟内不再发，
     过后重新取当前内容再发。时刻发送前落盘（`telemetry.rollup.sentAt.<站点>`、`team.usage.sentAt`），重启也算数；没连上不用等。
     团队用量的上报格式要改（如加 `deviceId`、`replaceLegacy`）先告诉官网，否则旧格式晚到会让当天重复计。
     **知识库附件不能原地再发**（官网回 409，会多出假的冲突副本）：下一轮先拉，认出是同一份就不再推。
     **统计事件流没有编号，认不出重复**：收到 502 就跳过那一批，不再发。
- 新增后台补报前先写测试：第一遍处理完、只把回答改成 502，再报一遍，结果只有一份。认不出重复就不能自动再报。
- 定时补报失败后用 `service/BackgroundRetry` 拉长间隔并随机错开（0.5–1.5 倍），免得恢复后所有电脑同时涌上来；用户点的同步不受它限制。

## 云端停机：先答完手上的请求

- `config/FinishRequestsOnShutdown` 只在带 `ops` 配置的云端打开（`awd.shutdown.finish-requests`），桌面后端不开。
  上限**按阶段各算各的，不是总共**：监听端口当场关，答完请求和 AI 回答最多 20 秒，之后定时任务最多 5 秒，审计与知识库收尾各最多 5 秒；都占满约 35 秒（真后端、H2 实测 35.6 秒；空闲 0.5 秒，有 45 秒请求 20.7 秒，有定时任务 5.6 秒）。
  改任何一段或新加一个会等人的收尾，都要用真后端重新实测从发出停止到进程退出的总时长，目标 40 秒以内。
- 长连接：没有在回答的对话连接当场关；正在回答的继续出字，答完就关；约 19 秒还没答完的关掉，已出的字留在界面，不是出错回答。
  前端自动重连，此时前面的代理答 503，状态栏显示「正在维护」；恢复后自动连上，没答完的那条显示为中断并给「继续」。停机中不开始排队的下一条提问。
- 测试 `FinishRequestsOnShutdownTest`、`AgentRunStateServiceTest`。

验证：`node --test shared/tests/maintenance.test.mjs`；`cd frontend && node --test tests/maintenance/*.test.mjs`；
`cd office-addin && node --test taskpane/lib/maintenance.test.js`；`mvn test -Dtest='ServerMaintenanceTest,RestoreIsolationTest,LlmErrorClassifierTest,LostAnswer*Test,BackgroundRetryTest,FinishRequestsOnShutdownTest'`。
