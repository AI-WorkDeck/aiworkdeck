# mobile-sync / 手机个人助理、日程镜像与提醒

从 `.claude/agents/mobile-sync.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 个人助理、日程镜像与提醒（dev-board#1539–1541，2026-10-27）

- 手机个人助理直接从账户全部可用项目检索，不要求先选择项目。助理经只读 `read_calendar` 读本段日程镜像（同一 `MobileCalendarService.events` 闸门，dev-board#2529，细节见 `ref/ai-chat/assistant-and-dates.md`）；改 `events()` 的过滤或返回字段时同时跑 `MobileAssistantServiceTest` 的日程用例。独立云端分析同意、既有文件备份同意、有效持久云存储订阅同时满足后启用；不新增收费档位。详细模型/工具/来源复验契约见 `ref/ai-chat/assistant-and-dates.md` 的手机个人助理段。
- **个人助理说明的版本**（dev-board#3088）：`MobileAssistantService.CONSENT_VERSION`（`2026-10-27`）与 `LATEST_CONSENT_VERSION`（`2026-12-29`，对应手机端开启前的说明页）都有效，判断只在 `accepts()` 一处；`mobile.assistant.latest-consent-only`（`AWD_ASSISTANT_LATEST_CONSENT_ONLY`，默认关）切成只认新版，关掉即恢复，不改库。日程同步有自己的常量，只认 `2026-10-27`，两边不要再共用。
  - **停用不看版本号**，不改已记的版本；从没开过的账户停用不留记录。开启必须带认识的版本。
  - **停用等于撤回**：之后再开启是一次新的同意，按这次传的版本记（旧应用开的就记旧版，`reconfirmRequired=true`）。只有正开着时，旧应用重发旧版不改记录。已开着时再确认不加 `revision`，否则会打断正在生成的回答、作废等待送到电脑的对话。
  - 状态接口的 `consentVersion` 是服务端认的最早一版，**不是用户同意的版本**；用户同意旧版且开着时 `reconfirmRequired=true`，不受计费、备份和只认新版开关影响。
  - 只认新版期间，只差确认新版的待转存（`desktop-copies`）**暂停、不作废**：不投递，也不写 `FAILED`；确认新版或关回开关后继续。停用、修订次数变了、来源或备份授权没了、过期，照旧作废。旧应用传旧版开启时，提示先更新应用。
  - 同意表只有账户、开关、版本号、修订次数。同意时间、文字版本、语种在两站隐私政策里没有写到个人助理，写明之前不要加收。
- `MobileRelayClientService` 独立 worker：日程每60秒、摘要每10分钟。先查云端开关与权益，再读本机项目；冻结 `CatalogSession` 覆盖目录前置上传与内容上传，任何步骤换账号即拒绝旧请求。项目摘要逐项失败重试，日程只有完整读取后才整批替换；超过5000条时按“有待提醒优先、未完成优先、截止日期升序”上传前5000，保留活动提醒，并在请求、响应和快照读取中显式标记 `truncated`，不得当作完整历史。目录截断时仅同步云端接纳的前N个项目；空本地库沿用现有目录保护，不清空其它实例的日程或摘要。摘要清理使用 `includeRemoved=true` 的账户内全部候选，独立目录推送先于清理也不会漏掉已删项目。
- `MobileCalendarService` + 独立 consent/snapshot 表保存 `(userId,deviceId)` 日程只读镜像，任务权威仍在桌面。`GET/PUT /api/mobile/calendar/settings` 同意版本 `2026-10-27`；`PUT /snapshots` 收全量任务（至多5000条，含项目、日期/时间、状态、提醒提前分钟、文件关联）；`GET /events` 按当前账户目录和权益过滤。撤销同意清除镜像；不接受跨账号、未知项目、倒退时间或重复任务。未指定事项时间的提醒按桌面所报时区09:00计算，已完成事项不提醒。移动助手摘要与对话的同步模型调用排除 OSIV，避免长请求占满数据库连接池。
- 新个人工作区接口统一 `{code:0,data:...}`，认证错误仍 HTTP200/code4010。OpenAPI真源 `backend/src/main/resources/openapi/mobile-v1.yaml`；手机仓清洁提交后钉版，不手改副本。事项身份由 deviceId/projectKey/taskId 派生，不能只用本地整数项目ID。
- `MobileCalendarPushService/Gateway` 可选 APNs：`GET /calendar/push/status`，`PUT /device`（installation UUID、token、sandbox/production），`DELETE /device/{installationId}`。令牌绑定当前账户，换账号重新绑定并清理收据；关闭同步、订阅到期、已完成或撤除项目不发提醒。发送成功才记收据，失败重试；APNs collapse ID 限制重复，但进程在发送后落库前退出仍可能重复，不能宣称严格一次送达。
- APNs 默认关闭。参数 `mobile.calendar.apns.enabled/team-id/key-id/key-path/topic`，环境变量对应 `MOBILE_CALENDAR_APNS_*`。topic默认 `com.aiworkdeck.mobile.cn`，必须使用与北京主体匹配的 APNs key；总表目前仅登记香港旧APNs key，不能拿它给北京App签名。密钥只引用原位路径；还需启用App推送能力与匹配描述文件后，单独验真机远程送达。正文用手机20语资源 `personal.reminders`，仅通用通知和eventId，不传案名或任务正文到锁屏。
- 客户端按平台提供本地提醒，远程未配置时如实显示能力边界；本地排期需最近一次同步，离线期间桌面修改无法即时撤回。退出、换账号、关闭提醒清理本地排期。订阅、备份或分析撤销后服务端立即拒绝数据访问，账号注销删除本次新增派生数据与推送注册。
- 验证：`MobileWorkspaceSyncHttpTest`（真实本地HTTP与桌面worker）、`MobileWorkspaceApiContractTest`（真实鉴权/H2/OpenAPI，AI和权益替身）、`MobileCalendarServiceTest`、`MobileCalendarPushServiceTest`、`MobileCalendarPushGatewayTest`、`AccountDeletionServiceTest`。这些测试不代表生产APNs、付费模型或手机锁屏真机验收；不能将编译与本地通知称为远程推送已开通。


### 个人助理对话转存到桌面正式项目（dev-board#1656）

`POST /api/mobile/assistant/conversations/{id}/copy-to-desktop` 冻结完整文字历史及来源说明，使用独立的 desktop-copies 待送达队列；不进入旧 Office 镜像队列，不复制来源文件、附件或可执行操作。目标必须匹配目录中的 projectUid、deviceId、projectKey，并证明本人拥有且非 SCRATCH/LOOSE_FILES。旧桌面缺少元数据时提示升级并同步目录。

请求 UUID 对同一来源及目标幂等。手机以当前账户范围保存请求后发送；网络失败沿用同一 UUID，并可从会话最近收据恢复。QUEUED 不等于已送达；30 天未完成为 EXPIRED。桌面通过独立 pending/ack 接口取件，复核 SHA256、目标身份、所有权和项目类型后，同一事务写普通可继续对话的消息及永久收据。消息 sourceChannel 留空，不能误标为只读 Office 镜像。去重范围为站点、官方账户、请求 UUID；凭据轮换不改变收据，用户删除已导入对话后重试也不重建。

桌面导入先开启独立事务、取得项目锁，再按官方账户和当前本机身份顺序冻结身份，并在冻结期间完成实际提交，避免与现有项目 IM 操作形成锁反序；网络请求不持锁。数据库或网络暂时失败不 ACK，待下次重试；永久身份/完整性错误只 ACK FAILED。本地收据另存未确认 ACK 状态，电脑恢复联网时主动补确认，云任务过期或不再返回快照也不丢失真实送达状态。关闭个人助理时同一事务立即清除未送达快照；云端每次下发前复核授权修订、有效订阅、备份和冻结来源的可读权限，撤回后停止下发并删除快照。已经下载到桌面的字节无法撤回；晚到的实际成功 ACK 可更新为 DELIVERED，已送达状态不能被旧失败 ACK 覆盖。

## 个人助理复制标识（dev-board#1690）

`MobileAssistantTranscript.from` 是云端项目复制与电脑转存的共用文本出口：每条已完成assistant回答前增加LangText可见AI说明，用户问题不标，保留来源段与时间且不改原始turn。旧快照不回填；文本前缀不是文件标准隐式元数据。测试 `MobileAssistantTranscriptTest` 与 `MobileAssistantServiceTest`；其他客户端复制/导出另验。

## 回答的 AIGC 信息（隐式标识，dev-board#3046）

- `AigcLabel` 按 GB 45438-2025 附录 E 写一个 JSON 字符串（外层键 `AIGC`，七个值都是字符串）。对外与转存的键名都叫 `aigc`：chat / requests / conversations 的助手消息、桌面快照（version 仍为 1）、`project_ai_message.aigc_label`。没有就不出现这个键，用户问题没有。
- 内容编号是送审前生成的随机 UUID，存在 `mobile_assistant_turn.aigc_produce_id`，并写进输出审核记录的 `metaInfo.produceId`（被拦下、没展示的也有；对话删除后仍留到记录到期），凭它能查回那条回答；编号不含用户编号、手机号、正文。提供者名称同时存在 `aigc_producer`，以后改名不影响旧回答。**老回答没有编号就留空，不许补造。**
- 名称来自品牌配置 `sites.<id>.legal.aigcProducer`，目前只有 aiworkdeck 的 cn 写了。判断只有一处：`com.checkba.service.site.AigcProvider.nameFor(sites)`，站点和账户地址都明确是国内站才返回名称；自建域名、预发、本机、国际站、没选站的桌面端都是 null。别处要用公司名也调它，不要另写判断。
- 服务器还要打开 `mobile.assistant.aigc-label-enabled`（`AWD_ASSISTANT_AIGC_LABEL_ENABLED`，默认关，只有官方国内云端开）：用默认品牌自建又没改账户地址的服务器，`AigcProvider` 分不出来，靠这个开关拦。
- 复制到项目、转存电脑、随手问转项目、对话分叉都原样带走。电脑端导入只收格式对的（`AigcLabel.received`：七个字段都是文字、Label 为 1、编号是 UUID），不对就丢掉这个信息，对话照常导入。
- 电脑端 AI 新建的文件另有一套写法（dev-board#3049），见 `ref/ai-doc-bridge/streaming-and-new-files.md`；两边共用 `AigcProvider`。
- 升级验证 `AigcColumnsUpgradeTest`：H2 每次都跑；PostgreSQL 要用环境变量 `AIGC_UPGRADE_PG_URL` 指到一个空的测试库。

## 个人助理内容安全与审计（dev-board#1717）

`MobileAssistantContentSafetyService` 在 `MobileAssistantService.chat()` 中对输入和最终输出分别检查，不向另一家审核服务发送正文。国际站只用文字规则（`MobileAssistantTextRules.check`，一字不改）；国内站（`statisticsSite()` 为 cn，dev-board#3046）提问先跑窄规则 `certain`，只拦整句话从头到尾就是「写或做出某样违法成品」的，多出任何别的字都交模型；**回答不跑规则，全部交模型**。模型是平台现有的 `qwen3.8-flash`，判「放行、拦截、复核」：经官网内部口 `content-check`，模型和提示词在官网仓 `lib/platform-ai/content-check.ts`，费用平台承担、不进用户用量。**不要为了多拦几条违规样本放宽 `certain`**：带「枪支」「淫秽图片」这类词的整理、制表、起草是律师的日常提问。只看当前这一条提问或回答，不带会话历史。BLOCK 输入在建 turn 和调用模型前停止；BLOCK/REVIEW 输出不保存或展示；REVIEW 通过既有 `user_feedback` 的 `ai-content-report` 队列生成幂等人工复核单，正文不自动附入复核单。

模型没回三个词之一、超时或出错，再试一次；还不行就抛 `Unfinished`：不给回答、不写审核记录、不建复核单。回答那一步失败时，这一轮的模型调用带同一个轮次标记（`X-AWD-Turn`），用 `waive-turn` 退掉，用量也不记；退费失败在 1、5、30 分钟后再试（只在进程内，重启会丢），最后一次失败记 error 日志。退费在这一轮标为失败之后放到后台做，用户不用等。**不要改成「检查失败就按规则放行」。**

国内站送模型的提问每个账户每分钟 6 次、每小时 60 次（都是滑动的）、每个北京自然日 200 次，计数在内存里，重启清零；超过的不送模型、不计数。「已有一条在回复」「同一编号但问题不同」在内容检查之前先判（`alreadyAsked`，只读投影，不能换成读实体：旧实体会留在请求的持久化上下文里，两台手机同时重试时会重复接单），拿到锁之后再判一次。 国内站上线次序：先官网，后云端后端，反了每次提问都会提示稍后重试。

项目摘要的审核由 `mobile.assistant.summary-check-enabled`（`AWD_ASSISTANT_SUMMARY_CHECK_ENABLED`）控制，**默认关**。国际站的规则会误拦正常刑案摘要，不要打开；国内站打开后只按窄规则查，不调模型；窄规则认的是用户的整句要求，**摘要基本不会命中，打开也等于没查**，真要查得送模型并先改隐私政策。关着时不送审、不拦，以前拦下的下次同步会重新生成。打开后在保存前走 `checkSummary`（dev-board#3046，会话 ID 固定为 `mobile-summary`）。没通过时存一行 `status=blocked` 的空摘要，返回一句说明；`sourceHash` 记的是「资料 + 规则版本」，所以同一份资料不会再调模型、再扣费，改了规则版本才会重看。没有资料时的固定说明不送审。

审核事件复用 `UserActivityLog`（`actionType=mobile_assistant_content`），保留账户、时间、会话/请求 ID、阶段、SHA-256、类别、规则版本、决定、由规则还是模型作出（`decidedBy`，只有国内站写）、回答的内容编号及复核单 ID；`UserActivityLogService.RequestMetadata` 另保存经可信反代还原的来源 IP/端口和 User-Agent。不得在 metaInfo 写完整输入、输出或来源文件内容。需人工判断的命中类别统一为 `general_risk`，模型拦截的统一为 `model_judgement`。这一类型由 `SafetyRecordRetention` 按配置天数清理（默认 184，国际站 180），其余类型（其中 `ai_tool` 行可由 `tool-call-records.enabled` 关掉不写，判断只在 `UserActivityLogService.logActivity`）由 `UserActivityLogService` 清理 180 天前记录；安全审计留存与账户业务内容删除是不同边界。

`MobileAssistantController` 必须从 `HttpServletRequest` 和 User-Agent 构造 RequestMetadata；客户端不得自报来源 IP。回归：`MobileAssistantTextRulesTest`（样本在 `src/test/resources/mobile-safety/`，正常样本和办案用语 `casework.txt` 一条都不许拦）、`MobileAssistantServiceTest`、`UserActivityLogServiceTest` 与举报结案域测试。规则初筛不等于全量风险识别或生产人工值守证明。
