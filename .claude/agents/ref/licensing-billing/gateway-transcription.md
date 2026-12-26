# licensing-billing / 网关：语音转写与本地 ASR

从 `.claude/agents/licensing-billing.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 平台服务网关（2026-08-17 起，分六批 P0-P5）（节选）

**语音转写（P2）**
- `service/meeting/MeetingTranscriptionService.java` — **分档在编排层**。platform 档
  完全不碰 `MeetingOssClient` / `TingwuClient`（那两个实现一字未动，只服务 byok 档）。
  不在接口内部分档：两条路的失败语义完全不同，塞一起错误分类就再也拆不开。
- `MeetingRecording.gatewayTaskId` 是**新列**，与 `tingwuTaskId` 不是一回事，也不许合并——
  一个查 `/api/gateway/asr/task/{id}`，一个查听悟 OpenAPI。**轮询走哪条路由由这两列决定，
  不由当前档位设置决定**：用户转写途中切档，按设置分派就会拿网关的 taskId 去问听悟，
  结果是永远查不到的任务 + 永远结不了的预扣。
- **静音不等于免扣（dev-board#478）**：听悟完成但无有效语音时客户端落 `EMPTY`，
  结算仍在官网、取不到词尾时间时可能回落预扣估算。录前文案与 EMPTY 状态必须提示
  仍可能计费、重试可能再次计费；不许客户端擅自承诺退款。EMPTY 的平台计费提示看
  `gatewayTaskId`，不看用户此刻的档位设置。
- `isConfigured()` 按档分：platform 档「已连账户」即算配好，byok 档仍要那 5 个凭证。
- 直传是**普通 HTTP PUT**（`BinaryUploader` 接缝），OSS SDK 不引到这条路上：签名官网签好，
  客户端只负责发字节。`Content-Type` 进了 OSS 签名，必须逐字用 ticket 下发的那个值。

29. **预签名 PUT 绑不住请求体大小**。OSS 的 v1 与 v4 签名都只覆盖
    方法 / 对象键 / Content-Type / 有效期，**没有任何字段能约束 Content-Length**，
    所以「申报 1 分钟传两小时」这个绕过余额闸的做法只能在服务端拦：
    `/asr/submit` 先 HEAD 一次对象、按申报时长复核体积，超了就删对象再拒。
    ticket 下发的 `maxUploadBytes` 只是给客户端自检用的，不是闸。

30. **听悟的 `GetTaskInfo` 不返回时长**。它只有 `taskStatus` 和四个结果 URL，
    所以「计价以上游真实计量为准」这条红线在语音上的落点是
    **从转写结果里最后一个词的 `End` 时间戳算真实分钟数**
    （`actualMinutesFromTranscription`）。取不到时回落到预扣估算——宁可少收不可乱收。

31. **听悟的 `taskStatus` 有四个值不是三个**：ONGOING / COMPLETED / FAILED / **INVALID**。
    只按前三个写分支的话，INVALID 会一路落到「还在跑」，桌面端永远轮询下去、
    钱一直被预扣占着直到 TTL。两侧的终态判定都要带上它。

32. **platform 档下的中转音频有两道删除，两道都要**：转写完成/失败时代码删，
    过期回收时 `sweepExpiredAsrObjects` 删，OSS 生命周期规则（前缀 `asr/`，1 天）兜底。
    规则的天数**必须大于** `GW_HOLD_TTL_MINUTES`，否则会在任务还能正常完成时把音频抽走。
    配置写在官网 `DEPLOY.md` §7.1。

36. **「录音不出本机」这类开关在引擎就绪之前不许留在打开态**。
    把开关做成「能打开、录完两小时才在转写那一刻炸」，用户只剩「放弃这份录音」或
    「关掉开关传上云」两条路——后者与他打开开关的目的正好相反。这不是体验差，
    是把用户推回他主动规避掉的合规风险里。判据在
    `frontend/src/config/platformServices.js` 的 `LOCAL_TIER_READY`，
    **admin 的档位下拉与会议面板的开关共用它**（只关一处 = 另一处仍能切进去）。
    P3 起它不再是写死的常量：`refreshLocalAsrReadiness()` 打
    `GET /api/asr/local/probe` 回填，用 `reactive` 装着——普通对象改了不触发 computed
    重算，探测结果会拖到下次进页面才生效。切换时**就地探一次**，未就绪就不写档位
    （开关自然回到关闭态）并就地给下载入口。
    同理，档位与就绪状态必须摆在**录音开始之前**，不能拖到转写那一刻才暴露。

37. **本地 ASR 的探测必须能分开「服务没起」与「模型没下」**。两者的下一步毫无共同点：
    前者重启应用，后者要下 1.5GB 模型。合并成一句「不可用」等于让律师猜。
    为此 `asr-service` 与 kokoro 有一处**刻意的不同**：kokoro 的 descriptor 用
    `enabled` 把服务门在模型上（没模型不起进程），而 asr-service **无论有没有模型都启动**
    ——不起进程的话探测只剩「服务没起」一种结论，用户照提示重启一万次也不会有模型。
    模型懒加载，空跑一个 FastAPI 进程只占几十 MB。

38. **本地转写没有说话人分离，而且慢**。faster-whisper 不提供分离能力
    （pyannote 要 HF token + 许可协议 + 额外几百 MB 模型，与零配置直接冲突），
    所有段落 `speaker="1"`。速度实测约实时的 1.5 倍（M 系列 CPU、medium int8 + VAD，
    两小时的会要跑一小时上下）。两条都必须写在界面上——让用户以为两档等价，
    他会拿本地档去录一场需要区分发言人的听证会。
    `LocalAsrClient.ProbeResult.diarization` 从 `/health` 读而不是前端写死，
    换引擎时界面自动跟上。

39. **local 档全程没有 taskId，所以「被关机打断」必须另有判据**。
    云端两档靠 `gatewayTaskId` / `tingwuTaskId` 恢复轮询，本地档整段推理就在
    `MeetingTranscriptionService` 的后台执行器里跑完，重启后库里只剩一个「转写中」。
    而 `startTranscription` 对 TRANSCRIBING 是幂等返回——用户连「重试转写」都点不动，
    会议永远挂着。判据是进程内的 `inFlight` 集合：两个 taskId 都为空且不在集合里 =
    上次运行被打断，落 FAILED 并说明「录音本身完好，重新提交即可」。
    云端两档的转码上传阶段同样落在这个窗口里，这条顺带补上了那个既有缺口。

40. **会议录音的告知是「告知」不是「同意」，强度与跨境那条刻意不同**。
    跨境同意（`ai.crossBorder.*`）走的是个保法第三十九条「向境外提供」，所以它在
    `AdminConfigController` 里做成了写库前的硬拦截；会议录音走境内听悟 + 境内对象存储，
    **不出境**，触发的是告知义务。**照抄那道硬闸的代价是律师录完两小时会、点转写时
    被模态框拦住**——最差的打断时机。所以主把关在
    `MeetingRecordingPanel` 的录音键与「开始转写」两处，摆在**录音开始之前**
    （唯一一个什么都还没发生的时刻）。

    但**服务端也有一道，只是它是「一次性」不是「每次」**：
    `MeetingTranscriptionService.recordingNoticePending()` 在提交转写那条缝上查一次
    （仅 platform 档——byok 走用户自己的 OSS 与听悟账号、local 不出本机，两者都没有要告知的事）。
    这道闸不能省，因为**真正的上传时刻不是「点转写」而是录音结束**：
    `POST /api/meetings/{id}/finish` 会自动提交，常见路径下用户在上传那一刻没有任何动作。
    没有它，任何绕过面板的调用方（未来的插件/命令、崩溃恢复补刀）都能不经告知把一场会传上来，
    而**被录的是第三方——他不是我们的用户，没同意过任何条款**。
    它仍然不是「每次硬闸」：确认过一次就永远为 false（除非告知改版），
    正常路径下用户在录音之前就确认过了根本撞不到；会被拦住的只有
    「从没看过告知、却有东西替他上传」这一种，那正是要拦的。
    三条会在重构里失守的事：
    版本机制要照抄（改文案就推 `MeetingRecordingNotice.VERSION`，旧确认作废）、
    **绝不预勾选**（预先勾选的同意在个保法下无效，服务端缺字段也一律按未确认）、
    告知取不到时**不拦录音**（为一次设置端点抖动把录音键焊死，比漏一次告知更坏）。

43. **测 `startTranscription` 时，先把后台线程卡住再断言状态**。`save` 桩原样返回入参，
    返回值与测试持有的实体是**同一个可变实例**；提交后 `executor` 里的 submit 第一步
    `findById` 拿到同一实例，紧接着因桩里没有音频文件走 `failMeeting` 写成 FAILED，
    与断言抢跑。本机断言总是先做完永远复现不出，CI 上已经三次翻红（08-30 / 09-03 /
    09-09，三条不同用例，每次都是 expected TRANSCRIBING but was FAILED）。生产没有
    这个竞态（JPA 给后台线程另一份实例），所以修在测试：在 `findById` 桩里按线程身份
    把非调用线程 `await` 在一把 latch 上，断言做完 `finally` 放行——
    `MeetingTranscriptionTimeoutTest.startTranscriptionStampsAnchor` 与
    `MeetingTranscriptionServiceTest.concurrentStartTranscriptionOnlySubmitsOnce` 是现成写法。
    要「还原病灶」就在断言前插 200ms 睡眠，必红。
