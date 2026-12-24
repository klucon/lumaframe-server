# Lumaframe Server API

The v1 contract covers the system, sign-in, setup wizard, libraries, catalog, playback, profiles, live TV,
add-ons and administration.

## Principles

1. **Versioned REST API** under `/api/v1`, described by OpenAPI 3.1. The specification is the source of truth;
   contract tests verify it in CI.
2. **Stability:** only backward-compatible changes within `v1`. Removing a field = a new API version.
3. **Paging** for all lists; filtering and sorting happen in the database.
4. **Fields on request** (`fields=`), so a client catalog does not download unnecessary data.
5. **Errors** in the RFC 9457 format (`application/problem+json`) with a machine-readable `code` (and `reason`
   where it helps). A client never has to guess from the text; the web client translates errors by code.
6. **Event texts** (server events, the add-on log, task results) carry `code` + `params` next to the English
   `message`. Clients show the template for the code in the user's language and fall back to `message`; free text
   reported by an add-on has no code.
7. **Language and localisation:** the `Accept-Language` header, metadata in the library language, translated genres.

## Contract and generated client

| What | Where |
|---|---|
| OpenAPI 3.1 specification (source of truth) | `server-api/src/main/resources/openapi/lumaframe-api.yaml`, at runtime `GET /api/v1/openapi.yaml` |
| Contract test | `ApiContractTest`: server routes = paths in the specification; serialized DTOs = schemas (fields, required, nullability) |
| Kotlin client | module `:server-api-client`, generated during the build (openapi-generator, `kotlin` + `jvm-okhttp4` + kotlinx-serialization); generated code is not committed |
| Over-the-wire test | `GeneratedClientTest`: the generated client against a real server (session cookie, CSRF, profiles) |

Rules:
- An API change = a specification change in the same pull request; otherwise the contract test fails.
- Responses are serialized in full (default values and `null` included), so all fields in response schemas are required.
- The client keeps the session itself: the `lf_session` cookie via the OkHttp `CookieJar`; the CSRF token from sign-in
  goes into `ApiClient.apiKey["X-CSRF-Token"]` (the generator does not support cookie authentication).

## Authentication

| Case | Mechanism |
|---|---|
| Web interface | sign-in with a user name and password → session in an HttpOnly cookie, CSRF protection |
| Client (TV, mobile) | device pairing with a code → a long-lived, revocable device token |
| Profile | profile selection within a signed-in session or device, optionally with a PIN |

- Tokens are bound to a device and can be revoked from device management.
- A permission error for a single item (403) **never** signs the whole device out.

## Main areas

| Area | Examples |
|---|---|
| System | `GET /api/v1/system/info`, `/health`, first-run setup wizard |
| Accounts | users, profiles, devices, pairing |
| Libraries | list, settings, starting a scan, state |
| Catalog | items, search, filters, "continue watching", "recently added", collections |
| Playback | playback decision by client capabilities, progress reports, HLS |
| Images | thumbnails by size and format |
| Live TV | stations, guide, streams, reminders, recording |
| Administration | tasks, events, add-ons, server status |

## Possible compatibility layers

- **Subsonic/OpenSubsonic API** for music: would open the server to many existing music apps.
- **A subset of the Jellyfin API** for third-party clients. It is a large and moving surface, so only after the
  native API is stable and only to the extent that can be tested.
