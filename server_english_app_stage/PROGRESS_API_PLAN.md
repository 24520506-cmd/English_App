# Progress API implementation plan

**Goal:** Implement Progress API reporting, activity points/streaks, rankings, display-name moderation and admin anomaly review.

**Architecture:** Add an immutable, idempotent point ledger and day activity records in Flyway, writing lesson points in the existing lesson completion transaction and review points in the existing milestone transaction. Expose learner summary/ranking/name/report endpoints and admin moderation/anomaly endpoints through focused services/controllers.

**Tech Stack:** Java 21, Spring Boot, PostgreSQL, Flyway, JdbcTemplate, existing `learning_attempt`, `learning_submission`, `review_point_event`, and timezone snapshot tables.

**Spec:** `docs/product-spec.md`, sections 3.0 ONB-03 and 7 (PRG-01–08, PRG-R01–10, AC-PRG-01–10).

## Global constraints

- Point events are unique by completed lesson or review milestone; review points are not subject to the daily lesson cap.
- Lesson completion gives a maximum of 100 awarded lesson points per learner per `Asia/Ho_Chi_Minh` day; preserve zero-award completion events.
- Streak dates use a validated IANA timezone snapshot and UTC offset at event time; default to `Asia/Ho_Chi_Minh` and retain anomalies for admin review.
- Ranking periods use fixed `Asia/Ho_Chi_Minh` boundaries, rank by awarded activity points, share rank on ties and display first-submission listening accuracy separately.
- Public names are moderated and pseudonymous aliases never derive from `user_id`; admin hiding does not delete points or allow user edits to restore visibility.
- Do not run tests or apply migrations to a database in this task; compile/package and inspect diffs only.

## Work plan

1. Add V22 tables/indexes for point ledger, activity days, pseudonymous public names, name reports, blocked terms and completion flags; backfill existing review awards and at-most-once lesson completions.
2. Add a Progress service that atomically awards lesson points from snapshot vocabulary count/band, computes the daily cap, records streak day and completion-time flags; connect it to `LearningService` completion. Add ledger insertion for review milestones and activity-day recording to `ReviewService`.
3. Add learner endpoints for progress summary, ranking period (`all_time`, `week`, `month`), public-name read/update and reporting a displayed name; enforce name validation and 720-hour rename rule.
4. Add admin endpoints for name reports, hide/unhide, blocked-term management and anomaly feeds; protect all with `ROLE_ADMIN`.
5. Document routes/data rules and compile with tests skipped; run `git diff --check`.
