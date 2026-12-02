# Content/Admin API contract

Base path: `/api/v1/admin`. Every route requires a bearer token for an account
with the `admin` role. All other authenticated roles receive `403 FORBIDDEN`.
Lesson bodies use the dataset JSON shape with `topic_id` and `band_id`; the
server fills the display labels and owns `version` and `status`.

| Method and path | Purpose |
|---|---|
| `GET /topics` | List topics, active state, description and order. |
| `POST /topics` | Create `{ "id":"...", "label":"...", "description":"..." }`. |
| `PUT /topics/{topic_id}` | Update supplied `label`, `description`, `active`; omitted values are preserved. Set `active:false` to hide from learner selection. |
| `GET /topics/{topic_id}/events` | Read topic changes, including actor, reason and timestamp. |
| `PUT /topics/order` | Replace order with `{ "topic_ids":["...", ...] }`, containing every topic exactly once. |
| `GET /lessons?status=draft` | List lessons; status filter is optional. |
| `POST /lessons` | Create a lesson draft from a dataset-shaped JSON object. |
| `GET /lessons/{content_id}` | Read draft/published/hidden content and current validation result. |
| `PUT /lessons/{content_id}` | Update a draft. Editing a non-draft creates the next draft version and leaves the prior version intact. |
| `GET /lessons/{content_id}/validation` | Return `{ "valid":bool, "errors":[], "warnings":[] }`. |
| `POST /lessons/{content_id}/publish` | Publish a valid version. Validation failures return `400 CONTENT_VALIDATION_FAILED` with `error.fields[]`. Transcript target coverage is a warning for admin review. |
| `POST /lessons/{content_id}/hide` | Hide a published version; optional body `{ "reason":"..." }`. |
| `POST /lessons/{content_id}/revoke` | Revoke a version with required `{ "reason":"..." }`. Review start/submission/audio and reminder delivery are blocked for that version; learner history and points stay intact. |
| `POST /lessons/{content_id}/audio-assets/{asset_id}/upload` | Multipart form field `file`; WAV only, up to 20 MB. New media requires admin approval. |
| `POST /lessons/{content_id}/audio-assets/{asset_id}/tts` | Generate WAV from `{ "text":"...", "voice":"..." }`; provider config is required. Generated audio also requires admin approval. |
| `GET /lessons/{content_id}/audio-assets/{asset_id}` | Preview any attached asset, including draft media. Response is WAV and `Cache-Control: no-store`. |
| `POST /lessons/{content_id}/audio-assets/{asset_id}/approve` | Mark an attached playable WAV approved by the current admin. |
| `GET /lessons/{content_id}/events` | Read the lesson entry audit events with actor, reason and timestamp. |

Validation enforces the product spec: 5–8 vocabulary items, required Vietnamese
definitions, accepted forms, examples/dialogue/usage scenarios and approved
pronunciation media; approved listening WAV, transcript, comprehension and
fill-blank questions with answers/explanations; and 2–3 writing prompts mapped
to different lesson vocabulary targets. Learner endpoints only expose published
versions. Audio bytes for admin content are stored beneath the writable
`CONTENT_ADMIN_MEDIA_DIR` root and referenced with an internal `@admin/` path.

`TTS_ENDPOINT` must accept a bearer-authenticated JSON POST with
`{ "text":"...", "voice":"...", "format":"wav" }` and return WAV bytes
with `audio/wav`, `audio/x-wav`, or `application/octet-stream` content type.
`TTS_API_KEY` is never returned by the API. If either value is unset, generation
returns `503 TTS_NOT_CONFIGURED`.
