# Agile Agent

Deployable Java 25 / Spring Boot 3.5 WebFlux Agent server: multi-tenant OAuth2, encrypted tenant model keys, and vector-free 4-layer long-term memory.

[![JDK 25](https://img.shields.io/badge/JDK-25-orange)](https://openjdk.org/projects/jdk/25/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.5.16-6DB33F)](https://spring.io/projects/spring-boot)
[![WebFlux](https://img.shields.io/badge/WebFlux-reactive-brightgreen)](https://docs.spring.io/spring-framework/reference/web/webflux.html)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue)](LICENSE)
[中文文档](README.zh-CN.md)

- **A server you deploy.** HTTP APIs, OAuth2 login, tenant model keys encrypted with `LLM_CONFIG_SECRET`, and business capabilities that plug in through `agent-spi`.
- **Vector-free 4-layer memory.** Hot context, key memories, a retrieval index, and the raw conversation archive. Recall uses deterministic codes and Chinese full-text search.
- **Memory you can audit.** Provenance, anti-poisoning checks, and an explanation of what was recalled on each turn. Live-model baseline: M1 11/12, M2a 16/17, M2b **24/24**, Recall@5 = **1.00**, **0** poisoned items.
- **autoDream, on by default.** After a conversation goes idle, the model may update derived index notes, key memories, and the inventory overview—or return `NO_CHANGE`. Raw conversations stay untouched. Set `app.memory.autodream.enabled: false` to turn it off.

![Memory eval baselines by version](docs/images/recall-by-version.svg)

*Memory eval by version — bars: answer accuracy (correct/total, with case count n); line: Recall@5 from M2a onward (M1 is n/a — full history, no retrieval). Numbers from the live-model baselines in [docs/memory/eval-baseline.md](docs/memory/eval-baseline.md) / [eval-baselines.json](docs/memory/eval-baselines.json). MRR was not measured.*

Most Agent toolkits are libraries you embed in your own process. Agile Agent is a **deployable Agent server** for teams that already run Java and Spring: HTTP APIs, OAuth2 login, per-tenant model configuration, conversation memory, and business capabilities that plug in as ordinary Maven dependencies.

## Why Agile Agent

The Java/Spring enterprise stack has plenty of LLM *libraries*. It has fewer ready-to-run Agent *servers* that already speak multi-tenant identity, encrypted tenant model keys, and durable memory.

- **A server, not a SDK.** `agent-server` exposes HTTP APIs, authentication, orchestration, model integration, and a built-in `KNOWLEDGE` capability. You deploy it; you do not have to assemble an Agent runtime from scratch.
- **Stable capability SPI.** External systems connect through `agent-spi` (`AgentCapabilityProvider` and related types). Adapters are regular Spring Boot dependencies—the server does not download or dynamically load JARs.
- **Orchestrator + domain agents.** An `Orchestrator` routes each turn to a `DomainAgent`, which only executes tools declared by the selected capability.
- **Multi-tenant OAuth2.** Authorization-code login against your identity provider, with claim mappings for tenant, roles, and organization scope. A standalone `mock-oauth2` module exists for local development only.
- **Vector-free 4-layer memory.** Durable persistence and crash recovery (M1), context budget plus Chinese full-text recall (M2a), and long-term memory with provenance, anti-poisoning checks, explainable per-turn recall, and opt-in compression (M2b). Background `autoDream` consolidation is on by default.
- **Reactive throughout.** JDK 25 and Spring Boot 3.5.16 with `spring-boot-starter-webflux`. SPI methods return Reactor `Mono` values.

## Architecture

```mermaid
flowchart TB
  Client[HTTP client or frontend] --> Server["agent-server<br/>Spring WebFlux :8088"]
  IdP["OAuth2 identity provider<br/>or mock-oauth2"] --> Server
  Server --> Orchestrator[Orchestrator]
  Orchestrator --> DomainAgent[DomainAgent]
  DomainAgent --> Knowledge["Built-in KNOWLEDGE capability"]
  DomainAgent --> Adapters["External adapters via agent-spi"]
  Adapters --> Business[Your business systems]
  Server --> MySQL[(MySQL)]
  Server --> Redis[(Redis)]
```

Maven modules:

| Module | Role |
| --- | --- |
| `agent-spi` | Public identity and capability contracts used by server-side adapters |
| `agent-server` | HTTP APIs, authentication, orchestration, model integration, memory, and `KNOWLEDGE` |
| `mock-oauth2` | Standalone development identity service for local OAuth2 login |

## Key features

- **Capability adapters.** Implement `AgentCapabilityProvider` (`code()`, `displayName()`, `routingDescription()`, `definition(...)`, `execute(...)`) and register a Spring bean. See [Write your own capability adapter](#write-your-own-capability-adapter).
- **Built-in `KNOWLEDGE` capability.** The server ships a knowledge-base provider that lets the model read approved documents through `readKnowledgeDoc`.
- **OAuth2 multi-tenancy.** Configure authorization, token, user-info, and optional revocation endpoints; map subject, tenant, roles, and readable/manageable organization IDs from user-info claims.
- **Tenant LLM configuration.** Tenant model API keys are encrypted with `LLM_CONFIG_SECRET`. The same secret must be used by every instance that reads those keys.
- **Conversation memory (M1 / M2a / M2b).** MySQL-backed conversations, turns, tool calls, and attachments; interrupted-turn recovery and single-instance protection; per-model context budget and Chinese full-text recall (no vector service); LLM + versioned Rules memory judgement with provenance and anti-poisoning checks; explainable per-turn recall.
- **autoDream consolidation.** On by default (`app.memory.autodream.enabled: true`). The idle scan gives the model one background opportunity to write derived index notes, key memories, and the inventory overview, or to return `NO_CHANGE`. It never rewrites or deletes L3 raw conversations. The stored overview stays in full; each message cites a selected excerpt.
- **Opt-in storage features.** Memory judgement, turn records, and raw-message compression default to off. Cross-conversation recall is off by default.

Current operational constraint: **one live server instance per deployment namespace**. See [Documentation](#documentation).

## How it compares

LangChain4j and Spring AI are excellent libraries for calling models and composing Agent logic *inside* an application you write. Agile Agent is a different layer: a multi-tenant Agent **service** you deploy, then extend with capability adapters.

| | LangChain4j | Spring AI | Agile Agent |
| --- | --- | --- | --- |
| What you take home | A Java library you embed | A Spring library you embed | A deployable Agent server (`agent-server`) plus `agent-spi` |
| Identity | You wire it in your app | You wire it in your app | Built-in OAuth2 authorization-code login and tenant/org claim mapping |
| Extending tools / skills | Library APIs in your process | Library APIs in your process | `AgentCapabilityProvider` adapters as Maven dependencies |
| Conversation memory | You choose and integrate a store | You choose and integrate a store | Built-in vector-free 4-layer memory, autoDream, APIs, and eval baselines |
| Typical use | Build Agent features into an existing service | Build Agent features into a Spring app | Run an Agent platform and plug business systems into it |

This table is about positioning, not a feature checklist of the other projects.

## Quick start

The fastest path is Docker Compose with prebuilt GHCR images. It starts the web UI, the server, the mock identity provider, MySQL 8.4, and Redis. JDK 25, Maven, and Node.js are not required.

**Prerequisites:** Docker Compose and a way to generate `LLM_CONFIG_SECRET` (the example uses `openssl`). Reserve memory beyond the server image's fixed 1 GB heap (`-Xms1024m`/`-Xmx1024m`).

```sh
export LLM_CONFIG_SECRET="$(openssl rand -base64 32)"
docker compose -f docker/docker-compose.demo.yml up
```

Then open `http://127.0.0.1:5173`, sign in, and pick a seeded mock identity. The UI completes the OAuth2 callback on `/login/callback`. Published images are `ghcr.io/sukimiya/agile-agent-server`, `ghcr.io/sukimiya/agile-agent-mock-oauth2`, and `ghcr.io/sukimiya/agile-agent-web`. The default tag is `latest`; set `AGILE_AGENT_IMAGE_TAG` to pin a version such as `v0.1.0`. GitHub Actions publishes those images on `v*` tags and on manual `workflow_dispatch`, for `linux/amd64` and `linux/arm64`.

To stop the demo stack, press Ctrl-C. Remove demo databases and uploaded files with:

```sh
docker compose -f docker/docker-compose.demo.yml down -v
```

### Build from source

Developers who already have JDK 25 and Maven can build locally and start the Compose `local-mock` profile. It starts an isolated server, the mock identity provider, MySQL, and Redis.

**Prerequisites:** JDK 25, Maven, Docker Compose, and a way to generate `LLM_CONFIG_SECRET`. The server image is based on `eclipse-temurin:25-jdk-alpine-3.22` with a fixed 1 GB heap (`-Xms1024m`/`-Xmx1024m`). Reserve additional memory beyond the heap for the container.

```sh
export LLM_CONFIG_SECRET="$(openssl rand -base64 32)"
mvn -pl agent-server,mock-oauth2 -am -DskipTests package
docker compose -f docker/docker-compose.yml --profile local-mock up --build agile-agent-server-local-mock
```

Then open `http://localhost:8088/api/auth/oauth2/authorize`. The server redirects to the mock identity chooser on port 8090; after you pick a seeded identity, the callback redirects to `http://localhost:5173/login/callback#token=...`. The fragment contains the Agile Agent application token. A frontend on port 5173 is only needed to *render* that final route—the token is already in the URL.

Notes:

- Keep `LLM_CONFIG_SECRET` stable while encrypted tenant keys need to be read, including across restarts, redeployments, and restores of the same database; never commit it. Compose has no fallback value.
- The server's other production OAuth settings include `OAUTH2_AUTHORIZATION_URI`, `OAUTH2_TOKEN_URI`, `OAUTH2_USERINFO_URI`, optional `OAUTH2_REVOCATION_URI`, `OAUTH2_CLIENT_ID`, and `OAUTH2_CLIENT_SECRET`. Configure the claim mappings such as `OAUTH2_CLAIM_SUBJECT`, `OAUTH2_CLAIM_DISPLAY_NAME`, `OAUTH2_CLAIM_ROLES`, `OAUTH2_CLAIM_MANAGEABLE_ORG_IDS`, and `OAUTH2_CLAIM_READABLE_ORG_IDS` for your provider's user-info response. See the [OAuth2 provider guide](docs/oauth2-provider-integration.md) for the complete variable list, HTTPS requirements, claim defaults and admin grants for providers without role or organization claims, and a GitHub OAuth App example.
- The local-mock profile publishes the server and mock provider ports on `127.0.0.1` only. The demo Compose file uses the same loopback binding, and also publishes the web UI on `127.0.0.1:5173`. They are reachable from the same host and cannot be reached directly from other machines. The published ports are the web UI (`5173`, demo only), the server (`8088`), and the mock provider (`8090`).
- Package `agent-server` and `mock-oauth2` first so Compose can mount the mock provider JAR.
- More local commands (`start.sh`, extra Maven targets, and the image JVM flags) are in [local development](docs/local-development.md).
- These profiles are for isolated development. Do not expose the mock provider to the internet or reuse its development passwords elsewhere.

Seeded mock identities (local fixtures, not business accounts): `platform-admin`, `tenant-a-admin`, `tenant-a-user`, `tenant-b-admin`, and `tenant-b-user`. Details are in the [OAuth2 provider guide](docs/oauth2-provider-integration.md#local-mock-provider).

To stop the source-build stack, press Ctrl-C. Remove local development databases and uploaded files with:

```sh
docker compose -f docker/docker-compose.yml --profile local-mock down -v
```

The web frontend lives in [`web/`](web/README.md). `start.sh` starts it when `web/node_modules` is present. Build and static hosting, including the SPA fallback for `/login/callback`, are described in [local development](docs/local-development.md#frontend).


## Write your own capability adapter

Depend on `agile-agent-spi` (not `agent-server` internals) and implement `AgentCapabilityProvider`:

```java
package example.adapter;

import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.sukimiya.agileagent.spi.capability.AgentCapabilityProvider;
import io.github.sukimiya.agileagent.spi.capability.AgentExecutionContext;
import io.github.sukimiya.agileagent.spi.capability.CapabilityDefinition;
import io.github.sukimiya.agileagent.spi.capability.ToolDefinition;
import io.github.sukimiya.agileagent.spi.capability.ToolInvocation;
import io.github.sukimiya.agileagent.spi.capability.ToolResult;
import reactor.core.publisher.Mono;

public final class InventoryCapabilityProvider implements AgentCapabilityProvider {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Override
    public String code() {
        return "INVENTORY";
    }

    @Override
    public String displayName() {
        return "Inventory";
    }

    @Override
    public String routingDescription() {
        return "Look up stock levels for catalog items";
    }

    @Override
    public Mono<CapabilityDefinition> definition(AgentExecutionContext context) {
        var schema = JSON.valueToTree(Map.of(
                "type", "object",
                "properties", Map.of(
                        "sku", Map.of("type", "string", "description", "Item SKU")),
                "required", List.of("sku")));
        return Mono.just(new CapabilityDefinition(
                "You help users look up inventory.",
                List.of(new ToolDefinition("lookupStock", "Look up stock for an item SKU", schema))));
    }

    @Override
    public Mono<ToolResult> execute(ToolInvocation invocation, AgentExecutionContext context) {
        // Use context.identity() for authorization. Call context.accessTokenAccessor()
        // only immediately before an authenticated upstream request, and never log the token.
        return Mono.just(new ToolResult(true, "12 units in stock"));
    }
}
```

Register the provider as a Spring bean (typically via `@AutoConfiguration` and `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`). Capability codes must be stable and unique. Full guidance: [capability adapter guide](docs/capability-adapters.md).

The current reactor version is `0.0.1-SNAPSHOT`; consumers should use a released version when one is published.

## Memory and evaluation

Conversation memory is a vector-free 4-layer runtime, shipped in three phases on `main`:

- **L0 — hot context.** The messages assembled for this turn, under a per-model context budget.
- **L1 — key memories.** Durable items with provenance, written by optional idle judgement, user corrections, forget/restore, and autoDream.
- **L2 — retrieval index.** Original-text chunks and optional turn records. Recall uses deterministic codes and Chinese full-text search.
- **L3 — raw archive.** Conversations, turns, tool calls, and attachments stored in MySQL. Soft deletion keeps the rows; normal reads exclude them.

The three delivery phases:

- **M1 — durable persistence.** Conversations, turns, tool calls, and attachments are stored in MySQL, with idempotent chat entry points, recovery of interrupted turns, and single-instance protection. [M1 acceptance](docs/memory/phase-1-acceptance.md)
- **M2a — context and recall.** A per-model context budget, background for domain agents, per-turn memory records, and basic recall (deterministic codes plus Chinese full-text; no vector service). Cross-conversation recall is off by default. [M2a acceptance](docs/memory/phase-2a-acceptance.md)
- **M2b — long-term memory.** LLM + versioned global Rules memory judgement with provenance and anti-poisoning checks; corrections update or supersede existing items; a per-tenant consolidation token quota; optional per-user profile and light one-hop relations; per-turn recall explanation and a user memory API; soft deletion, forgetting/restoring in chat, recall-recency decay, Rules version replay, and tiered compression of raw messages. [M2b acceptance](docs/memory/phase-2b-acceptance.md)

### autoDream

`autoDream` is background memory consolidation, off the reply path. It is **enabled by default** (`app.memory.autodream.enabled: true`) and can be turned off. When a conversation goes idle, the existing idle scan enqueues one `AUTODREAM` opportunity. The model sees recent experiences, the derived index, L1 items, and the inventory overview, then decides whether to write.

- Writes land only on derived results: index notes on chunks (the original chunk text is unchanged), L1 items, and the full inventory overview.
- It never rewrites, truncates, or deletes L3 raw conversations.
- Returning `NO_CHANGE` is a complete outcome: the job finishes and is not retried as a failure.
- The inventory overview is stored in full. Each later message cites a selected excerpt whose length follows the configured context window; that excerpt is not written back over the stored overview.
- `app.memory.consolidation.*` is the per-tenant daily token quota for background model jobs, including `AUTODREAM`. It is not autoDream itself.

Details: [consolidation principles](docs/memory/consolidation-principles.md) and [memory operations](docs/memory/operations.md).

The real-model evaluation (`-Pmemory-eval-live`) runs 24 answer cases against one fixed provider model, by hand, in an isolated environment. Results are compared case by case with every recorded baseline in [eval-baselines.json](docs/memory/eval-baselines.json):

- **M2b: 24/24 correct**, with no regressions against M1 (11/12) or M2a (16/17).
- **Recall@5 = 1.00** and source accuracy = 1.00; 0 poisoned items asserted as user facts.
- The Task 9 run forced warm-then-cold compression of every original before the probes and was also **24/24** with no regressions.

Details, cost, and latency are in [eval-baseline.md](docs/memory/eval-baseline.md) sections 4–5. The quality gate is: no regression against any baseline, no poisoned content, and Recall@5 ≥ 0.9. The live-model baseline above was recorded for M2b recall and judgement; it is not an autoDream quality measurement.

## Roadmap

Known follow-ups from the current tree:

- Relations have no production write path yet (`main` as of this writing; a write-path change is in progress on a separate branch).
- The compression ratio has not been measured on production data.
- The Alpine image (`eclipse-temurin:25-jdk-alpine-3.22` with zstd-jni) has been verified with a real Docker build on aarch64 musl, not only in a chroot.
- The `Jenkinsfile` builds the server image locally and does not log in to or push to a registry. JDK 25 has been verified in one Jenkins environment; confirm the same JDK on any other build agents before the first release.
- GHCR images (`agile-agent-server`, `agile-agent-mock-oauth2`, `agile-agent-web`) are published by `.github/workflows/publish-images.yml` for `linux/amd64` and `linux/arm64`. The multi-stage server image keeps the Alpine JDK 25 runtime and zstd-jni native access flags used by `docker/Dockerfile`.
- Adaptation of the enterprise API Agent (`mcp-tool`) follows M2 acceptance.

## Documentation

| Topic | Document |
| --- | --- |
| Capability adapters | [docs/capability-adapters.md](docs/capability-adapters.md) |
| Production OAuth2 | [docs/oauth2-provider-integration.md](docs/oauth2-provider-integration.md) |
| Local development (Maven, `start.sh`, image flags) | [docs/local-development.md](docs/local-development.md) |
| Memory HTTP API | [docs/memory/api.md](docs/memory/api.md) |
| Memory operations, single-instance protection, compression, recovery | [docs/memory/operations.md](docs/memory/operations.md) |
| autoDream consolidation principles | [docs/memory/consolidation-principles.md](docs/memory/consolidation-principles.md) |
| Evaluation baselines | [docs/memory/eval-baseline.md](docs/memory/eval-baseline.md) |
| Embodied local-memory derivative (design note, not implemented) | [docs/memory/embodied-local-derivative.md](docs/memory/embodied-local-derivative.md) |
| Migrating from the earlier single-module layout | [docs/spec/migration-from-single-module.md](docs/spec/migration-from-single-module.md) |

Raw-message compression defaults, zstd warm/cold tiers, and related metrics live under [memory operations](docs/memory/operations.md#原始消息分层压缩m2b-task-9默认关闭). Deployment is single-instance (`replicas=1`); a second live instance in the same namespace logs `INSTANCE_CONFLICT`, marks `/actuator/health` `OUT_OF_SERVICE`, and refuses new turns with 503 until only one remains. See [single-instance protection](docs/memory/operations.md#单实例保护). Do not use that health status as a liveness probe that restarts the container.

## Contributing

Issues and pull requests are welcome. For larger changes, open an issue first so the design can be discussed.

- Write tests first, and make sure both the default suite and the real-MySQL integration suite pass before pushing.
- Changes to `main` go through pull requests; please don't force-push.
- Keep the repository vendor-neutral: don't name specific model providers or models in docs (an open-source boundary test enforces this).

- JDK 25 and Maven are required to build from the repository root.
- Default tests: `mvn -pl agent-server -am test`
- Some tests expect `redis-server` on `PATH`. The mock OAuth2 end-to-end test is `mvn -pl agent-server -am -Dtest=MockOAuth2EndToEndTest test`.
- Real-MySQL memory tests and live-model evaluation are opt-in Maven profiles; they are not part of the default build. See [eval-baseline.md](docs/memory/eval-baseline.md).
- The `Jenkinsfile` packages the server and mock provider, then builds a local Docker image. It does not log in to a registry or push the image.

## License


Licensed under the [Apache License 2.0](LICENSE).
