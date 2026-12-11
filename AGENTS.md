# AGENTS.md

Tabula backend: a modular-monolith Spring Boot app that manages conversation flows and
integrations with IBM Watson/watsonx Assistant. JSON API under `/api/v1`. Contract docs are in
Portuguese.

## Stack & build

- Java 21, Spring Boot 4.1.2, Maven via the wrapper (`./mvnw`, or `.\mvnw.cmd` on Windows).
- **Two databases**: MySQL (Spring Data JPA + Flyway) holds metadata/identity; MongoDB holds
  document JSON (flows, layouts, conversations, diagram projections).
- `spring.jpa.hibernate.ddl-auto=validate` — the schema is owned by Flyway migrations in
  `src/main/resources/db/migration/V*.sql`. Any new table/column needs a new `V<n>__*.sql` file.
- Package root is `com.tabula.tabula_backend` (**underscore**, unlike the `tabula-backend`
  artifact name).

## Modules (package-per-domain)

Implemented: `identity`, `portfolio`, `integration`, `flow`, `conversation`, `history`, `runtime`.
`runtime` has its own persisted-session API, separate from browser-simulation history; the frontend chat is not connected to it.
Planned only (do not create empty packages or implement): `diagram`, `operation`, `audit`, `shared`.

Each module layers `controller / service / repository / model / dto` (`integration` adds
`client`/`config`). Repositories and entities are private to their module — access another module
only through its service contracts. Controllers never touch DB or IBM clients directly.

## Configuration (`.env`)

- Config loads from `.env` in the **project root** (not `src/main/resources`) via
  `spring.config.import=optional:file:./.env[.properties]`. Run with the project root as working
  directory. Copy `.env.example`; never commit `.env` (it is also excluded from the JAR).
- `.env` is **Java Properties** format: `KEY=value`, no `export`, no quotes, escape backslashes as
  `\\`. Real process env vars override file values.
- `spring.profiles.active=identity` (in `application.properties`) activates the MySQL datasource
  defined in `application-identity.properties` (references `MYSQL_URL/USERNAME/PASSWORD` only).
- `app.bootstrap-admin.enabled=false` — bootstrap admin provisioning is disabled post-setup.
- `IBM_CREDENTIAL_ENCRYPTION_KEY` (AES-256-GCM, base64 of 32 bytes) encrypts per-portfolio IBM API
  keys stored in MySQL; keep it stable across restarts. `IBM_API_KEY` is only for the legacy
  PROPERTIES binding.

## Auth (session-based, not JWT)

- Auth uses a `JSESSIONID` cookie + CSRF, not Bearer tokens. `UserDetailsServiceAutoConfiguration`
  is excluded; accounts use custom `AccountUser`/`SessionAccountFilter`.
- Fetch the CSRF token from `GET /api/v1/auth/csrf`, send it as the `X-CSRF-TOKEN` header on every
  write. Login renews the session and CSRF token (re-fetch after login). `/api/v1/admin/**`
  requires `ROLE_ADMIN`. Passwords use BCrypt(12).

## Tests

Plain `mvn test` runs only the isolated tests: H2 in-memory (`MODE=MySQL`) and
`MongoAutoConfiguration` excluded via `src/test/resources/application.properties`. No external
services needed.

Everything else is opt-in behind a JUnit system property. `Local*` tests need MySQL/MongoDB plus a
filled `.env`; `RealIbm*` tests hit the real IBM account and can mutate remote Draft skills (they
restore after).

| Class                            | Enable with                                                                                           |
|----------------------------------|-------------------------------------------------------------------------------------------------------|
| `LocalMysqlIdentityTests`        | `-Dtabula.mysql.verify=true`                                                                          |
| `LocalMysqlPortfolioTests`       | `-Dtabula.mysql.portfolio.verify=true`                                                                |
| `LocalAdminBootstrapTests`       | `-Dtabula.admin.bootstrap.verify=true`                                                                |
| `LocalConversationTests`         | `-Dtabula.conversation.local.verify=true`                                                             |
| `LocalFlowImportTests`           | `-Dtabula.flow.import.verify=true`                                                                    |
| `LocalFlowLayoutTests`           | `-Dtabula.layout.local.verify=true`                                                                   |
| `LocalIbmReadTests`              | `-Dtabula.ibm.read.verify=true`                                                                       |
| `LocalIbmCredentialStorageTests` | `-Dtabula.ibm.credentials.local.verify=true`                                                          |
| `RealIbmConversationTests`       | `-Dtabula.conversation.ibm.verify=true` + `IBM_TEST_MESSAGE` set                                      |
| `RealIbmSkillWriteTests`         | `-Dtabula.skill.write.verify=true` (+ `-Dtabula.skill.write.recover=true` for the two recovery tests) |

Run a single opt-in test, e.g.:

```
.\mvnw.cmd test -Dtest=LocalMysqlIdentityTests -Dtabula.mysql.verify=true
```

`RuntimeRealDatabasesTests` is opt-in via `-Dtabula.runtime.real-databases.verify=true`: it requires
explicit `RUNTIME_TEST_*` credentials for pre-existing dedicated localhost databases named
`tabula_runtime_test*`; read the test before running. It never uses the project's `.env`.

## Bruno collection (hand-maintained)

`bruno/` is a hand-maintained Bruno collection with a `ROUTES.md` inventory. The manual test
workflow (CSRF order, idempotency keys, IBM rate limits) is in `bruno/README.md`.

## Documentation (local-only)

The authoritative contract docs live in `docs/` (see `docs/README.md` for the index). They are **gitignored and untracked** — local reference, not committed history. Keep them in sync with
contract/data/security changes.
