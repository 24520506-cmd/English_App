# Remove Phone Features Implementation Plan

> **For agentic workers:** Execute inline in this session. Complete tasks in order and review each diff before moving on.

**Goal:** Remove active phone contact, verification, recovery, and SMS delivery features while retaining existing Google account linking and Gmail verification.

**Architecture:** Keep the existing email-only learner account flow in Spring services and remove phone-specific branches at controller/service boundaries. Preserve legacy database columns and migration history so deployed phone data is not erased; application code no longer reads or exposes those columns. Google OAuth remains unchanged.

**Tech Stack:** Java 21, Spring Boot, PostgreSQL, Flyway, YAML configuration, Markdown API documentation.

**Spec:** `docs/superpowers/specs/2026-12-04-remove-phone-features-design.md`

## Global Constraints

- Do not delete existing phone values or rewrite historical Flyway migrations.
- Keep Google OAuth for account linking and Gmail contact verification; do not add Google sign-in.
- Keep email OTP password recovery and email verification.
- Preserve phone-number redaction in learner writing feedback because it protects user-submitted text.
- No test or test-suite commands are included in this plan.

---

## File map

- `server_english_app_stage/src/main/java/com/englishapp/server/auth/UserController.java`: registration DTO and phone verification routes.
- `server_english_app_stage/src/main/java/com/englishapp/server/auth/AuthService.java`: user persistence reads, account response, registration validation/insert.
- `server_english_app_stage/src/main/java/com/englishapp/server/auth/PasswordRecoveryService.java`: remove SMS recovery branch and sender dependency.
- `server_english_app_stage/src/main/java/com/englishapp/server/auth/ContactChangeService.java`: email-only contact-change logic; retain Gmail OAuth handoff.
- `server_english_app_stage/src/main/java/com/englishapp/server/auth/PhoneVerificationService.java`, `SmsOtpSender.java`: remove unused service classes after callers are gone.
- `server_english_app_stage/src/main/resources/application.yml`, `.env.example`: remove eSMS settings.
- `server_english_app_stage/README.md`, `docs/user-api-contract.md`, `USER_API_DATABASE.md`, `docs/product-spec.md`: remove active phone feature requirements/configuration and describe email-only recovery/contact changes, while retaining legacy database notes as appropriate.
- `server_english_app_stage/src/main/java/com/englishapp/server/content/WritingFeedbackService.java`: keep its phone masking rules unchanged.
- Existing database migrations and database-level tests: leave unchanged because the legacy schema is retained.

## Task 1: Remove phone from registration and account responses

**Files:**
- Modify: `server_english_app_stage/src/main/java/com/englishapp/server/auth/UserController.java`
- Modify: `server_english_app_stage/src/main/java/com/englishapp/server/auth/AuthService.java`

- [x] Remove `phone` from `RegisterRequest` and call `auth.register(username, password, email)`.
- [x] Remove phone fields from the internal `AuthService.User` record and remove `phone` / `phone_verified_at` from user SELECTs and row mapping.
- [x] Remove phone from the `contacts` account response.
- [x] Change `register` to accept username, password and email only; insert into `app_user` without setting its legacy phone column.
- [x] Remove `normalizePhone` after removing all application callers.
- [x] Review the diff to confirm no account response or registration path reads or writes phone.

## Task 2: Remove phone verification and SMS recovery/contact changes

**Files:**
- Modify: `server_english_app_stage/src/main/java/com/englishapp/server/auth/UserController.java`
- Modify: `server_english_app_stage/src/main/java/com/englishapp/server/auth/PasswordRecoveryService.java`
- Modify: `server_english_app_stage/src/main/java/com/englishapp/server/auth/ContactChangeService.java`
- Delete: `server_english_app_stage/src/main/java/com/englishapp/server/auth/PhoneVerificationService.java`
- Delete: `server_english_app_stage/src/main/java/com/englishapp/server/auth/SmsOtpSender.java`

- [x] Remove `PhoneVerificationService` injection, constructor parameter, and the three `/me/phone-verifications` routes from `UserController`.
- [x] Remove the `SmsOtpSender` dependency and `zalo`/phone branch from `PasswordRecoveryService`; preserve the generic response for unknown or unsupported recovery input and create/deliver a challenge only for a matching Gmail recovery request.
- [x] Remove phone branch and SMS delivery methods from `ContactChangeService`; accept only `kind=email` and keep its `google_oauth` response so Gmail verification continues through the existing `/me/google-link/start` flow.
- [x] Remove the two phone-only service classes once `rg` confirms there are no callers.
- [x] Review the diff to confirm Google account linking and Gmail contact verification code paths are untouched.

## Task 3: Remove eSMS configuration and update contracts

**Files:**
- Modify: `server_english_app_stage/src/main/resources/application.yml`
- Modify: `server_english_app_stage/.env.example`
- Modify: `server_english_app_stage/README.md`
- Modify: `server_english_app_stage/docs/user-api-contract.md`
- Modify: `server_english_app_stage/USER_API_DATABASE.md`
- Modify: `server_english_app_stage/docs/product-spec.md`

- [x] Remove `app.esms` and `ESMS_*` sample settings; preserve OTP HMAC and Gmail SMTP settings.
- [ ] Remove phone verification/recovery/contact-change routes and phone payload fields from the read-only API contract.
- [x] Update README and writable database notes for email-only recovery/contact changes; preserve Google account linking and Gmail verification descriptions.
- [ ] Update the read-only product requirements that actively promise phone OTP, phone verification, or phone contact changes.
- [ ] Review the read-only contract and product-spec references to `zalo`, eSMS and API-U16–U18 for consistency with the remaining code.

## Task 4: Final static review

**Files:** No additional files.

- [x] Search application sources and writable docs for remaining phone OTP, phone contact-change, and eSMS references; distinguish retained PII redaction from active features.
- [x] Confirm Google-link routes and callback remain registered and Gmail contact change still uses the Google OAuth path.
- [x] Run `git diff --check` and review the full diff for accidental database/data deletion.
- [x] Do not run tests; report that tests were not run.
