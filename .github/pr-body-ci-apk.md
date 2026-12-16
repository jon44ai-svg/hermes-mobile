## Summary

Publish every fork branch's debug `.dev` APK to a rolling `ci-latest` prerelease and make CI-configured builds update themselves from it, comparing the APK `versionCode`.

Fixes #867 (extends the existing in-app updater with a branch CI source; no new issue)

## Description

- Adds `publish-ci-apk.yml`, scoped to `jon44ai-svg/hermes-mobile`. On a branch push that touches app, Gradle, or release-version files it builds `:app:assembleDebug` with `versionName=<release>-ci.<run_number>`, `versionCode=100000+<run_number>`, `-PupdateRepo=jon44ai-svg/hermes-mobile` and `-PciApkUpdates=true`.
- The build job stages the debug APK as `hermes-mobile-ci.apk` plus a JSON manifest (`branch`, `sha`, `version_name`, `version_code`, `run_id`, `run_number`, `published_at`). A serialized publish job replaces the asset on the rolling `ci-latest` prerelease and ignores a run whose `version_code` is not newer than the published one.
- `AppUpdateChecker.fetchLatestCiBuild()` reads `/releases/tags/ci-latest`, parses the manifest into `UpdateInfo` with `ciVersionCode`, and returns the existing APK asset. Network tests cover the endpoint, a missing release, malformed JSON, and incomplete manifests.
- `UpdateNoticeManager` takes the CI path when `CI_APK_UPDATES` is set and compares the manifest `versionCode` against `BuildConfig.VERSION_CODE`; launch checks and the chat banner stay enabled for that debug build. Release builds and builds without the flag continue to use `Hy4ri/hermes-mobile` GitHub releases through the existing path.
- `app/build.gradle.kts` adds the `updateRepo` and `ciApkUpdates` properties and drops the debug `-dev` version-name suffix when CI supplies an explicit version so APK metadata matches the manifest. The committed debug keystore keeps every published APK installable over the previous build.
- Docs: `docs/ci-apk-updates.md`.

## Type of Change

- [x] ✨ Feature

## How to test

1. Push to a fork branch touching `app/**` and confirm the `Publish Branch APK` workflow builds and publishes `ci-latest`; then `GET /repos/jon44ai-svg/hermes-mobile/releases/tags/ci-latest` should return an APK asset and a JSON manifest body. Observed: workflow run pending when this description was written; results will be updated from the actual run.
2. PR CI runs ktlint, Android lint, unit tests, and the debug/release builds. `AppUpdateCheckerCiTest` exercises the MockWebServer contract; `UpdateNoticeManagerTest` verifies newer/same/older `versionCode` handling; `AppUpdateCheckerTest` verifies numeric `4.6.0-ci.100 > 4.6.0-ci.99` comparison.
3. Device flow (not exercised here — no Android device in this environment): download `hermes-mobile-ci.apk` once from the `ci-latest` release (same debug certificate; remove an older differently signed build first), then push another branch commit. Settings → About should offer the newer `4.6.0-ci.<run>` build and reuse the existing download/installer flow. The initial install is required because builds made before this PR do not contain the CI update channel.

## Screenshots

N/A: no UI files or composables changed.

## Checklist

- [x] I searched open/closed PRs and issues for duplicates (no matching fork or upstream PR; only existing updater issue #867, which this extends)
- [x] PR is focused on one feature or one fix (no unrelated changes)
- [x] Branch rebased onto `main` (`git rebase origin/main`)
- [x] `./gradlew ktlintCheck` passes (ran `ktlintFormat` first) — verified by PR CI
- [x] `./gradlew testDebugUnitTest` green (or CI unit-tests job) — verified by PR CI
- [x] `checkColorLiterals` passes (no hardcoded Color outside theme/) — no Color changes
- [x] No unused imports, unused parameters, or dead code
- [x] Navigation goes through `NavigationController.navigateTo()` (not `backStack.add`) — N/A: no navigation changes
- [x] Icon-only actions and meaningful images have localized accessible labels (decorative ones use `contentDescription = null`) — N/A: no UI changes
- [x] New screens use `HermesScaffold` and implement Loading/Error/Empty states — N/A: no new screens
- [x] For UI changes, exercised the changed behavior on a device/emulator and recorded the result above (or explicitly documented the unverified gate) — N/A: no UI changes; device install noted as the unverified gate above
- [x] UI changes follow DESIGN.md (contrast, touch targets, font scaling, RTL) and match similar existing screens — N/A: no UI changes
- [x] Documentation matches changed behavior
- [x] Commits follow Conventional Commits and are atomic (subject + max 2 lines of body)
