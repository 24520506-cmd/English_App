# API Contract and Access Documentation Design

**Status:** Draft for user review
**Scope:** API contract hardening, without registration rate limiting

## Context

The Spring Boot server already includes Springdoc/OpenAPI and exposes Swagger UI and `/v3/api-docs`. `ApiFailureHandler` already returns a shared error envelope containing a stable code, message, and request ID. Security is bearer-token based; `/api/v1/admin/**` handlers perform admin-role checks, while the security filter chain currently requires authentication for all routes except its explicit public allowlist.

Pagination is inconsistent. Learning and review history use zero-based `page` and `size`; ranking has `period`, `page`, and `size`; the admin anomaly endpoint uses `limit`. Lesson and catalog lists do not currently paginate. Registration has no dedicated registration rate limiter, and adding one is explicitly out of scope.

## Goal

Make the current API contract discoverable and accurate in OpenAPI, document the access requirement for every endpoint, and establish a compatible pagination convention for potentially growing collection endpoints.

## Proposed approach

1. Treat generated OpenAPI as the machine-readable API reference, retaining Swagger UI and `/v3/api-docs` as currently configured.
2. Add operation summaries, descriptions, tags, request/response schemas, relevant status codes, and security requirements to controller operations. The public operations must explicitly show that bearer auth is not required; protected operations must show the appropriate bearer requirement.
3. Document access as one of: public, authenticated learner/self, or admin. Admin authorization remains enforced server-side and is not inferred from documentation.
4. Standardize pagination for potentially growing collections on zero-based `page` and `size`, defaulting to `page=0` and `size=50`, with a maximum `size=100`. Keep endpoint-specific filters. The response retains existing collection keys and adds pagination metadata so clients can migrate without losing existing fields. Small, bounded lookup lists remain unpaginated. Keep the admin anomaly endpoint's existing `limit` contract and document its valid range instead of forcing it into page-based pagination.
5. Document the existing error envelope and identify endpoint-specific error codes/statuses. This phase describes and fills gaps in the contract; it does not replace the existing response format.
6. Do not rename routes, alter authentication behavior, add registration throttling, or change storage/provider architecture in this phase.

## Pagination contract

For eligible collection endpoints, accept `page` (zero-based, default `0`) and `size` (default `50`, range `1..100`). Return the current data key plus a `pagination` object containing `page`, `size`, `total_elements`, and `total_pages`. Existing response keys remain available. Invalid pagination values return the standard validation error envelope.

Paginate these collections in this phase: `GET /api/v1/lessons`, the `lessons` collection in `GET /api/v1/me/catalog`, `GET /api/v1/me/learning/history`, `GET /api/v1/me/ranking`, `GET /api/v1/me/review-history`, `GET /api/v1/admin/lessons`, `GET /api/v1/admin/progress/name-reports`, `GET /api/v1/admin/topics/{topicId}/events`, and `GET /api/v1/admin/lessons/{lessonId}/events`. Before implementation, confirm each query supports deterministic ordering and a total count. Do not paginate fixed lookup data such as bands/topics, or the admin anomaly endpoint, which keeps its existing `limit` contract.

## Access documentation

- Public: registration, login, refresh, password-reset challenge flow, Google OAuth callback, public topic/band lookup, and OpenAPI/Swagger documentation routes as configured.
- Authenticated learner/self: profile, preferences, sessions, contacts, lessons/catalog, learning, progress, ranking/public-name, review, reminders, and writing feedback. Each operation is scoped to the token owner unless the operation explicitly addresses shared public data.
- Admin: all `/api/v1/admin/**` operations; requires a valid bearer token with role `admin`.

The generated OpenAPI document must accurately represent exceptions (for example, the Google callback is a redirect and does not use bearer auth). Role descriptions are documentation only; existing controller/service checks remain authoritative.

## Error contract

Keep the current `{ "error": { "code", "message", "request_id", ... } }` envelope. Document validation failures, authentication/authorization errors, not-found/conflict/rate-limit outcomes where applicable, and specialized fields such as validation `fields` or cooldown timestamps. Do not promise a status/code that the implementation does not currently produce; record mismatches for focused follow-up.

## Files and responsibilities

- `server_english_app_stage/src/main/java/com/englishapp/server/OpenApiConfig.java`: API metadata and shared OpenAPI security scheme.
- `server_english_app_stage/src/main/java/com/englishapp/server/auth/*Controller.java` and `server_english_app_stage/src/main/java/com/englishapp/server/content/*Controller.java`: operation-level summaries, auth exceptions, parameters, and response documentation; pagination behavior only for selected growing collections.
- `server_english_app_stage/src/main/java/com/englishapp/server/auth/ApiFailureHandler.java`: only if an implementation mismatch requires correction to the shared envelope.
- `server_english_app_stage/src/main/resources/db/migration/`: no change expected; pagination should use existing indexed ordering and must not require schema changes unless query profiling proves otherwise.
- Existing API contract docs under `server_english_app_stage/`: reconcile domain contracts with generated API documentation and pagination conventions.

## Acceptance criteria

1. OpenAPI lists all 88 HTTP operations currently declared by the controllers.
2. Every operation has a concise summary, accurate authentication requirement, and its meaningful success/error responses.
3. Public callbacks and public lookup routes do not inherit bearer auth in OpenAPI; protected self routes and admin routes do.
4. Potentially growing collection endpoints use the agreed page/size defaults and maximum, retain existing response keys, and include pagination metadata.
5. Fixed lookup lists and the bounded anomaly `limit` contract are documented accurately.
6. Error documentation matches the existing error envelope and actual status/code behavior.
7. No registration rate limit, route rename, or media/provider architecture change is included.

## Out of scope

Route restructuring/deprecation, outbox jobs, email/TTS/push retry policy changes, object storage/CDN migration, schema consolidation, and registration rate limiting.

## Open implementation check

The workspace currently contains unrelated uncommitted changes, including edits to several controllers, services, configuration files, and tests. Implementation must preserve those changes and make only focused edits after the user approves this spec.
