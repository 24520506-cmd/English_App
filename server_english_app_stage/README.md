# English App backend

Java 21, Spring Boot 4.1.2, PostgreSQL, Flyway, and Spring Security are configured. The User API includes registration, authentication/session management, profile/preferences, OTP password recovery, phone contact verification/change, Gmail contact change through Google OAuth, and Google account linking. Admin endpoints and lesson APIs remain separate slices.

Run `mvn test` for unit tests. To also run HTTP and database integration tests, provide a disposable PostgreSQL database with `TEST_DATABASE_URL=jdbc:postgresql://host:port/database`, plus `TEST_DATABASE_USER` and `TEST_DATABASE_PASSWORD` if different from the defaults, then run `mvn test`. Flyway applies migrations to that test database. The integration tests are skipped when `TEST_DATABASE_URL` is absent.

Learner audio is served from a read-only content directory. Admin uploaded and
generated WAV files use a separate writable directory; back it up with the
database so published lesson versions retain their audio.

## Docker, local data, and VPS deployment

The repository includes a multi-stage Java 21 `Dockerfile` and `compose.yaml` for
the API plus PostgreSQL 17. Flyway creates and upgrades the database. Lesson JSON
is stored as `jsonb`; WAV files remain on the mounted filesystem and are streamed
by the API.

The current workspace dataset is in `../English_App/datasets` relative to this
directory. Start the stack with that dataset:

```bash
cd server_english_app_stage
cp .env.example .env
# Set strong POSTGRES_PASSWORD and OTP_HMAC_SECRET values in .env.
docker compose config --quiet
docker compose up --build -d
docker compose logs -f api
```

The example environment file sets `HOST_CONTENT_DATA_DIR=../English_App/datasets`
and Compose mounts it read-only at `/data/lessons`. Admin audio is mounted at
`/data/admin-media` from `HOST_ADMIN_MEDIA_DIR` (default `../admin-media`). Change
these variables if your paths differ. The API imports or refreshes every JSON file
idempotently at startup. Source-relative paths are used as stable keys because
the supplied dataset contains a duplicate `lesson_id` and several schema
variants.

Topic catalog and learner endpoints are:

- `GET /api/v1/topics` (public; returns topic-folder IDs from imported lessons, with labels in display order)
- `GET /api/v1/bands` (public; returns band IDs from imported lessons, with labels in display order)
- `GET /api/v1/lessons?band=...&topic=...`
- `GET /api/v1/me/catalog?band=...&topic=...` (learner bearer; prioritized topics and per-lesson learner status)
- `GET /api/v1/lessons/{content_id}`
- `GET /api/v1/lessons/{content_id}/audio`
- `GET /api/v1/lessons/{content_id}/audio-assets/{asset_id}`
- `GET /api/v1/me/lessons/{content_id}/progress` (learner bearer token; returns both stage flags)
- `PUT /api/v1/me/lessons/{content_id}/progress/{stage_id}` with `{ "completed": true }`; `stage_id` is `stage_1` or `stage_2`
- Learning attempts, vocabulary/listening/writing submissions, history, auth rules, response shapes, and Android integration notes are documented in [`LEARNING_API_CONTRACT.md`](LEARNING_API_CONTRACT.md).
- Personalized catalog filters and response fields are documented in [`CATALOG_API_CONTRACT.md`](CATALOG_API_CONTRACT.md).
- Writing feedback jobs/corrections, review milestones/sessions, and reminder endpoints are covered in the same contract; configure the AI and push gateway variables in `.env` to enable external delivery.
- Admin content routes and payload rules are covered in [`CONTENT_ADMIN_API_CONTRACT.md`](CONTENT_ADMIN_API_CONTRACT.md); access requires an authenticated account with the `admin` role. Configure `CONTENT_ADMIN_MEDIA_DIR` and `HOST_ADMIN_MEDIA_DIR` for admin WAV storage. TTS is optional and uses `TTS_ENDPOINT` plus `TTS_API_KEY`; provider requests ask for JSON input and a WAV response.
- Progress summaries, streak/points, ranking, public names and admin moderation/anomaly routes are covered in [`PROGRESS_API_CONTRACT.md`](PROGRESS_API_CONTRACT.md).

For a VPS, install Docker Engine with the Compose plugin, clone the repository,
download or copy the lesson directory, create `.env` from `.env.example`, then
run `docker compose up --build -d`. Keep PostgreSQL unexposed (the supplied
Compose file does), allow only the API/reverse-proxy ports through the firewall,
and terminate HTTPS through a reverse proxy. Back up the named
`postgres_data` volume, external lesson directory, and writable admin media
directory separately.

To run all tests without installing Maven locally, while the Compose database is
running, create a disposable test database and run Maven on the Compose network:

```bash
docker compose exec db createdb -U english_app english_app_test
docker run --rm --network server_english_app_stage_default \
  -v "$PWD:/workspace" -w /workspace \
  -e TEST_DATABASE_URL=jdbc:postgresql://db:5432/english_app_test \
  -e TEST_DATABASE_USER=english_app \
  -e TEST_DATABASE_PASSWORD="$POSTGRES_PASSWORD" \
  maven:3.9.11-eclipse-temurin-21 mvn -B clean test
```

## Learner onboarding preferences

`GET /api/v1/me/preferences` and `PUT /api/v1/me/preferences` require a learner bearer token. PUT replaces the learner's band and ordered topic selection atomically. Before the first save, GET returns `{"band":null,"topic_ids":[]}`. Use the `id` values from `GET /api/v1/bands` and `GET /api/v1/topics`; the preferences API accepts only active values present in the imported lesson database.

Topic IDs are stable API identifiers; clients should display localized labels separately:

| Topic ID | English label | Vietnamese label |
|---|---|---|
| `daily_life` | Daily Life | Đời sống hằng ngày |
| `education` | Education | Giáo dục |
| `technology` | Technology | Công nghệ |
| `environment` | Environment | Môi trường |
| `finance` | Finance | Tài chính |
| `travel` | Travel | Du lịch |
| `health` | Health | Sức khỏe |
| `work` | Work | Công việc |

## SMS phone OTP

Phone verification uses an approved eSMS brandname/template sent to the saved
phone number. Configure these environment variables before starting the server:

- `OTP_HMAC_SECRET`: at least 32 random bytes, used to protect OTP verification values.
- `ESMS_API_KEY` and `ESMS_SECRET_KEY`: credentials from the eSMS account.
- `ESMS_BRANDNAME`: registered SMS sender name.
- `ESMS_OTP_CONTENT_TEMPLATE`: registered content containing `{code}`.

The API never returns or logs the raw OTP. Without the eSMS credentials, creation
returns `503 OTP_DELIVERY_FAILED` and leaves the phone unverified.

## Gmail email OTP

Email verification uses Gmail SMTP. Set `GMAIL_USERNAME`, a 16-character
`GMAIL_APP_PASSWORD`, and `OTP_HMAC_SECRET` (at least 32 random bytes). The
endpoints create, resend, and verify a six-digit code without returning or
logging the raw value.

## Password recovery

`POST /api/v1/auth/password-reset/challenges` accepts `channel`,
`login_identifier`, and the saved `contact`. It always returns the same `202`
message and an opaque `challenge_id`, whether the account matches or not.
Resend and verify use that challenge ID; successful verification returns a
five-minute, one-use `reset_grant`, which can only call
`POST /api/v1/auth/password-reset/complete`. A successful reset revokes all
sessions. Phone recovery currently uses the configured eSMS sender adapter;
the `zalo` API channel does not configure a Zalo OA integration.

## Contact changes and Google OAuth

Phone changes use `POST /api/v1/me/contact-changes` with `kind: "phone"`,
`new_value`, and `current_password`, then verify the OTP at
`POST /api/v1/me/contact-changes/{change_id}/verify`. Email changes currently
accept Gmail addresses only. Start one with `kind: "email"`; pass its returned
`change_id` and `current_password` to `POST /api/v1/me/google-link/start` to get
the Google authorization URL. Google's verified address must exactly match
the pending candidate. The callback then commits the contact change and
revokes all sessions.

Configure these deployment variables for Google OAuth:

- `GOOGLE_CLIENT_ID` and `GOOGLE_CLIENT_SECRET` from the Google OAuth client.
- `GOOGLE_CALLBACK_URI`, an HTTPS redirect URI registered for that client.
- `GOOGLE_MOBILE_RETURN_URI`, the app link/scheme opened after callback.
- `GOOGLE_PKCE_ENCRYPTION_KEY`, a Base64-encoded random 32-byte AES key for
  encrypting PKCE verifiers stored temporarily in PostgreSQL.

Google OAuth remains unavailable until all variables are set. Do not commit
provider secrets or encryption keys.
