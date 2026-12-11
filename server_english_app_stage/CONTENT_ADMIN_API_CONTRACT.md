# Content/Admin API contract

Base path: `/api/v1/admin`. Every route requires a bearer token for an account
with the `admin` role. All other authenticated roles receive `403 FORBIDDEN`.
Public-name moderation is available under `/public-names/**`; the previous
`/progress/**` path remains as a deprecated alias during client migration.
Lesson bodies use the dataset JSON shape with `topic_id` and `band_id`; the
Web Admin builds this JSON from form fields. The server resolves display labels,
generates missing `lesson_id`, item/question/prompt IDs and the listening asset
ID, and owns `version` and `status`. Writing targets may be submitted as
`target_item_headword`; the server resolves that to the generated
`target_item_id`. Accepted forms default to the headword when omitted.

| Method and path | Purpose |
|---|---|
| `GET /topics` | List topics, active state, description and order. |
| `POST /topics` | Create `{ "id":"...", "label":"...", "description":"..." }`. |
| `PUT /topics/{topic_id}` | Update supplied `label`, `description`, `active`; omitted values are preserved. Set `active:false` to hide from learner selection. |
| `GET /topics/{topic_id}/events` | Read topic changes, including actor, reason and timestamp. |
| `PUT /topics/order` | Replace order with `{ "topic_ids":["...", ...] }`, containing every topic exactly once. |
| `GET /lessons?status=draft` | List lessons; status filter is optional. |
| `POST /lessons` | Create a lesson draft from a dataset-shaped JSON object. |
| `GET /lessons/{lessonId}` | Read draft/published/hidden content and current validation result. |
| `PUT /lessons/{lessonId}` | Update a draft. Editing a non-draft creates the next draft version and leaves the prior version intact. |
| `GET /lessons/{lessonId}/validation` | Return `{ "valid":bool, "errors":[], "warnings":[] }`. |
| `POST /lessons/{lessonId}/publish` | Publish a valid version. Validation failures return `400 CONTENT_VALIDATION_FAILED` with `error.fields[]`. Transcript target coverage is a warning for admin review. |
| `POST /lessons/{lessonId}/hide` | Hide a published version; optional body `{ "reason":"..." }`. |
| `POST /lessons/{lessonId}/revoke` | Revoke a version with required `{ "reason":"..." }`. New learner writes, attempt audio, review start/draft/submission/audio and reminder delivery are blocked for that version. Learner history and points stay intact. |
| `POST /lessons/{lessonId}/audio-assets/{asset_id}/upload` | Upload the complete WAV as multipart form field `file`, up to 20 MB. The server validates the WAV contents (not the client `Content-Type`), stages it, and returns `202` with an `audio-upload-job` ID; final validation/storage run in the background. |
| `GET /audio-upload-jobs/{job_id}` | Read upload job state (`queued`, `processing`, `succeeded`, `failed`), attempts and processed asset result/error code. |
| `GET /lessons/{lessonId}/audio-assets/{asset_id}` | Preview any attached asset, including draft media. Response is WAV and `Cache-Control: no-store`. |
| `POST /lessons/{lessonId}/audio-assets/{asset_id}/approve` | Mark an attached playable WAV approved by the current admin. |
| `GET /lessons/{lessonId}/events` | Read the lesson entry audit events with actor, reason and timestamp. |

Validation enforces the product spec: 5–8 vocabulary items, required Vietnamese
definitions, accepted forms, examples/dialogue/usage scenarios; listening WAV,
transcript, comprehension and fill-blank questions with answers/explanations;
and 2–3 writing prompts mapped to different lesson vocabulary targets. A
vocabulary pronunciation clip is optional; if supplied, it must be approved.
The listening WAV must be uploaded and approved before publishing. Learner
endpoints only expose published versions. Audio uses the local `CONTENT_ADMIN_MEDIA_DIR` root by default
(`@admin/` paths), or a shared S3-compatible bucket when
`CONTENT_STORAGE_PROVIDER=s3` (`@s3/` paths). Existing dataset WAVs are copied
into S3 by the startup importer, and learner/review audio snapshots are updated
to the shared object key.

The upload request receives the full multipart file and stages it under the
admin media volume. Background workers validate the WAV, store it in local or
S3-compatible media storage, and attach it to the draft asset. At most two jobs
run at once across app instances by default; configure
`AUDIO_UPLOAD_MAX_CONCURRENT` to change this. Transient processing failures
are retried up to three attempts. Poll the job resource, then use the admin
audio-assets preview route to listen; approval remains a separate explicit
step. Job polling requires admin access, which is broader than creator-only
access because every authenticated admin can inspect jobs.

For object storage, configure `CONTENT_S3_BUCKET` and `CONTENT_S3_REGION`. For
R2 or another S3-compatible service, also set `CONTENT_S3_ENDPOINT`, access and
secret keys, and keep path-style addressing enabled when required. The optional
`CONTENT_CDN_BASE_URL` redirects published learner audio to the CDN; configure
the bucket/CDN origin so it can serve these public lesson assets. Admin preview
continues to stream through the authenticated API.
