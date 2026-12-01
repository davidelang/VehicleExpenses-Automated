# Environment Setup — Build & Multi-Agent Layout

This is the **source of truth** for bringing up Vehicle Expenses Automated:

1. **Plain app environment** — clean `git clone` of `master` → successful `./build_app` / Gradle assemble.
2. **Full multi-worktree environment** — orchestration root + `master/` + `agent-N/` + shared sandbox (current primary workflow).

Related docs: `docs/specs/PERMISSIONS_MODEL.md`, `README-multi-agent.md`, `AGENT_MANDATES.md` (agent protocol, not host bootstrap).

---

## 1. What is in git vs external clones

### 1.1 No git submodules; third-party dependencies are pinned artifacts

There is **no** `.gitmodules` dependency in this repository. All native and prebuilt libraries are managed under the `third_party/` directory using pinned artifacts (`libpin.toml` contracts):

| Component | In git? | Path | Purpose / Build source |
|-----------|---------|------|------------------------|
| App Kotlin / Compose / Hilt / Room | Yes | `app/src/main/java/…` | N/A (source of truth) |
| JNI / C++ app code | Yes | `app/src/main/cpp/` (`BufferSet.cpp`, `NativeImageUtils.cpp`, headers) | Built by CMake during Gradle |
| LibRaw prebuilt archive & headers | Yes (artifact) | `third_party/libraw/artifact/` | Static library `lib/<abi>/libraw.a` + `include/` |
| OpenCV shared lib & jar | Yes (artifact) | `third_party/opencv/artifact/` | `jni/<abi>/libopencv_java4.so` + `opencv-java.jar` |
| Paddle Lite optimize tool | Yes (artifact) | `third_party/paddle-opt/artifact/` | Host binary `linux-x86_64/opt` |
| Paddle OCR models & tailor lists | Yes (artifact) | `third_party/paddle-models/artifact/` | `app/{armv8,armv7,x86_64}/{det,rec_v3}_*.nb` (embedded into `libpaddle_models.so` via CMake `.incbin`), plus `tailor/` kernel lists |
| Paddle Lite JNI & Java helper | Yes (artifact) | `third_party/paddle/artifact/` | `jni/<abi>/libpaddle_*.so` + `PaddlePredictor.jar` |
| rclone Android AAR | Yes (artifact) | `third_party/rclone/artifact/` | `librclone.aar` (cloud photo sync) |
| RemoteTable AAR | Yes (artifact) | `third_party/remotetable/artifact/` | `remotetable.aar` (Google Sheets backend) |
| ExtractMail AAR | Yes (artifact) | `third_party/extractmail/artifact/` | `extractmail.aar` (RFC 822 / MBOX receipt parser) |
| Paddle OCR dictionary | Yes | `app/src/main/assets/paddle/en_dict.txt` | Apache-2.0 PaddleOCR character dictionary |
| Other AndroidX / Hilt | Maven | `app/build.gradle.kts` | Downloaded by Gradle |

### 1.2 Build Modes

1. **Checked-in pin artifacts (default local / Play Store clone):**
   - Normal clones of `master` or feature branches already contain all artifacts under `third_party/*/artifact/`.
   - No external repository clones, Docker daemons, or Python ML environments are needed.
   - Running `./build_app` or `./gradlew` builds the app directly from the checked-in artifacts.

2. **Full from-source / F-Droid rebuild (no Docker):**
   - In a completely FOSS or F-Droid build environment, checked-in binaries can be wiped and rebuilt from source using `./third_party/fetch-deps`.
   - For Paddle, rebuild order must be: `paddle-opt` -> `paddle-models` -> `paddle` (so `paddle-opt` produces `opt`, `paddle-models` optimizes models and produces tailored operator/kernel lists, and `paddle` compiles tailored lean JNI libraries).
   - Rebuilding without Docker uses `PADDLE_USE_DOCKER=0`, `PADDLE_OFFLINE=1`, `PADDLE_THIRD_PARTY_TARBALL`, and `PADDLE_PY` for Python `< 3.14` with `paddlepaddle`.
   - Debian Bookworm / Ubuntu prerequisites: `build-essential`, `cmake` (3.22.1+), `openjdk-17-jdk`, `python3`, `go`, Android SDK 36, NDK r28c.
   - For detailed build recipes and reproducible hashes, see each library's `third_party/<lib>/SOURCE.md` and `docs/specs/THIRD_PARTY_PIN_BUILDS.md`.

---

## 2. Host prerequisites (plain or multi-user)

| Requirement | Notes |
|-------------|--------|
| **Linux** (this project’s multi-user model is Linux) | macOS may build app sources but permissions helpers assume Linux groups |
| **Git** | Version from `git describe` is baked into `versionName` |
| **JDK 17** | Prefer a full JDK. Toolchain: `jvmToolchain(17)` in `app/build.gradle.kts`. For F-Droid and offline builds with system JDK 17, pass `-Porg.gradle.java.installations.auto-download=false` so Gradle uses the local JDK without network toolchain downloads. |
| **Android SDK** | `compileSdk` / `targetSdk` **36**; platform-tools; build-tools |
| **Android NDK** | Project uses NDK for CMake (e.g. **28.x** on the primary machine). Must be installed under the SDK (`ndk/…`) |
| **CMake 3.22.1** | Requested in `app/build.gradle.kts` `externalNativeBuild.cmake.version` (SDK CMake package is fine) |
| **Network** once | Gradle downloads Maven deps |
| **Optional: `adb`** | Only for device install (`./deploy` — **humans only**) |

### 2.1 Point Gradle at the SDK

Create **`local.properties`** at the repo root (usually **gitignored** / machine-local):

```properties
sdk.dir=/absolute/path/to/Android/Sdk
```

Android Studio generates this automatically. Agents and scripts expect a real SDK path.

### 2.2 Multi-user SDK readability (`ai-coder` builds)

If agents build as a non-primary user:

- NDK sysroot libs (e.g. `libc++_shared.so`) must be group/other-readable.
- As primary, after NDK install/upgrade: `chmod -R a+rX "$ANDROID_SDK_ROOT/ndk"`.
- See `docs/specs/PERMISSIONS_MODEL.md` and sandbox research `ndk-build-permission-failure-ai-coder-*.md`.

### 2.3 Debug signing (one key)

| Item | Location |
|------|----------|
| Canonical keystore | `<repo-or-orchestration>/.android-shared/debug.keystore` (seeded from primary `~/.android/debug.keystore`) |
| Runtime env | `build_app` / `deploy` / `env` / `run-grok*` set `ANDROID_USER_HOME` → **worktree** `.android-shared` (copy from orch if missing) |

Foreign per-user keys cause `INSTALL_FAILED_UPDATE_INCOMPATIBLE` on devices. Phones already on the shared cert stay fine; a device installed with a foreign cert needs **one** uninstall then re-deploy by a human.

---

## 3. Plain environment — `git clone` of `master`

Goal: compile the Android app **without** multi-agent worktrees.

### 3.1 Steps

```bash
git clone <repo-url> VehicleExpenses-automated
cd VehicleExpenses-automated
git checkout master   # if default is not master

# SDK pointer
echo "sdk.dir=$HOME/Android/Sdk" > local.properties   # adjust path

# Optional: group-friendly umask if you will share the tree
umask 002

# Preferred project gateway (commits + tags + assembleDebug):
./build_app "initial smoke"   # or with no dirty files: ./build_app
# assembleDebug now builds three ABI APKs:
#   app/build/outputs/apk/arm64/debug/app-arm64-debug.apk
#   app/build/outputs/apk/x86_64/debug/app-x86_64-debug.apk
#   app/build/outputs/apk/armv7/debug/app-armv7-debug.apk
# ./deploy picks the matching APK from ro.product.cpu.abi (Play AAB/PAD later).

# Or, for a one-off local compile only (not the agent-mandated path):
# ./gradlew --no-daemon assembleDebug
```

### 3.2 Release builds (Play Store vs F-Droid)

- **Play Store 3-ABI AAB (`bundlePlayRelease`):**
  ```bash
  # Commits, builds standard and test flavors, then packages 3-ABI Play bundle (needs human terminal for signing):
  ./build_app --play
  # Optional OAuth client IDs can be passed via Gradle properties if configured:
  # -PveGoogleOAuthClientId="..." -PveMicrosoftOAuthClientId="..."
  ```

- **F-Droid / FOSS per-ABI release APKs (`assemble<Abi>Release`):**
  ```bash
  # Standalone per-ABI release APKs with default (empty) OAuth credentials and offline JDK:
  ./gradlew --no-daemon -Porg.gradle.java.installations.auto-download=false :app:assembleArm64Release
  ./gradlew --no-daemon -Porg.gradle.java.installations.auto-download=false :app:assembleArmv7Release
  ./gradlew --no-daemon -Porg.gradle.java.installations.auto-download=false :app:assembleX86_64Release
  ```

### 3.3 What you get on a plain `master` checkout

Tracked on `master` tip (via normal git history + periodic `update-rules` commits of brain files):

- Full **`app/`** tree, Gradle wrapper, `build_app`, `deploy`
- Mandates / launchers / `fix-perms` (brain files currently present on master as well as orchestration; separation is still evolving — see README)
- **Not** required: orchestration branch, `agent-N/` directories, Grok CLI

### 3.4 What you do *not* need for plain build

- Cloning Paddle / OpenCV / rclone source trees  
- Creating `ai-coder` / groups (single-user primary is enough)  
- `dev-ai-interaction` sandbox (only for agent plans/logs)  
- Grok / Gemini install  

### 3.5 Success criteria

- `./build_app` or `./gradlew assembleDebug` completes **BUILD SUCCESSFUL**
- Flavor APKs:
  - `app/build/outputs/apk/arm64/debug/app-arm64-debug.apk`
  - `app/build/outputs/apk/x86_64/debug/app-x86_64-debug.apk`
  - `app/build/outputs/apk/armv7/debug/app-armv7-debug.apk`
- Native tasks (`configureCMake*`, `buildCMake*`) succeed (NDK readable)

### 3.6 Known doc gap

`CONTRIBUTING.md` still points at `docs/developer-guide.md`, which is **missing**. Prefer **this file** for setup; architecture lives under `docs/specs/`.

---

## 4. Full multi-worktree environment (current primary)

### 4.1 Layout

```
VehicleExpenses-automated/          # orchestration branch (managing root)
├── master/                         # worktree → branch master
├── agent-N/                        # worktrees → feature branches
├── dev-ai-interaction/             # shared sandbox (plans, PRs, logs)
├── .gradle-shared/                 # leftover orch Maven cache (not agent GRADLE_USER_HOME)
├── .android-shared/                # canonical debug keystore (copy into each worktree)
├── ve-resolve-orch                 # print/source orch_root (no parent walk)
├── update-rules.sh                 # push brain FILES; stamp orch_root= in project.config
├── setup_agent.sh                  # create agent-N worktree
├── run-grok-*                      # role launchers
└── build_app, deploy, fix-perms, env, …
```

App worktrees symlink: `dev-ai-interaction` → `../dev-ai-interaction`.

### 4.2 Bootstrap (once on a machine)

1. **Users/groups** (names from `project.config` / example):  
   `ai-code`, `ai-shared`, `ai-sandbox`; users `ai-coder`, `ai-orchestrator`, `ai-planner`, primary `dlang`.  
   See `docs/specs/PERMISSIONS_MODEL.md` and comments in `project.config.example` / `setup-project` (emit-only user commands).
2. **Copy** `project.config.example` → **`project.config`** (gitignored); fill real usernames/paths including absolute **`orch_root=`** (or run `./update-rules.sh` from this root to stamp it on orch + every worktree).
3. Clone or worktree the **orchestration** branch as the managing root (or run `./enable-full-orchestration.sh` from a plain tree for guidance).
4. **`sudo ./fix-perms`** (rare) for systemic ownership/setgid; day-to-day prefer `source ./env`.
5. **`./install-ve-refresh-shell.sh --all`** (or via fix-perms) for setuid group refresh helper.
6. Seed orch **`.android-shared`** (canonical keystore). Worktree `.android-shared` / `.gradle-home` are created on first `env` / `build_app`.
7. Install **Grok CLI** (or Gemini) binaries referenced by launchers (`GROK_BIN` / project.config).

### 4.3 Daily multi-agent flow

```bash
# Managing root (orchestration)
source ./env          # umask 002 + groups; ANDROID_USER_HOME
./setup_agent.sh my-feature
cd my-feature            # or agent-N
../run-grok-coder        # or run-grok-planner / run-grok-master *from that worktree*

# Builds: always inside the worktree
./build_app "msg" changed.kt …

# Deploy: human only, from the same worktree
./deploy
```

After brain/infra edits on orchestration:

```bash
./update-rules.sh --dry-run   # preview COPY vs SKIP (dirty / worktree-ahead protected)
./update-rules.sh             # publish; skips worktree-ahead or dirty paths
./update-rules.sh --force     # always take orchestration content when different
```

Equal content is always a no-op. Host installers (`grok-install.sh`, `antigravity-install`) are **not** in git and are **not** synced; `run-grok*` / `run-antigravity*` **are** synced.

### 4.4 Worktree infra parity checklist

`update-rules.sh` **FILES** list is the contract. On a healthy machine, for each path in `FILES`:

- Present under orchestration root, `master/`, and each `agent-N/`
- **Byte-identical** to orchestration after a successful sync
- Scripts that must be executable: `build_app`, `deploy`, `fix-perms`, `env`, `run-grok*`, etc. (`update-rules` / fix-perms force `+x` on known names)

**Not** in FILES (machine-local or generated):

| Path | Notes |
|------|--------|
| `local.properties` | SDK path; per machine / worktree |
| `project.config` | gitignored secrets/names |
| `app/build/`, `.gradle/`, `.cxx/` | build outputs |
| `ve-refresh-shell` binary | setuid; built by `install-ve-refresh-shell.sh` |
| `run-as-primary` binary | optional setuid helper |
| `.android-shared/`, `.gradle-shared/` | **orch** — canonical keystore + leftover Maven cache. Not live agent homes. Discovery is `orch_root=` in `project.config` (`./ve-resolve-orch`). Worktree `.gradle-home/` (`GRADLE_USER_HOME`, shared caches; `daemon/` wiped around Gradle), `.gradle/` (project incremental), `.android-shared/` (`ANDROID_USER_HOME`), and `app/build/` are per-tree writes. |

### 4.5 Orchestration root vs app worktree

| | Orchestration root | `master/` / `agent-N/` |
|--|--------------------|------------------------|
| Branch | `orchestration` | `master` / feature |
| `app/` + `gradlew` | Often **absent** | Present |
| `./build_app` | Tags only if no gradlew | Full compile + tag |
| `update-rules.sh` | **Source** of brain push | Receiver |
| `setup_agent.sh` | Run here | Creates sibling worktree |

---

## 5. Build gateway rules (both modes)

| Do | Do not |
|----|--------|
| `./build_app` for agent-mandated builds (commit + tag + assemble) | Raw `./gradlew` as the normal agent path |
| Human `./deploy` for install | Agents running `deploy` / `adb install` / `installDebug` |
| `source ./env` if groups/umask wrong | `newgrp` for multi-group restore |

---

## 6. Quick verification recipes

### 6.1 Plain clone build smoke

```bash
test -f local.properties && test -x gradlew
./gradlew --no-daemon :app:assembleDebug
# or ./build_app
```

### 6.2 Infra sync smoke (multi-worktree)

```bash
# From orchestration root — all FILES present and matching (example)
cmp -s build_app master/build_app && cmp -s build_app agent-2/build_app && echo build_app OK
test -x master/build_app && test -x agent-2/deploy
```

### 6.3 NDK readable as coder

```bash
# as ai-coder:
test -r "$ANDROID_SDK_ROOT/ndk/"*/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/aarch64-linux-android/libc++_shared.so
```

---

## 7. Troubleshooting map

| Symptom | First action |
|---------|----------------|
| `libc++_shared.so: Permission denied` | as primary: `chmod -R a+rX "$ANDROID_SDK_ROOT/ndk"` |
| `Unable to delete …/generated/ksp/…` on deploy | Owner wipe of `app/build/generated` or fail-fast message from deploy; ensure group-writable build dirs |
| `INSTALL_FAILED_UPDATE_INCOMPATIBLE` | Copy the canonical `.android-shared/debug.keystore` to the role home; uninstall once on poisoned device; human re-deploy |
| Missing groups / umask | `source ./env` |
| Uncommitted tracked files block `build_app` | Commit via `./build_app msg files…` or restore; after ad-hoc `cp` of tracked scripts, commit or `update-rules` |
| Orchestration `./build_app` “No gradlew” | Expected; compile inside `master/` or `agent-N/` |

---

## 8. Document ownership

| Topic | Document |
|-------|----------|
| Host + plain + multi setup | **This file** (`docs/ENVIRONMENT_SETUP.md`) |
| Unix permissions model | `docs/specs/PERMISSIONS_MODEL.md` |
| Pin build architecture | `docs/specs/THIRD_PARTY_PIN_BUILDS.md` |
| Agent protocol | `AGENT_MANDATES.md` |
| Multi-agent workflows | `README-multi-agent.md` |

Update this file when: new native prebuilts are required, SDK/NDK floors change, or the FILES sync contract changes.
