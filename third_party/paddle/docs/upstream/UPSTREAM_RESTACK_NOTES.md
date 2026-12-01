# Paddle-Lite upstream PR restack (VE durable notes)

**Canonical location:** `third_party/paddle/docs/upstream/` in the VehicleExpenses tree  
(Do **not** rely on files only under `~/git/paddle` — that tree is rebased/cleaned often.)

Agent rule: **no git push** to GitHub; **fetch/pull via HTTPS only**.

## Branches (local + origin fork as of restack)

Rebased on `upstream/develop` @ `8c07d68f8`:

| Branch | Tip (short) | Role | Existing open PR |
|--------|-------------|------|------------------|
| `pr-upstream-cleanup` | `ea7612d41` | PR1 → base `develop` | [#10712](https://github.com/PaddlePaddle/Paddle-Lite/pull/10712) |
| `pr-x86-android-mobile-gap` | `d76d74982` | PR2 → base cleanup | [#10713](https://github.com/PaddlePaddle/Paddle-Lite/pull/10713) |
| `pr-calib-safe-uint8-dequant` | `a9a254b27` | PR3 → base x86-gap | [#10714](https://github.com/PaddlePaddle/Paddle-Lite/pull/10714) |
| `pr-opt-analytic-quant` | `aa215f58a` | PR4 → base uint8 | [#10718](https://github.com/PaddlePaddle/Paddle-Lite/pull/10718) |

Local tips may be ahead of `origin/*` until **you** push (agents do not push).

**Ancestry:** cleanup ⊂ x86-gap ⊂ uint8 ⊂ opt-analytic-quant.

Each tip commit body ends with **`test=develop`** (Paddle docs: required to trigger CI).

## Suggested PR bodies (copy-paste)

| File | Use for |
|------|---------|
| [PR1_UPSTREAM_CLEANUP.md](./PR1_UPSTREAM_CLEANUP.md) | #10712 / cleanup |
| [PR2_X86_ANDROID.md](./PR2_X86_ANDROID.md) | #10713 / x86 mobile gap |
| [PR3_CALIB_SAFE_UINT8.md](./PR3_CALIB_SAFE_UINT8.md) | #10714 / uint8 dequant |
| [PR4_OPT_ANALYTIC_QUANT.md](./PR4_OPT_ANALYTIC_QUANT.md) | #10718 / opt analytic quant |

Template fields match `.github/PULL_REQUEST_TEMPLATE.md`: **PR devices**, **PR types**, **PR changes**, **Description**.

## Why GitHub CI looked stalled

1. Checks showed only **CLA** green (`license/cla`).
2. Commits lacked **`test=develop`** → project docs say CI will not run.
3. No in-repo GitHub Actions Android build; Travis job is **pre-commit only** (`.travis.yml` → `.travis/pre-commit-job.sh`).
4. Code owners: `@zhupengyang` `@hong19860320` — review requested, no activity.

## Push + update PRs script

```bash
# YOU push + update PR titles/bodies (agents do not push to GitHub)
# From VE worktree or anywhere:
./third_party/paddle/docs/upstream/push-and-update-prs.sh
# Preview only:
DRY_RUN=1 ./third_party/paddle/docs/upstream/push-and-update-prs.sh
```

## VE pin zero-overlay status

With the pin retargeted to `3286394e5d8126795bfa1bd564aea34636673545` (tip of `pr-arm-fp16-v5-v6-ops`):
- All 48 overlay files, 3 Python patchers, `apply_patches.sh`, and `apply_int8_patches.sh` are deleted.
- Build scripts pass native PR1/PR2 CMake flags directly with zero source mutations.
- Both Docker and host-native builds are fully supported.

## Related VE docs

- `docs/specs/PADDLE_PIN_BUILDS.md` — pin/build variations  
- `third_party/paddle/SOURCE.md` — pin contract  
