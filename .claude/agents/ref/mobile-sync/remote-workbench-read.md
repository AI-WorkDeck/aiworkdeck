# mobile-sync / 远程工作台：读项目、对话列表和历史（dev-board#1918）

`WB_PROJECTS`、`WB_CONVERSATIONS`、`WB_HISTORY`，只读。发消息、回答、停止见 `remote-workbench-send.md`。先读 `remote-access.md`；请求与响应字段见 `resources/openapi/mobile-v1.yaml` 的 `RemoteWorkbench*`，说明见协议规格第 5 节。

## 文件

- 电脑一侧：`DesktopWorkbenchRelayService`，只由 `RemoteDeviceService.execute` 在核对过设备之后调用。
- 与手机助理共用一条消息的样子：`DesktopAssistantRelayService.message / cut / currentTurnStart`。
- 云端没有新代码：`WB_*` 由 `MobileWorkbenchRelayService` 原样转交。新的失败 kind 加在 `RemoteAccessException`，文案加在 `remote-access.json`（20 语种），云端按同名 kind 取文案。

## 契约与地雷

- **没有 GET 接口**：项目编号、对话编号会进网址和访问日志，GET 也带不了签名。参数一律放在签过的 `body` 里。
- 项目范围 = `ProjectService.getUserProjects`（已去掉隐藏工作区）再去掉本人只是客户的。直接给编号时走同一条规则，不另写一份；不存在和无权都回 `PROJECT_GONE`。
- 对话归属按首条消息认，混进来的别人或别的项目的行也不给。不要改用 `canUseConversation`：它对还没有消息的编号放行。
- 不联网查案件库；`inCaseLibrary` 只看本机有没有关联记录。
- 两台电脑可能有相同的项目编号，各端存放时要连同 `deviceId`。
- 历史往前翻看 `nextBefore`，不看条数：不给看的行也占位置，一页可以是空的。对话列表的游标是「置顶、时间、编号」三样，少一样会漏掉同一时刻的对话。
- 每页 50 条、每条最多 2 万字，最坏约 6 MB，低于中转的 8 MB。调大任何一个都要重算（测试守着）。
- 正在写的回答不给，写完才出现；`running` 告诉各端电脑还在忙。
- `question` 是此刻在等人的那一步，只在最近一页、没有在跑时才有，否则为 `null`。
- 本类不写日志；异常里也不带请求内容。

## 「只用本机 AI」的内容（dev-board#3009）

远程只列项目名称，`contentWithheld=true`，对话列表和历史一律回 `CONTENT_WITHHELD`。判断：项目文件夹在设过名单（`awd-local-ai-folders.json`）的知识库里面，或把这个知识库包在里面；不看名单里具体是哪几个文件夹；查不清就不给。

**#3009 的名单功能还没有合入**，合入时必须同时做两件事：
1. 普通项目里读过这类笔记的对话，现在认不出来，会照常显示。对话标记做好后接到 `history` 和 `conversations`。
2. 名单文件被删时，这里按没有名单处理。#3009 若保留「上次的名单」作兜底，这里要改用同一个判断。

## nginx

`/api/mobile/workbench/` 单独一段，请求和响应缓冲都要关，否则对话会写进 nginx 的临时目录。先改 nginx，再打开开关，见 `deploy/cloud/README.md`。

## 验证

```
mvn -Dtest='DesktopWorkbenchRelayServiceTest,MobileWorkbenchOpenApiContractTest,MobileWorkbenchControllerTest,MobileAssistantsControllerTest,MobileAssistantsOpenApiContractTest,DesktopAssistantRelayServiceTest,RemoteDevice*Test,BrandMessagesTest' test
```
