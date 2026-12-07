# Spec: WebDAV file access (file DAV)

Status: proposed, decisions settled with the owner on 7 December 2026 (grilling session)
Target: DAVy 1.3.0 (versionCode 17), one release
Base: `main` at `509658e` plus the uncommitted 7 December fixes

## 1. Why

DAVy syncs calendars, contacts and tasks, but users of Nextcloud and NAS servers also
want their files on the phone. Today they need a second app for that. DAVy already holds
the server URL and the credentials, so it can offer the files of the same account.

## 2. What exists today (measured 7 December 2026)

| Area | Fact | Where |
|---|---|---|
| File code | None. PROPFIND is used only for CalDAV/CardDAV discovery and sync | `ServiceDiscovery.kt`, `CalDAVClient.kt`, `carddav/*` |
| Account model | `AccountEntity` has no server-type field; `calendar_enabled`, `contacts_enabled`, `tasks_enabled`; `auth_type` BASIC / BEARER / APP_PASSWORD | `AccountEntity.kt:27-84` |
| Certificate field | `certificate_fingerprint` exists, documented as "SHA-256 fingerprint of server certificate (for self-signed)", never used for trust | `AccountEntity.kt:25,66` |
| Database | `DavyDatabase` version 19, `exportSchema = true`, schemas in `app/schemas/`, manual migrations 7 to 19 plus AutoMigration 14 to 15 | `DavyDatabase.kt:64-68`, `DatabaseModule.kt:47-59` |
| HTTP | One singleton `OkHttpClient` (30 s timeouts), Basic auth added per request, no custom TrustManager anywhere | `NetworkModule.kt:81-108` |
| TLS | Release: system CAs only, cleartext off. Debug: also user CAs | `network_security_config.xml` |
| Add account | `LoginMethod` NEXTCLOUD, ICLOUD, FASTMAIL, OTHER_SERVER; discovery throws "No CalDAV or CardDAV services found" when neither service exists | `AddAccountScreen.kt:1474`, `ServiceDiscovery.kt:131-137` |
| Nextcloud | Login Flow v2 returns `server`, `loginName`, `appPassword` | `NextcloudLoginFlowV2.kt:213-233` |
| Account screen | Tabs CalDav, CardDav, Tasks, WebCal | `AccountDetailScreen.kt:82-110` |
| Sync | WorkManager periodic work per account and type, `SYNC_TYPE_*` constants, Wi-Fi-only via `NetworkType.UNMETERED` | `SyncManager.kt:40-164`, `SyncWorker.kt:71-74` |
| Manifest | No DocumentsProvider, no FileProvider; `allowBackup="true"` with backup rules | `AndroidManifest.xml` |
| Tests | Unit tests in `app/src/unitTest/java`, MockWebServer 4.12.0 available; CI runs `lintRelease` and `testReleaseUnitTest` | `app/build.gradle.kts:166-170,237`, `release.yml:141-144` |
| SDK | minSdk 26, so `StorageManager.openProxyFileDescriptor` (API 26) is available | `gradle/libs.versions.toml:9` |

## 3. Decisions (owner, 7 December 2026)

| # | Branch | Decision |
|---|---|---|
| D1 | Scope | Android DocumentsProvider mount (Files app and every file picker) plus offline pins |
| D2 | Accounts | Mounts reuse the DAV account and its credentials; a new files-only account type covers servers without CalDAV/CardDAV |
| D3 | Servers | Nextcloud/ownCloud, Synology WebDAV, generic WebDAV, cloud providers. Tested: Nextcloud (Docker) and generic WebDAV (rclone). Others ship labelled untested |
| D4 | Operations | Full read-write: browse, open, create file and folder, save, rename, move, copy, delete |
| D5 | Offline operations | Delete, rename and move need a connection and fail offline. Only saves to pinned files are queued |
| D6 | Open model | Seekable streaming with HTTP Range through `openProxyFileDescriptor`; full download when the server ignores Range |
| D7 | Cache | LRU cache with a user-set size limit, revalidated by ETag |
| D8 | Offline pins | Files and folders (recursive, new files included); set in an in-app Files tab |
| D9 | Pin edits | Saves to pinned files while offline go to the local copy and upload later |
| D10 | Pin refresh | With the account's sync interval; per-account switch "pins only on Wi-Fi"; queued uploads start when the network returns |
| D11 | Conflicts | Save gets HTTP 412: upload as `name (conflict YYYY-MM-DD HHmm).ext` next to the server file, plus a notification. Nothing is lost |
| D12 | Uploads | Nextcloud chunked upload v2 above the threshold, single PUT elsewhere |
| D13 | Roots | One root per account in the Files app, named after the account |
| D14 | Thumbnails | Nextcloud preview endpoint; for other servers only cached files, generated locally |
| D15 | Search | WebDAV SEARCH (RFC 5323) only where the server advertises it; otherwise the root does not offer search |
| D16 | Share links | Nextcloud only: read-only public link, optional password and expiry, existing link reused |
| D17 | TLS | Trust on first use (TOFU) for certificates that fail the system CA check; the pin covers all traffic of the account (CalDAV, CardDAV, files) |
| D18 | Pin trigger | Only when the system CA check fails. CA-valid servers are never pinned |
| D19 | Certificate change | A pinned account whose certificate changes is blocked; a notification shows old and new SHA-256 fingerprints; the user accepts or rejects in the app |
| D20 | Pricing | Included for all users, no billing code |
| D21 | Release | One release, 1.3.0 |
| D22 | Hostname | For a certificate that matches the stored pin exactly, the hostname check is skipped for that host (R25) |

Defaults set during grilling and confirmed with the summary:
- cache limit 500 MB; pins do not count against it
- chunked upload above 10 MB
- no "recent files" in the Files app
- cache and pins in app-private storage
- TOFU fingerprint stored in the existing `certificate_fingerprint` column

## 4. Requirements

### 4.1 Accounts and discovery

- **R1.** `accounts` gains `files_enabled` (boolean, default false) and `files_url` (nullable text).
  The column and the existing `calendar_enabled` flags decide which tabs and services an account has.
- **R2.** Nextcloud accounts (Login Flow v2 or a discovered `remote.php` URL) get
  `files_url = <base>/remote.php/dav/files/<loginName>/`, validated with PROPFIND Depth 0
  (expect 207 and `<d:collection/>`). `files_enabled` defaults to true for new Nextcloud accounts.
  Existing accounts get a "Files" switch in account settings; discovery runs when it is turned on.
- **R3.** Other accounts: the Files switch asks for a WebDAV URL, prefilled with the account
  server URL, and validates it the same way.
- **R4.** `LoginMethod` gains `WEBDAV_FILES`. That flow asks for URL, username, password,
  validates the URL as a WebDAV collection and creates an account with calendars,
  contacts and tasks disabled and `files_enabled = true`. It does not run CalDAV/CardDAV
  discovery, so "No CalDAV or CardDAV services found" never appears for it.
- **R5.** The add-account screen and the release notes name Nextcloud and generic WebDAV as
  tested, and ownCloud, Synology WebDAV and cloud providers as untested (D3: only a Docker
  Nextcloud and rclone are tested).

### 4.2 DocumentsProvider

- **R6.** One `DocumentsProvider`, authority `${applicationId}.files`, exported with
  `android.permission.MANAGE_DOCUMENTS` and the `android.content.action.DOCUMENTS_PROVIDER` intent filter.
- **R7.** `queryRoots`: one root per account with `files_enabled`; title = account display name;
  flags `FLAG_SUPPORTS_CREATE`, `FLAG_SUPPORTS_IS_CHILD`, plus `FLAG_SUPPORTS_SEARCH` only when R20 holds.
  Root list changes call `notifyChange` on the roots URI.
- **R8.** Document id = `<accountId>/<server path relative to files_url>`, percent-decoded,
  with `/` as separator. The root document id is `<accountId>/`.
- **R9.** `queryChildDocuments`: returns the cached listing at once; if it is older than 60 s
  or missing, sets `EXTRA_LOADING`, runs PROPFIND Depth 1 in the background, stores the result
  and calls `notifyChange` on the children URI. Properties: `displayname`, `getcontentlength`,
  `getcontenttype`, `getlastmodified`, `getetag`, `resourcetype`, and on Nextcloud also
  `oc:fileid`, `oc:permissions`.
- **R10.** Document flags from server permissions where known (Nextcloud `oc:permissions`),
  otherwise all write flags: `FLAG_SUPPORTS_WRITE`, `FLAG_SUPPORTS_DELETE`,
  `FLAG_SUPPORTS_RENAME`, `FLAG_SUPPORTS_MOVE`, `FLAG_SUPPORTS_COPY`,
  `FLAG_DIR_SUPPORTS_CREATE`, `FLAG_SUPPORTS_THUMBNAIL` (R18).
- **R11.** Operations map to WebDAV: create file = PUT with empty body and `If-None-Match: *`;
  create folder = MKCOL; delete = DELETE; rename and move = MOVE with `Overwrite: F`;
  copy = COPY with `Overwrite: F`. A name clash on create gets " (2)", " (3)" like the system does.
- **R12.** Without a network connection, delete, rename, move and copy throw with a
  readable message ("Needs a connection"); the Files app shows it (D5).

### 4.3 Reading and writing content

- **R13. Read (`r`).** `openDocument` returns `StorageManager.openProxyFileDescriptor`
  with a `ProxyFileDescriptorCallback` on a dedicated `HandlerThread`. `onRead` serves
  1 MiB blocks: from the cache file if present and the ETag matches, else a
  `GET` with `Range: bytes=a-b` and `If-Match: <etag>`. A 200 answer instead of 206 switches
  to a full download into the cache and serves from there. A 412 (file changed while open)
  ends the read with an I/O error.
- **R14. Write (`w`, `wt`, `rw`).** Content goes to a local temp file (for `rw` downloaded first).
  On close the file uploads with `If-Match: <etag>` (existing file) or `If-None-Match: *`
  (new file). On 412 the upload goes to the conflict name (D11) and a notification names both files.
- **R15. Large uploads.** On Nextcloud, files above 10 MB use chunked upload v2:
  `MKCOL remote.php/dav/uploads/<user>/<id>`, chunk `PUT`s numbered `00001`... with
  `Destination` and `OC-Total-Length`, then `MOVE <id>/.file` to the destination
  (Nextcloud developer manual, "Chunked file upload"). Elsewhere a single streaming PUT.
  Uploads run in a WorkManager job so they survive the app leaving the foreground.

### 4.4 Cache and offline pins

- **R16. Cache.** Opened files are kept in `cacheDir/files/<accountId>/` with their ETag,
  size and last-access time in Room. When the total exceeds the limit (setting, default
  500 MB), the least recently used unpinned entries are deleted. Revalidation: PROPFIND
  Depth 0 ETag compare before serving a cached copy, at most once per 60 s per file.
- **R17. Pins.** Pinned files and folders live in `noBackupFilesDir/pins/<accountId>/`.
  The pin worker (`SYNC_TYPE_FILES`, runs with the account's periodic sync) refreshes
  pinned folders recursively (PROPFIND Depth 1 per level, ETag compare), downloads new or
  changed files, deletes local copies of files removed on the server, and uploads dirty
  pinned files with the R14 conflict rule. The Wi-Fi-only switch (D10) applies the
  `UNMETERED` constraint to this worker only. Saves to a pinned file while offline mark it
  dirty and enqueue a one-time upload job with a `CONNECTED` constraint.

### 4.5 Thumbnails, search, share links

- **R18. Thumbnails.** Nextcloud: `GET index.php/core/preview?fileId=<id>&x=<px>&y=<px>&a=1`
  (measured on Nextcloud 34; a file without a preview answers 404, which is remembered).
  Other servers: only files already in the cache or pinned, decoded locally. No download
  just for a thumbnail.
- **R19. Files tab.** A fifth account tab "Files" (only when `files_enabled`): folder
  browser with breadcrumb, pin toggle per file and folder (folder shows total size before
  pinning), cache usage with "Clear cache", cache-limit setting, Wi-Fi-only switch for pins,
  and on Nextcloud "Copy public link".
- **R20. Search.** `OPTIONS` on the DAV root (Nextcloud: `remote.php/dav/`, which carries the
  `DASL` header; other servers: the files URL); if `DASL` contains `<DAV:basicsearch>`, the root
  sets `FLAG_SUPPORTS_SEARCH`. `querySearchDocuments` sends
  `SEARCH` to the DAV root (Nextcloud: `remote.php/dav/`) with scope `/files/<user>`,
  depth infinity, `<d:like>` on `displayname` with `%query%`, limit 100.
- **R21. Share links.** Nextcloud only. `GET /ocs/v2.php/apps/files_sharing/api/v1/shares?path=<path>`
  with header `OCS-APIRequest: true`; reuse an existing public link (`share_type` 3, read-only:
  no update, create or delete bit; Nextcloud stores such a link as permissions 17). The path is
  relative to the user's home, not to the files URL.
  Otherwise `POST` the same endpoint with `shareType=3`, `path`, `permissions=1` and optional
  `password` and `expireDate`. The link goes to the clipboard.

### 4.6 Trust on first use

- **R22.** A per-account `X509TrustManager` wraps the platform default trust manager.
  The platform check runs first; when it passes, the connection proceeds and no pin is
  stored (D18). Accounts with a stored fingerprint and a failing platform check compare the
  SHA-256 of the leaf certificate's DER with the stored value.
- **R23.** No stored fingerprint and a failing platform check: the request fails with an
  `UntrustedCertificateException` carrying subject, issuer, validity and SHA-256. The
  add-account flow and account settings show an accept dialog; accepting stores the
  fingerprint in `certificate_fingerprint`.
- **R24.** Stored fingerprint and a different certificate that also fails the platform
  check: every request of the account fails, sync stops for that account, a notification
  shows old and new fingerprint; the app offers accept (replace the pin) or reject (D19).
  A certificate that now passes the platform check is accepted; the stored pin is then unused
  and the user can remove it in account settings.
- **R25.** For a matching pinned certificate the hostname check is skipped for that host only,
  because self-signed NAS certificates often name another host or an IP address.
- **R26.** The trust manager is installed once on the shared `OkHttpClient` and looks pins up
  by the connected host (the hosts of the account's server URL and files URL). So every request
  to that server uses the pin: discovery, CalDAV, CardDAV, files, and a WebCal feed on the same
  host. Other hosts never match a pin. Changed from per-account clients during phase 2, because
  one host-keyed trust manager covers all about 20 call sites without changing them.

### 4.7 Data, backup, privacy

- **R27.** Migration 19 to 20 (manual, with an exported schema): new columns on
  `accounts`; new tables `file_entries` (listing cache), `file_local` (cache and pin copies:
  path, etag, local path, size, last access, pinned, dirty), `file_pins` (pinned paths).
- **R28.** Backup export adds `filesEnabled`, `filesUrl` and the pin list; import treats
  them as optional so older backups still restore. Cached and pinned file contents are not
  backed up: `backup_rules.xml` and `data_extraction_rules.xml` exclude `pins/` and the cache.
- **R29.** No telemetry, no new third-party SDK. All new network calls go to the account's
  own server.

## 5. Non-goals for 1.3.0

Recent files, sharing with users or groups, upload or edit share links, two-way folder
sync outside pins, content (full-text) search, queued delete/rename/move, own pin interval,
cleartext HTTP, a separate paid unlock.

## 6. Acceptance criteria

1. A Nextcloud account added with Login Flow v2 shows a DAVy root in the Files app; folders
   list; a 200 MB video starts playing in under 5 s on Wi-Fi without a full download
   (Range requests visible in the server log).
2. A text file opened from the DAVy root in a text editor, changed and saved, arrives on the
   server; the same save after a server-side change creates the conflict copy and a notification.
3. Create folder, upload, rename, move, copy and delete work from the Files app against
   Nextcloud and `rclone serve webdav`; offline, delete shows "Needs a connection".
4. A pinned folder opens in airplane mode; a save in airplane mode uploads after the network
   returns; a file added on the server appears locally after the next sync.
5. A files-only account against `rclone serve webdav` works without CalDAV/CardDAV.
6. A server with a self-signed certificate shows the accept dialog with the SHA-256;
   after accept, files, CalDAV and CardDAV work; a changed self-signed certificate blocks
   the account and notifies; a CA-valid server never shows a dialog.
7. Nextcloud: search in the Files app returns name matches; "Copy public link" returns the
   same link twice; a 200 MB upload uses chunked v2.
8. Upgrade from 1.2.x keeps all accounts, calendars, contacts and tasks (migration 19 to 20).
9. `lintRelease` and `testReleaseUnitTest` green; release gate passed.

## 7. Open checks

- Exact parameters of `index.php/core/preview` on Nextcloud 30+.
- How to detect chunked-upload support (Nextcloud capabilities endpoint or a probe MKCOL).
- Range support of `rclone serve webdav` and Nextcloud behind common reverse proxies.
- Synology WebDAV Server and cloud providers stay untested (D3).
- Pre-existing, found while mapping: backup import reads `authType` with default
  `"BASIC_AUTH"`, which is not an `AuthType` value (`BackupRestoreManager.kt:425-470`);
  a backup without `authType` would fail to import. Not part of this feature.
