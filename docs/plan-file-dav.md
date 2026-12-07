# Execution plan: WebDAV file access (file DAV)

Companion to [spec-file-dav.md](spec-file-dav.md). The spec says what to build and why.
This plan says in what order, with which gate after each phase, and where work can run
in parallel.

Target release: 1.3.0, versionCode 17, one release (spec D21). Risk areas on the
release path: database migration (phase 1) and TLS trust (phase 2).

## 1. Constraints that shape the order

**The migration comes first and lands once.** Version 19 to 20 adds columns and three
tables. Every later phase reads them. Changing the schema again before release would
mean a second migration or a rewrite of the first, so the tables in spec R27 are designed
complete in phase 1, including pin and dirty columns that phase 6 uses.

**TOFU touches every request of an account.** Today one singleton `OkHttpClient` serves
all accounts and adds Basic auth per request (`NetworkModule.kt:81-108`, about 20 call
sites). Per-account trust needs a per-account client. That refactor is independent of the
file feature and must not break CalDAV/CardDAV, so it is its own phase with its own
regression gate.

**`DocumentsProvider` is hard to unit-test.** Its methods need a `Context` and a
`ContentResolver`. The plan keeps the provider thin: all WebDAV logic lives in a plain
`WebDavFileClient` (OkHttp only) and a `FileRepository` (client + Room), both testable with
MockWebServer and Room in-memory. The provider only maps cursors and document ids.

**Real-server tests need Docker and rclone.** The owner named a local Docker Nextcloud and
`rclone serve webdav`. Docker needs the owner's approval once per task (CLAUDE.md gated
tools); both need a quick tunnel for the phone, because release and debug builds require HTTPS.

**CI runs only unit tests.** `release.yml` runs `lintRelease` and `testReleaseUnitTest`;
instrumented tests are not run in CI. Device checks are manual on the SM-A356B.

## 2. Phases

Each phase ends with a gate. A gate that fails gets two fix attempts, then stops the plan
for a decision.

### Phase 1: Data model and migration (risk area)

Files: `AccountEntity.kt`, `Account.kt`, `AccountRepository.kt`, `DavyDatabase.kt`,
`DatabaseModule.kt`, new `FileEntryEntity.kt`, `FileLocalEntity.kt`, `FilePinEntity.kt`
and their DAOs, `app/schemas/.../20.json`, `BackupRestoreManager.kt`.

- `MIGRATION_19_20`: `accounts.files_enabled INTEGER NOT NULL DEFAULT 0`,
  `accounts.files_url TEXT`; create `file_entries`, `file_local`, `file_pins` with foreign
  keys to `accounts` (ON DELETE CASCADE) and an index on `(account_id, parent_path)`.
- Backup export and import of `filesEnabled`, `filesUrl`, pins (optional on import).
- Gate: Room `MigrationTestHelper` unit test 19 to 20 on a v19 database with data
  (accounts, calendars, contacts survive); `testDebugUnitTest` green; schema 20.json committed.

### Phase 2: Per-account TLS trust (risk area)

Files: `NetworkModule.kt`, new `AccountHttpClientFactory.kt`, `TofuTrustManager.kt`,
`UntrustedCertificateException.kt`, the CalDAV/CardDAV/discovery call sites that take the
singleton client, account settings UI (accept dialog), notification for a changed certificate.

- `TofuTrustManager` per spec R22 to R25; factory caches one client per account and
  rebuilds it when the fingerprint changes.
- Call sites move from the singleton to `factory.clientFor(account)`; WebCal stays on the
  singleton (R26).
- Gate: unit tests with `okhttp-tls` `HeldCertificate` and MockWebServer HTTPS:
  CA-valid passes without pin, self-signed without pin throws with the right SHA-256,
  pinned matches, changed self-signed blocks, CA-valid replacement clears the pin.
  Full `testDebugUnitTest` green (CalDAV/CardDAV tests unchanged). Device: one existing
  Nextcloud account still syncs.

### Phase 3: WebDAV file client and repository

Files: new package `com.davy.data.remote.webdav` (`WebDavFileClient.kt`,
`WebDavPropfindParser.kt`, `ChunkedUploader.kt`), `com.davy.data.repository.FileRepository.kt`.

- PROPFIND Depth 0/1 with the R9 properties, prefix-agnostic parsing like the CardDAV
  parser; GET with Range; PUT with If-Match / If-None-Match; MKCOL, DELETE, MOVE, COPY;
  OPTIONS with DASL detection; SEARCH; Nextcloud chunked v2.
- Repository: listing cache with 60 s freshness, conflict naming (D11), cache LRU
  bookkeeping (R16).
- Gate: MockWebServer tests per method, including 207 parsing with and without `d:`
  prefix, 206 vs 200 on Range, 412 on PUT, chunk sequence and final MOVE, DASL header
  present and absent.

### Phase 4: Accounts and discovery

Files: `AddAccountScreen.kt` (new `LoginMethod.WEBDAV_FILES`), `ServiceDiscovery.kt`
(files root discovery), `AccountSettingsScreen.kt` (Files switch and URL),
`AuthenticationManager.kt`, strings in `values/` and `values-de/`.

- Nextcloud `files_url` from Login Flow v2 (`remote.php/dav/files/<loginName>/`),
  validated with PROPFIND Depth 0 (R2); files-only flow without CalDAV/CardDAV discovery (R4);
  tested/untested server labels (R5).
- Gate: unit tests for files-root derivation and validation; device: add a files-only
  account against rclone and a Nextcloud account with Files on.

### Phase 5: DocumentsProvider (read and write)

Files: new `com.davy.files.DavyDocumentsProvider.kt`, `ProxyReadCallback.kt`,
`UploadOnCloseFile.kt`, `FileUploadWorker.kt`, `AndroidManifest.xml`, conflict notification.

- R6 to R15: roots, children with `EXTRA_LOADING`, flags, create, delete, rename, move, copy,
  offline refusal, proxy file descriptor reads with 1 MiB blocks, write via temp file and
  upload on close, upload as a WorkManager job.
- Gate: device on the SM-A356B against Docker Nextcloud and rclone: acceptance criteria
  1, 2, 3 and 5 from the spec; logcat free of `StrictMode` and ANR warnings while browsing.

### Phase 6: Cache, pins and the Files tab

Files: `FileRepository.kt` (pins), new `PinSyncWorker.kt`, `SyncManager.kt` and
`SyncWorker.kt` (`SYNC_TYPE_FILES`), `AccountDetailScreen.kt` (fifth tab), new
`FilesTabContent.kt` and `FilesViewModel.kt`, settings for cache limit and Wi-Fi-only pins.

- R16, R17, R19: LRU eviction, recursive folder pins with size preview, queued uploads
  for dirty pinned files, Wi-Fi-only constraint for the pin worker only.
- Gate: unit tests for LRU eviction and pin refresh decisions (Room in-memory + MockWebServer);
  device: acceptance criterion 4 (airplane mode).

### Phase 7: Nextcloud extras

Files: `WebDavFileClient.kt` (preview, OCS shares), `DavyDocumentsProvider.kt`
(`openDocumentThumbnail`, `querySearchDocuments`), `FilesTabContent.kt` (share dialog).

- R18 thumbnails (first confirm the preview parameters on the Docker Nextcloud),
  R20 search, R21 share links with reuse.
- Gate: MockWebServer tests for OCS create and reuse and for SEARCH body; device:
  acceptance criterion 7.

### Phase 8: Release path

- Completion ledger over R1 to R29 and acceptance criteria 1 to 9.
- Upgrade test: install 1.2.1, add data, install 1.3.0 debug over it (criterion 8).
- TOFU device test against a self-signed HTTPS endpoint (criterion 6). The quick tunnel
  terminates TLS with a public certificate, so this needs rclone serving its own
  self-signed certificate on the LAN; the phone reaches it over the lab Wi-Fi.
- Fresh-context risk review (opus) of the full diff with this plan and the spec.
- `whats_new_v1_3_0` in `values/` and `values-de/`, CHANGELOG block with `<en-US>` and `<de-DE>`,
  version mapping in `WhatsNewDialog.kt`, versionCode 17.
- Release gate: ranked findings list to the owner before tagging.

## 3. Parallel work

Phases 1 and 2 touch disjoint files (`NetworkModule` and call sites vs. entities and
`DavyDatabase`) and can run in parallel. Phase 3 depends only on phase 2's client factory
interface, so it can start once that interface exists. Phases 4 to 7 build on 1 and 3 and
share `AccountDetailScreen.kt`, `SyncManager.kt` and the provider, so they run in order.
The parallel question (inline, subagents or sessions) is asked before the first edit.

## 4. Size

New code is mostly in new files: about 12 new Kotlin files plus tests. Existing files with
larger edits: `AddAccountScreen.kt`, `AccountDetailScreen.kt`, `NetworkModule.kt`,
`DavyDatabase.kt`, the CalDAV/CardDAV call sites for the client factory. Phases 2 and 5 carry
most of the risk.

## 5. Where the plan can stop

- After phase 2: TOFU alone is a useful release (self-signed NAS for CalDAV/CardDAV) and
  could ship as 1.2.2 if the owner changes D21.
- After phase 5: a read-write mount without pins and Nextcloud extras is usable on its own.
- Phases 6 and 7 add value but nothing earlier depends on them.
