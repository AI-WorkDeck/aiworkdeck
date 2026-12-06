<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# CourtListener / SEC EDGAR 证据来源插件

一个 `evidence.retrieve.v1` Provider 插件（插件规范 v2.8），把美国公开法律来源
解析为 AI WorkDeck 内可点击、可核验的证据锚点：

| 来源 | sourceId | 解析对象 | 是否需要密钥 |
|---|---|---|---|
| CourtListener（Free Law Project） | `courtlistener-edgar-evidence.courtlistener` | 美国判例引证与判例检索 | 需要免费 API token（见下） |
| SEC EDGAR 全文检索 | `courtlistener-edgar-evidence.sec-edgar` | 上市公司备案文件（10-K、8-K、附件等） | 不需要 |

## 行为约定

- **引证走核验通道**：查询本身形如美国引证（如 `410 U.S. 113`）时走 CourtListener
  的 citation-lookup 接口，其余走判例检索接口。查不到的引证如实返回空——绝不编造判例。
- **条条有锚点**：`locator` 即引证本身（或 EDGAR 的 accession number + 文件名），
  `source_uri` 直达原文，References/Sources 面板可跳转核验。
- **锚点漂移检测**：`evidence_id` 与 `content_hash` 只由来源内容决定、不掺检索时间，
  重放查询逐字稳定；来源内容变更后哈希随之变更，宿主即可对同一 `evidence_id` 检出漂移。
- **契约纪律**：给不出精确定位符的结果直接丢弃、不装饰；`as_of` 过滤时点之后的证据；
  来源不可用时降级为空列表，不抛异常。
- **限速礼仪**：请求带显式 `User-Agent`，内置限速器约束调用间隔
  （CourtListener 默认配额 5 次/分钟，EDGAR 公平访问上限 10 次/秒）。

## 配置

代码中不硬编码任何密钥。只有两个环境变量：

| 变量 | 用途 |
|---|---|
| `COURTLISTENER_API_TOKEN` | 你自己的免费 CourtListener token（courtlistener.com 个人主页获取），以 `Authorization: Token …` 发送。未配置时 CourtListener 来源降级为空结果，EDGAR 不受影响。 |
| `AWD_EVIDENCE_USER_AGENT` | 发往 SEC EDGAR 的 User-Agent。SEC 建议形如「公司名 联系邮箱」；未设置时使用带说明的默认值。 |

## 构建与测试

```bash
mvn -q -f ../../backend/plugin-api/pom.xml install   # 仅一次：SPI 不在 Maven 中央仓
mvn test                                             # 离线单测 + 一致性套件
mvn -q package
mkdir -p ../../backend/plugins/courtlistener-edgar-evidence
cp manifest.json target/courtlistener-edgar-evidence-1.0.0.jar ../../backend/plugins/courtlistener-edgar-evidence/
```

全部单测基于 `src/test/resources/fixtures/` 中录制/合成的 HTTP 夹具离线运行，
CI 不依赖真实网络。两个 Provider 均通过 `EvidenceProviderConformanceKit`（见 `ConformanceTest`）。
