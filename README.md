# AdLib

Android ads library on top of the Google Mobile Ads Next-Gen SDK (`ads-mobile-sdk`) and UMP.
Design (source of truth): `docs/ads-lib-phase1-v3.txt`.

## Modules
- `ads-core` - Kotlin only (no View/Compose): config, pool, consent, events, full-screen ads.
- `ads-ui-compose` - Compose helpers (NativeAd, BannerAd).
- `ads-testing` - fakes for tests (not shipped in release apps).
- `sample` - demo app (`com.example.adlib.sample`, Google test app id).

`ads-ui-view` comes later. Root package: `com.example.adlib` (temporary).

## Build
```
export ANDROID_HOME=<sdk path>   # or local.properties (sdk.dir=..., git-ignored)
./scripts/check.sh               # assembleDebug + testDebugUnitTest, log in build/check.log
```
Style: ktlint (CLI via root Gradle tasks, rules in `.editorconfig`). `check.sh` runs it automatically.
`./gradlew ktlintCheck` to lint, `./gradlew ktlintFormat` to auto-fix.
Static analysis: detekt 1.23.8 (CLI via root task, rules `config/detekt/detekt.yml`, parked findings `config/detekt/baseline.xml`). `./gradlew detekt` runs it (part of `check.sh`; only new findings fail). After fixing parked findings or accepting new ones: `./gradlew detektBaseline` and commit the baseline.

## Publishing
- groupId `com.magicik.adlib`; artifacts `com.magicik.adlib:ads-core`, `com.magicik.adlib:ads-testing`,
  `com.magicik.adlib:ads-ui-compose` (version from the publication blocks).
- Local publish: `./gradlew publishToMavenLocal` (lands in `~/.m2/repository/com/magicik/adlib/`). Nothing is published for real.
- Open question (owner check on the first real JitPack build): JitPack normally serves a GitHub repo as
  `com.github.magicik:adlib:<tag>`; confirm whether the custom group `com.magicik.adlib` is served as-is.
- If mediation is added later, exclude `play-services-ads` from dependencies.

## Usage
Install (once, `Application.onCreate`; no network, returns immediately):
```kotlin
Ads.install(this, AdsOptions(placements = listOf(...), debug = BuildConfig.DEBUG))
```
App Open on return to the app is watched automatically when an App Open placement is declared (not when `initialPremium`).
Set `AdsOptions(autoAttachResume = false)` to take control and call `Ads.appOpen.attachResume()` yourself (a repeat call is a no-op).
Set `com.google.android.gms.ads.APPLICATION_ID` meta-data in the manifest.

- Consent: the app calls `Ads.consent.gather(activity)` (UMP). The SDK is initialised only once ads can be requested.
- Consent debug: `AdsOptions.consentDebug = ConsentDebugConfig(ConsentDebugGeography.EEA, listOf("<hashed id>"))` shows the
  UMP form outside the EEA. The hashed id is printed in logcat by UMP on the first request. Default = none (`consentDebug` unset); the sample's hashed id is sample-only, so real apps use their own id and normally leave `consentDebug` unset in release.
- Placements: `Placement(name, AdFormat, default = PlacementConfig(...))`. Remote JSON (new schema only, see
  `docs/ads-lib-phase1-v3.txt` section 3) is supplied through `AdsOptions.configProvider`; missing fields come from
  the placement default, bad/empty JSON = default, no default = off, `tiers.normal[].enable` missing = true.
- Formats: `Ads.interstitial.showThen(...)`, `Ads.rewarded.request(...)`, `Ads.native`, `Ads.banner`, `Ads.isPremium`.
- Wait overlay (optional, default off): `FullScreenOptions(waitOverlay = true, waitOverlayDelayMs = 300)` covers the screen with a
  progress overlay (the App Open one, `AdsOptions.appOpenOverlay`; touches and Back blocked) only while `showThen` / `rewarded.request`
  waits for an ad that is not ready after the delay. It is removed before the ad shows or `then` / `onUnavailable` runs.
- Per-call wait (splash): `Ads.interstitial.showThen(activity, placement, waitForAdMs = 12_000) { ... }`. One budget from the call
  (default = `InterstitialOptions.waitForAdMs`, 3 s): waiting for the UMP answer, SDK init and config comes out of it, the ad gets
  the rest. Safe to call before UMP answered; consent known and denied runs `action` at once; never ready runs it once at the budget.
  Still clamped to the placement `total_timeout_ms`, so give a splash placement a `total_timeout_ms` >= `waitForAdMs`.
  Caps (`oneInN`, `dailyCap`) are only consumed once ready. The wait overlay covers the whole wait.
- App Open on demand (splash, T32): `Ads.appOpen.showThen(activity, splashAppOpenPlacement, waitForAdMs = 5_000) { ... }` (any `APP_OPEN` placement). Same
  budget/exactly-once/overlay rules as the interstitial call; no dailyCap/oneInN; the shared full-screen gap applies and the closed ad starts it,
  so the resume App Open skips the next return.
- Test mode: `AdsOptions.debug = true` and `testDeviceIds`; use Google test ad unit ids.
- `revenueStore` defaults to in-memory (resets on process death); `capStore` defaults to SharedPreferences (daily cap survives restarts).
- `ageRestricted` is not supported yet.

## Sample app and smoke test
`sample` has one demo screen per format plus an event log. Run `./gradlew :sample:installDebug`; the steps and
result table are in `docs/sample-smoke.md`.
