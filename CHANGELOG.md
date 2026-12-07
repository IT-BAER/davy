# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [1.3.0] - Unreleased

<en-US>
### Added
- Files: your server files appear in the Android Files app. Browse, open, save, create, rename, move, copy and delete, on Nextcloud and any WebDAV server
- Files-only accounts for WebDAV servers without calendars or contacts, such as a NAS share
- A Files tab per account: keep files and folders offline, see how much space the cache and offline files use, set the cache limit and clear the cache
- Offline files refresh with the account's sync interval, optionally only on Wi-Fi; a file saved without a connection uploads when the network returns
- Nextcloud: thumbnails and search in the Files app, and "Copy public link" for files and folders. An existing read-only link is reused
- Self-signed certificates: DAVy shows the certificate's SHA-256 and asks once. If a trusted certificate changes, sync stops and a notification shows the old and new fingerprint

### Changed
- A file saved while the server copy changed is uploaded as a conflict copy next to it, so nothing is lost
- Large uploads to Nextcloud are sent in chunks

### Fixed
- Contacts with &, < or > in their details now show correctly. Contacts stored with the wrong text are downloaded again once
- Changed contacts reach the right address when Nextcloud runs in a subfolder
</en-US>

<de-DE>
### Neu
- Dateien: Deine Serverdateien erscheinen in der Android-Dateien-App. Durchsuchen, öffnen, speichern, anlegen, umbenennen, verschieben, kopieren und löschen, auf Nextcloud und jedem WebDAV-Server
- Konten nur für Dateien, für WebDAV-Server ohne Kalender oder Kontakte, zum Beispiel eine NAS-Freigabe
- Ein Dateien-Tab pro Konto: Dateien und Ordner offline verfügbar halten, Speicherbedarf von Cache und Offline-Dateien sehen, Cache-Grenze festlegen und Cache leeren
- Offline-Dateien werden im Sync-Intervall des Kontos aktualisiert, auf Wunsch nur über WLAN; eine ohne Verbindung gespeicherte Datei wird hochgeladen, sobald das Netz zurück ist
- Nextcloud: Vorschaubilder und Suche in der Dateien-App sowie „Öffentlichen Link kopieren“ für Dateien und Ordner. Ein vorhandener schreibgeschützter Link wird wiederverwendet
- Selbst signierte Zertifikate: DAVy zeigt den SHA-256 des Zertifikats und fragt einmal. Ändert sich ein vertrautes Zertifikat, stoppt die Synchronisierung und eine Benachrichtigung zeigt alten und neuen Fingerabdruck

### Geändert
- Eine Datei, deren Serverkopie sich inzwischen geändert hat, wird als Konfliktkopie daneben hochgeladen, damit nichts verloren geht
- Große Uploads zu Nextcloud werden in Teilen gesendet

### Behoben
- Kontakte mit &, < oder > in ihren Angaben werden jetzt richtig angezeigt. Falsch gespeicherte Kontakte werden einmal neu geladen
- Geänderte Kontakte gehen an die richtige Adresse, wenn Nextcloud in einem Unterordner läuft
</de-DE>

## [1.2.1] - 2026-10-27

<en-US>
### Fixed
- Synology NAS: contacts from Synology Contacts are now imported. The address book was found, but its contacts never reached the Contacts app
- Contact changes and deletions now reach the right address on servers other than Nextcloud
- Contacts are now downloaded right after adding an account, instead of only at the next sync
</en-US>

<de-DE>
### Behoben
- Synology NAS: Kontakte aus Synology Contacts werden jetzt importiert. Das Adressbuch wurde gefunden, aber die Kontakte kamen nie in der Kontakte-App an
- Geänderte und gelöschte Kontakte gehen bei anderen Servern als Nextcloud jetzt an die richtige Adresse
- Kontakte werden jetzt direkt nach dem Hinzufügen eines Kontos geladen, nicht erst bei der nächsten Synchronisierung
</de-DE>

## [1.2.0] - 2026-10-24

<en-US>
### Fixed
- Synology NAS: calendars are now found as well as contacts. Synology Calendar points discovery at an internal address, which DAVy now maps back to your server
- A full DAV address such as https://example.com/caldav/ is now tried exactly as entered, including the trailing slash
- Calendars and contacts are searched separately, so a server that announces only one of them through the standard discovery address is still fully detected
- The test button on the add-account screen no longer cuts off its German "failed" label

### Security
- Account discovery no longer follows a redirect from HTTPS to plain HTTP, so your credentials are never sent unencrypted
</en-US>

<de-DE>
### Behoben
- Synology NAS: Kalender werden jetzt zusätzlich zu Kontakten gefunden. Synology Calendar verweist die Erkennung auf eine interne Adresse, die DAVy jetzt auf deinen Server zurückführt
- Eine vollständige DAV-Adresse wie https://example.com/caldav/ wird jetzt genau wie eingegeben versucht, inklusive abschließendem Schrägstrich
- Kalender und Kontakte werden getrennt gesucht, damit ein Server, der nur einen der beiden Dienste über die Standard-Erkennungsadresse meldet, trotzdem vollständig erkannt wird
- Die Test-Schaltfläche beim Hinzufügen eines Kontos schneidet die Beschriftung „Fehler“ nicht mehr ab

### Sicherheit
- Die Kontoerkennung folgt keiner Weiterleitung mehr von HTTPS auf unverschlüsseltes HTTP, deine Zugangsdaten werden also nie unverschlüsselt gesendet
</de-DE>

## [1.1.5] - 2026-09-08

<en-US>
### Fixed
- Contact sync no longer downloads every vCard once an hour just to check for deletions, which cuts mobile data and battery use substantially
- The hourly WebCal refresh no longer triggers a second full CalDAV sync
- Contact and calendar edits made while a sync is already running are retried instead of dropped
</en-US>

<de-DE>
### Behoben
- Die Kontaktsynchronisation lädt nicht mehr stündlich alle vCards herunter, nur um Löschungen zu erkennen, das spart deutlich mobile Daten und Akku
- Die stündliche WebCal-Aktualisierung startet keine zweite vollständige CalDAV-Synchronisation mehr
- Änderungen an Kontakten und Terminen während einer laufenden Synchronisation werden wiederholt statt verworfen
</de-DE>

## [1.1.4] - 2026-03-18

<en-US>
### Fixed
- Detect Cloudflare blocks for CalDAV/CardDAV and show a specific fix hint
- Prevent blocked WebDAV requests from appearing as generic authentication failures
- Improve DAV discovery and sync fallback handling for 403/404 responses
</en-US>

<de-DE>
### Behoben
- Erkennt Cloudflare-Blockierungen bei CalDAV/CardDAV und zeigt einen konkreten Lösungshinweis
- Verhindert, dass blockierte WebDAV-Anfragen als allgemeine Authentifizierungsfehler erscheinen
- Verbessert DAV-Erkennung und Sync-Fallback bei 403/404-Antworten
</de-DE>

## [1.1.3] - 2026-03-12

<en-US>
### Fixed
- Fixed false "authentication failed" notifications appearing even when sync completes successfully
- Removed spurious notification triggers from CalDAV/CardDAV principal discovery
- Improved HTTP error classification to prevent false positives from unrelated error messages containing status codes
</en-US>

<de-DE>
### Behoben
- Falsche „Authentifizierung fehlgeschlagen"-Benachrichtigungen behoben, die trotz erfolgreicher Synchronisation angezeigt wurden
- Fehlerhafte Benachrichtigungsauslöser aus CalDAV/CardDAV Principal Discovery entfernt
- Verbesserte HTTP-Fehlerklassifizierung zur Vermeidung von Fehlalarmen
</de-DE>

## [1.1.2] - 2026-03-11

<en-US>
### Added
- "Re-authenticate with Nextcloud" button in account settings — re-establishes credentials via Nextcloud Login Flow V2 when app passwords are revoked server-side
- Informational hint for App Password accounts explaining the authentication method

### Fixed
- Deep-link navigation not working when the app was already running
</en-US>

<de-DE>
### Hinzugefügt
- Schaltfläche „Erneut mit Nextcloud authentifizieren" in den Kontoeinstellungen — stellt die Anmeldedaten über Nextcloud Login Flow V2 wieder her
- Informationshinweis für App-Passwort-Konten

### Behoben
- Deep-Link-Navigation korrigiert, wenn die App bereits im Vordergrund lief
</de-DE>

## [1.1.1] - 2026-03-04

<en-US>
### Fixed
- Fixed a bug introduced in v1.1.0 where upgrading from earlier versions could reset all app data (accounts, calendars, contacts, tasks)
- Added complete database migration path covering all versions from the initial release to the current schema (v7 → v19)
</en-US>

<de-DE>
### Behoben
- Fehler behoben, durch den beim Update von älteren Versionen alle App-Daten zurückgesetzt werden konnten
- Vollständiger Datenbankmigrationsweg für alle Versionen seit der Erstveröffentlichung (v7 → v19)
</de-DE>

## [1.1.0] - 2026-02-28

<en-US>
### Added
- Full CalDAV task sync with VTODO standard compliance
- 10 new task properties: location, URL, geo, organizer, recurrence (RRULE/RDATE/EXDATE), classification, categories, and related tasks
- Overdue task indicators in the task list
- DURATION fallback when DUE date is missing

### Changed
- Kotlin 2.0.21, Compose 1.7.6, Material 3 1.3.1 upgrade
- Database schema v19 with safe migration
- Improved iCalendar parsing with robust DTSTART/DUE date handling
- Proper timezone support for task dates
- Improved enum handling for task status values
- Better compatibility with industry CalDAV standards
</en-US>

<de-DE>
### Hinzugefügt
- Vollständige CalDAV-Aufgabensynchronisation nach VTODO-Standard
- 10 neue Aufgaben-Eigenschaften: Ort, URL, Geo-Koordinaten, Organisator, Wiederholung, Klassifizierung, Kategorien und verknüpfte Aufgaben
- Überfälligkeitsanzeige in der Aufgabenliste
- DURATION-Fallback wenn kein Fälligkeitsdatum gesetzt ist

### Geändert
- Kotlin 2.0.21, Compose 1.7.6, Material 3 1.3.1 Upgrade
- Datenbankschema v19 mit sicherer Migration
- Verbesserte iCalendar-Analyse mit robuster Datumsverarbeitung
- Korrekte Zeitzonen-Unterstützung für Aufgabendaten
- Bessere Kompatibilität mit CalDAV-Industriestandards
</de-DE>

## [1.0.2] - 2025-12-30

<en-US>
### Added
- Translations for all 15 languages (ES, FR, PT, IT, NL, PL, RU, AR, HI, ID, JA, KO, TR, ZH)
- Translated Privacy Policy & Terms
- New Feedback & GitHub links

### Fixed
- CI/CD dependency issues
</en-US>

<de-DE>
### Hinzugefügt
- App jetzt in 15 Sprachen verfügbar
- Datenschutzerklärung & AGB übersetzt
- Neue Feedback- & GitHub-Links

### Behoben
- CI/CD-Prozesse optimiert
</de-DE>

## [1.0.1] - 2025-11-25

<en-US>
### Added
- Privacy Policy and Terms of Service
- Onboarding experience for first-time users
- "What's New" dialog after updates
- Send Feedback option in Settings
- Expanded FAQ with Open Source and Help sections
</en-US>

<de-DE>
### Hinzugefügt
- Datenschutzerklärung und Nutzungsbedingungen
- Onboarding für Erstnutzer
- "Was ist neu"-Dialog nach Updates
- Feedback-Option in den Einstellungen
- Erweiterte FAQ (Open Source & Hilfe)
</de-DE>
