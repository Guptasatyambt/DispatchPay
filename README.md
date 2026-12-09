# DispatchPay backend

Spring Boot 4 / Java 21 modular monolith (Step 1 of the development plan).

## Run locally

```sh
cp .env.example .env          # set DB_PASSWORD, DB_PASSWORD_dev, STORAGE_ACCESS_KEY, STORAGE_SECRET_KEY
docker compose up -d          # PostgreSQL 17 + MinIO (S3-compatible object storage)
./gradlew bootRun             # dev profile is the default; reads .env
```

Probes: `GET /actuator/health/liveness`, `GET /actuator/health/readiness` (readiness includes the database and the storage bucket). The `dev` profile creates the bucket (`dispatchpay-dev`) when it is missing; the MinIO console is at http://localhost:9001.

## API docs (springdoc)

With the `dev` profile, Swagger UI is at http://localhost:8080/swagger-ui.html. Pick a module (M01–M08, or **All modules**) in the definition selector. To call business-scoped endpoints, click **Authorize** and paste an access token, then fill in `X-Business-Id`. The raw OpenAPI JSON is served at `/v3/api-docs/{group}` (`all`, `m01-iam`, `m02-audit`, `m03-masters`, `m04-imports`, `m05-stock`, `m06-orders`, `m07-dispatch`, `m08-receivables`). M00's conventions are in the API description. Other profiles serve docs only with `API_DOCS_ENABLED=true`. `OpenApiDocsIT` also writes each group to `build/openapi/<group>.json`.

## Tests

```sh
./gradlew test                # needs Docker (Testcontainers starts PostgreSQL)
```

## Profiles and secrets

| Profile   | Purpose                                   | Configuration source                         |
|-----------|-------------------------------------------|----------------------------------------------|
| `dev`     | Local development (default)               | `.env` (git-ignored) + `application-dev.yml` |
| `staging` | Shared environment                        | Environment variables only: `DB_URL`, `DB_USERNAME`, `DB_PASSWORD`, `JWT_SECRET`, `OTP_PEPPER`, `INVITATION_TOKEN_SECRET`, `INVITATION_LINK_BASE_URL`, `MAIL_HOST`, `MAIL_USERNAME`, `MAIL_PASSWORD`, `STORAGE_ENDPOINT`, `STORAGE_BUCKET`, `STORAGE_ACCESS_KEY`, `STORAGE_SECRET_KEY` (optional `MAIL_PORT`, `EMAIL_FROM`, `STORAGE_REGION`, `STORAGE_PUBLIC_ENDPOINT`); probes on `MANAGEMENT_PORT` (8081). The bucket must already exist |
| `test`    | Automated tests                           | Testcontainers (PostgreSQL, MinIO)           |

## Authentication (M01.S01–S03)

Sign-up and sign-in are one flow: a code sent to the email. Email is the account identity.

| Endpoint | Purpose |
|---|---|
| `POST /v1/auth/otp/request` `{email, deviceId?}` | Emails a sign-in code. Always `202` with a generic body for any valid email; `429` + `Retry-After` when limited |
| `POST /v1/auth/otp/verify` `{email, code, deviceId?, deviceName?}` | Creates the account on first sign-in (sign-up), opens a device session, returns tokens |
| `POST /v1/auth/token/refresh` `{refreshToken}` | Rotates the refresh token; reusing an old one revokes the session |
| `POST /v1/sessions/revoke` `{scope, sessionId?}` | Authenticated sign-out: `CURRENT` (this device), `SESSION` + `sessionId` (one of your devices; others' are `404`), or `ALL`. Returns `revokedSessionIds`; repeating is a no-op |

- Access token: HS256 JWT, 15 min, claims `sub` (user id) and `sid` (session id) only — no permissions.
- Every authenticated request checks the token's session in the database, so revoked or expired sessions and disabled accounts get `401` immediately, not after the token expires.
- Refresh token: opaque 256-bit value, stored as SHA-256, single use, 30-day idle / 90-day absolute session lifetime.
- Email: trimmed and lower-cased (one account per mailbox); dots and `+tags` are kept as typed.
- OTP: 6 digits, 5 min, 5 attempts, 30 s resend cooldown, stored as HMAC with `OTP_PEPPER`.
- Limits (fixed windows in PostgreSQL): 3 / 15 min and 10 / day per email, 10 / h per device, 30 / h per IP for requests; 60 / h per IP for verify and refresh.
- Delivery: `EMAIL_DELIVERY=smtp` (default) sends through `MAIL_HOST`/`MAIL_PORT`/`MAIL_USERNAME`/`MAIL_PASSWORD` from `EMAIL_FROM`; the `dev` profile defaults to `log`, which prints emails to the console. Other profiles fail to start without SMTP.
- SMS codes: `OtpService` can still send and check codes for an Indian mobile through `OtpSender` (the `dev` profile prints them), but no endpoint uses it; it is kept for verifying profile mobiles later.
- Accounts created before email sign-in (mobile only) have no email and cannot sign in.
- Behind a proxy, set `server.forward-headers-strategy` so IP limits see the real client address.

## Profile mobile

| Endpoint | Purpose |
|---|---|
| `PUT /v1/iam/me/mobile` `{mobile}` | Sets or changes the caller's mobile (Indian, stored as E.164). Not verified, not unique. Returns the same body as `GET /v1/iam/me` |

- A mobile is required after sign-up: until one is added, every business-scoped endpoint, `POST /v1/businesses` and `POST /v1/iam/invitations/accept` answer `403 PROFILE_INCOMPLETE`. `/me`, profile update, refresh and sign-out keep working.

## Businesses (M01.S04)

| Endpoint | Purpose |
|---|---|
| `POST /v1/businesses` `{name, timezone?}` + `Idempotency-Key` | Any signed-in user registers a business and becomes its owner. `timezone` is an IANA zone (default `Asia/Kolkata`). Returns `201` with the business id, owner `membershipId` and `role: OWNER`; a retry with the same key replays it |

- Ownership is a single required `business.owner_membership_id`, so a business has exactly one owner by construction: no ownerless state, no second owner. Transfer (M01.S13–S14) changes that one column.
- Database-enforced: the owner must be a membership of the same business (deferred composite FK), one membership owns at most one business, and an active business's owner membership must be `ACTIVE` (deferred constraint trigger). Business and owner membership are inserted in one transaction.
- Memberships (`business_membership`) are unique per user and business and carry no role; whether a membership is the owner comes from the business row.

## Current access (M01.S05)

| Endpoint | Purpose |
|---|---|
| `GET /v1/iam/me` | The caller's `userId`, `email`, `mobile` (null until added), `profileComplete` and `memberships[]` (`membershipId`, `businessId`, `businessName`, `timezone`, `role` `OWNER`/`WORKER`, `status`), sorted by business name. Suspended memberships are listed so the app can show them; no business needs to be selected |
| `GET /v1/iam/permissions` + `X-Business-Id` | Effective access in the selected business: `role`, sorted `permissions[]` and `godownScope {all, godownIds}` |

- **Tenant selection**: business-scoped endpoints take the business in the `X-Business-Id` header. Declare a `BusinessAccess` controller parameter to resolve it; use `access.require(Permission.X)` / `access.requireOwner()` and `access.requireGodown(id)` (or `access.godownScope().includes(id)`).
- Missing header → `422 BUSINESS_NOT_SELECTED`; malformed → `422 VALIDATION_FAILED`; a business the caller does not belong to (or that does not exist) → the same `404 NOT_FOUND`; suspended membership → `403 MEMBERSHIP_SUSPENDED` (other businesses stay accessible).
- Access is read from the database on every request, never from the token, so revoked grants and suspensions apply to the next request.
- The owner holds the whole `Permission` catalog and every godown. Workers are default-deny: exactly the rows in `membership_permission` (written by M01.S09; codes unknown to the application are ignored). A worker's godown scope is exactly the rows in `membership_godown` (M01.S10). Managing people, grants and ownership is owner-only and not in the grantable catalog.

## Invitations (M01.S06–S07)

| Endpoint | Purpose |
|---|---|
| `POST /v1/iam/invitations` `{email}` + `X-Business-Id` + `Idempotency-Key` | Owner only. Invites an email and emails the invite link to it; returns `201` with the invitation `id`, normalized `email`, `status: PENDING`, `createdAt`, `expiresAt` and the same `inviteLink`, so the owner can also share it directly |
| `POST /v1/iam/invitations/accept` `{token}` + `Idempotency-Key` | `token` is the invite link from the email or just its token. The signed-in user whose email was invited (with a mobile on their profile) joins as an `ACTIVE` worker with no permissions; returns `201` with `membershipId`, `businessId`, `businessName`, `role: WORKER` |

- Link: `<INVITATION_LINK_BASE_URL>/<token>`, sent by email after the invitation commits (a delivery failure is logged; invite again to resend). A replay of the create request sends nothing but returns the same `inviteLink`, which is rebuilt from the id and never stored (not even in the idempotency record). The token is 256-bit, URL-safe and derived as HMAC-SHA256 of the invitation id with `INVITATION_TOKEN_SECRET`; the database keeps only its SHA-256. Rotating the secret invalidates every open link.
- The invitation is bound to the invited email: a forwarded link is useless to anyone signed in with another email.
- Validity: `dispatchpay.invitation.ttl` (7 days). Invitations still pending for a mobile when email sign-in arrived were closed as `SUPERSEDED`.
- Re-inviting an email supersedes its pending invitation, so only the newest token works (one pending invitation per business and email, enforced by a partial unique index). Invitations for one business serialize on the business row, which also re-checks ownership.
- Invite errors: worker → `403 ACCESS_DENIED`; email already a member (including the owner) → `409 ALREADY_MEMBER`.
- Accept errors: no mobile on the profile → `403 PROFILE_INCOMPLETE`; unknown token, or a token for another email → `404 NOT_FOUND` (indistinguishable); already accepted → `409 INVITATION_ALREADY_USED`; replaced → `410 INVITATION_SUPERSEDED`; expired → `410 INVITATION_EXPIRED`. A retry with the same `Idempotency-Key` replays the original `201`; acceptances of one token serialize on the invitation row.

## Workers (M01.S08)

| Endpoint | Purpose |
|---|---|
| `GET /v1/iam/workers?page=&size=` + `X-Business-Id` | Owner only. Paginated non-owner memberships: `membershipId`, `email`, `mobile`, `status`, `joinedAt`, oldest first |
| `GET /v1/iam/workers/{membershipId}` + `X-Business-Id` | Owner only. The same plus `permissions[]` and `godownScope` |

- Only membership facts and the worker's email and (unverified) profile mobile are exposed: never the user id, other businesses, sessions or devices.
- A membership id from another business, the owner's own membership, an unknown or malformed id all return the same `404 NOT_FOUND`. Workers get `403 ACCESS_DENIED`.

## Worker access changes (M01.S09–S12)

| Endpoint | Purpose |
|---|---|
| `PUT /v1/iam/workers/{id}/permissions` `{permissions[], version}` + `X-Business-Id` + `Idempotency-Key` | Owner only. Replaces the worker's grants with exactly `permissions` (catalog codes only; anything else → `422`). Returns the worker detail with the new `version` |
| `PUT /v1/iam/workers/{id}/godowns` `{godownIds[], version}` + `X-Business-Id` + `Idempotency-Key` | Owner only. Replaces the worker's godown scope with exactly `godownIds`. Any id that is not a godown of this business (another tenant's or unknown, reported alike) → `422` and nothing changes; the database also refuses cross-tenant scope rows |
| `POST /v1/iam/workers/{id}/suspend` + `X-Business-Id` | Owner only. Suspends the membership in this business; repeating is a no-op. Returns the worker detail |
| `POST /v1/iam/workers/{id}/reactivate` `{permissions[], version}` + `X-Business-Id` + `Idempotency-Key` | Owner only. Reactivates a suspended worker with exactly the listed (reviewed) grants: grants held before suspension are kept only if listed again. Not suspended → `409 CONFLICT` |

- **Authorization version**: the membership's `version` (shown in the worker detail) increases with every access change, including suspension. A permission change sent with an older `version` → `409 VERSION_CONFLICT`; concurrent changes serialize on the business row and the owner is re-checked under that lock.
- Access is evaluated from the database on every request (there is no permission cache), so a revoked permission or a suspension blocks the worker's next request, even with an access token issued earlier.
- Suspension affects only this business: the user's account, sessions and other memberships are untouched. A suspended worker gets `403 MEMBERSHIP_SUSPENDED` here, including when confirming anything prepared before suspension.
- **Godown scope**: a worker may act only in the godowns assigned to them, whatever action permissions they hold. Operations on a godown call `access.requireGodown(id)` → `403 ACCESS_DENIED` outside scope.
- Every change is audited with its before/after (see below).

## Godowns (M03.S01)

| Endpoint | Purpose |
|---|---|
| `GET /v1/godowns?page=&size=` + `X-Business-Id` | Godowns in the caller's scope (owner: all; worker: assigned ones), by name: `id`, `name`, `createdAt`, `updatedAt`, `version` |
| `POST /v1/godowns` `{name}` + `X-Business-Id` + `Idempotency-Key` | Requires `GODOWN_MANAGE`. Returns `201` |
| `PATCH /v1/godowns/{id}` `{name, version}` + `X-Business-Id` + `Idempotency-Key` | Requires `GODOWN_MANAGE` and the godown in scope. Older `version` → `409 VERSION_CONFLICT` |

- Names are unique per business, ignoring case (`409 CONFLICT`).
- A godown of another business, an unknown or malformed id → `404 NOT_FOUND`; one of this business outside a worker's scope → `403 ACCESS_DENIED`.
- Godowns are referenced through `(business_id, id)` composite keys, so other tables cannot point at another tenant's godown.

## Products (M03.S02–S04)

| Endpoint | Purpose |
|---|---|
| `GET /v1/products?q=&includeInactive=&page=&size=` + `X-Business-Id` | Requires `PRODUCT_READ`. Search by SKU, name or approved alias (case-insensitive, contains; wildcards are literal). Exact matches first, then by name. Each item: `id`, `sku`, `name`, `baseUnit`, `status`, `brand`, `packSize`, `price`, `matchedAliases[]`. Inactive products only with `includeInactive=true` |
| `GET /v1/products/{id}` + `X-Business-Id` | Requires `PRODUCT_READ`. Any product of the business, active or not, with `aliases[]`, `conversions[]` and `version` |
| `POST /v1/products` `{sku, name, baseUnit, brand?, packSize?, price?}` + `X-Business-Id` + `Idempotency-Key` | Requires `PRODUCT_MANAGE`. Created `ACTIVE`. `201` |
| `PATCH /v1/products/{id}` `{sku?, name?, status?, brand?, packSize?, price?, version}` + `X-Business-Id` + `Idempotency-Key` | Requires `PRODUCT_MANAGE`. Omitted fields stay; `null` clears `brand`, `packSize` or `price`; unknown fields → `422`. `status` is `ACTIVE`/`INACTIVE`. Older `version` → `409 VERSION_CONFLICT`; an edit that changes nothing keeps the version |
| `POST /v1/products/{id}/aliases` `{alias}` + `X-Business-Id` + `Idempotency-Key` | Requires `PRODUCT_MANAGE`. Adds an alias approved by the caller. `201` |
| `PUT /v1/products/{id}/unit-conversions` `{conversions: [{unit, factor}], version}` + `X-Business-Id` + `Idempotency-Key` | Requires `PRODUCT_MANAGE`. Replaces all conversions; `factor` = base units in one `unit` (e.g. `BOX` = 12 for a `PCS` product) |

- **SKU**: 1–64 of `[A-Za-z0-9._/-]`, unique per business ignoring case (`409 CONFLICT`); another business may use the same SKU.
- **Brand** (≤ 120 chars) and **pack size** (≤ 60 chars, free text such as `500 g` or `Pack of 6`) are optional and help tell similar products apart. **Price** is optional: the selling price of one base unit in integer paise (`2800` = ₹28.00), 0 to 10¹²; decimals → `422`.
- **Units**: `PCS`, `PAIR`, `DOZEN`, `G`, `KG`, `QUINTAL`, `TONNE`, `ML`, `L`, `M`, `BOX`, `CARTON`, `PACK`, `BAG`, `BUNDLE`, `ROLL`, `BOTTLE`, `CAN`, `SET` (case-insensitive on input). Anything else → `422`.
- **Stable history**: products are never deleted (deactivate instead) and the base unit never changes (`422`; the database enforces both). Documents should still copy the SKU, name and unit they used.
- **Aliases**: matched after lower-casing and collapsing whitespace. Unique per product (`409`), but the same alias may be approved for several products, and search then returns every one of them as a candidate — nothing picks one silently.
- **Conversions** are rejected (`422`, nothing changes) when: the unit is the base unit; the factor is not positive; it has more than 6 decimals or 13 integer digits; a unit is listed twice; or both units are standard units of one dimension and the factor contradicts the fixed ratio (a `KG` product's `G` is `0.001`, a `PCS` product's `DOZEN` is `12`, a `DOZEN` product's `PCS` is `0.083333`). Packaging units take any valid factor. Factors are `NUMERIC(19,6)` and returned without trailing zeros.
- Products, aliases and conversions are tenant-scoped through composite keys; another business's product → `404`.

## Customers (M03.S05–S07)

| Endpoint | Purpose |
|---|---|
| `GET /v1/customers?q=&page=&size=` + `X-Business-Id` | Requires `CUSTOMER_READ`. Search by username, name, phone or approved alias (case- and spacing-insensitive, contains). Exact username, name or alias matches first, then by name. Each item: `id`, `username`, `name`, `contactPerson`, `phone`, `matchedAliases[]` |
| `GET /v1/customers/{id}` + `X-Business-Id` | Requires `CUSTOMER_READ`. Contacts, `credit`, `aliases[]`, `createdByMembershipId`, `updatedByMembershipId`, timestamps and `version` |
| `POST /v1/customers` `{username, name, contactPerson?, phone?, address?, paymentTermsDays?, creditLimit?, openingBalance?: {amount, asOfDate}}` + `X-Business-Id` + `Idempotency-Key` | Requires `CUSTOMER_MANAGE`. `201`. `openingBalance` is the customer's previous balance (paise, as of a date; needs `INVOICE_MANAGE`, see M08) |
| `PATCH /v1/customers/{id}` `{…, version}` + `X-Business-Id` + `Idempotency-Key` | Requires `CUSTOMER_MANAGE`. Omitted fields stay; `null` clears any field except `username` and `name`; unknown fields → `422`. Older `version` → `409 VERSION_CONFLICT` |
| `POST /v1/customers/{id}/aliases` `{alias}` + `X-Business-Id` + `Idempotency-Key` | Requires `CUSTOMER_MANAGE`. Adds an alias explicitly approved by the caller. `201` |

- **Username**: required, 3–40 of `[A-Za-z0-9._-]` starting with a letter or digit, stored lower-case. Unique within the business ignoring case (`409 CONFLICT`, also enforced by the database); another business may use the same username. It can be changed but not cleared. Customers created before it existed were given `c-` + their id.
- **Receivables fields**: `credit {paymentTermsDays, creditLimit}` is returned only to holders of `CUSTOMER_RECEIVABLES_READ` (otherwise `credit` is `null`), and setting either field needs that permission too (`403`). `paymentTermsDays` is 0–365 (0 = cash); `creditLimit` is in paise, `null` = no limit set. The detail also shows `openingBalance {amount, asOfDate}` to the same holders.
- **Attribution**: every customer records the member who created it and who last changed it; each change is also audited with its diff.
- **Never merged**: names (unlike usernames) are not unique; similar or identical names stay separate customers and no alias is created automatically. An alias is unique per customer (`409`) but may be approved for several customers; search then returns every plausible match.
- `phone` is 6–20 digits with an optional leading `+`, spaces or `-`. Another business's customer → `404`; search never returns another tenant's customers.

## Imports (M04.S01–S04)

| Endpoint | Purpose |
|---|---|
| `POST /v1/imports` `{type, fileName, sizeBytes}` + `X-Business-Id` + `Idempotency-Key` | Registers an import (`PRODUCTS`, `CUSTOMERS`, `OPENING_STOCK` or `INVOICES`) and returns `201` with `status: AWAITING_UPLOAD` and `upload {url, method: PUT, headers, expiresAt}` |
| `PUT <upload.url>` (to object storage, not the API) | Upload the file with exactly the returned `headers` (`content-type: text/csv`, `content-length`). The URL lives 15 min and accepts only the declared size |
| `POST /v1/imports/{id}/validate` + `Idempotency-Key` | `202`, `status: VALIDATING`. A worker parses the file into staged rows; nothing else changes. Not uploaded yet → `409 FILE_NOT_UPLOADED` |
| `GET /v1/imports/{id}?page=&size=&errorsOnly=` | Status, `totalRows`, `errorRows`, `failure {code, message}`, `commitAvailable`, and a page of `rows[] {rowNumber, values, errors[], resourceId}` |
| `POST /v1/imports/{id}/commit` + `Idempotency-Key` | `202`, `status: COMMITTING`. Only a `VALIDATED` import (zero row errors); otherwise `409 CONFLICT`. Opening stock rows post `OPENING` movements to the stock ledger (M05) |
| `GET /v1/imports/{id}/errors` | `{url, fileName, expiresAt}`: a 5-minute download link for a CSV of the rows with errors. No row errors → `409` |

- **Lifecycle**: `AWAITING_UPLOAD → VALIDATING → VALIDATED | INVALID`, then `VALIDATED → COMMITTING → COMMITTED | FAILED`. `INVALID`, `COMMITTED` and `FAILED` are final: to retry, fix the file and create a new import.
- **Access**: every endpoint needs `IMPORT_MANAGE` plus the type's permission — `PRODUCT_MANAGE`, `CUSTOMER_MANAGE`, `STOCK_INWARD` or `INVOICE_MANAGE` (`403` otherwise). Customer `paymentTermsDays`/`creditLimit` also need `CUSTOMER_RECEIVABLES_READ`, and an opening balance `INVOICE_MANAGE`; opening-stock godowns must be in the member's scope. Another business's import → `404`.
- **Files**: CSV only — a `.csv` name without path separators, `text/csv`, UTF-8 (a BOM is fine), at most 2 MB and 5,000 data rows (`dispatchpay.imports.*`). The first row names the columns (any order, case-insensitive); unknown, duplicate or missing required columns reject the file. Blank rows are skipped; row numbers count the header as row 1, as in a spreadsheet.
- **Columns** (`*` required). Money is integer paise; lists are `|`-separated.
  - `PRODUCTS`: `sku*, name*, baseUnit*, brand, packSize, price, aliases, conversions` — e.g. `SOAP-01,Lux Soap,PCS,Lux,100 g,2800,lux|lux sabun,BOX=12|CARTON=144`
  - `CUSTOMERS`: `username*, name*, contactPerson, phone, address, paymentTermsDays, creditLimit, aliases`, `openingBalance` (paise) with `openingBalanceAsOf` (both or neither)
  - `OPENING_STOCK`: `sku*, godown*, quantity*, unit` — godown by name; `unit` defaults to the base unit and otherwise needs a conversion; one row per product and godown, and only for pairs with no stock movement yet (`STOCK_EXISTS`)
  - `INVOICES` (M08): `customer*` (username), `number*, invoiceDate*, dueDate, goodsAmount*, discountAmount, taxAmount, otherCharges, note` — amounts in paise; total = goods − discount + tax + other; `dueDate` defaults to the invoice date plus the customer's payment terms. A number that exists (ignoring case) → `ALREADY_EXISTS`, so re-importing a file adds nothing; a date on or before the customer's opening balance → `COVERED_BY_OPENING_BALANCE`. Also startable with `POST /v1/invoice-imports {fileName, sizeBytes}`
- **Create only**: an existing SKU or username, or one repeated in the file, is a row error. Values follow exactly the same rules as the API.
- **Errors**: file problems end validation with `failure.code` `FILE_MISSING`, `FILE_TOO_LARGE`, `FILE_NOT_CSV`, `FILE_ENCODING`, `HEADER_INVALID`, `NO_ROWS` or `TOO_MANY_ROWS`. Row problems give `failure.code: ROW_ERRORS` and per-row `errors[] {column, code, message}` with stable codes (`REQUIRED`, `TOO_LONG`, `INVALID_FORMAT`, `INVALID_NUMBER`, `OUT_OF_RANGE`, `INVALID_UNIT`, `INVALID_CONVERSION`, `DUPLICATE_ALIAS`, `DUPLICATE_IN_FILE`, `ALREADY_EXISTS`, `PERMISSION_REQUIRED`, `UNKNOWN_PRODUCT`, `PRODUCT_INACTIVE`, `UNKNOWN_GODOWN`, `GODOWN_NOT_IN_SCOPE`, `UNIT_NOT_CONVERTIBLE`, `STOCK_EXISTS`, `COLUMN_COUNT`).
- **Commit is all-or-nothing**: the worker re-checks every staged row against current data and the committing member's current access, then creates all of them in one transaction. If anything no longer passes (e.g. a SKU created meanwhile) nothing is written: `FAILED` with `COMMIT_CONFLICT` and the offending rows' errors. Lost access → `ACCESS_REVOKED`. Each committed row records the id it created; retries cannot duplicate.
- **Workers**: the import's status is the job. Workers claim it with a lease (`FOR UPDATE SKIP LOCKED`), read the file outside any transaction and finish in one transaction only while still holding the lease. A crashed worker's step is taken over when its lease (5 min) expires; a step failing `max-attempts` (5) times ends as `PROCESSING_FAILED`.
- **Storage**: the bucket is private. The source file is `imports/{businessId}/{importId}/source.csv`; the error report is written next to it on first download. Its cells starting with `= + - @`, tab or CR get a leading `'` so spreadsheets never evaluate them.
- **Audit**: `import.create`, `import.validate`, `import.commit` (the member), `import.validation.finish`, `import.commit.finish` (system, with the member as initiator). Imported products and customers are audited as `product.create`/`customer.create` with `source: IMPORT`, actor `SYSTEM` and the committing member as initiator; that member is also their creator and the approver of their aliases. Opening stock rows are audited per movement as `stock.opening` (resource `stock_movement`) the same way.

## Stock (M05.S01–S05)

| Endpoint | Purpose |
|---|---|
| `GET /v1/stock/balances?godownId=&productId=&nonZero=&page=&size=` | `STOCK_READ`. Balances of every product and godown pair that has had a movement (zero included unless `nonZero=true`), ordered by godown name then SKU: `{godownId, godownName, productId, sku, productName, baseUnit, productStatus, quantity, updatedAt}` |
| `GET /v1/stock/movements?godownId=&productId=&type=&from=&to=&cursor=&size=` | `STOCK_READ`. Ledger history, newest first, `{items, nextCursor}`; pass `nextCursor` back as `cursor` (`null` on the last page). `from` inclusive, `to` exclusive (ISO-8601 instants) |
| `POST /v1/stock/inwards` `{godownId, source, reference, note, lines[{productId, quantity, unit}]}` + `Idempotency-Key` | `STOCK_INWARD`. `201` with the stock document and its lines (`movementId`, entered `quantity`/`unit`/`unitFactor`, `baseQuantity`, `balanceAfter`). `source` is `INWARD` (default) or `OPENING` |
| `POST /v1/stock/adjustments` `{godownId, reason, note, lines[{productId, quantity, unit}]}` + `Idempotency-Key` | `STOCK_ADJUST`. Signed quantities; `reason` is `DAMAGE`, `LOSS`, `THEFT`, `EXPIRY`, `COUNT_CORRECTION` or `OTHER` (`OTHER` needs a `note`) |

- **Ledger**: `stock_movement` is append-only (updates/deletes are refused by trigger). Each movement records the signed base-unit `quantity`, what was entered (quantity, unit and the factor at that moment), `balanceAfter`, its source (`STOCK_DOCUMENT` line, `IMPORT` row, or a `DISPATCH`, `DISPATCH_REVERSAL` or `SALES_RETURN` line from M07; unique so a source line posts once), the actor (`USER` member or `SYSTEM`) and initiator. `stock_balance` is the projection, updated in the same transaction.
- **Documents**: one request is one godown and 1–100 lines, each product at most once; all lines post or none do. Units: the base unit (default) or any unit the product has a conversion for; a quantity whose base-unit value needs more than 6 decimals or 13 integer digits is refused, never rounded. Inward stock needs an active product (`422 PRODUCT_INACTIVE`); adjustments may move inactive products so leftovers can be written off. Times are server UTC instants (no backdating).
- **Invariants**: no balance ever goes below zero, for any member including the owner (`409 INSUFFICIENT_STOCK`). `OPENING` is only accepted for a product and godown with no movement yet (`409 OPENING_STOCK_EXISTS`). The ledger locks every touched balance in one global (godown, product) order before checking, so concurrent postings serialize per key and cannot deadlock.
- **Scope**: workers act on and see only their godowns (`403` for another godown, including as a filter). Another business's godown → `404`; its product → `422`.
- **Idempotency**: a retried request with the same key returns the original document and posts nothing; the same key with different content → `409 IDEMPOTENCY_KEY_REUSED`.
- **Reconciliation**: every `dispatchpay.stock.reconciliation-interval` (1 h) one instance compares each balance with the sum of its movements. A variance opens a `stock_discrepancy` row, is logged at `ERROR` and counted by the `dispatchpay.stock.discrepancies.open` gauge; it is resolved automatically once a later run finds agreement. Nothing is ever rewritten: correct stock through an audited adjustment.
- **Audit**: `stock.inward`, `stock.opening`, `stock.adjust` per document (resource `stock_document`) with every line's quantities and balance before/after.

## Sales orders (M06.S01–S06)

| Endpoint | Purpose |
|---|---|
| `POST /v1/orders` `{customerId, godownId, requestedDate, promisedDate, note, lines[{productId, quantity, unit, unitPrice, discountPercent, taxRate}], charges[{label, amount}]}` + `Idempotency-Key` | `ORDER_CREATE`. `201` with a `DRAFT` order. No stock movement, no receivable |
| `GET /v1/orders?status=&customerId=&godownId=&requestedFrom=&requestedTo=&q=&cursor=&size=` | `ORDER_READ`. Newest first, `{items, nextCursor}`. `status` comma-separated or repeated; requested dates inclusive; `q` is an order-number prefix |
| `GET /v1/orders/{id}` | `ORDER_READ`. Lines with ordered/dispatched/cancelled/remaining base quantities and amounts, charges, totals, cancellations, linked dispatches, `revision`, `version` |
| `PATCH /v1/orders/{id}` `{version, …}` + `Idempotency-Key` | `ORDER_EDIT`. Draft: any field (`lines`/`charges` replace the whole list). Confirmed: only `promisedDate` and `note` (anything else → `409 INVALID_ORDER_STATE`). Stale `version` → `409 VERSION_CONFLICT` |
| `POST /v1/orders/{id}/confirm` `{version}` + `Idempotency-Key` | `ORDER_CONFIRM`. Prices every line, checks credit, assigns `SO-000001…`, stores revision 1. Confirming a confirmed order returns it unchanged |
| `POST /v1/orders/{id}/cancel` `{reason, note, lines[{orderLineId, quantity}]}` + `Idempotency-Key` | `ORDER_CANCEL`. Cancels the given undispatched quantities, or everything remaining when `lines` is omitted (drafts: whole only) |
| `POST /v1/orders/{id}/dispatch-drafts` `{note, lines[{orderLineId, quantity}]}` + `Idempotency-Key` | `DISPATCH_CREATE`. `201` with a `DRAFT` dispatch linked to the order lines; everything remaining when `lines` is omitted |

- **Lifecycle**: `DRAFT → CONFIRMED → PARTIALLY_DISPATCHED → FULFILLED` (the last two are driven by dispatch confirmation, M07; a dispatch reversal moves the order back). Cancelling everything that remains closes the order: `CANCELLED` if nothing was dispatched, otherwise `FULFILLED`.
- **Lines**: 1–100, each product once, active products only (`422 PRODUCT_INACTIVE`), any unit the product converts (stored as entered plus base quantity, like the stock ledger). Dates are calendar dates; past dates are allowed.
- **Money (paise, half-up at each step)**: a line without `unitPrice` uses the product price × unit factor; at confirmation that price is frozen, and a line with no price at all fails confirmation. `amount = unitPrice × quantity`, `discount = amount × discountPercent`, `tax = (amount − discount) × taxRate`; `total = Σ(amount − discount + tax) + charges`. Charges (0–10, untaxed) drop out only when the whole order is cancelled. Amounts use the ordered quantity less cancelled quantity.
- **Credit**: at confirmation, if the customer has a `creditLimit`, this order's total plus the remaining value (and charges) of their other open orders must not exceed it, together with everything the customer owes (M08 receivables) — `409 CREDIT_LIMIT_EXCEEDED` for everyone, owner included. The customer row is locked, so concurrent confirmations cannot jointly exceed the limit.
- **Revisions**: confirmation writes `sales_order_revision` 1 (an immutable JSON snapshot); every later edit, cancellation, dispatch confirmation or dispatch reversal of a confirmed order writes the next one.
- **Cancellation**: `reason` is `CUSTOMER_REQUEST`, `OUT_OF_STOCK`, `DUPLICATE`, `PRICING` or `OTHER` (`OTHER` needs a `note`). Quantities are in the line's unit and limited to ordered − dispatched − cancelled (`409 QUANTITY_EXCEEDS_REMAINING`); dispatched history is never touched. Open dispatch drafts do not block it.
- **Dispatch drafts**: quantities are checked against what remains now; other open drafts are not counted, because dispatch confirmation (M07) rechecks every linked line under lock, so competing drafts cannot over-fulfil. A remainder that isn't a whole quantity of the line's unit is drafted (or cancelled) in the base unit.
- **Scope**: workers see and act on orders of their godowns only; another godown's order → `404`, as a filter → `403`. Another business's customer → `422`, godown → `404`.
- **Audit**: `order.create`, `order.update`, `order.confirm` (with prices and the credit check), `order.cancel`, `order.dispatch`, `order.dispatch-reversal` (resource `sales_order`) and `dispatch.create` (resource `dispatch`).

## Dispatch and returns (M07.S01–S07)

| Endpoint | Purpose |
|---|---|
| `POST /v1/dispatches` `{orderId?, customerId, godownId, note, dispatchDate, vehicleNumber, driverName, driverPhone, transportReference, lines[…]}` + `Idempotency-Key` | `DISPATCH_CREATE`. `201` with a `DRAFT`; no stock effect. Direct: `customerId`, `godownId`, `lines[{productId, quantity, unit}]`. With `orderId`: customer and godown are the order's, `lines[{orderLineId, quantity}]` in the order line's unit, everything remaining when omitted. A duplicate request returns the original draft |
| `GET /v1/dispatches?status=&customerId=&godownId=&orderId=&dateFrom=&dateTo=&q=&cursor=&size=` | `DISPATCH_READ`. Newest first, `{items, nextCursor}`; dates are dispatch dates (inclusive), `q` a dispatch-number prefix |
| `GET /v1/dispatches/{id}` | `DISPATCH_READ`. Lines with dispatched/reversed/returned/outstanding base quantities, order link, transport details, reversals, returns, cancellation, `reversibleUntil`, `history` (audit summary), `version` |
| `PATCH /v1/dispatches/{id}` `{version, …}` + `Idempotency-Key` | `DISPATCH_EDIT`. Drafts only (`409 INVALID_DISPATCH_STATE` otherwise); `lines` replace all. An order's dispatch keeps the order's customer and godown, and its lines are rechecked against what remains |
| `POST /v1/dispatches/{id}/confirm` `{version}` + `Idempotency-Key` | `DISPATCH_CONFIRM`. Posts one `DISPATCH` movement per line, adds the quantities to the order, assigns `DSP-000001…` and the dispatch date (today in the business time zone unless set). Confirming a confirmed dispatch returns it unchanged |
| `POST /v1/dispatches/{id}/cancel` `{reason, note}` + `Idempotency-Key` | `DISPATCH_CANCEL`. Drafts only; `reason` is `NOT_NEEDED`, `DUPLICATE`, `WRONG_DETAILS`, `OUT_OF_STOCK` or `OTHER` (needs a `note`). A confirmed dispatch → `409 INVALID_DISPATCH_STATE` (reverse it) |
| `POST /v1/dispatches/{id}/reverse` `{reason, note, lines[{dispatchLineId, quantity}]}` + `Idempotency-Key` | `DISPATCH_REVERSE`. Reverses the given quantities (in the dispatch line's unit), or everything neither reversed nor returned. `reason` is `WRONG_ENTRY`, `WRONG_CUSTOMER`, `WRONG_QUANTITY`, `NOT_DELIVERED` or `OTHER` (needs a `note`) |
| `GET /v1/dispatch-settings`, `PUT /v1/dispatch-settings` `{reversalWindowDays}` + `Idempotency-Key` | Read: `DISPATCH_READ`. Write: owner only. Days after confirmation a dispatch may be reversed: 0–3650, or `null` for no limit (the default) |
| `POST /v1/returns` `{dispatchId, note, creditNoteDecision, lines[{dispatchLineId, quantity}]}` + `Idempotency-Key` | `RETURN_RECORD`. `201` with a `RECEIVED` return `RET-000001…` against a `CONFIRMED` dispatch; no stock effect yet. `creditNoteDecision`: `PENDING` (default), `REQUIRED`, `NOT_REQUIRED` |
| `POST /v1/returns/{id}/inspect` `{version, note, creditNoteDecision, lines[{returnLineId, restockQuantity, writeOffReason}]}` + `Idempotency-Key` | `RETURN_RECORD`. Every line once: `restockQuantity` (0 up to the returned quantity, in its unit) goes back into the dispatch's godown as a `RETURN` movement; the rest needs a `writeOffReason` (`DAMAGED`, `EXPIRED`, `DEFECTIVE`, `WRONG_ITEM`, `OTHER` — needs a `note`). Becomes `INSPECTED`; inspecting again → `409 INVALID_RETURN_STATE` |
| `GET /v1/returns?status=&dispatchId=&customerId=&godownId=&cursor=&size=`, `GET /v1/returns/{id}` | `DISPATCH_READ`. Newest first; lines with restocked/written-off base quantities |

- **Lifecycle**: dispatch `DRAFT → CONFIRMED → REVERSED` (once every line is reversed in full), or `DRAFT → CANCELLED`. Return `RECEIVED → INSPECTED`.
- **Confirmation**: locks the dispatch, then its order, then the stock keys (in the ledger's global order). Every order-linked line must still be within ordered − dispatched − cancelled (`409 QUANTITY_EXCEEDS_REMAINING`; edit the draft), the order must be open (`409 INVALID_ORDER_STATE`), and every balance must cover the line (`409 INSUFFICIENT_STOCK`); otherwise nothing is posted. Two dispatches for the last stock: one succeeds. The order becomes `PARTIALLY_DISPATCHED` or `FULFILLED` and gets a `DISPATCH` revision.
- **Reversal**: confirmed history is never edited. A reversal is appended with its lines, posts `DISPATCH_REVERSAL` movements back into the godown, takes the quantities off the order again (reopening a fulfilled order, `REVERSAL` revision) and emits `dispatch.reversed` so invoicing (M08) can react explicitly. Each line can give back at most dispatched − reversed − returned. Outside the owner's window → `409 REVERSAL_WINDOW_CLOSED` for everyone, owner included; record a return instead.
- **Returns**: counted against the original dispatch lines under the dispatch's lock (same limit as reversals). A return never changes the order's fulfilment and never touches an invoice; it only records the credit-note decision for M08.
- **Events** (outbox): `dispatch.confirmed`, `dispatch.reversed`, `return.recorded`, `return.inspected`, each with business, dispatch, order, customer and per-line quantities; metadata carries the actor.
- **Scope**: workers see and act on dispatches and returns of their godowns only; another godown's dispatch → `404`, as a filter → `403`.
- **Audit**: `dispatch.create`, `dispatch.update`, `dispatch.confirm` and `dispatch.reverse` (with movement ids and balances), `dispatch.cancel` (resource `dispatch`); `return.record`, `return.inspect` (resource `sales_return`); `business.dispatch-settings` (resource `business`).

## Invoices and receivables (M08.S01–S05)

DispatchPay does not issue invoices (S06 is deferred): they come from the external accounting system, by import or entered when a dispatch is linked. Every invoice is **goods amount − discount + charges** (tax and other labelled charges), in paise. Nothing owed is ever stored: it is derived from approved rows.

| Endpoint | Purpose |
|---|---|
| `POST /v1/customers` `{…, openingBalance: {amount, asOfDate}}`, `POST /v1/customers/{id}/opening-balance` `{amount, asOfDate}` + `Idempotency-Key` | `INVOICE_MANAGE`. A customer's previous balance, given when they are added (or once, later, for customers that already existed). Stored as an `OPENING_BALANCE` invoice |
| `POST /v1/invoice-imports` `{fileName, sizeBytes}` + `Idempotency-Key` | `IMPORT_MANAGE` + `INVOICE_MANAGE`. Starts an `INVOICES` import (see Imports); re-importing a file adds nothing |
| `POST /v1/dispatches/{id}/invoice-link` `{invoiceId}` or `{invoice: {number, invoiceDate, dueDate?, goodsAmount, discountAmount?, charges[{type: TAX\|OTHER, label, amount}], note?}}` + `Idempotency-Key` | `INVOICE_MANAGE`. Links a `CONFIRMED` dispatch to an invoice of the same customer. A known number (ignoring case) links the existing invoice — never a duplicate; repeating it with different amounts → `409`. Many dispatches per invoice and many invoices per dispatch |
| `GET /v1/dispatches/{id}/invoice-suggestion` | `INVOICE_READ`. For an order's dispatch: goods, discount and tax of its outstanding quantities at the order's prices (a hint only), plus invoices already linked |
| `GET /v1/invoices?customerId=&kind=&status=OPEN\|SETTLED&overdue=&needsReview=&q=&dateFrom=&dateTo=&dispatchId=&cursor=&size=`, `GET /v1/invoices/{id}` | `INVOICE_READ`. Detail: amounts, charges, `creditedAmount`, `adjustedAmount`, `outstandingAmount`, `overdue`, linked dispatches, credits, review flag |
| `POST /v1/invoices/{id}/resolve-review` `{note}` + `Idempotency-Key` | `INVOICE_MANAGE`. Clears the `NEEDS_REVIEW` flag a dispatch reversal raised |
| `POST /v1/credit-notes` `{customerId, invoiceId?, returnId?, reason, amount, date?, note?}` + `Idempotency-Key` | `RECEIVABLE_ADJUST`. `CN-000001…`, `PENDING_APPROVAL`. Without `invoiceId` it is on account. `reason`: `SALES_RETURN`, `PRICE_CORRECTION`, `QUALITY_CLAIM`, `SCHEME`, `OTHER` (needs a note) |
| `POST /v1/receivable-adjustments` `{invoiceId, type, amount, date?, note?}` + `Idempotency-Key` | `RECEIVABLE_ADJUST`. `ADJ-000001…`, `PENDING_APPROVAL`. `type`: `TDS`, `DISCOUNT`, `WRITE_OFF` (needs a note), `ROUND_OFF` |
| `POST /v1/credit-notes/{id}/approve\|reject`, `POST /v1/receivable-adjustments/{id}/approve\|reject` `{note?}` + `Idempotency-Key` | `RECEIVABLE_ADJUST`. Approval by another member, or by the owner (who may approve their own); the creator → `403`. Already decided → `409 INVALID_APPROVAL_STATE` |
| `GET /v1/credit-notes`, `GET /v1/receivable-adjustments` `?customerId=&invoiceId=&status=`, and `/{id}` | `INVOICE_READ` |
| `GET /v1/customers/{id}/statement?from=&to=` | `CUSTOMER_RECEIVABLES_READ`. Opening balance at `from`, every invoice (debit) and approved credit note/adjustment (credit) with a running balance, totals and the closing balance. `to` defaults to today (business time zone) |

- **Outstanding**: invoice = total − approved credit notes against it − approved adjustments against it (receipts and allocations join in M09/M10). Customer balance = all invoices − all approved credit notes (including on account) − all approved adjustments; it equals the statement's closing balance. `SETTLED` once nothing is outstanding; `overdue` = something outstanding past the due date.
- **No double counting**: one opening balance per customer, refused when the customer has an invoice dated on or before its as-of date; any later invoice dated on or before it is refused too (`409`, or `COVERED_BY_OPENING_BALANCE` in imports). Invoice numbers are unique per business, ignoring case.
- **Over-adjustment**: a credit note or adjustment against an invoice must fit what is outstanding, checked under the invoice's lock when created and again when approved (`409 OVER_ADJUSTMENT`), so concurrent approvals cannot take an invoice below zero. Pending and rejected rows never count. None of them is cash.
- **Reversals**: the `dispatch.reversed` outbox event flags every invoice of that dispatch `NEEDS_REVIEW`; amounts are never changed automatically.
- **Credit limit**: order confirmation (M06) now counts the customer balance too.
- **Scope**: invoices belong to customers, not godowns. Another business's invoice or customer → `404`.
- **Audit**: `invoice.opening-balance`, `invoice.import` (system, with the importing member), `invoice.create`, `invoice.link`, `invoice.review-flag` (system), `invoice.review-resolve` (resource `invoice`); `credit-note.create/approve/reject`, `receivable-adjustment.create/approve/reject`.

## Audit (M02.S01–S02)

**Writing** — `AuditWriter.append(AuditEvent)` inside the mutation's transaction (it refuses to run without one), so an event exists exactly when its mutation commits.

- An event records: business, `actorType` (`USER`/`SYSTEM`), actor membership, initiator, approver, `source` (`MANUAL`, `VOICE`, `IMPORT`, `SYNC`, `SYSTEM`), `action`, resource type and id, field diff `{field: {before, after}}`, and the request's correlation id. `AuditEvent.manual(...)` covers a member's direct API action.
- A `SYSTEM` actor never carries a membership (checked in code and by `ck_audit_event_actor`); background work names the user who caused it as initiator instead.
- Membership references are tenant-safe composite keys: an event can only be attributed to members of its own business.
- `audit_event` is append-only: `UPDATE` and `DELETE` are refused by trigger.
- Fields whose names contain `token`, `secret`, `password`, `pepper`, `otp` or `hash` are stored as `[REDACTED]`. Invitations record only the masked email.
- Audited today: `business.create`, `iam.invitation.create`, `iam.invitation.accept`, `iam.worker.permissions.replace`, `iam.worker.godowns.replace`, `iam.worker.suspend`, `iam.worker.reactivate`, `godown.create`, `godown.update`, `product.create`, `product.update`, `product.alias.add`, `product.conversions.replace`, `customer.create`, `customer.update`, `customer.alias.add`, `import.create`, `import.validate`, `import.validation.finish`, `import.commit`, `import.commit.finish`.

**Reading** — `GET /v1/audit-events` + `X-Business-Id`, requires `AUDIT_READ` (the owner holds it; workers only if granted, else `403`). Newest first, paginated (`page`, `size`), optional `resourceType`, `resourceId`, `from` (inclusive) and `to` (exclusive) ISO-8601 instants; invalid filters → `422`. Only the selected business's history is visible, and sensitive fields are redacted again on read.

## Platform conventions (M00)

- **Errors**: RFC 9457 `application/problem+json` with `code`, `correlationId`, `timestamp`, and `errors[]` for validation. Codes live in `ErrorCode`; 422 for validation, 409 for conflicts.
- **Correlation**: `X-Correlation-Id` is accepted (8–64 chars of `[A-Za-z0-9._-]`) or generated, echoed on the response, logged via MDC and carried on outbox events.
- **Idempotency**: mutating commands go through `IdempotentCommandExecutor` with an `Idempotency-Key` header. Same key + same content replays the stored response (`Idempotency-Replayed: true`); different content → 409 `IDEMPOTENCY_KEY_REUSED`. Failed commands are not stored.
- **Outbox**: `OutboxWriter.append(...)` inside the business transaction; `OutboxPublisher` polls with `FOR UPDATE SKIP LOCKED`, retries with exponential backoff, parks as `DEAD` after `max-attempts`. Handlers implement `OutboxEventHandler` and are de-duplicated per event via `processed_event`.
- **Pagination**: declare a `PageQuery` controller parameter (`?page=0&size=20`, max 100) and return `PageResponse<T>`.
- **Time and money**: instants are UTC (`Clock` bean); money will be integer minor units, quantities `NUMERIC`.
