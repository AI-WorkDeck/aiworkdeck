<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# 自己的技能包

> **发布前的完整代码已经在分支 `brand/into-master` 上**，这个分支只有手册。请从[那里的说明](https://github.com/AI-WorkDeck/aiworkdeck/blob/brand/into-master/README.zh-CN.md)开始，并看[那里的这份手册](https://github.com/AI-WorkDeck/aiworkdeck/blob/brand/into-master/docs/own-skills.zh-CN.md)；
> 正式使用请等 `v0.100.0` 发布。

技能是写给 AI 的工作说明：遇到某类事情时，按什么步骤做、交出什么结果。它只有文字，不含程序，会写文档的同事就能写。
全程不改上游的文件，拉取新版本也不受影响。

| | 技能包，放进插件市场 | 预装 |
|---|---|---|
| 用户怎么得到 | 在插件市场里点安装 | 装好软件就有 |
| 放在哪里 | 一个文件夹，自己保存 | 品牌文件夹里的 `skills/` |
| 改了以后 | 发布新版本，用户的软件自动更新 | 桌面端要重新构建安装包，用户重新安装 |

拿不准就用技能包。Word、WPS 加载项和手机端没有预装技能。

## 一、写一个技能

从例子开始，里面有两个技能、一份参考资料和一个文书模板：

```bash
cp -R deploy/self-host/skill-pack-example ~/legal-pack
```

一个技能是一个文件夹，里面有 `SKILL.md`，开头是设置，下面是正文：

```markdown
---
name: contract-approval-note
display_name: 合同审批说明
description: 读完合同后，写一页给业务部门和领导看的审批说明，列出要点、风险和需要谁决定的事。
version: 1.0.0
author: 青禾法律科技
languages: [zh-CN, en-US]
triggers: [合同审批说明, 写审批说明, 审批意见]
---
# 合同审批说明

读者是业务部门和公司领导，不是律师。用平常的话写，不超过一页。
……
```

- `name` 必须和文件夹同名，定了就不要改。前面加公司代号，如 `qinghe-weekly-report`，就不会和自带的技能重名。
- 用户的话里**包含**一个触发词，技能就会启用。「合同」这样的词会到处误触发，要写具体。
- `languages` 只写 `zh-CN` 的话，切到英文界面就用不了。英文界面里的名称、说明、触发词写在 `name_en`、`description_en`、`triggers_en`。
- 正文写清四件事：给谁看、分几步、交出什么、什么不能做。长期引用的清单放进 `references/`。
- 脚本和程序文件不会被执行，导入时会跳过。

更多例子见公开的技能库 [aiworkdeck-skills](https://github.com/AI-WorkDeck/aiworkdeck-skills)。

## 二、试用

用桌面软件，或服务器上的浏览器版工作台（管理员登录）：

1. 左边栏「插件」→「已安装」里的「技能」→「导入 SKILL.md」。有参考资料的话，把整个技能文件夹压缩成 zip 再选。
2. 打开一个项目，说一句带触发词的话。对话方式不要选「只回答，不改文件」，那种方式不启用技能。

演练模式的服务器上，模拟的 AI 会回答「本轮用到的技能：……」，可以用来确认触发词。写得好不好，要接上真实的模型再看。

**试完把它卸载。** 自己导入的优先于市场里安装的：不卸载，以后用的仍然是这份旧的。

## 三、放进自己的插件市场

改好 `manifest.json` 里的 `id`（定了就不要改）、`name`、`description`、`author`、`version` 和 `skills`，把文件夹复制到服务器上，然后：

```bash
cd /root/aiworkdeck/deploy/self-host
./awd-host.sh publish /root/legal-pack
```

最后一行应是「已上架」。脚本用你自己的 `registry.key` 签名，别人改过的包装不上。用户在「插件」→「可安装」里安装，再启用。

更新：把 `version` 改大，再运行一次 `publish`。已安装的软件默认自动更新。

## 四、随产品预装

把技能文件夹放进品牌文件夹的 `skills/`，运行 `node brand/tools/validate.mjs --release ~/brand-qinghe`，再重新构建：
服务器运行 `./awd-host.sh build` 和 `install`；桌面端见[换标手册](rebranding.zh-CN.md)。

桌面端的小更新带不过去预装的技能，要等版本号的前两段变大时再发，例如从 `0.100.x` 到 `0.101.x`。常改的技能请做成技能包。

上游以后新增了和你同名的技能时，桌面端会停止构建并说明是哪一个；服务器会跳过你的那份，并提醒。换一个代号就好。
