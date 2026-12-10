# Writing Feedback and Review API Plan

**Goal:** Implement asynchronous writing feedback jobs and review milestones, sessions, history, and reminder preferences from `docs/product-spec.md` sections 5–6.

**Architecture:** A forward-only Flyway migration adds durable feedback/review state. Learner ownership derives from bearer auth; feedback/push use configurable provider boundaries. Writing completion creates jobs and milestones atomically and keeps lesson completion independent from AI availability.

**Tech:** Java 21, Spring Boot 4.1.2, PostgreSQL, Flyway, JdbcTemplate, Jackson, Spring scheduling.

**Spec:** `docs/product-spec.md` sections 5–6 and `LEARNING_API_CONTRACT.md`.

## Constraints

- Mask email and phone patterns before AI calls; never send auth/session/profile data.
- Validate AI output schema, prompt IDs, target forms, and field lengths before persistence.
- Max three provider calls per job; max 30 actual calls per learner per UTC day; defer excess until next UTC midnight.
- Review milestones D+1/D+3/D+7 use the learner timezone snapshot at lesson completion and are valid from local midnight inclusive to next midnight exclusive.
- A valid first review in an active window completes its milestone once; outside-window reviews remain history only.
- Reminders at 19:00 and 21:00 use milestone timezone snapshots and idempotent per-device delivery receipts.

## Work plan

1. Add V20 feedback job/version/call ledger and review milestone/session/draft/reminder tables. Hook writing completion to job + milestone creation.
2. Add AI provider boundary, worker, feedback status/retry endpoints, PII masking, strict response validation, quota and one-correction-per-prompt flow.
3. Add review list/start/resume/draft/submit/history APIs against completed attempt snapshots; preserve first lesson listening result and completion.
4. Add reminder preferences, device tokens, scheduled grouped delivery at 19:00/21:00, recheck-before-send, and delivery deduplication.
5. Update API/operations documentation; run a compile check and inspect the final diff without running tests or mutating a live database.
