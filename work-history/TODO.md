# TODO

Backlog only. Completed items → `CHANGELOG.md` § Backlog completed. Journal → `ENGINEERING_LOG.md`.

- [x] History purge: strip git blobs >100MB (fat Paddle JNI); see `docs/reference/GIT_HISTORY_OVERSIZE_BLOB_PURGE_20260713.md` (2026-07-13).

## Backlog (native / paddle)
- [ ] True `LITE_BUILD_TAILOR` for **x86_64** emulator (space only; prod-path speed matches fat kernels)
- [ ] True `LITE_BUILD_TAILOR` for **armeabi-v7a** or drop the ABI (space only if kept)
- [x] Strip debug information and excessive logging from Paddle Lite **x86_64** Android build (binary size)
- [ ] **16KB page size alignment:** rebuild OpenCV, rclone/gomobile, and other prebuilt `.so` libs with 16KB ELF segment alignment (see `docs/reference/16k-pages-compatibility-notes.md`)

## Backlog (OCR / alignment / identity)
- [ ] **Dashboard Polarity:** refine polarity detection beyond simple corner sampling (Algorithm A/B fallback)
- [x] **Conflict resolution:** field-level UI for multi-device sync column conflicts + wire `ConflictResolutionScreen` into identification flow for ambiguous matches (`ConflictResolutionScreen` **exists**; identification wiring incomplete)
- [ ] **Landmark management:** add ability to remove landmarks (not only ignore-crop); improve landmark CRUD in Manage Vehicles
- [x] **BufferSet anti-pattern audit:** eliminate cached `Mat`/`Slice` pointer aliases repo-wide (see `docs/specs/BUFFER_SET_SPEC.md`)

## Backlog (sync / settings / data model)
- [ ] Multi-currency normalization: convert amounts to a standard currency using exchange rates (row storage done)
- [ ] Expense multi-vehicle picker UI + multi-page receipt capture UX (schema/sync ready)
- [ ] Import **fill data** and **expense receipts** from email and/or file pickers (not only camera / gallery)
- [ ] **Email hook:** receive/import fill and expense data via email intent or similar
- [ ] **OnlyOffice / Collabora** tabular sync (catalog + DeferredTabularBackendStub present; **real backends still TODO** — prior “spike NO-GO” was API approach; product still wanted)
- [x] **MSAL app registration:** obsolete; MSAL removed in ed4bef694 (replaced by AppAuth), no placeholder `msal_auth_config.json` remains
- [ ] **Deep linking** (not implemented per `docs/reference/NAVIGATION_MAP.md`)

## Backlog (location)
- [x] **Location Lookup Worker:** background POI resolution (Overpass/OSM; `dev-ai-interaction/LOCATION_LOOKUP_WORKER.md`)
- [x] **Troubleshoot missing lat/long:** EXIF from photos; if absent, explicit location permission + capture at save

## Backlog (features / product)
- [ ] **Expense receipt parsing:** OCR/parse store name, cost, line items from receipt photos
- [ ] **ODB-II integration:** live odometer reading
- [x] **Advanced reports and charts** (beyond current Reports screen)
- [ ] **Prepare for Play Store** (signing, listing, policy, release pipeline)
- [x] **Generate UI manual / in-app guide** (expand beyond `docs/reference/USER_GUIDE.md`)
- [x] Quick Fill: Settings default currency/volume to "use system"
- [ ] Quick Fill: GPS-based currency default + locale filter for symbol chooser

## Backlog (engineering / tech debt)
- [x] **Dead code cleanup**
- [ ] **Code optimization / hardening**
- [ ] **Remove pump and alignment experiment UIs** once no longer needed for diagnostics
- [ ] Create `docs/reference/DATABASE_SCHEMA.md`
- [ ] Create `docs/reference/OCR_ENGINE_STRATEGY.md`
- [ ] Create `docs/reference/ALIGNMENT_PIPELINE.md`
- [ ] **NDK as git subproject:** migrate standalone NDK tree to tracked `ndk/` subproject with pinned revision
# Future work

Missed fill logging: fuel added but not recorded so MPG/$/mi cannot span that gap; needs UX + report/side-effect handling

Trip tax-mile reporting (remaining polish): open→open packaging/export if still needed — open-only + Lab trip miles/personal filters shipped via ui-followups

i18n later: language packs for LTR locales; RTL and beyond deferred — see dev-ai-interaction/research/i18n-rtl-and-beyond-languages-20260730.md (odometers/pumps still primarily Western digits; full UI RTL/complex scripts much later)

i18n language packs (later): include Help + user-manual pipeline translation; debug/failure/feedback email templates stay English; RTL/beyond still deferred

Location multi-candidate picker: nearby POIs ranked by distance/accuracy; pick one

Post-save location confirm UI on edit screens (silent worker fill uses confirmed:false)

Reports multi-select vehicle checkboxes + Sum/Average (not Each-only); deferred from efficiency Each-vehicle

Trip miles packaging polish (export labels/annual packs); core open-only + implicit personal shipped


Expense receipt field extraction helper (assistive OCR propose vendor/amount/line items; HITL confirm; offline): research cache + open decisions — dev-ai-interaction/research/expense-receipt-field-extraction-deep-research-20260801.md (also see RECEIPT_PARSING_RESEARCH.md; existing backlog bullet "Expense receipt parsing")

Keep **armeabi-v7a** (aftermarket head units): true LITE_BUILD_TAILOR + pin-build OpenCV fat jni for armv7 (16KB); wire app jniLibs — see plans/paddle-armv7-fp16-and-functional-calib-20260803-plan.md

Pin slim **armeabi-v7a** paddle JNI with strip path; collect third_party/paddle/artifact/jni/armeabi-v7a + app jniLibs

Email loyalty: live Gmail/IMAP production hardening + expense-from-email path still open; fuel Shell/Sam's Room ingest shipped on master

extractmail: browser-based human-confirm extract helper (open file/email; avoid auto-picking non-visible fields)

Vehicle preferred fuel grade/product field for future auto-assignment of loyalty email fills

third_party get-artifacts pick=smart (release/RC/nightly tiers) when from uses globs; fallback mtime

- [ ] Create an iPhone version of the app

Review the user manual against the current app (screenshots and behavior may be out of date)

- [ ] Test the remotetable (including Zoho Sheet) and rclone sync backends, after the code-review bugs are fixed (dev-ai-interaction/research/fix-plan-post-impl-20261028.md)

- [x] First-party libs / row-db backends still need live verification (dev-ai-interaction/plans/first-party-libs-m3-full-migration-roadmap-20260802-plan.md)

- [ ] Sync/fuel merge conflict UI: a reachable resolution screen when one fill's fields contradict (dev-ai-interaction/research/code-review-conflict-resolution-mining-20261015-1905.md)

- [ ] Live verification of remotetable row-db/Firebase backends and standalone Google/Excel CLIs (dev-ai-interaction/research/first-party-libs-remaining-20261125.md)

- [ ] Port HTML field extraction to pure Kotlin in extractmail.aar to replace in-app Shell/Sam's parsers (dev-ai-interaction/research/first-party-libs-remaining-20261125.md)

- [ ] Package and document extractmail Google Apps Script no-install path (dev-ai-interaction/research/first-party-libs-remaining-20261125.md)

- [ ] Package standalone remotetable and extractmail host CLIs (tgz/deb/rpm/OpenWrt/LuCI) (dev-ai-interaction/research/first-party-libs-remaining-20261125.md)

- [ ] Standalone-library OAuth/token handoff for remotetable and extractmail CLIs (dev-ai-interaction/research/first-party-libs-remaining-20261125.md)
