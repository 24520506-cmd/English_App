# Progress API contract

All learner routes require a learner bearer token and derive `user_id` from the
session. Ranking responses expose a random `public_profile_id`, never the account
ID. Admin routes require a bearer token with role `admin`.

## Learner routes

| Method and path | Purpose |
|---|---|
| `GET /api/v1/me/progress` | Return started/completed/in-progress lesson counts, first-listening totals, extra listening submissions, writing/review counts, point totals, daily lesson-cap use, streak and latest active local date. |
| `GET /api/v1/me/ranking?period=week&page=0&size=50` | Return `week`, `month`, or `all_time` ranking, ordered by awarded points; tied scores share a rank. Week/month boundaries are fixed to `Asia/Ho_Chi_Minh`; a user's first-listening accuracy appears separately and does not affect ranking. Page size is 1–100. |
| `GET /api/v1/me/public-name` | Return random stable alias, custom public name if set, moderation visibility and next permitted change time. |
| `PUT /api/v1/me/public-name` | Set or clear `{ "display_name":"..." }`. Names are 2–30 characters after whitespace normalization and cannot include markup, control characters, email, or phone. Initial custom naming is unrestricted; later changes are limited to one per 720 hours. A cooldown returns `429 PUBLIC_NAME_CHANGE_COOLDOWN` and `error.next_change_at`. Admin-hidden names stay hidden after learner edits. |
| `POST /api/v1/me/public-name/reports` | Body `{ "public_profile_id":"...", "reason":"inappropriate|impersonation|personal_information|other", "details":"..." }`; blocks self-reports, returns an existing open report for duplicate submissions, snapshots the displayed name, and allows up to five new reports per hour. |

## Admin routes (`/api/v1/admin/progress`)

| Method and path | Purpose |
|---|---|
| `GET /name-reports?status=open&page=0&size=20` | List name reports and the name as it appeared when reported. `status=all` returns every status. Response includes pagination metadata; page size is 1–100. |
| `POST /name-reports/{report_id}/resolve` | Body `{ "action":"hide|dismiss", "note":"..." }`; hide applies ranking fallback alias and records reviewer/time. |
| `PUT /public-names/{public_profile_id}/visibility` | Body `{ "hidden":true, "reason":"..." }`; explicitly hide or restore a name after review. |
| `GET /anomalies?type=all&limit=100` | List `completion_too_fast` and timezone anomalies with observed values, thresholds and timestamps. `type` accepts `all`, `completion_too_fast`, or `timezone`; limit is 1–500. These are review signals and do not affect points or access. |

## Admin learning attempts (`/api/v1/admin/learning/attempts`)

| Method and path | Purpose |
|---|---|
| `GET /?status=all&page=0&size=20` | List recent learning attempts with username, user ID, lesson, state, elapsed time and any too-fast flag. `status` accepts `all`, `in_progress`, or `completed`; page size is 1–100. |
| `GET /{attempt_id}` | Return the attempt, immutable lesson snapshot, submitted listening/writing answers and grading results, unsent drafts, vocabulary progress, and audio completion. Admin role required. |

## Admin statistics

| Method and path | Purpose |
|---|---|
| `GET /api/v1/admin/statistics/overview?from=YYYY-MM-DD&to=YYYY-MM-DD` | Return learner, lesson, topic, started/completed attempt totals and daily series, plus API request volume, 4xx/5xx counts and average response time. Dates use `Asia/Ho_Chi_Minh`, are optional (default: the latest 30 days), and the range is limited to 90 days. API traffic history starts when migration V27 is deployed. |

Lesson points are awarded once per learner/`lesson_id`: vocabulary count times
the band rate (2/3/4/5 points per item). The `lesson_completed` ledger event
records base, awarded and capped points; awarded lesson points are capped at
100 per learner per Vietnam calendar day. Review milestone awards are limited to one award per learner, logical lesson and milestone day and remain two
points each and do not use the lesson cap. Both event types and valid activity
days are written in the same transaction as the completion. Activity dates
retain the IANA zone and UTC offset accepted at event time. A new or unnamed
learner appears using a cryptographically random `Learner-…` alias.
