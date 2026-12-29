# Cloud Page Backend

## Local Development

Use Java 21, Bash, OpenSSL and Docker Compose with `--wait` support.
Follow [Start PostgreSQL in Vault Web](https://github.com/Vault-Web/vault-web#start-postgresql).
The `db` service creates `cloud-db` on first initialization. pgAdmin and
ClamAV are optional.

Cloud Page reads its own [database configuration](src/main/resources/application.properties).
The defaults connect to `localhost:5433/cloud-db`. If you change the development
database settings, set `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`
and `SPRING_DATASOURCE_PASSWORD` in the Cloud Page process as needed.
Cloud Page does not load the portal's Compose environment file.

### Running Standalone

In a new terminal, start from the parent directory where you want to clone Cloud Page.
For a standalone API check, generate a temporary development key.

```bash
git clone https://github.com/Vault-Web/cloud-page.git
cd cloud-page/backend
export JWT_SECRET="$(openssl rand -hex 32)"
SERVER_ADDRESS=127.0.0.1 ./mvnw spring-boot:run
```

Open [Swagger UI](https://localhost:8090/swagger-ui.html) or the
[OpenAPI document](https://localhost:8090/v3/api-docs). The development
server uses a self-signed HTTPS certificate. The direct API prefix is `/api`.

### Connect to the portal

1. Set the same development `JWT_SECRET` in both backend processes before
   starting them. Skip the key generation line above if you already have
   a shared development key. It must contain at least 32 UTF-8 bytes.
   Use development keys only. The portal's one-off quick start generates
   a new key on each run, so replace that assignment with the shared key.
   Keep the refresh and media keys in [Vault Web](https://github.com/Vault-Web/vault-web/blob/main/backend/README.md#required-configuration).
2. Sign in to Vault Web. Cloud Page looks up the token's username in the
   `users` table in `cloud-db`. Portal registration alone does not create
   that record.
3. Give each Cloud user a dedicated, writable directory. For a local Java
   process, `root_folder_path` is an absolute path on the development machine.
   For a container, follow the [deployment mapping guide](https://github.com/Vault-Web/deploy#8-cloud-page-user-root-folder-mapping).

### First local file listing

Use this example only with a fresh local `cloud-db` and a test account
named `cloudfixture` that you registered in your local portal. Start
Cloud Page once to create its tables. From the `vault-web` repository root
on the same machine, create an empty test directory and link it to the account.

```bash
CLOUD_ROOT="$(mktemp -d)" &&
docker compose exec -T db sh -c '
  exec psql -X -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d cloud-db -v folder="$1"
' sh "$CLOUD_ROOT" <<'SQL'
INSERT INTO users (id, username, root_folder_path)
SELECT gen_random_uuid()::text, 'cloudfixture', :'folder'
WHERE NOT EXISTS (SELECT 1 FROM users WHERE username = 'cloudfixture')
RETURNING username, root_folder_path;
SQL
```

Expect one new row. If the username already exists, the statement leaves
its mapping unchanged. The example uses a temporary folder for test files.
Use a persistent directory for any files you need to keep.

To check the mapping, request `GET /api/folders/content?page=0&size=10` with
the portal access token. Expect HTTP 200 and a `content` array. If the
request returns 404, check that the Cloud user record matches the portal
username. For file access errors, verify that the directory still exists
and that the Cloud Page process can read and write it.

## Running Tests

Run commands in this guide from `cloud-page/backend` unless stated otherwise.
The test suite uses in-memory databases and test credentials. Run the
[backend CI checks](../.github/workflows/backend.yml) locally with the Maven wrapper.

```bash
./mvnw spotless:check
./mvnw verify
```

### Versioned OpenAPI contract

The checked-in [`openapi/cloud-page-v1.json`](openapi/cloud-page-v1.json) is the
provider contract for client generation. Regenerate it with Java 21:

```bash
./mvnw -Dtest=OpenApiContractTest -Dcloud.openapi.write=true test
```

The export starts Springdoc against an isolated in-memory database with fixture
credentials. It normalizes the mock server URL and object key order. `./mvnw
verify` regenerates and compares the result byte for byte. Commit contract
changes with their controller or DTO changes so consumers can review the diff.

Pin the contract to an exact Cloud Page commit. This example uses the
current checkout. Record the revision and checksum alongside your client.

```bash
CLOUD_PAGE_COMMIT="$(git rev-parse HEAD)"
git show "$CLOUD_PAGE_COMMIT:backend/openapi/cloud-page-v1.json" > cloud-page.json
sha256sum cloud-page.json
```

Direct Cloud Page routes begin with `/api`. The Vault Web reverse proxy maps
`/cloud-api` to that prefix. Keep the host and routing choice in client runtime
configuration. Internal requests use `Authorization: Bearer <access-token>`.
Public link routes use the link's access controls and optional password header.
Use an OpenAPI 3.1 generator that handles nullable type unions and binary
responses. The contract test exercises the paginated folder listing and ZIP
schema alongside drift detection.

### Storage quota concurrency

Direct uploads, shared-folder uploads, shared edits and trash restores serialize their quota
check and write using the same real-root lock. Different users' roots remain independent;
root symlink aliases share one lock. Trash remains excluded from active usage, and replacements
count only their size difference. Locks include pending writers and are removed after use.
File/folder moves and trash moves (including database-failure compensation) also hold that lock
so usage measurement cannot miss relocated bytes or race with a compensating restore.

This protects the current single-instance Cloud deployment only. External filesystem writers
(including synchronization tools) and additional Cloud instances do not participate; multiple
instances require a shared reservation mechanism before rollout. No schema, API, environment
or stored-file migration is needed. Deploy through the existing single-instance update process;
rolling back the application restores the earlier concurrency behavior without changing data.

Run the concurrent quota regressions with `./mvnw -Dtest=StorageQuotaConcurrencyTest test`.

---

## Package Structure

The project is organized into the following packages:

| Package | Purpose |
|---------|---------|
| `controller` | Handles incoming API requests |
| `service` | Contains the business logic |
| `model` | Defines the application's data models |
| `dto` | Stores data transfer objects used by the API |
| `ratelimit` | Controls request rate limiting |
| `scan` | Handles file scanning functionality |

---

## ClamAV

Folder scans are disabled by default. To enable them, configure a reachable
ClamAV daemon in [application.properties](src/main/resources/application.properties)
or supply the equivalent Spring environment variables.

```properties
cloudpage.virus-scan.enabled=true
cloudpage.virus-scan.host=localhost
cloudpage.virus-scan.port=3310
```

An authenticated user can start an asynchronous folder scan with
`POST /api/files/scan` and check its progress with `GET /api/files/scan/{jobId}`.

## Search

`GET /api/folders/search` performs a fuzzy (Jaro-Winkler) name match and accepts optional metadata
filters and sort controls:

```
GET /api/folders/search?folderPath=/&query=report&type=file&minSize=1024&sortBy=size
```

| Param | Description |
|-------|-------------|
| `type` | `file` or `folder` |
| `mimeType` | MIME-type prefix, e.g. `image` matches `image/png` |
| `minSize` / `maxSize` | size bounds in bytes |
| `modifiedAfter` / `modifiedBefore` | last-modified bounds (epoch millis) |
| `sortBy` | `relevance` (default), `name`, `size`, or `lastModified` |
| `ascending` | sort direction; defaults to `false` (best / largest / newest first) |

---

## Inline File Viewing

`GET /api/files/view?path=<user-relative-path>` serves a file for display in the browser. The
response keeps the file's detected MIME type, uses `Content-Disposition: inline`, and supports
HTTP byte-range requests for seeking in video, audio, and PDF files. Unknown file types use
`application/octet-stream`, allowing the client to show a download fallback.

The endpoint uses the same authenticated user root and path validation as the other file APIs.
Viewer actions can reuse the existing endpoints:

| Action | Endpoint |
|-------|----------|
| Rename or move | `PATCH /api/files/move?filePath=<path>&newPath=<path>` |
| Delete (move to trash) | `DELETE /api/files?filePath=<path>` |
| Download | `GET /api/files/download?path=<path>` |
| Next/previous source list | `GET /api/folders/content?path=<folder>&page=<page>&size=<size>` |

All requests require the existing bearer-token authentication. A frontend using native
`<video>`, `<audio>`, `<img>`, or embedded PDF elements should expose the endpoint through its
authenticated same-origin backend/proxy, because those elements cannot attach an arbitrary
`Authorization` request header.

---

## Folder Archive Download

`GET /api/folders/download?path=<user-relative-folder>` streams the selected folder as a ZIP
archive. The archive keeps nested and empty directories, excludes `.trash`, and does not follow
symbolic links. Omitting `path` downloads the authenticated user's root folder.

The response uses `Content-Type: application/zip` and an attachment filename based on the selected
folder. Requests use the existing download rate limit and the same authenticated user-root path
validation as other file and folder APIs.

---

## Secure Send

Secure Send exposes one file or folder through an opaque external URL. The recipient can browse
only the shared folder and its contents, without a Vault Web account.

All management endpoints require the normal JWT:

| Method | Endpoint | Description |
|---|---|---|
| `POST` | `/api/secure-sends` | Create a link for one file |
| `GET` | `/api/secure-sends` | List the current user's links |
| `DELETE` | `/api/secure-sends/{id}` | Revoke a link immediately |

Create request:

```json
{
  "filePath": "documents/report.pdf",
  "expiresAt": "2026-07-19T10:00:00Z",
  "password": "optional password"
}
```

The response includes a `url` suitable for the file viewer or chat UI. The raw token is returned
only as part of this URL and is not stored by the service. Consequently, the listing endpoint does
not return reusable URLs; if the creation response is lost, revoke the entry and create a new link.

The recipient downloads through the public endpoint:

```http
GET /api/public/secure-sends/{token}
X-Secure-Send-Password: optional password
```

Passwords are sent in a header so they do not appear in URLs or browser history. Unknown, expired,
revoked, or unavailable targets return `404`. An incorrect or missing required password returns
`401`. A folder link accepts paths only within the shared folder.

Each link is bound to the original filesystem entry. Create a new link after moving the resource
or replacing it with a different filesystem entry, including saves that replace the file atomically.
Links created before the resource binding was introduced are unavailable because their original
entries cannot be verified. The management API marks them with `requiresNewLink` so owners can
recreate the links they still need.

`cloudpage.secure-send.max-upload-size` (default `1GB`) limits cumulative guest uploads per link
in addition to the owner's quota. New files count in full and replacements count only positive
growth. Shrinking, deleting or renaming files never restores the allowance.

Secure Send expiry, cleanup, and rate limits are configurable with
`cloudpage.secure-send.*` and `cloudpage.rate-limit.per-client.secure-send-*` properties. Expiry
blocks access immediately, but the database record remains for the configured retention period
before scheduled cleanup removes it.

---

## User-to-user Sharing

Registered users can grant another registered user access to one file or folder without exposing
the rest of their storage. This authenticated flow is separate from Secure Send. Shares support
`VIEW`, `DOWNLOAD`, and `EDIT` permissions; permissions are checked again on every shared
operation.

| Method | Endpoint | Description |
|---|---|---|
| `POST` | `/api/shares` | Share an owned file or folder |
| `GET` | `/api/shares` | List shares created by the current user, including revoked shares |
| `GET` | `/api/shares/shared-with-me` | List active shares received by the current user |
| `DELETE` | `/api/shares/{id}` | Revoke an owned share immediately |
| `GET` | `/api/shares/{id}/content?path=<relative-path>` | List a shared folder or nested folder; requires `VIEW` |
| `GET` | `/api/shares/{id}/view?path=<relative-path>` | View a shared file or nested file; requires `VIEW` |
| `GET` | `/api/shares/{id}/download?path=<relative-path>` | Download a shared file or nested file; requires `DOWNLOAD` |
| `GET` | `/api/shares/{id}/download-folder?path=<relative-path>` | Download a shared folder or nested folder as ZIP; requires `DOWNLOAD` |
| `PUT` | `/api/shares/{id}/edit?path=<relative-path>` | Replace a shared file or nested file using multipart field `file`; requires `EDIT` |

Create request:

```json
{
  "path": "projects/website",
  "recipientUsername": "bob",
  "permissions": ["VIEW", "DOWNLOAD", "EDIT"]
}
```

The resource type is inferred from the owned path. A recipient uses the returned share ID and, for
a folder share, may supply only paths relative to that shared folder. Omitting `path` addresses the
shared file or folder itself. Absolute paths, parent traversal outside the shared folder, symbolic
link escapes, and `.trash` paths are rejected. Moving or deleting the original resource makes the
share unavailable; revocation removes recipient access immediately. `EDIT` replaces the contents
of an existing shared file and cannot create files or change anything outside the shared boundary.
It also enforces the owner's storage quota. Creating the same active share again reuses that share
and updates its permissions instead of adding a duplicate. Shared browsing, downloads, and edits
use the existing listing, download, and upload rate-limit budgets respectively.

---

## Duplicate-content hints

`POST /api/files/upload` returns an additive JSON response after a successful save:

```json
{
  "duplicate": true,
  "duplicates": [
    { "fileName": "original.txt", "filePath": "archive/original.txt" }
  ]
}
```

Matches are based on SHA-256 and limited to the authenticated owner's storage root.
Empty files, the uploaded path itself, trash and symbolic links are excluded. Content
matches do not reject an upload. Duplicate-content hints are separate from the
duplicate-filename protection.

Folder badges can be requested with
`GET /api/folders/content?page=0&size=50&includeDuplicates=true`. The flag defaults
to `false`, so existing listing requests do not traverse the storage tree or hash
file contents for duplicate detection. The existing `duplicate` response property
is an advisory match flag; a false value is not proof of uniqueness, especially
when detection was not requested, its budget was exhausted, or some files could not be read.

The upload's checksum is calculated while copying its incoming bytes, inside the
existing edit lock after precondition and quota validation. Detection runs only
after a successful save and cannot turn that save into a failed response.

Detection is best-effort and synchronous when requested: it walks file metadata
within the root and hashes only nonempty same-size candidates. Listing scans
are limited to size groups represented on the requested page, skip unique-size
groups, and hash each candidate at most once per request. There are no persistent
checksum or directory-index caches, so mutations are reflected on the next scan
and deleted/moved files do not leave unbounded server-side cache entries.

Each upload or optional listing scan has its own budget: at most 10,000 visited
filesystem entries (including directories), 1,000 hashed candidates, and 64 MiB
of existing-file content read. These limits are shared across all size groups in
that request. Oversized candidates are skipped without opening their contents;
files growing during a read cannot exceed the byte budget. Results can therefore
be incomplete, but any reported match has a complete SHA-256 checksum. Exhausting
a budget does not reject or roll back a saved upload. Concurrent requests each
have their own limits; this is a work bound, not a wall-clock timeout or a global
I/O concurrency limit. Hashing the incoming upload itself remains part of saving
its bytes and is separate from this advisory scan budget.

Share uploads do not return owner-wide duplicate hints and therefore skip both
the duplicate scan and the extra checksum calculation entirely.

The backend can return hints before the portal displays warnings or badges.
When upgrading an older stack, deploy the
[portal editor changes](https://github.com/Vault-Web/vault-web/pull/400)
before enabling [stricter file name conflicts](https://github.com/Vault-Web/cloud-page/pull/186).
