# hello-evidence-plugin

中文：[README.md](./README.md)

Minimal sample JAR plugin implementing the public `evidence.retrieve.v1` provider contract ([docs/EVIDENCE_CONTRACT.md](../../docs/EVIDENCE_CONTRACT.md)).

## What it does

`DemoRegistryProvider` is an in-memory fake company registry that returns structured evidence items for sample queries without external network calls. Use it as a starting point when integrating your own legal or registry database.

## Files

- `manifest.json` — Plugin manifest declaring the `evidence.retrieve.v1` capability.
- `src/main/java/com/example/helloevidence/DemoRegistryProvider.java` — Minimal in-memory provider implementation.
- `src/test/java/com/example/helloevidence/DemoRegistryProviderConformanceTest.java` — Conformance test verifying the provider against the contract.

## Build & test

```bash
mvn test
```