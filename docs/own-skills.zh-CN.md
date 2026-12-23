<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# 自己的技能包

技能是写给 AI 的工作说明：遇到某类事情时，按什么步骤做、交出什么结果。它只有文字，不含程序，会写文档的同事就能写。

这里讲怎么写自己的技能，在本机试用，放进自己的插件市场，以及随产品预装。全程不改上游的文件。
先按[完整自建手册](self-hosting.zh-CN.md)装好服务器；例子里的公司「青禾法律科技」是虚构的。

## 两种发放方式

| | 技能包，放进插件市场 | 预装 |
|---|---|---|
| 用户怎么得到 | 在插件市场里点安装 | 装好软件就有 |
| 放在哪里 | 一个文件夹，自己保存 | 品牌文件夹里的 `skills/` |
| 改了以后 | 发布新版本，用户的软件自动更新 | 桌面端要重新构建安装包，用户重新安装 |
| 适合 | 经常改的，只给部分人用的 | 很少改的，人人都要的 |

拿不准就用技能包。

## 一、写一个技能

一个技能就是一个文件夹，里面有一个 `SKILL.md`。仓库里有一套可以直接用的例子，先复制一份出来：

```bash
cp -R deploy/self-host/skill-pack-example ~/legal-pack
```

```text
legal-pack/
├── manifest.json                      技能包的名称、版本，以及包里有哪些技能
├── skills/
│   ├── contract-approval-note/        合同审批说明
│   │   └── SKILL.md
│   └── seal-request-check/            用印申请核对
│       ├── SKILL.md
│       └── references/checklist.md    参考资料，可以没有
└── templates/approval-note.md         文书模板，可以没有
```

`SKILL.md` 开头的两行 `---` 之间是设置，下面是正文：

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

| 设置 | 说明 |
|---|---|
| `name` | 英文代号，只用小写字母、数字和连字符，**必须和文件夹同名**。定了就不要改。前面加上公司代号，如 `qinghe-weekly-report`，就不会和自带的技能重名 |
| `display_name`、`description` | 用户看到的名称和一句话说明。里面有英文冒号的话，整句加上引号 |
| `triggers` | 触发词。用户的话里**包含**其中一个，这个技能就会启用。写具体一点，「合同」这样的词会到处误触发 |
| `languages` | 在哪些界面语言里可用。只写 `zh-CN` 的话，切到英文界面就用不了 |
| `version`、`author` | 版本和作者 |

正文写清四件事：给谁看、分几步、交出什么、什么不能做。要长期引用的清单放进 `references/`，AI 会一起读到。

只能放文字。脚本和程序文件不会被执行，导入时会跳过。

更多例子见公开的技能库 [aiworkdeck-skills](https://github.com/AI-WorkDeck/aiworkdeck-skills)。

## 二、在本机试用

用装好的桌面软件，或服务器上的浏览器版工作台（要用管理员登录）：

1. 点左边栏的「插件」，在「已安装」里点「技能」，再点「导入 SKILL.md」。
2. 选择 `SKILL.md`。有参考资料的话，把文件夹压缩成 zip 再选。看过预览，点「确认导入」。
3. 打开一个项目，在对话框里说一句带触发词的话，例如「请写审批说明」。对话方式不要选「提问」，那种方式不启用技能。

改了以后重新导入，勾选「覆盖已导入的同名技能」。

在演练模式的服务器上，模拟的 AI 会回答「本轮用到的技能：合同审批说明」，可以用来确认触发词有没有写对。写得好不好，要接上真实的模型再看。

**试完把它卸载。** 自己导入的优先于市场里安装的：不卸载，以后装了技能包，用的仍然是这份旧的。

## 三、放进自己的插件市场

把 `legal-pack` 文件夹复制到服务器上，例如 `/root/legal-pack`。先改 `manifest.json`：

| 设置 | 说明 |
|---|---|
| `id` | 技能包的英文代号，定了就不要改 |
| `name`、`description`、`author` | 用户在市场里看到的 |
| `version` | 三段数字。每次发布都要比上一次大 |
| `skills` | 包里每个技能的文件夹 |
| `contributes.templates` | 文书模板。没有就整段删掉 |

然后发布：

```bash
cd /root/aiworkdeck/deploy/self-host
./awd-host.sh publish /root/legal-pack
```

最后一行应是「已上架」加名称和版本。脚本用你自己的 `registry.key` 签名，软件安装时会验证；别人改过的包装不上。

用户在「插件」的插件市场里找到「公司法务技能包」，点安装，再启用。

**更新**：改好技能，把 `manifest.json` 里的 `version` 改大，再运行一次 `publish`。软件默认会自动更新已安装的插件；关掉了自动更新的用户会看到「有更新」，点一下就好。

## 四、随产品预装

把技能文件夹放进品牌文件夹的 `skills/`：

```text
brand-qinghe/
├── brand.json
└── skills/
    └── legal-weekly-report/
        └── SKILL.md
```

检查一遍，再重新构建：

```bash
node brand/tools/validate.mjs --release ~/brand-qinghe
```

- **浏览器版工作台**：更新服务器上的品牌文件夹，运行 `./awd-host.sh build` 和 `./awd-host.sh install`。
- **桌面端**：按[换标手册](rebranding.zh-CN.md)第五步重新构建。

**改了预装的技能以后**，浏览器版工作台重新 `build` 和 `install` 就好。桌面端的小更新带不过去，要等版本号的前两段变大时再发，例如从
`0.99.x` 到 `1.0.x`，用户重新下载安装。常改的技能请做成技能包。

Word、WPS 加载项和手机端没有预装技能。

## 五、拉取上游新版本以后

| 东西 | 会不会受影响 |
|---|---|
| 技能包和品牌文件夹 | 不会。它们不在上游的仓库里 |
| 插件市场里已经上架的 | 不会。数据在服务器的数据目录里，备份里也有 |
| 用户已经安装的 | 不会 |
| 上游新增了和你同名的技能 | 桌面端会停止构建，并说明是哪一个；服务器会跳过你的那份，并提醒。换一个代号就好。代号前加公司代号可以避免 |

升级后在测试服务器上，把每个技能的触发词说一遍。
