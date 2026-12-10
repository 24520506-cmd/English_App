# Content/Admin API implementation plan

**Goal:** Add admin-only topic and lesson authoring APIs, validation, immutable published versions, hiding/revocation, audio upload/TTS, and lifecycle audit.

**Architecture:** Keep learner catalog compatibility through `lesson_content` and `onboarding_topic`. Add a stable admin lesson entry linked to immutable published versions, audit all state changes, store generated/uploaded WAV files under a separate writable media root, and protect all admin routes with `ROLE_ADMIN`.

**Tech:** Java 21, Spring Boot 4.1.2, PostgreSQL, Flyway, JdbcTemplate, Jackson, MultipartFile, Java Sound WAV validation, configurable HTTP TTS adapter.

**Spec:** `docs/product-spec.md` section 2 (CNT-01–09, CNT-R01–11, AC-CNT-01–07).

## Global constraints

- Only `ROLE_ADMIN` can mutate, preview unpublished content, approve media, or revoke a version.
- Learners continue to receive only published lesson content; listening answers and transcript remain hidden until submission.
- Editing a published lesson creates a new draft version; past attempts keep their snapshots and media paths.
- Publish requires 5–8 complete vocabulary entries, approved playable audio, listening questions/answers, and 2–3 distinct writing prompts tied to lesson targets.
- Topic hide and lesson hide/revoke are soft state transitions with actor/time/reason audit; learner history remains intact.
- TTS converts admin-authored text only. TTS and push/media credentials come from environment configuration.

## Work plan

1. V21 schema for admin topic metadata, stable lesson entries, version links, and audit events; preserve importer behavior for admin-managed topics.
2. Admin topic CRUD, lesson draft CRUD, draft preview, version creation, lifecycle routes, server-side validation and audit records.
3. Admin WAV upload, WAV verification, media storage/serving, audio approval, learner pronunciation audio route, and configurable TTS adapter.
4. Update Compose/env configuration, learner catalog/media behavior, API contract, and README.
5. Run compile/package and diff checks; do not run tests or mutate a database.
