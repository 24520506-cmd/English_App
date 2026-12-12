# Learning API contract

Base path: `/api/v1`. The Android project and Retrofit sources were not present in this workspace, so the existing client declarations could not be inspected. The three existing lesson paths remain unchanged. New `/me/**` endpoints derive the learner from the bearer access token; clients must not send `user_id` to select data or permissions.

## Endpoint matrix

| Method and path | Auth | Purpose and body |
|---|---|---|
| `GET /me/catalog?band={band_id}&topic={topic_id}` | Learner bearer | Published lessons with preferred topics ordered first and per-lesson status across versions; omitted band uses saved active band, while omitted topic keeps all topics discoverable. |
| `GET /lessons?band={band_id}&topic={topic_id}` | Existing policy | Published lessons only; either filter is optional. |
| `GET /lessons/{lessonId}` | Existing policy | Published lesson content; removes listening transcript and answer keys. |
| `GET /lessons/{lessonId}/audio` | Existing policy | Streams the WAV file as `audio/wav`; absent/unavailable file returns `404 LESSON_NOT_FOUND`. |
| `POST /me/lessons/{lessonId}/attempts` | Learner bearer | Starts or resumes the learner's open attempt. Body `{}`; returns `201` with snapshot. |
| `GET /me/lessons/{lessonId}/attempts/{attempt_id}` | Learner bearer | Reopens the learner's own snapshot; another learner's attempt returns 404. |
| `PUT /me/lessons/{lessonId}/attempts/{attempt_id}/vocabulary/{item_id}` | Learner bearer | Body `{ "seen": true }`; item must belong to the snapshot. |
| `PUT /me/lessons/{lessonId}/attempts/{attempt_id}/listening/drafts/{question_id}` | Learner bearer | Body `{ "answer":"..." }`; upserts a listening answer draft without grading. |
| `PUT /me/lessons/{lessonId}/attempts/{attempt_id}/writing/drafts/{prompt_id}` | Learner bearer | Body `{ "text":"..." }`; upserts a writing draft and returns a non-blocking dictionary hint. |
| `POST /me/lessons/{lessonId}/attempts/{attempt_id}/listening/audio-completions` | Learner bearer | Body `{ "audio_asset_id":"...", "played_ms":123000 }`; requires reported playback at least as long as approved asset duration. This is device telemetry, not proof of human listening. |
| `POST /me/lessons/{lessonId}/attempts/{attempt_id}/listening/submissions` | Learner bearer | Body `{ "idempotency_key":"UUID", "answers":[{"question_id":"...","answer":"..."}] }`; backend grades, then reveals transcript/explanations. |
| `POST /me/lessons/{lessonId}/attempts/{attempt_id}/writing/submissions` | Learner bearer | Body `{ "idempotency_key":"UUID", "answers":[{"prompt_id":"...","text":"..."}] }`; validates and completes attempt. |
| `GET /me/learning/history?page=0&size=50` | Learner bearer | Own attempts, newest first, page size max 100. |
| `GET /me/learning/attempts/{attempt_id}/writing-feedback` | Learner bearer | Feedback job status/result plus original and corrected text versions. |
| `POST /me/learning/attempts/{attempt_id}/writing-feedback/{job_id}/retry` | Learner bearer | Create the next idempotent job generation from a terminal failed job; each generation is capped at three provider calls and daily quota still applies. |
| `POST /me/learning/attempts/{attempt_id}/writing-feedback/corrections` | Learner bearer | Body `{ "prompt_id":"...", "text":"..." }`; one corrected version per prompt after initial feedback is ready. |
| `GET /me/reviews` | Learner bearer | Own D+1/D+3/D+7 milestones with upcoming/due_today/completed/expired status; revoked lesson versions are marked `revoked`. |
| `POST /me/reviews/{source_attempt_id}` | Learner bearer | Start or resume a review session using the completed lesson snapshot. |
| `GET /me/reviews/attempts/{review_attempt_id}` | Learner bearer | Review snapshot, sanitized listening questions, selected writing scenario and saved drafts. |
| `GET /me/reviews/attempts/{review_attempt_id}/audio` | Learner bearer | Streams audio referenced by the completed lesson attempt snapshot, including hidden lessons. |
| `PUT /me/reviews/attempts/{review_attempt_id}/drafts/{kind}/{item_id}` | Learner bearer | Body `{ "answer": ... }`; kinds: vocabulary, listening, writing. |
| `POST /me/reviews/attempts/{review_attempt_id}/submissions` | Learner bearer | Idempotent submission requiring vocabulary, listening, audio and a valid sentence. |
| `GET /me/review-history?page=0&size=50` | Learner bearer | Own review sessions and outcomes. |
| `GET /me/review-reminders` / `PUT /me/review-reminders` | Learner bearer | Read/update reminder preference with `{ "enabled": true }`. |
| `PUT /me/review-reminders/devices` / `DELETE /me/review-reminders/devices/{device_key}` | Learner bearer | Register/update or remove an owned device push token. |
| `GET /me/lessons/{lessonId}/progress` | Learner bearer | Existing two-stage legacy API retained for compatibility; not source of truth for attempt flow. |
| `PUT /me/lessons/{lessonId}/progress/{stage_id}` | Learner bearer | Existing legacy API retained for compatibility. |

`POST attempts` resumes an open attempt for the same logical `lesson_id` across published, hidden and superseded versions. The response contains the attempt's actual `content_id`; clients use it for subsequent requests even if it differs from the requested version. When no usable open attempt exists, a new attempt requires a published version, including when replaying a completed lesson. There is no abandon operation. Attempts snapshot lesson JSON and audio. For hidden or superseded content, the owner of an open attempt can still open lesson detail. Use `GET /lessons/{lessonId}/audio-assets/{assetId}?attempt_id=...` for snapshot audio. Requests without `attempt_id` serve only published content.

All vocabulary items must be marked seen before audio completion or listening submission. Listening requires every configured question to have a nonblank answer; audio completion is telemetry and is not required to submit. Answers are compared case-insensitively after trimming whitespace, including `accepted_answers[]`. Wrong answers are valid and do not block writing. Writing requires all prompts; each sentence needs at least three Latin-letter tokens and two distinct tokens, and duplicate normalized sentences in a submission are rejected. Missing required vocabulary does not block writing. Writing completion creates a durable `queued` feedback job and completes the lesson independently from provider availability.

Listening retries with a new key are stored as practice submissions; response fields `submission_number` and `is_practice` identify the first result versus later practice. A repeated key and same answer body replays the stored response; reuse with a different body returns `409 IDEMPOTENCY_KEY_REUSED`. Writing allows one submission per attempt; a further submission returns `409 SUBMISSION_ALREADY_COMPLETED`. A successful writing completion includes base/awarded/capped lesson points and the daily cap reset timestamp.

Writing draft saves and final submitted answers include `dictionary_warning` with `show_warning`, `message`, recognized/total token counts, percentage, the 60% threshold, and a dictionary version. The bundled version is `common-en-v1`; it checks alphabetic tokens against a curated common-word baseline plus lesson headwords and accepted forms. The warning does not block draft saves, valid submissions, lesson completion, or points. It is a heuristic and can flag valid names, specialist terms, slang, or words missing from the bundled list.

## Response and error format

Attempt start returns `attempt_id`, `content_id`, `current_step`, `status`, progress counters/flags, saved listening/writing drafts and a sanitized lesson snapshot. Before listening submission, the snapshot excludes `transcript`, `correct_answer`, `accepted_answers`, and `explanation`. Listening submission returns `submission_number`, `is_practice`, `correct`, `total`, `accuracy`, per-question correctness/expected answer/explanation and transcript. Writing returns each original sentence, detected missing target form, `completed: true`, and feedback status. History includes first and best listening accuracy plus writing feedback status.

Errors follow the existing envelope, for example:

```json
{"error":{"code":"VALIDATION_ERROR","message":"Vui lòng trả lời đầy đủ câu hỏi nghe.","request_id":"..."}}
```

Learning-specific codes: `LESSON_NOT_FOUND`, `VALIDATION_ERROR`, `LESSON_CONTENT_INCOMPLETE` (no approved audio duration), `ATTEMPT_ALREADY_COMPLETED`, `IDEMPOTENCY_KEY_REUSED`, and `SUBMISSION_ALREADY_COMPLETED`. Authentication/session errors are handled by the existing auth filter. Malformed JSON uses the shared `VALIDATION_ERROR` envelope.

## Dataset and Android notes

- Dataset JSON contains 5–8 vocabulary items, listening questions with `correct_answer` and optional `accepted_answers`, transcript, writing prompts, and audio metadata. All checked-in lessons are `draft`; none will appear in learner catalog until published.
- Several checked-in listening assets have `duration_seconds: null` or stale `file_name` values. On startup, the importer now measures the WAV file it will serve and sets that duration on the asset referenced by `listening.audio_asset_id`. The current lesson JSON is still `draft` and some asset review fields are pending, so a product/admin publish decision is still required before learner access.
- Android must add Retrofit requests for attempt start/resume, vocabulary progress, listening/writing draft saves, audio completion, listening submission, writing submission, and history. Persist the returned attempt ID and show saved state only after server acknowledgement. Generate a UUID idempotency key for an intentional submission and reuse it for network retries.
- History is paged. Prior attempt details use `GET /me/lessons/{lessonId}/attempts/{attempt_id}`. The first completion of a logical lesson schedules D+1/D+3/D+7; later attempts can still complete and receive feedback. The legacy `GET/PUT /me/lessons/{lessonId}/progress` stage flags are isolated from attempts and must not drive learner progress, completion, or points.
- The Android project was not found in this workspace, so no Retrofit interface or screen model was modified.

## Writing feedback and review

Writing submission may include `timezone_id` and `utc_offset_seconds`; an invalid or mismatched timezone falls back to the saved timezone, then `Asia/Ho_Chi_Minh`, and is logged as a validation flag. The completion transaction creates a feedback job and creates D+1/D+3/D+7 milestones on the first completion per learner and logical lesson. Reminder preferences only control push delivery. Configure `OPENROUTER_API_KEY` and optionally `OPENROUTER_MODEL` (default `openrouter/free`) in `.env`. The worker sends a strict JSON Schema request to OpenRouter's chat completions API using bearer authentication; the free router selects an available free model that supports the request's structured-output feature. The response contains a `results` array with exactly `prompt_id`, `version`, `grammar_feedback`, `usage_feedback`, `naturalness_feedback`, `missing_target`, and `suggested_sentence`. The backend validates identifiers, target forms and lengths (500 characters per feedback field, 300 for suggestions), masks email/phone patterns before calling OpenRouter, retries up to three calls per job generation, and caps calls at `AI_FEEDBACK_DAILY_LIMIT` (default 30) per learner per UTC day. Terminal failures can be retried as a new generation; each retry request is idempotent. Each changed limit is recorded as a policy version. Quota excess is deferred until next UTC midnight. No provider request is made until configured.

Review submission body: `{ "idempotency_key":"UUID", "vocabulary":[{"item_id":"...","seen":true}] }`. The Android client submits every vocabulary item once with `seen=true` and receives `vocabulary_reviewed`. Older clients can still submit the legacy listening and writing fields together. The first valid submission accepted on a milestone's due date completes it and records a two-point review event; out-of-window reviews remain in history without milestone points. Configure `PUSH_GATEWAY_ENDPOINT` and `PUSH_GATEWAY_API_KEY` to send grouped reminders at 19:00 and 21:00 using milestone timezone snapshots. The gateway receives token, user ID, milestone IDs, count, and window. In-app milestones remain available without push configuration. The Progress API contract covers point totals, streaks, rankings, public names and moderation.

If an admin revokes a lesson version, it is excluded when resuming, and writes and attempt-scoped lesson audio return `410 LESSON_VERSION_REVOKED`. Starting a review or writing to its in-progress review returns 410, review audio returns 404, and reminders for its milestones are excluded. Past submissions, attempt history and awarded points are retained. A learner can start on a published replacement. Expired milestones remain visible in history. There is no snooze or skip endpoint. Old datasets with repeated milestone sets may still contain those sets, but a learner can earn points only once for each milestone day of a logical lesson.

## Migration and test fixture

Flyway migration `V19__learning_attempts_and_submissions.sql` adds immutable attempt snapshots, vocabulary progress, answer drafts, player completion telemetry and idempotent submission records. `LearningApiPostgresIntegrationTest` embeds a minimum published lesson fixture covering vocabulary, listening and writing; no synthetic lesson is inserted into production data.

Springdoc exposes generated OpenAPI at `/v3/api-docs` and Swagger UI at `/swagger-ui/index.html`; learning routes include operation summaries and use the global bearer security scheme.

Run database integration tests against a disposable database:

```bash
TEST_DATABASE_URL=jdbc:postgresql://localhost:5432/english_app_test \
TEST_DATABASE_USER=english_app TEST_DATABASE_PASSWORD=... mvn test
```
