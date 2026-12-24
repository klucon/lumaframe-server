# Development guidelines

## Building and testing

- JDK 21, Gradle wrapper: `./gradlew build` builds the server, the web interface (`web/`, Node.js) and runs the tests.
- `./gradlew ktlintCheck detekt` – code style and static analysis; CI fails on any finding.
- Database integration tests need PostgreSQL: set `LUMAFRAME_TEST_DATABASE_URL`
  (e.g. `postgresql://user:password@localhost:5432/lumaframe_test`). Without it, the tests are skipped locally;
  in CI they must run. The test database name must end with `_dev` or `_test` – the tests wipe it.
- The web interface: `cd web && npm ci && npm test && npm run build`.

## Code

- Kotlin, official style (`ktlint`), static analysis (`detekt`), no warnings in CI.
- Core domain rules belong in `:server-domain` and must not depend on Ktor or the database.
- No logic tuned to particular folders or data sets: behaviour comes from library types and metadata,
  not from the names of specific folders, and there are no country-specific heuristics.
- Errors: typed, with a code for the API. No swallowed exceptions.
- Configuration: environment variables with the `LUMAFRAME_` prefix and a file in `/config`; sensible defaults.
- Logs: in English, without tokens and passwords.
- Comments, documentation and messages in English. User-facing texts of the web interface live in `web/src/i18n.js`
  (Czech and English).

## Manual testing against a running server

- Always start a test instance on a **free port** (chosen by the system), never a fixed one. Before testing, check
  that the port is served by the process you just started – otherwise you may be testing an old instance.
- The Ktor test engine reports the client as `localhost`, not an IP: check network rules (proxies, client IP) with
  pure functions on real addresses and against a running server.

## Database

- Every schema change = a new Flyway migration, tested on PostgreSQL in CI.
- Migrations only go forward and are never edited once released (Flyway checksums). Destructive data changes need
  a backup and an explicit mention in the release notes.

## Dependencies

- Only with a compatible free software license, recorded in the license overview. A new dependency needs a reason
  in the pull request.
- No code taken from Jellyfin or Emby. Formats (NFO, HLS) and public APIs are fine.

## CI

| Step | Contents |
|---|---|
| lint | ktlint, detekt |
| test | unit, integration (PostgreSQL service), contract tests |
| web | web interface tests and build |
| build | the server distribution |

## Versions

- The version is passed to the build as `-PlumaframeVersion=<version>` (the Docker build uses the `VERSION` build
  argument); without it, the version is `0.1.0-dev`.

## Documentation

- Distinguish an **approved requirement**, a **proposal** and a **verified feature**. A plan is not presented as done.
