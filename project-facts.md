# project-facts.md — Stable orientation map (orchestration)

Cold-start map so agents do not hunt or invent wrong procedures. Anything discovered that would help the *next* agent is a **candidate** to add here (short pointer). Merge process validates and prunes if large.

Read in full early on startup/new cycle.

## Manage Vehicles (drawer)
- Route **`managevehicles`** is the paddle seed screen (`ManageVehicles2Screen` composable). The retired drag-crop screen is documented in `docs/obsolete/MANAGE_VEHICLES_DRAW.md`.

## Build and commit
- **Standard build:** debug
- **Test build:** qa
- Build: `./build_app --standard --test`. Never `--play`: it needs David at a terminal.
- Commit: the same flags, then `"<message>"|@<msg_file> <paths...>` (commits exactly the named paths, builds, and tags builds)

## App docs (master `docs/`)
- `README.md` — GitHub front page
- `docs/README.md` — index
- `docs/OVERVIEW.md` — product story
- `docs/QUICK_GUIDE.md` — short use
- `docs/reference/FILL_CAMERA.md` — dash, pump, location
- Locked contracts: `docs/specs/` (code is wrong if it disagrees)
- Coordinates: ICRS or raw pixel integers (`docs/specs/ISOTROPIC_COORDINATE_SPEC.md`)

## Sandbox (dev-ai-interaction)
- Absolute path: `@@ORCH_ROOT@@/@@SANDBOX_PATH@@/`
- `latest-report/heatmap/tablet/` — captured tablet det-heat set. Future pump runs do not write `pump_reports/heatmap/`.
- `@@SANDBOX_PATH@@/plans/` — designated active plan (user names exact file)
- `@@SANDBOX_PATH@@/historical-plans/` — archived plans
- **TODO-linked plans/research:** keep paths referenced by **open** (`- [ ]`) TODO items in `plans/`/`research/`. If the plan is obsolete, **close/eliminate the TODO** then archive. Do not leave open TODOs pointing at dead plans.
- `@@SANDBOX_PATH@@/implementation-failure-logs/` — scan on planner startup / recovery
- `@@SANDBOX_PATH@@/PRs/PR-<branch>.md` — local PR docs for Master
- Planner prompt: `.grok/prompts/packs/planner.pack` in the worktree. Not a sandbox file.
- Pump BufferSet A/B who-writes-what: `@@SANDBOX_PATH@@/research/bufferset-use.md` (inventory). Spec remains `docs/specs/BUFFER_SET_SPEC.md`.
- Pump rot 7-seg dest/clear: photo is `A.p` (never JPEG/warp dest). Overlay is `B.p` (clear once per column, then accumulate). Look-ink dest is `B.s` origin crop after native (`clear` then warp from `B.p`). Rec flatten dest is `A.s` (`clear` then warp from `A.p`). Detail: `@@SANDBOX_PATH@@/research/pump-rot-column-buffers-20260904-2206.md`.
- Pump rot 7-seg walk is u/v math on the photo plane (`A.p` gray; tint `A.s` at photo size). Look-bin is an A.s/B.s view ≤ photo. Overlay paint is inside seed u/v. White = walk ink (on and off seed); purple = too-wide/too-tall only. Warp is look-ink JPEG + rec only (not a uv search canvas). Rot look-ink dest is the k-pad union scaled so seed short-axis is 96.
- Pump look-ink outlines: red = seed, blue = official (final walk after jump/retract), yellow = jump-far / retract-start (not the walk rect). Draw on the encode Mats (`dest.mat` / `dest.uvMat`). `AnnYuv` exhaustive `when` (includes WHITE); no `else` / unknown→white fallback.
- Pump look-ink JSON/HTML: `inkSeed` / `inkBlue` / `inkYellow` are thr-ink pixel counts (includes poison-ink; not post-poison look-bin). 7seg `fill` = (nLookBin + nRecovered) / red area after poison (recovered = poison ink 8-connected to look-bin). 7-seg look_ink has `attempts[]` (per-evaluate thr/fill/keep/poison); energy has none. Energy look-ink counts dest/energy U8 `>0` in the same three rects.

## Device / crash logs
- Prefer `adb logcat -d` (or device-specific) into sandbox once; analyze locally. Do **not** start broad `find … *.log` hunts on the host.

## At orchestration root
- `.gradle-shared/` — **orch leftover** Maven/JDK/wrapper cache. Not agent `GRADLE_USER_HOME` (landlocked worktrees must not write orch).
- `.android-shared/` — **orch**: canonical debug keystore to **copy**. Not a live agent `ANDROID_USER_HOME`.
- `orch_root=` in gitignored `project.config` — absolute orchestration root. Worktrees do **not** guess via `../.gradle-shared`. Resolve: `./orch/ve-resolve-orch`. `update-rules.sh` / `setup_agent.sh` stamp it.
- Per worktree writes: `app/build/`, `.gradle/` (project incremental only), `.gradle-home/` (`GRADLE_USER_HOME` — shared caches; `build_app`/`deploy` wipe `daemon/` before and after Gradle), `.android-shared/` (`ANDROID_USER_HOME`, seeded from orch keystore). `build_app` wipes `app/build` intermediates/generated/kspCaches when those dirs are not owned by the current user (same-uid incremental stays). Kotlin in-process via `gradle.properties` + `-P`/`-D` (do not grant Landlock on `~/.local/share/kotlin`).
- AGP Maven `aapt2` zip mode is 0644 (transform cache drops +x). `build_app`/`deploy` pass `-Pandroid.aapt2FromMavenOverride` to the newest executable SDK `build-tools/*/aapt2` from this worktree `local.properties` `sdk.dir` (`ve_aapt2_from_sdk` in `orch/ve-resolve-orch`). Do not commit an absolute SDK path in `gradle.properties`.
- Git LFS: unscheduled Paddle **server** dets (`third_party/paddle/exp_det_ab_unscheduled/PP-OCR*_server_det_*.nb`) — never APK; GitHub 100 MiB hook. Also the large experiment models under `app/src/{arm64,x86_64}/paddle-models/exp_models` (PP-OCRv6_medium det/rec, en_PP-OCRv5_server_rec). Need `git-lfs` on PATH (`sudo apt install git-lfs`) and `git lfs pull` (needed to build qa). Pointers in `.gitattributes`. See `docs/obsolete/EXPERIMENT_DET_MODELS.md`.
- Launch master from `master/` (`./run-grok-master` there). Orch `./run-grok-master` binds `--worktree` to orch.
- `ENGINEERING_LOG.md` — append only via `./orch/append-to-engineering-log`
- `TODO.md` — future backlog via `./orch/todo-append` / `./orch/todo-close`
- Launchers: `run-grok-orchestrator`, `run-grok-master`, `run-grok-planner`, `run-grok-coder`, bare `run-grok` (@@PRIMARY_USER@@). All exec grok with `--no-alt-screen` and `--minimal` via `.grok/lib/grok-launch-common.sh`.
- `env` — `source ./env` sets umask 002; if session groups stale, re-execs shell via setuid `ve-refresh-shell` (no full desktop logout). One-time: build + `sudo chmod 4755 ve-refresh-shell` (or `sudo ./fix-perms`). Never `newgrp` for multi-group. See `./env how-to-fix-groups`
- **Deploy:** `./deploy` installs the APKs recorded by the last `./build_app --standard` (or `--test`) for each device's ABI (flavor APK from `ro.product.cpu.abilist`; reads `app/build/outputs/build_app/*.json`). `-r` / `--rebuild` runs `build_app` first. Version from APK `versionName` when not rebuilding. Human-only (agents do not run `./deploy` / `adb install`). After merging stacked wrappers, human publishes orch via `./publish-stacked-wrappers-to-orch --apply` from `master/`, then orch `./update-rules.sh` (no `--force`).
- Scripts: `update-rules.sh`, `build_app` and `deploy` (no raw gradlew; both pass `--no-daemon`; deploy wipes `kspCaches`/`intermediates`/`generated` and **fails fast** if residual foreign 2755 dirs block wipe), `orch/get-builds-tag.sh`, `fix-perms` (rare), `setup_agent.sh` — on success **exec**s a shell in the new worktree with env semantics (`VE_ENV_CWD` + setuid `ve-refresh-shell` for full groups + umask 002). `project.config` is gitignored; setup seeds it before checkout. **`ve-refresh-shell` binary is not in git** (setuid root + arch-specific); source `ve-refresh-shell.c` is tracked. Install/deploy with `./install-ve-refresh-shell.sh` [dir|`--all`] — called from `setup_agent`, `fix-perms`, and `update-rules` so each worktree gets a correct root:root 4755 binary. `run-as-primary` similarly gitignored. `remove_worktree.sh`, `generate_pr.sh`, `cleanup_pr.sh`
- **Launcher umask:** `run-grok*` set `umask 002` **inside** `sudo -u <role>` (not only in the parent shell). Parent-only umask is ignored by sudo → agents create 2755 build dirs.
- **Debug keystore:** one key only — orch `.android-shared/debug.keystore` (same SHA as @@PRIMARY_USER@@). Launchers/`env`/`build_app`/`deploy` set `ANDROID_USER_HOME` to the **worktree** `.android-shared`. Foreign keys cause `UPDATE_INCOMPATIBLE` on devices.
- Master merge: `./orch/install-merge-drivers.sh`, then `./orch/merge-branch-into-master.sh <branch>` (`git merge --no-ff --no-commit`; index-first fallback). Drivers in `git-merge-drivers/`: `ve-englog` (branch tail appended via `orch/append-to-engineering-log`), `ve-special-ours` (keep master TODO/project-facts), `ve-versioncode` (larger `app/versionCode.txt` base). Every merge re-validates TODO (`./orch/todo-close`) and project-facts (prune) against the **branch delta**. Handoff/recovery: `docs/reference/ORCHESTRATION_MERGE_INFRA_SYNC.md`.
- **Worktree file deploy:** copying tracked files into agent-N/master without a commit dirties the tree and **blocks `./build_app`**. Prefer `./update-rules.sh` (cp + per-worktree commit). Ad-hoc `cp` of tracked paths must be followed by commit on that worktree. Gitignored binaries (`ve-refresh-shell`) do not need commit.
- `.grok/config.toml` + `.grok/hooks/` + `.grok/skills/` (prepare-local-pr, master-merge)
- `MASTER_AGENT_MANDATE.md` — Master review/merge SoT
- `standard-plan-compliance-block.md` — cite by path in plans
- `docs/ENVIRONMENT_SETUP.md` — plain `master` clone build + multi-worktree host setup; in-repo prebuilts vs external rebuilds (on orch + synced to app worktrees)
- Ground-truth fixtures on **orchestration root** (not versioned with app): `ground_truth.json`, `ground_truth_odo.json`. Sandbox `latest-report` scripts often resolve `~/git/VehicleExpenses-automated/ground_truth_odo.json`. Do not delete. Untracked cousins (`processed_ground_truth.json`) are disposable.
- Host installers (`grok-install.sh`, `antigravity-install`) are **local only** (gitignored); `run-*` launchers sync to worktrees. `./update-rules.sh` skips worktree-ahead/dirty paths unless `--force`; supports `--dry-run`.

## Application ABI / Paddle assets
- Production OCR (debug, release, Play): `PP-OCRv6_tiny_det` + `en_PP-OCRv5_mobile_rec` embedded into `libpaddle_models.so` via CMake `.incbin` from `third_party/paddle-models/artifact/app/{armv8,armv7,x86_64}/` on all three ABIs (arm64 fp16 `*_armv8.nb`, armv7 and x86_64 fp32; keys `paddle/exp_models/{det,rec}/<id>_<arch>.nb`). Paddle pin sha `3286394e5d8126795bfa1bd564aea34636673545`. Play `abiFilters` are arm64-v8a, armeabi-v7a, and x86_64. Dictionary: `app/src/main/assets/paddle/en_PP-OCRv5_mobile_rec_dict.txt` (same text as the qa v5 dict). Qa (`VE_EMBED_EXP_DET`) also embeds pin `{det,rec_v3}_<arch>.nb` from those same artifact dirs (keys `paddle/prod_u8fp16/` arm64, `paddle/prod_u8fp32_u8/` armv7 + x86_64) plus the experiment list where the file exists. The two production keys appear once, from the pin. Pin dict `app/src/main/assets/paddle/en_dict.txt`. `exp_det_ab/product_det_<arch>.nb` is qa-only. Unscheduled nbs stay in `third_party/paddle/exp_det_ab_unscheduled/` and are not in the APK.
- Runtime: `third_party/paddle/artifact/jni/{arm64-v8a,armeabi-v7a,x86_64}/`, `third_party/paddle/artifact/PaddlePredictor.jar` (the app reads them there; no copies under `app/`)
- JNI builds: arm64-v8a tailored + fp16; armeabi-v7a tailored + int8; x86_64 slim thin jni + `libpaddle_light_api_shared.so` (not tailored)
- Product ABIs: arm64-v8a + armeabi-v7a + x86_64 flavor APKs (`useLegacyPackaging = false`). The light-SO stamp (`BuildConfig.PADDLE_SO_STAMP`) is computed by `app/build.gradle.kts` from the three pin light SOs and changes when any of those SOs is rebuilt; sizes are in `third_party/paddle/SOURCE.md` (Verified products).

## Versions and F-Droid
- `app/versionCode.txt` is the base; store versionCode is base×10 + digit (play 0, armv7 1, arm64 2, x86_64 3). `versionName` is `./android-build-info version-name` (newest build-input commit).
- F-Droid recipe: `fdroid/com.davidlang.vehicleexpensesautomated.yml` (three Builds entries, one unsigned APK each; CurrentVersionCode is the x86_64 code). Listing: `fastlane/metadata/android/en-US` (changelogs named `<versionCode>.txt`). Check with `./android-build-info fdroid check`. The next `./build_app --play` regenerates the recipe.

## Worktree layout
- App worktrees (`agent-N/`, `master/`): `app/` + root scripts + symlink `dev-ai-interaction -> ../@@SANDBOX_PATH@@`
- Orchestration root: source of brain for `update-rules.sh`; may lack `app/` depending on layout mode
- Sessions: human `cd`s into worktree once, then launcher; agents keep that cwd (no per-command `cd && helper`)

## Permissions targets
- Source: dirs **2775**, files **664**, umask **002**
- Build: dirs **2770**, files often **660**
- See `docs/specs/PERMISSIONS_MODEL.md`

Update only with orientation facts valid for future work. Effort/plan details → plan file or ENGINEERING_LOG.

## First-party libraries

- Library hosts: `~/git/remotetable`, `~/git/extractmail`
- The app consumes them as pins under `third_party/{remotetable,extractmail}` (`libpin.toml`, `artifact/*.aar` via `fetch-deps`/`get-artifacts`).
- Staging leftovers: `@@SANDBOX_PATH@@/subprojects/`.

## project.config (local only — all multi-agent hosts)
- **Never commit** `project.config` (usernames, binary paths, sandbox dir). Track `project.config.example` only.
- Applies to VE **and** first-party library hosts (`~/git/remotetable`, `extractmail`). Same rule for any third_party consumer machine.
- Seed: copy example → `project.config` on each machine/worktree. Filters/smudge need the local file.
- Library `update-rules.sh` does **not** update VE `third_party/<lib>/src` worktrees (co-dev checkouts, not dedicated lib agents).

- Launchers: thin run-grok* + .grok/prompts/packs on VE and lib hosts; local PR skills prepare-local-pr / master-merge; sandbox_dir (VE dev-ai-interaction, libs sandbox).

- Third-party pin promote (optional): `promote-third-party-pins.sh`.

- Multi-user git (all hosts): `.git` group **@@SHARED_GROUP@@** (not @@CODE_GROUP@@), dirs **2770** setgid, `core.sharedRepository=group`. Doc: `docs/reference/MULTIUSER_GIT_VE_PARITY.md`. Repair: `./fix-multiuser-git-hosts.sh` (VE + libs + orchestration-example) or `./fix-ve-git-shared.sh` (VE only). Run as **@@PRIMARY_USER@@** with sudo. Partial chgrp of `.git` top only is insufficient — children re-infect via setgid. **Hooks must not** run `fix-perms --all` or chown/chmod common `.git` (see PERMISSIONS_MODEL).
- Session Landlock: `agent-landlock` + wire in `.grok/lib/grok-launch-common.sh`; always grants `$HOME/.grok` (session/trust). Smoke: `./orch/landlock-smoke-matrix`. Publish: `./deploy-landlock-fix.sh [--commit] [--also-ve]`.
- Grok confinement: sandbox profile (`extends=read-only`, generated `.grok/sandbox.toml`). Cursor launchers still use `agent-landlock`. Planner writes `work-history/` (root `TODO.md` and `ENGINEERING_LOG.md` are symlinks).
- Grok 1.0 free-form (primary/orch): optional `GROK_SANDBOX=workspace` and/or `GROK_WORKTREE=1|name` (or args after `--`). Does **not** enable native plan mode. Local pool dir `grok-worktrees/` (gitignored). Master: Grok worktrees for merge **dry-run** only; final merge on real `master/`.
- Stance: avoid native plan mode for multi-agent; capability_mode not general policy; personas held; memory ⊂ project-facts; `/goal` `/deep-research` workflows opt-in. Completeness Stop hook opt-in: `VE_STOP_COMPLETENESS=1` (`.grok/hooks/stop-completeness-gate.*`).
- The coding model is the one in that OS user’s Grok config. `grok -c` keeps the stored session model. Planner launchers set `GROK_SUBAGENTS=0` and `GROK_WORKFLOWS=0`. Coder launchers set `GROK_WORKFLOWS=0`. Process is `AGENT_MANDATES.md`.
- **Permission blocks:** authoritative rule is **`AGENT_MANDATES.md` §1.1** (report; do not work around). Orientation only here.

## Sign-in and location
- Google and Microsoft sign-in use AppAuth (OAuth 2.0 PKCE; `OAuthTokenStore`; redirect scheme from `manifestPlaceholders.appAuthRedirectScheme`). Client IDs come from `-PveGoogleOAuthClientId` / `-PveMicrosoftOAuthClientId` (default empty) or Settings. No MSAL, Google Sign-In, or Play Services in the app (F-Droid build). Location uses `LocationManager` (`ui/util/CaptureLocation.kt`).

## Google Sheets destination sign-in
- Before changing spreadsheet Google sign-in: `GoogleSheetsAuth.spreadsheetDestinationSignInIntent` requests spreadsheets plus `drive.file` and `drive.readonly` in one flow. Do not drop the Drive scopes. Photo backup stays `GoogleDriveAuth.signInIntent` (`drive.file` only). Setup note: `docs/user-manual/manual.md` example "add Google Sheets".

## Translations
- Contract: `docs/facts/translations.md`.
- **Build:** `./build_app --standard --test`. Never `--play`.
- **Commit:** those flags, then `"<message>"|@<msg_file> <paths...>`.

## Review after implement
- Record HEAD before the executor starts. Each phase: `git diff` that phase's paths against that phase's observable, then commit and build green before the next phase. Before handoff, re-read the plan once.
- A plan line `Review: diff` starts one reviewer. Prompt is the plan path and `<recorded>..HEAD`. Diff that range only. Check the plan's Critical Files and Acceptance lines. Reply in chat. Do not diff `master..<branch>`.
- A deletion, a doc edit, or a pin bump omits `Review: diff`.
- A reviewer `STATUS: FAIL` names a bug: the executor fixes that bug, then the reviewer runs again on the new range.
