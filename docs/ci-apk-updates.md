# Branch CI APK auto-updates

The fork publishes the newest debug `.dev` APK from every branch push so the
installed CI build can update itself without downloading an artifact by hand.

## Pipeline (`publish-ci-apk.yml`)

- Triggered on pushes that touch app, Gradle, or release-version files (and
  manually via `workflow_dispatch`), only in `jon44ai-svg/hermes-mobile`.
- Builds `:app:assembleDebug` with:
  - `-PversionName=<release-version>-ci.<run_number>`
  - `-PversionCode=100000 + <run_number>`
  - `-PupdateRepo=jon44ai-svg/hermes-mobile`
  - `-PciApkUpdates=true`
- Replaces the single `hermes-mobile-ci.apk` asset on the rolling `ci-latest`
  prerelease and writes a JSON manifest into the release body:
  `branch`, `sha`, `version_name`, `version_code`, `run_id`, `run_number`,
  `published_at`.
- A serialized publisher job ignores a finished build whose `version_code` is
  not newer than the already published one.

The debug keystore is committed in `app/debug.keystore`, so every published
APK has the same signature and installs over the previous `.dev` build.

## App updater

When the app is built with `CI_APK_UPDATES=true`:

- `AppUpdateChecker.fetchLatestCiBuild()` reads
  `releases/tags/ci-latest`, parses the manifest, and returns the APK asset.
- `UpdateNoticeManager` compares the manifest's `version_code` with
  `BuildConfig.VERSION_CODE` (and does not use the GitHub release semver path).
- The normal update check, chat banner, download, and system-installer flow is
  reused.
- `UpdateNoticeManager.enabled` stays on for `.dev` debug builds in this
  configuration so launch checks and the banner are active.

Release builds and builds without `-PciApkUpdates=true` continue to use the
upstream `Hy4ri/hermes-mobile` GitHub releases through the existing code path.
