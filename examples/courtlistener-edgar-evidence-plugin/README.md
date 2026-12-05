# courtlistener-edgar-evidence-plugin

English: [README.en.md](./README.en.md)

公开 `evidence.retrieve.v1` Provider SPI（[docs/EVIDENCE_CONTRACT.md](../../docs/EVIDENCE_CONTRACT.md)，插件规范 v2.8 §13）的 JAR 插件示例。
它只是 `examples/` 下的示例，不进插件广场，也不属于官方插件。

两个证据来源：

| sourceId | 查询对象 | 查询示例 |
|---|---|---|
| `courtlistener-edgar-evidence-plugin.courtlistener` | 美国判例引注，走 CourtListener 引注查询接口（`POST /api/rest/v4/citation-lookup/`） | `Obergefell v. Hodges, 576 U.S. 644 (2015)` |
| `courtlistener-edgar-evidence-plugin.sec-edgar` | SEC EDGAR 披露文件，走 `data.sec.gov/submissions/CIK##########.json` | `CIK 320193 10-K`、`0000320193-23-000106` |

## 每条证据带什么

| 字段 | CourtListener | SEC EDGAR |
|---|---|---|
| `evidence_id`（稳定） | `courtlistener:cluster:<id>` | `sec-edgar:<受理号>` |
| `source_uri`（可点击） | courtlistener.com 上的判决页 | `www.sec.gov/Archives/edgar/data/...` 下的主文件 |
| `locator` | 规范化引注 + cluster 编号 | 受理号 / 表格类型 / 主文件名 |
| `content_hash` | 判例记录（案名、判决日期、链接、平行引注）的 sha256 | 披露记录（CIK、受理号、表格类型、日期、文件名）的 sha256 |
| `effective_date` | 判决日期 | 提交日期 |
| `supersedes` / `superseded_at` | - | 同一报告期有更晚的 `<表格>/A` 修正时标出 |

漂移检测：在文书里把 `evidence_id` 和 `content_hash` 与引注一起存下。之后再检索一次：id 相同而哈希不同，说明来源记录变了（比如案名被更正）。哈希覆盖的是来源的元数据记录，不是判决书或披露文件全文；需要逐字节比对时请自行对正文做哈希。

契约行为（§6）：有歧义的引注（CourtListener 状态 300）把每个候选判例都如实返回，各带自己的哈希；查不到、报告集不认识、超限的引注直接丢弃，不编造；`as_of` 会隐藏晚于该日期的判决和披露；HTTP 错误、超时或 JSON 损坏一律降级为空列表。

## 设置（代码里没有任何密钥）

| 设置（`manifest.settings`） | 环境变量兜底 | 说明 |
|---|---|---|
| `courtlistenerToken`（secret） | `COURTLISTENER_API_TOKEN` | 可选。只有填写后才发送 `Authorization: Token ...`。令牌在你自己的 CourtListener 账户里申请。 |
| `secUserAgent` | `SEC_EDGAR_USER_AGENT` | SEC 要求自动化客户端声明身份，例如 `Example Law LLP it@example.org`。默认值是通用占位（`... admin@example.com`），请改成自己的，否则 SEC 可能限流或拒绝。 |

插件会访问上述公开接口，因此声明了 `network` 权限。

## 构建、测试、安装

```bash
mvn -q -f ../../backend/plugin-api/pom.xml install   # 首次：安装 plugin-api SPI
mvn test                                              # 19 条离线测试
mvn package
mkdir -p ../../backend/plugins/courtlistener-edgar-evidence-plugin
cp -R manifest.json l10n target/courtlistener-edgar-evidence-plugin-0.1.0.jar \
      ../../backend/plugins/courtlistener-edgar-evidence-plugin/
```

然后在插件广场点「重新扫描」。打包桌面版的插件目录是 `~/.aiworkdeck/plugins/`。

测试完全不联网：`Transport` 是唯一的网络接缝，测试回放 `src/test/resources/fixtures/` 里手写的夹具（形状与公开接口响应一致；除 Obergefell 外，判例和公司编号均为虚构）。覆盖 conformance 自测、链接与定位符形状、可选令牌、歧义与查不到的引注、哈希漂移、`as_of`、修正披露、User-Agent 配置和出错降级。
