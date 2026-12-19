# hello-evidence-plugin

English: [README.en.md](./README.en.md)

实现公开 `evidence.retrieve.v1` 证据来源契约（[docs/EVIDENCE_CONTRACT.md](../../docs/EVIDENCE_CONTRACT.md)）的最小示例 JAR 插件。

## 功能说明

`DemoRegistryProvider` 是一个内存模拟企业注册库，无需外部网络请求即可针对示例查询返回结构化证据条目，适合作为接入自有法律或工商数据库时的起点。

## 目录结构

- `manifest.json` — 声明 `evidence.retrieve.v1` 能力的插件清单。
- `src/main/java/com/example/helloevidence/DemoRegistryProvider.java` — 最小内存提供方实现。
- `src/test/java/com/example/helloevidence/DemoRegistryProviderConformanceTest.java` — 验证提供方符合契约的一致性测试。

## 构建与测试

前置要求：使用 JDK 21，并先从仓库根目录将 `plugin-api` 安装到本地 Maven 仓库，然后再运行插件测试：

```bash
mvn -f backend/plugin-api/pom.xml install
cd examples/hello-evidence-plugin
mvn test
```