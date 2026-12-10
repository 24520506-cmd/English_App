# Catalog API contract

`GET /api/v1/me/catalog` requires a learner bearer token. It returns only
published lessons whose topic and band are active, plus the learner's state for
each stable `lesson_id`.

Optional query parameters:

- `band`: an active `band_id` or band label. When omitted, the learner's saved
  active band is used; without a saved selection, all active bands are shown.
- `topic`: a `topic_id` or topic label. When omitted, all active topics remain
  discoverable.

The response contains `lessons`, active `topics` ordered with selected topics
first, active `bands`, `preferred_topic_ids`, and the effective `filters`.
Each lesson includes `learner_status` (`not_started`, `in_progress`, or
`completed`), `attempts_started`, latest activity/completion timestamps, band,
topic, title, objective and audio availability. An open attempt takes
precedence over an older completed attempt in the status field. Progress is
aggregated across content versions sharing the same `lesson_id`.

Preferred topics only change display order. Learners can still discover lessons
under unselected topics and can request a different active band at any time.
The existing `GET /api/v1/lessons` and lesson detail/audio routes also require
a learner bearer token; they return published content without personalized
progress. The `/me/catalog` route adds preferred ordering and learner progress.
