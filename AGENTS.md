---
description: "Java Chat - AI-powered Java learning with streaming responses, citations, and knowledge augmentation"
alwaysApply: true
---

# Java Chat Agent Rules

> Extends global rules in ~/.claude/CLAUDE.md (0-series families); this file holds only repository-specific rules and architecture.

## [VG1] Version-Gap Answers

- [VG1a] **Never Deny For An Index Gap**: Do not refuse, reject, or error an in-scope question solely because the exact requested version of a dependency, framework, SDK, tool, language, platform, or Java release is absent from the indexed corpus.
- [VG1b] **Same-Family Evidence Only**: Use exact same-family evidence when available. Otherwise resolve to the nearest indexed lower and higher versions of that same source family; at either edge, use the nearest available version. Never substitute a different dependency or related project.
- [VG1c] **Name Evidence Versions**: State the requested version and every adjacent version used as evidence. Do not present adjacent-version evidence as exact-version documentation; explain documented differences across the span.
- [VG1d] **Answer The Uncovered Delta**: Use clearly labeled general knowledge for the uncovered version delta. Missing evidence changes provenance, never answer availability.
- [VG1e] **Executable Enforcement**: Keep code and tests proving an interior gap such as Java 22 answers from Java 21 and Java 25, plus prompt tests covering arbitrary versioned dependencies. Delete unsupported-version exception paths and error mappings; a prose promise or error-message rewrite does not satisfy this rule.

## [DP1] Deployment Ownership

- [DP1a] **Dokploy Is The Sole Deployment Owner**: Deploy Java Chat only through the existing Dokploy applications. Do not create or retain a Coolify application, service, container, webhook, or deploy hook for this repository. Do not invoke Coolify to deploy, start, or restart Java Chat; use its API only for read-only absence verification and the exact stale-resource retirement required by [DP1d].
- [DP1b] **Branch Routing**: `.github/workflows/build.yml` publishes one `linux/amd64` + `linux/arm64` image per push to `dev` or `main` and deploys its index digest to the Dokploy application named by the GitHub environment variable `DOKPLOY_APPLICATION_ID` (`development` for `dev` -> `dev.javachat.ai`; `production` for `main` -> `javachat.ai` plus `www.javachat.ai`). Both applications use `sourceType: docker`; never return them to Dokploy Git builds, which emit a single architecture. Never route production deployment from `prod` or another branch.
- [DP1c] **No Push-To-Coolify Path**: Do not add or retain a GitHub Actions workflow, repository webhook, Git hook, script, secret, variable, or external integration that sends a repository push to Coolify.
- [DP1d] **Retire Stale Owners**: Treat any Java Chat Coolify resource as an incident-grade stale deployment owner. Stop and delete its exact application and containers after proving the matching Dokploy application is healthy and receiving the intended domain.
- [DP1e] **Release Verification**: Before completing a release, prove tracked GitHub Actions, Git hooks, and scripts contain zero Coolify deployment paths; the GitHub repository has zero Coolify-targeting webhooks and zero Coolify-named Actions secrets, variables, or integrations; Coolify has zero Java Chat applications or containers; both Dokploy applications run the CI-published image digest for their branch and `/actuator/info` `deployment.commit` names the released commit; and `https://dev.javachat.ai/actuator/health`, `https://javachat.ai/actuator/health`, and `https://www.javachat.ai/actuator/health` each return JSON field `status` equal to `UP` through the matching Dokploy application.

## [EV1] Secrets and Env Vars

- [EV1a] **No Secrets In Properties/YAML**: Keep secrets out of `.properties` and `.yml`/`.yaml` files (including examples); do not add secret-looking keys with blank defaults to property files.
- [EV1b] **Secrets Source Of Truth**: Provide secrets via `.env` locally and Infisical-backed Dokploy environment references in deployment; keep secrets out of tracked config.
- [EV1c] **Non-Secret Defaults In Properties**: Keep non-secret defaults and environment-specific overrides in Spring property files (`src/main/resources/application*.properties`) and Spring profiles.
- [EV1d] **Allowed `.env`/Env Vars For External Services and CLI Authentication**: Shared-gateway inference, Qdrant connectivity, Clerk authentication, and non-interactive CLI access come from `.env`/environment variables:
  - LLM (model/base-url/api-key): `OPENAI_API_KEY`, `OPENAI_BASE_URL`, `OPENAI_MODEL`
  - Qdrant (host/ports/tls/api-key): `QDRANT_HOST`, `QDRANT_PORT`, `QDRANT_REST_PORT`, `QDRANT_SSL`, `QDRANT_API_KEY`
  - Clerk (frontend publishable key/server credential): `VITE_CLERK_PUBLISHABLE_KEY`, `CLERK_SECRET_KEY`
  - JavaChat CLI (headless key/target deployment): `JAVACHAT_API_KEY`, `JAVACHAT_HOST`
- [EV1e] **No New Env Var Settings**: Do not introduce additional env-var-driven settings without explicit written approval.
- [EV1f] **Dotenv Handling**: Keep `.env` loading working for local development and scripts. Do not add dotenv libraries to the Java runtime; load env vars at the process level (Makefile/scripts/Dokploy).

## [LM1] LLM & Streaming

- [LM1a] **Settings**: Do not change LLM settings without explicit written approval.
- [LM1b] **No Fallback**: Do not auto-fallback or regress models across providers; surface errors to the user.
- [LM1c] **Config**: Route generative inference through the shared OpenAI-compatible gateway using a non-blank `OPENAI_MODEL` gateway alias (default `claude-haiku-5-5`). Read model, base URL, and API key from `.env`/environment variables ([EV1d]); keep all other LLM settings in Spring property files and `@ConfigurationProperties`.
- [LM1d] **Behavior**: Diagnostic logging is allowed; do not silently change LLM behavior.
- [LM1e] **Streaming**: Target TTFB < 200ms and streaming start < 500ms.
- [LM1f] **Events**: `text`, `citation`, `code`, `enrichment`, `suggestion`, `status`.
- [LM1g] **Errors**: Use `onErrorContinue` for partial failures so a single failure does not drop the entire response.
- [LM1h] **Heartbeats**: Maintain connections with periodic events during long operations.
- [LM1i] **No GitHub Models**: Never add GitHub Models provider selection, endpoints, credentials, SDKs, tests, documentation, or fallback behavior. Preserve unrelated GitHub repository ingestion, citations, source links, and Actions.

## [MD1] Markdown & Parsing

- [MD1a] **No Regex**: Do not use regex for HTML or Markdown processing; use Flexmark and DOM APIs.
- [MD1b] **Structured Data**: Parse to AST/objects, transform, then serialize.
- [MD1c] **Idiomatic**: Use Java Streams, `Optional`, and standard HTML/DOM APIs.
- [MD1d] **Separation**: Backend owns structure; frontend owns presentation.
- [MD1e] **Fail-Safe**: Degrade gracefully on malformed Markdown input without crashing.

## [SS1] Direct Ownership & Boundary Locality

- [SS1a] **Direct Owner**: Put each behavior and business rule with its closest production owner rather than introducing a central owner merely because multiple consumers share equivalent shapes.
- [SS1b] **No Invented Schema Machinery**: Do not create manifests, catalogs, contracts, registries, or metadata layers solely to claim SSOT, enumerate field inventories, share shapes across languages, prove parity, or support tests.
- [SS1c] **Boundary-Local Duplication**: Duplicate a small, stable declaration at a genuine boundary (HTTP, persistence, CLI, frontend, or test) when direct typed code is clearer than invented schema machinery; keep it local and delete it when obsolete.
- [SS1g] **No Positional-Null Sludge**: Do not write constructor or factory calls with repeated placeholder `null` arguments; use named factories, builders, or parameter objects (including in shared Java test fixtures).
- [SS1j] **No Fabricated Sharing**: Cross-language code uses native boundary types without shared metadata, generated mirrors, or parity tests added merely because fields align.

## [AR1] Architecture, Spring & Java Conventions

- [AR1a] **Controllers (`adapters/in/web`)**: Translate HTTP to domain, validate `@RequestBody` parameters with `@Valid` ([TY1]), delegate to one use case, and return `ResponseEntity`; no repository calls or business logic.
- [AR1b] **Use Cases (`application/`)**: Own transactional boundaries, single commands, and orchestration of domain and ports.
- [AR1c] **Domain (`domain/`)**: Enforce invariants and transformations with zero Spring or framework imports. Wrap identifiers, amounts, and slugs in validated records rather than raw primitives across API boundaries.
- [AR1d] **Adapters (`adapters/out/`)**: Implement ports and persist validated models without HTTP/web concerns. Canonical package roots are `boot/`, `application/`, `domain/`, `adapters/`, `support/`.
- [AR1e] **Spring DI & Configuration**: Use constructor injection only and keep services stateless. Inject Spring-managed `ObjectMapper`, `RestTemplate`, and `HttpClient` beans instead of instantiating them manually. Bind custom `app.*` properties in `AppProperties` via `@ConfigurationProperties`. Deserialize JSON with typed classes or `TypeReference<T>`, never `Object.class` ([TY1]).
- [NO1] **Null & Optional**: Public methods do not return `null`; return `Optional<T>` for nullable singletons and `List.of()`/`Set.of()`/`Map.of()` for empty collections. Do not accept `Optional` parameters in business logic (accept nullable `T` and unwrap at call sites with `.orElse(null)`). Use `Optional.map`/`flatMap`/`orElseThrow` over `isPresent()`/`get()`.
- [CS1g] **Magic Literals**: Define named constants instead of inline magic numbers (other than `0`, `1`, `-1`).

## [TY1] Type Safety & Boundary Validation

- [TY1a] **Strict Generics & No `any`**: Do not use raw Java generics (`List` without `<T>`) or explicit TypeScript `any`; use concrete types, generic constraints, or `unknown` validated with Zod at boundaries.
- [TY1b] **No Unchecked Casts & Validated Inputs**: Guard conversions explicitly (e.g., `Number::intValue`) and annotate Spring `@RequestBody` parameters with `@Valid`.
- [TY1c] **No Suppressions & Typed Schemas**: Do not use `@SuppressWarnings` to silence lint checks; in frontend schema directories, infer types via `z.infer<>` and avoid `ZodTypeAny` or default `unknown` generics.
- [TY1d] **Typed Deserialization**: Avoid `Map<String, Object>` and `readValue(..., Object.class)`; deserialize JSON into typed records, classes, or `TypeReference<T>`.

## [FV1] Frontend Validation (Zod)

- [FV1a] **Boundary Validation**: Treat all external data (API responses, SSE events, `localStorage`) as `unknown` and validate it with Zod `safeParse()` before use; never use `parse()` or `as Type` assertions on external data.
- [FV1c] **Discriminated Unions**: Return `{ success: true, data }` or `{ success: false, error }` instead of `null` or silent fallbacks.
- [FV1d] **Contextual Error Logging**: Log every validation failure via `logZodFailure()` with full context and the failing record identifier (slug, ID, URL, or endpoint name).
- [FV1f] **Single Schema Location**: Define schemas in `frontend/src/lib/validation/schemas.ts`, infer types via `z.infer<>`, and match `optional()`/`nullable()`/`nullish()` to real API responses.

## [ND1] Naming Specifics

- [ND1b] **Single-Letter Variables**: Avoid single-letter variable/parameter names (`a`–`z`) except `i`, `j`, `k` in trivial indexed `for` loops, unambiguous one-expression lambdas (e.g., `list.stream().map(e -> e.name())`), and `e` in `catch` blocks.
- [ND1d] **No Abbreviations**: Spell out variable names instead of `val`, `res`, `req`, `resp`, `msg`, `str`, `num`, `cnt`, `idx`, `len`, `buf`, `ctx`, `cfg`, `mgr`, `impl`, `proc`, `ref`, `desc`, `doc`, `col`, `cb`.
- [ND1e] **Constants**: Use `UPPER_SNAKE_CASE` with a domain-qualifying prefix; avoid bare generic names like `VALUE`, `DATA`, `DEFAULT`, `THRESHOLD`, `LIMIT`, `SIZE`, `TIMEOUT`, `COUNT`, `MAX`, `MIN` (e.g., `EMBEDDING_DIMENSION`, `RERANKER_TIMEOUT_MS`).
- [ND1f] **Type Names**: Do not use `I`-prefix interfaces or generic suffixes (`*Data`, `*Info`, `*Object`, `*Item`, `*Wrapper`, `*Holder`, `*Container`, or `*Manager` unless managing a lifecycle).

## [JD1] Javadoc Standards

- [JD1a] Add Javadocs on public and protected classes, methods, and enums, focusing on why (purpose, rationale, constraints) over what.
- [JD1c] Write the first sentence as a complete summary in present tense, third person; avoid filler openings ("This method...", "Gets the...").
- [JD1d] Use `@param` and `@return` only when non-obvious, `@throws` for caller-handled exceptions, inline citations (e.g., "Per RFC 7231"), and both `@Deprecated` and `@deprecated` with migration path for deprecations.

## [TL1] Tooling, Verification & Browser Boundary

- [TL1a] **Commands**: `make build` (`frontend-build` + `./gradlew build -x test`), `./gradlew build` (full build with tests), `make test` (`test-shell` + `.env` + `./gradlew --no-daemon cleanTest test`), `./gradlew test --tests ClassName` (targeted Java tests), `make run`, `make dev`, `make compose-up`, `make compose-down`.
- [TL1b] **Docker**: `docker compose up -d` for the Qdrant vector store.
- [TL1c] **Ingest**: `curl -X POST http://localhost:8080/api/ingest ...`.
- [TL1d] **Stream & Health**: `curl -N http://localhost:8080/api/chat/stream ...`; health `GET http://localhost:8080/actuator/health`.
- [TL1f] **Integration Branch & Hooks**: `dev` is the integration branch. Git hooks use lefthook (`brew install lefthook`, then `make hooks`).
- [VR1k] **JShell Probe Lane**: `make probe FILE=<path outside the repo>/check.jsh` runs `jshell` against already-compiled `build/classes` without invoking Gradle. Probes see built bytecode only; recompile via `make build` if the lane prints `STALE`. Keep probe snippets outside every checkout/worktree. Third-party types are absent from the probe classpath: append cache JARs per [DS1], or verify against the running app (`make run`). Do not add a Gradle task to support this lane (Gradle stale-output cleanup empties `build/classes`).
- [BR1a] **Browser Tests**: `make test` and `npm test` are browser-free. Playwright runs only via explicit `npm run test:browser` or GitHub CI; `frontend/playwright.config.ts` enforces the browser-process guard before server or browser startup.
- [DS1] **Dependency Source Inspection**: Inspect Gradle cache `*-sources.jar` files (`~/.gradle/caches/modules-2/files-2.1`) via `unzip -l` and `unzip -p <jar> <file>` (or pipe into `ast-grep --lang java --stdin`) without full extraction. Scope `ast-grep` on frontend dependencies to a single package (`frontend/node_modules/<package>`).
