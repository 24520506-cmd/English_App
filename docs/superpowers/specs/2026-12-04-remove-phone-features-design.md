# Remove Phone Features Design

## Goal

Remove phone as an active account and recovery feature from the backend. Learners use email for password recovery. Google OAuth remains available for linking a Google account to an existing account and for verifying a Gmail address during an email change. Google sign-in is out of scope and is not part of the current backend flow.

## Scope

- Remove the phone field from registration requests, account/profile responses, and contact-change requests.
- Remove phone verification endpoints and their service implementation.
- Remove SMS password recovery; keep email OTP recovery and its generic response behavior.
- Restrict contact changes to email. Preserve Google OAuth verification for Gmail contact changes and the Google account-link flow.
- Remove SMS/eSMS sender code, configuration, sample environment variables, and documentation for phone OTP.
- Update API contracts and README to reflect the email-only contact/recovery flows and retained Google linking.

## Data and migration policy

Do not delete existing phone values or rewrite historical Flyway migrations. Existing phone columns, OTP records, and database routines may remain as legacy schema, but application code will no longer read, expose, or update phone data. No migration should erase learner data as part of this change.

## Behavior after the change

- Registration accepts username, password, and optional email only.
- Account/profile responses omit phone and phone verification state.
- Password-reset challenges accept email recovery only; unsupported phone/SMS channel requests fail validation without sending messages.
- Contact change accepts Gmail only. Gmail candidates continue through the existing Google OAuth callback.
- Google account linking remains available through its current authenticated start endpoint and callback. No Google sign-in endpoint or user-authentication behavior is added.

## Components

- `UserController`, `AuthService`, `PasswordRecoveryService`, and `ContactChangeService` lose phone-specific request/response and service branches.
- Remove `PhoneVerificationService` and `SmsOtpSender` if no remaining code references them.
- Keep `GoogleLinkService` and its callback behavior for both Google account linking and Gmail contact verification.
- Remove eSMS configuration from `application.yml` and `.env.example`.
- Update `USER_API_DATABASE.md`, `docs/user-api-contract.md`, `README.md`, and any phone-specific endpoint or environment notes.

## Compatibility and errors

The phone-related API routes will no longer be registered. Existing clients that call them will receive the framework's not-found response. Unknown `phone` fields in registration or contact-change JSON must not cause phone data to be stored. Email recovery and Google OAuth routes retain their existing contracts.

## Validation

Update focused unit/integration tests to cover email-only registration/recovery/contact changes, absence of phone routes and response fields, and continued Google account linking/Gmail verification. Run the relevant Maven checks and `git diff --check` before completion.

## Out of scope

- Dropping legacy phone columns or deleting already stored phone values.
- Google sign-in.
- Changing the email OTP provider or Google OAuth protocol.
