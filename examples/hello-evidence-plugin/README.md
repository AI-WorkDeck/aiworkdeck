<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# hello-evidence-plugin

English: [README.en.md](./README.en.md)

`evidence.retrieve.v1` 公开 Provider 协议（规范 v2.8，`docs/PLUGIN_SPEC.md`）的**最小示例**：一个内存假数据来源，演示 SPI 实现、conformance 自测与注册链路。

---

## 目录结构

```
hello-evidence-plugin/
├── manifest.json                       插件声明：evidenceSources、backendJars
├── pom.xml                             Maven 构建（Java 17+，依赖 plugin-api 1.4.0）
└── src/
    ├── main/.../DemoRegistryProvider.java      EvidenceProvider SPI 实现
    └── test/.../DemoRegistryProviderConformanceTest.java  conformance 自测
```

---

## 什么是证据来源（evidence source）

AI WorkDeck 允许文档结论"链回源"——律师在文档里看到一个数字或事实，可以点击追溯到原始数据库记录。
`evidence.retrieve.v1` SPI 定义了**数据来源插件**的接口：宿主发来查询（`EvidenceQuery`），插件返回匹配的 `EvidenceItem` 列表。

**本示例返回什么：**

- 注册信息来源：`hello-evidence-plugin.demo-registry`
- 数据：两条**假数据**工商记录（`示例科技有限公司` 和 `演示顾问合伙企业`）
- 用途：仅用于演示 SPI 链路与 conformance 自测，**不含任何真实数据**

> ⚠️ 本插件只有演示价值。真实插件应把 `FAKE_REGISTRY` 替换为自己的数据库 / REST API 调用。

---

## 构建

前提：安装 JDK 17 或更高版本、Apache Maven 3.9+。

**第一步：安装 plugin-api 到本地 Maven 仓库**

```bash
cd <仓库根目录>
mvn -q -f backend/plugin-api/pom.xml install
```

**第二步：在示例目录构建 jar**

```bash
cd examples/hello-evidence-plugin
mvn -q package
```

产物：`target/hello-evidence-plugin-1.0.0.jar`

---

## 运行 conformance 自测

```bash
cd examples/hello-evidence-plugin
mvn test
```

测试会调用 `EvidenceProviderConformanceKit.run()`，断言：
- `sourceId()` 返回值与 `manifest.json` 中 `contributes.evidenceSources[*].sourceId` 一致
- 给定查询 `"示例科技"` 至少返回一条 `EvidenceItem`，且 `evidenceId` 与 `contentHash` 由内容决定（幂等）

测试通过 → 插件满足 conformance 要求，可提交广场。

---

## 安装

把整个目录**或 jar + manifest.json** 拷贝到插件目录，重启或在插件广场点"重新扫描"：

| 场景 | 插件目录 |
|---|---|
| 本地开发（后端）| `backend/plugins/hello-evidence-plugin/` |
| 打包桌面版 | `~/.aiworkdeck/plugins/hello-evidence-plugin/` |

```bash
# 整目录拷贝（本地开发示例）
cp -R examples/hello-evidence-plugin backend/plugins/
```

广场扫描到后，在侧边栏的**证据来源**面板里会出现"演示工商登记库"条目。

---

## 更多资料

- 完整 SPI 规范：[`docs/EVIDENCE_CONTRACT.md`](../../docs/EVIDENCE_CONTRACT.md)
- 插件系统总览：[`docs/PLUGIN_SPEC.md`](../../docs/PLUGIN_SPEC.md)
- 更复杂的示例（带网络调用）：`examples/courtlistener-edgar-evidence-plugin/`（待合并）
