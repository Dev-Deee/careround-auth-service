# careround-auth-service

Accounts, login and tokens for CareRound. HTTP 8081 (clients use the gateway on 8080), gRPC 9095 (activation links for
notification-service), DB `careround_auth_db`, Redis for activation tokens.

- Issues RS256 access tokens (15 min) and refresh tokens (7 days). Claims: `sub` (user id), `role`, `grade`,
  `assignedWardId`, `permissions`, `jti`.
- `POST /api/v1/auth/unlock` `{refreshToken, password}` goes back into a locked session of the same person and answers like login.
  Its limits: 30 wrong passwords per person in 15 minutes (`app.unlock.wrong-passwords`, 429 with `Retry-After`), and per address at the gateway.
- A refresh token works once. Redis `careround:session-end:{userId}` ends access tokens early: `off` (switched off) or a second, before which
  they were issued. The gateway and realtime-service read it. With Redis away an access token works until it expires (15 minutes at most).
- **gRPC:** `StaffAccountService.GetStaffAccount` (ward-service: role, ward and whether the account is active, no contact details).
- Admins create staff accounts (`POST /api/v1/auth/admin/create-user`); the new user gets an activation email with a
  link to a set-password page (`GET /api/v1/auth/activate-account?token=…`, form POST to the same path).
- `assignedWardId` is verified with ward-service (`WardExists`) when an account is created.

## Admin: ward reassignment

`assignedWardId` is the JWT ward claim that authorises ward-scoped access (alert replay, realtime subscriptions).

| Endpoint | Permission | |
|---|---|---|
| `PUT /api/v1/auth/admin/users/{userId}/ward` body `{"wardId": "<ward publicId>"}` | `PERM_ASSIGN_WARD` | DOCTOR/NURSE only (else 400). Ward verified with ward-service: unknown 404, unreachable 503. Unknown user 404. Returns `userId, role, email, previousWardId, assignedWardId, note` |
| `POST /api/v1/auth/admin/users/{userId}/deactivate` | ADMIN with `PERM_DEACTIVATE_USER` | Every session ends at once and the person is clocked out. An administrator with rights the caller lacks: 403. 409 `code: STILL_IN_CHARGE` with `wardIds` until charge is handed on; 409 for yourself or someone only invited; ward-service away 503. Returns `{userId, status, sessionsEnded}` |
| `POST /api/v1/auth/admin/users/{userId}/reactivate` | ADMIN with `PERM_DEACTIVATE_USER` | The old password works again. `sessionsEnded: false`: the gateway could not be told; repeat it |
| `POST /api/v1/auth/admin/users/{userId}/password-link` | ADMIN with `PERM_RESET_PASSWORD` | A 30-minute link to choose a new password (event `user.verification_resent` with `purpose: NEW_PASSWORD`). Using it ends the person's other sessions |
| `GET /api/v1/auth/admin/users/ward-problems` | `PERM_ASSIGN_WARD` | DOCTOR/NURSE accounts whose ward is `MISSING` or `UNKNOWN_WARD` (one `WardExists` per distinct ward id). Returns `{total, cap, items[]}`; at most **500** items |

- **Tokens:** access tokens issued before a reassignment keep the old `assignedWardId` until they expire (at most
  15 minutes). The next login or refresh reads the new ward.
- **Audit:** auth-service has no audit table; each change is logged at INFO as
  `AUDIT ward reassignment: userId=… role=… from=<old> to=<new> by=<admin userId>`.
- `userId` is the account id (the JWT `sub`).

## Admin: user list

`GET /api/v1/auth/admin/users?role&status&q&page&size` — any ADMIN (no specific permission). `role`
(`DOCTOR`/`NURSE`/`ADMIN`), `status` (`PENDING_VERIFICATION`/`ACTIVE`/`INACTIVE`/`SUSPENDED`) and `q` are optional;
`q` matches part of the email (case-insensitive) or the start of the phone number. Newest `createdAt` first;
`page` 0-based, `size` 20 (max 100); `{items, page, size, total}`. Items: `id` (internal user id = JWT `sub`, the
id other services store for staff), `publicId`, `email`, `phoneNumber`, `role`, `grade`, `status`,
`assignedWardId`, `permissions`, `createdAt`, `userId` (same as `id`). Names are not here; they live in user-service
(`GET /api/v1/users/directory?ids=`).

Phone numbers are stored as E.164 (`0803…`, `234803…` and `+234 803 …` all become `+234803…`; what cannot be a number is a
400). The country code is `app.phone.default-country-code`. Login, the duplicate check and `q` find a number however it was
stored before.

PRD `GET /admin/staff` → built `GET /api/v1/auth/admin/users` (account side) + user-service directory (names).

## Errors

Every error uses the body `{"status", "error", "message", "timestamp"}`.

- A path no endpoint maps (e.g. a collection root with a trailing slash, or a wrong sub-path) → **404**
  `No endpoint <METHOD> <path>`. A wrong HTTP method on a mapped path → 405, unsupported content type → 415,
  malformed JSON → 400.
- Anything unexpected → 500 with a generic message; the exception is logged at ERROR with its stack trace.

## Environment variables

Copy `.env.example` to `.env` (gitignored, never committed) and fill in real values; plain environment variables work too. Names only:

| Variable | Purpose |
|---|---|
| `DB_USERNAME`, `DB_PASSWORD` | Postgres credentials |
| `JWT_PRIVATE_KEY`, `JWT_PUBLIC_KEY` | RSA key pair (PEM; `\|` may stand for newlines) used to sign/verify tokens |
| `KAFKA_BOOTSTRAP_SERVERS` | Kafka (outbox events such as `user.registered`) |
| `NOTIFICATION_GRPC_KEY` | Proves that notification-service is calling (activation links, one-time codes, family contacts). Random, 32+ characters, the same in auth-, patient- and notification-service; the service does not start without it. When upgrading, start notification-service first: calls without the key are refused and those activation links have to be issued again |
| `SEED_ADMIN_EMAIL`, `SEED_ADMIN_PHONE`, `SEED_ADMIN_PASSWORD` | the super-admin created on first start |
| `ACTIVATION_BASE_URL` | base of the activation link in emails. Default `http://localhost:8081/api/v1/auth/activate-account`. Set it to the **gateway**, `http://localhost:8080/api/v1/auth/activate-account`, so users open the page through the single entry point (the page's form posts back to the same path) |
| `AUTH_GRPC_BIND_ADDRESS` | address the gRPC server (9095) listens on; default `127.0.0.1`, this machine only. The calls carry no login: never publish the port |

## Postman

`postman/CareRound-AuthAdmin.*`: ward reassignment and ward-problems (see `postman/README.md`).

## Run

```bash
./mvnw clean package -DskipTests && java -XX:+ExitOnOutOfMemoryError -jar target/careround-auth-service-0.0.1-SNAPSHOT.jar
```

The whole system in containers: `careround-api-gateway/infra/up.sh`. After an `OutOfMemoryError` the service exits; its container is then started again.

**Database schema.** Flyway owns it (`src/main/resources/db/migration`); Hibernate only checks that it fits and the service does not start if it does not.
Change it with a new `V<n>__<what>.sql`, never by editing one that has run. A database from before Flyway is taken over as version 1 at the first start. Missing columns are no longer added by themselves: first run the last
version without Flyway once (`git log` before phase 12), with the manual SQL this README names, then this one.
If the service runs as a user who may not alter tables, set `DB_MIGRATION_USERNAME` and `DB_MIGRATION_PASSWORD` to the owner. Before the first start on an
empty database the owner has to run `ALTER DEFAULT PRIVILEGES GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO <service user>`.

