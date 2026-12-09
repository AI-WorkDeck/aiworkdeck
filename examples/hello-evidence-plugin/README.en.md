<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# hello-evidence-plugin

中文：[README.md](./README.md)

The **smallest working example** of the `evidence.retrieve.v1` public Provider contract (spec v2.8, `docs/PLUGIN_SPEC.md`): an in-memory fake data source that demonstrates the SPI implementation, conformance self-test, and registration chain.

---

## Directory layout

```
hello-evidence-plugin/
├── manifest.json                       Plugin declaration: evidenceSources, backendJars
├── pom.xml                             Maven build (Java 17+, depends on plugin-api 1.4.0)
└── src/
    ├── main/.../DemoRegistryProvider.java      EvidenceProvider SPI implementation
    └── test/.../DemoRegistryProviderConformanceTest.java  Conformance self-test
```

---

## What is an evidence source?

AI WorkDeck lets document conclusions "link back to source" — a lawyer reading a figure in a document can click through to the original database record. The `evidence.retrieve.v1` SPI defines the interface for **data-source plugins**: the host sends a query (`EvidenceQuery`) and the plugin returns a list of matching `EvidenceItem` objects.

**What this example returns:**

- Source ID: `hello-evidence-plugin.demo-registry`
- Data: two **fake** business-registry records (`示例科技有限公司` and `演示顾问合伙企业`)
- Purpose: demonstrates the SPI wiring and conformance self-test only — **no real data**

> ⚠️ This plugin is for demonstration only. A real plugin replaces `FAKE_REGISTRY` with its own database or REST API call.

---

## Build

Prerequisites: JDK 17 or later, Apache Maven 3.9+.

**Step 1 — install `plugin-api` into your local Maven repository**

```bash
cd <repo root>
mvn -q -f backend/plugin-api/pom.xml install
```

**Step 2 — build the jar**

```bash
cd examples/hello-evidence-plugin
mvn -q package
```

Output: `target/hello-evidence-plugin-1.0.0.jar`

---

## Run the conformance self-test

```bash
cd examples/hello-evidence-plugin
mvn test
```

The test invokes `EvidenceProviderConformanceKit.run()` and asserts:
- `sourceId()` matches `contributes.evidenceSources[*].sourceId` in `manifest.json`
- A query for `"示例科技"` returns at least one `EvidenceItem` with idempotent `evidenceId` and `contentHash`

If the test passes, the plugin meets the conformance requirement and can be submitted to the marketplace.

---

## Install

Copy the whole directory **or just the jar + manifest.json** to a plugin directory, then restart or click "Rescan" in the plugin marketplace:

| Scenario | Plugin directory |
|---|---|
| Local development (backend) | `backend/plugins/hello-evidence-plugin/` |
| Packaged desktop build | `~/.aiworkdeck/plugins/hello-evidence-plugin/` |

```bash
# Full directory copy (local development)
cp -R examples/hello-evidence-plugin backend/plugins/
```

After scanning, an **"演示工商登记库"** entry appears in the Evidence Sources panel in the sidebar.

---

## Further reading

- Full SPI specification: [`docs/EVIDENCE_CONTRACT.md`](../../docs/EVIDENCE_CONTRACT.md)
- Plugin system overview: [`docs/PLUGIN_SPEC.md`](../../docs/PLUGIN_SPEC.md)
- More complex example (with network calls): `examples/courtlistener-edgar-evidence-plugin/` (pending merge)
