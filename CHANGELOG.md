# Changelog

## Unreleased

* **Breaking: the Samsung Health Data SDK is no longer bundled** (release as a minor version). The SDK used to ship Samsung's proprietary `.aar` from `sdk/libs/maven/` as a runtime dependency. It now only compiles against it, and apps that use the `"samsung"` provider add the AAR themselves. **Migration:** apps that only use Health Connect do not need the AAR. Apps that use Samsung Health download the Samsung Health Data SDK from Samsung, copy the `.aar` to the app module (e.g. `app/libs/`) and add `implementation(files("libs/samsung-health-data-api.aar"))`. Apps that already added the AAR, as the integration guide described, keep it as it is. The build no longer needs the AAR: `:samsung-health-stub` (never published) declares the Samsung API the SDK calls, and its bytecode was checked to be identical to a build against the real AAR 1.0.0.
* **Breaking: new JitPack address**: the build now publishes one artifact, so JitPack serves it as `com.github.the-momentum:open_wearables_android_sdk:<version>`. The old `com.github.the-momentum.open_wearables_android_sdk:sdk:<version>` works only up to `v0.14.0`. **Migration:** change the address together with the version; the new one also works for `v0.14.0`.
* **Missing Samsung SDK is reported, not crashed on**: without the AAR, Samsung Health is unavailable and `getAvailableProviders()` adds `"unavailableReason": "samsungSdkMissing"` to the Samsung entry. In debuggable apps `setProvider("samsung")` and a stored `"samsung"` provider throw `IllegalStateException` with setup instructions. Release builds log a warning, `setProvider("samsung")` returns `false`, and the background worker for a stored `"samsung"` provider stops with `Result.failure()` instead of retrying forever. When Samsung Health is still the selected provider (a stored `"samsung"`, or neither store available), `configure()` tracks no types and `requestAuthorization()` returns `false`. `connect()` also catches `LinkageError` from an incompatible Samsung SDK. `consumer-rules.pro` adds `-dontwarn com.samsung.android.sdk.health.data.**`, so R8 release builds without the AAR do not fail on missing classes.
* **LICENSE and NOTICE**: the repository now has the MIT `LICENSE` (Copyright (c) 2026 Momentum) the README referred to, and a `NOTICE` stating that the Samsung Health Data SDK is licensed separately by Samsung and is not covered by it.
* **Samsung Health package visibility**: the manifest `<queries>` entry now names Samsung Health's package `com.sec.android.app.shealth` (was `com.samsung.android.app.shealth`). Detection on Android 11+ worked only through the entry in the Samsung AAR's manifest.

## 0.14.0

* **New Health Connect permissions in the SDK manifest**: `READ_NUTRITION`, `READ_MENSTRUATION`, `READ_INTERMENSTRUAL_BLEEDING`, `READ_CERVICAL_MUCUS`, `READ_OVULATION_TEST`, `READ_SEXUAL_ACTIVITY` and `READ_BASAL_BODY_TEMPERATURE`, for the nutrition and women's health types below. Manifest merging adds them to your app. **Migration:** before the next Google Play release, add the ones your app uses to the Play Console health apps declaration, and remove the others in your own manifest, for example `<uses-permission android:name="android.permission.health.READ_SEXUAL_ACTIVITY" tools:node="remove" />`.
* **Samsung Health deletions** (#68): the same day resend for Samsung Health. A `DELETE` change from `readChanges` carries the data point uid, which is saved before the change cursor moves and matched to its day. Covered: heart rate, blood oxygen, blood glucose, blood pressure, body temperature, floors climbed and body composition. Steps and active calories are hourly aggregates without uids and are not covered. A resent heart-rate day also carries the blood-pressure pulse samples of that day, so they are not lost; the pulse sample of a deleted blood-pressure reading stays on the server.
* **Health Connect deletions** (#66): a record deleted in Health Connect now leaves the server too. Each series type keeps a Bloom filter of its record ids per UTC day for the last year, built from Health Connect after a completed sync (up to 20 s in the foreground, 15 s in the background, continued by later syncs) and kept up to date by the sync. Deleted ids from `getChanges` are saved before the change token moves. Their days are read again and uploaded with `data.replaceRanges: [{type, start, end}]`, so the backend replaces what it holds for that day; a day whose exact count shows nothing missing is not sent. A series record with samples on both sides of midnight resends both days. **Requires a backend that supports `replaceRanges`:** an older backend answers 2xx, ignores the field and keeps the deleted samples. Not covered: food, water, women's health, sleep, workouts, power and total calories, deletions older than a year or the sync window, deletions older than 30 days without the history read permission, and deletions made while the change token was expired. Sign-out removes the filters of every provider.
* **Background sync reads Health Connect on phones without Samsung Health** (#20): when the app never calls `setProvider`, the background worker always used Samsung Health. On Pixel, OnePlus, Xiaomi and other phones without it, every periodic run stopped with "Samsung Health not available" and data synced only while the app was open. The worker now picks the store the same way as the SDK: the stored provider, else Samsung Health if available, else Health Connect.
* **No foreground service**: background sync no longer promotes itself to a `health` foreground service. Android 12+ refused that start for work launched in the background, so it ran only when the app was already on screen. The SDK manifest drops `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_HEALTH`, `HIGH_SAMPLING_RATE_SENSORS`, `POST_NOTIFICATIONS` and the `health` service type, so apps no longer need Play Console's foreground service declaration for the SDK. Expedited follow-up sync is requested only on Android 12+, where it runs as an expedited job. `setSyncNotification` is a deprecated no-op and `NotificationConfig` is removed. **Migration:** apps that post their own notifications and relied on the SDK's manifest for `POST_NOTIFICATIONS` must now declare `<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />` in their own manifest (and still request it at runtime on Android 13+).
* **Health Connect women's health** (#17): menstruation flow, menstruation period, intermenstrual bleeding, cervical mucus, ovulation test, sexual activity, and basal body temperature sync as `records`. Category fields keep the Health Connect number in `value` and the name in `metadata`. `unit` is null when there is no physical unit. Basal body temperature is `°C` and stays separate from `BODY_TEMPERATURE`. Samsung Health has no matching types.
* **Nutrition meals**: Health Connect `NutritionRecord` and Samsung `NutritionType` are uploaded as a `FOOD` parent plus one child record per filled nutrient (`DIETARY_ENERGY`, `DIETARY_PROTEIN`, …) with `parentId` pointing at the meal. A nutrient with no meal name and no meal type is sent on its own. Samsung does not have caffeine or most vitamins, so those rows are absent. Water stays `HYDRATION`.

## 0.13.3

* **Release builds with AGP 9 no longer crash on start**: apps built with Android Gradle Plugin 9.0 (R8 9.0) and `isMinifyEnabled = true` crashed before the first frame with `Unable to get provider androidx.startup.InitializationProvider ... Failed to create an instance of class androidx.work.impl.WorkDatabase`. WorkManager 2.9.0 pulled Room 2.5.0, whose bundled rule `-keep class * extends androidx.room.RoomDatabase` has no member spec, and R8 9.0 removes the no-arg constructor of `WorkDatabase_Impl` that Room calls by reflection. R8 8.x (AGP 8.9.1 checked) kept it, so AGP 8 apps were not affected. WorkManager is now 2.12.0 (Room 2.7.0, which keeps the constructor), and `consumer-rules.pro` keeps `RoomDatabase` subclasses' no-arg constructors and `androidx.room.Room` for apps whose dependency graph resolves an older Room. Apps that added these keep rules themselves can drop them after upgrading.

## 0.13.2

* **Health Connect authorization no longer fails after the data grant**: when the user granted data types, `requestAuthorization` returns `true` even if the follow-up background/history request fails. Before, on Android 14+ without the Health Connect app package, that request returned instantly, the fallback sent `androidx.health.ACTION_REQUEST_PERMISSIONS` to `com.google.android.apps.healthdata`, the launch threw `ActivityNotFoundException` and the whole call returned `false` ("Authorization denied"). Background and history read are now requested only when `HealthConnectClient.features` reports them available, and the Health Connect app screen fallback runs only when an installed activity resolves its intent.

## 0.13.1

* **Partial health permissions**: granting some data types is enough. Sync uploads those types and the example shows Start Sync after that screen, without a second Authorize tap. The permission screen opens on the main thread. Opening it from the Health Connect callback thread makes Android cancel the request and report no grants. On Android 14+ data types are requested separately from background and history, and an instant empty platform result falls back to the Health Connect app screen. When every requested data type is already granted, the permission screen stays closed.
* **Samsung steps and active calories revisit recent hours** (#42): hourly aggregates are not frozen. Each sync re-reads the last 48 hours, aligned to the local hour, so a watch batch that lands after the window was first read overwrites that hour. The read is one window, not a page that walks forward forever. Older rows that start mid-hour are not overwritten, because their timestamp is not on the hour.
* **Samsung active calories** (#41): `activeEnergy` aggregates `TOTAL_ACTIVE_CALORIES_BURNED`. The old `TOTAL_CALORIES` name is not an ActivitySummary operation, and the lookup then used the first operation it found, which uploaded distance in meters as `ACTIVE_CALORIES_BURNED` kcal. A missing operation name now skips the type instead of substituting another metric. Already uploaded buckets stay wrong until anchors are cleared and the type is exported again.

## 0.13.0

* **Optional mTLS client certificates** (#34, #16): the shared OkHttp client can present a client cert from the Android KeyChain (`pickClientCertificate` / `clearClientCertificate`) or a bundled `.p12` in assets. No cert configured = plain TLS, so existing backends keep working. The HTTP client reloads at runtime when the alias changes.
* **`redeemInvitationCode(host, code)`**: POST `{host}/api/v1/invitation-code/redeem` through the same OkHttp client, so redeem also sends the client cert when mTLS is configured.
* **Upload metrics**: streamed sync payloads now count the actual bytes sent instead of the response `Content-Length`.
* **Repo cleanup**: stop tracking accidentally committed `sdk/build/` artifacts (already in `.gitignore`).
* **Reject implausible timestamps** (#35, #28, #25): Samsung/Health Connect records with negative or far-future timestamps (observed: Fit3 heart-rate samples dated 2033–2105) are dropped at the read funnel before they can reach payloads, cursors, or persisted sync anchors. Default future-skew tolerance is 5 minutes.
* **Samsung watch device type** (#29): when Samsung reports a wearable as `MOBILE`, infer `watch` from the device name (`Galaxy Watch7`) or the Watch7+ model prefix (`SM-L*`). The group used in `getDevices()` is preferred over `Device.getGroup()` so a watch listed under both MOBILE and WATCH stays `watch`.
* **Health Connect change tokens** (#19): incremental HC sync uses `getChangesToken` / `getChanges` (write order). Backfilled records with an old `startTime` are no longer skipped. After a successful full-export type the token is minted at "now"; mint failure leaves the type incomplete so the next run retries instead of silently dropping the change stream. A missing or expired token does a one-time 30-day catch-up (HC token lifetime) then resumes change tracking. Deletions are counted for paging, not uploaded.
* **`signIn()` resets anchors**: every sign-in clears anchors and change tokens and the next sync is a full export. Skipping the reset for the same user is deferred until sync can follow a sync status from the backend.
* **`signOut()` reports disconnect** (#24): `DELETE {host}/api/v1/users/{userId}/connections/{samsung|google}` is sent before credentials are cleared. Best effort with a 10s timeout; network / 401 / timeout still sign out locally. Nothing is sent when there is no session.
* **Background / foreground sync** (#20): `startBackgroundSync` now kicks the first sync immediately instead of waiting for WorkManager. Periodic work uses `KEEP` so app restarts do not reset the 15-minute timer (OxygenOS/OnePlus). Workers retry when the device is locked (Keystore), connect the provider, fall back to the stored host, use 100-record background chunks, and re-enqueue expedited work if the run did not finish. Process lifecycle is observed inside the SDK so `onForeground` resumes an incomplete export without the host calling it. `stopBackgroundSync` also cancels the expedited one-shot.
* **Health Connect sync no longer pauses on unsupported types**: types with no Health Connect record (for example `walkingSpeed`) were treated as a failed change-token mint and stopped the whole export after the first uploaded round. Those types are dropped from the tracked set, and a type with no change stream is marked complete so the rest of the export continues.
* **Health Connect request quota**: the sync-start log no longer pages through the whole store to count records. That scan exhausted the Health Connect quota before any payload was uploaded. Start-log counts are already-sent totals; a fresh session reports 0. Workout session side-queries are capped at 24 per page, skip a metric after one missing-permission error, and pause for 15 minutes after a rate limit, so the rest of the sync can still read and upload.
* **Provider survives sign-out**: `signOut()` cleared the saved health provider along with the session. The next `configure()` then auto-selected Samsung Health whenever that app was installed, even after the user had chosen Health Connect. The provider preference is kept across sign-out.
* **Health Connect history read**: full export stopped about 30 days back (steps in one run: 2289 records, oldest around mid-August) because the SDK never requested `READ_HEALTH_DATA_HISTORY`. Without that permission Health Connect only returns the recent window, and the short last page was treated as the end of the store. The permission is now requested with the other Health Connect reads. Granting it for the first time clears anchors so the next sync re-exports the older records; a later incremental sync would not, because the finished export already minted change tokens at "now".
* **Samsung workout activity type** (#27): Samsung exercise codes (`11007` = cycling) are sent as the same names Health Connect already uses (`CYCLING`, `RUNNING`, …). A raw code was stored as `other`.
* **Samsung body composition numbers** (#26): weight, height, BMI, and fat fields are read as any number. Samsung sometimes returns `Integer` instead of `Float`; the old `Float` cast threw and the whole record was dropped.
* **Samsung Health changes**: incremental Samsung sync uses `readChanges`, filtered by when the record was written. A sample inserted later with an older start time is no longer skipped. Steps and active energy have no change stream and stay on a timestamp cursor. Blood pressure and body-composition ids that share one Samsung record are read once.
* **Switching provider clears anchors**: choosing the other health store (Samsung Health or Health Connect) drops the previous cursors and starts a full export. A running sync cannot write those cursors back after the switch. Setting the same provider again does not reset.
* **Faster Health Connect full export**: alias type ids that share one record (`distanceWalkingRunning` / `distanceCycling`, the three blood-pressure ids, speed / power / hydration) were each read and uploaded separately. A round now reads up to four Health Connect types at once, reads the next page while the current one uploads, and writes records straight to the JSON body instead of copying them into a Map tree first. The page size stays 2000.
* **Faster full export while the app is open**: a WorkManager run always used the 100-record background page, split across every incomplete type (often 3–6 records per Health Connect call). Quota is charged per call, so a few thousand records took a long chain of tiny rounds, then a rate-limit was treated as “all data sent”, the change-token mint failed, and the worker restarted immediately and hit the limit again. An open app now uses the 2000-record page. A rate-limited read leaves the cursor unchanged and the next run waits 2 minutes.

## 0.12.0

* **Health Connect: power / speed / cadence / total calories** (#12): the SDK now reads `PowerRecord`, `SpeedRecord`, `CyclingPedalingCadenceRecord`, and `TotalCaloriesBurnedRecord` when the host app requests them. Previously those type IDs were silently dropped even when Health Connect had the data (Peloton, Strava, Zwift, Garmin). Emitted as `POWER` / `SPEED` / `CYCLING_PEDALING_CADENCE` / `TOTAL_CALORIES_BURNED`.
* **Health Connect workouts: session aggregates** (#13): `readWorkouts` no longer sends only `duration`. Each exercise session now side-queries HR / power / speed / distance / total calories / cadence in the session window and attaches min/avg/max stats (`averageHeartRate`, `averageRunningPower`, `distance`, `totalCalories`, …) so `workout_details` can populate. Time-series `samples` on the workout stay empty.
* **Health Connect pagination** (#14): descending full-export cursor now uses `startTime - 1ms` so range records (steps, distance, workouts, …) are not re-included at page boundaries. `countRecordsForTypes` page size capped at Health Connect’s 5000 limit (was 10000), so sync-start counts no longer under-report.

## 0.11.2

* **New `getSyncStatus()` fields**: `initialExportDone` (Bool) and `isSyncing` (Bool) — allows apps to show progress UI during the initial historical export.

## 0.11.1

* **Fixed JVM signature clash**: removed the redundant `setLogLevel` setter that clashed with the `logLevel` property's generated JVM signature.

## 0.11.0

* **Public `setLogLevel(level)` method** added for parity with iOS. Convenience wrapper around the existing `logLevel` property, intended for cross-platform bridges (React Native, Flutter) and Java callers. The `logLevel` property remains available.
* **Fixed published Maven version**: the `:sdk` module publication was still declaring `0.9.0` in `build.gradle.kts` despite the `SDK_VERSION` constant being bumped. The published POM now matches the git tag and `SyncDefaults.SDK_VERSION`.

## 0.10.0

* **Sync telemetry**: new `/logs` endpoint integration for initial full sync diagnostics.
  - `historical_data_sync_start` event sent before the first payload with per-type record counts, time range, and device state.
  - `historical_data_type_sync_end` event sent per data type as each completes, with record count, duration, success status, and device state snapshot.
  - Device state includes battery level/state, thermal state, low power mode, and RAM usage.
  - Types with zero records are excluded from end events.
  - Type names in logs now match payload record types (e.g. `STEP_COUNT`, `HEART_RATE`).
* **Auto full export on first sync**: `syncNow` now automatically upgrades to full export when the initial sync hasn't been completed, matching iOS behavior.
* **Fixed OkHttp connection leaks**: response bodies are now properly closed in sync payload uploads, token refresh retries, and log requests.

## 0.9.0

* **Smarter token refresh error handling**: token refresh failures are now classified as either `AUTH_FAILURE` (refresh token rejected with 401/403) or `NETWORK_ERROR` (timeout, DNS, 5xx). Only genuine auth failures trigger user disconnect — transient network errors during refresh no longer force sign-out, allowing the SDK's retry mechanism to recover automatically.

## 0.8.0

* **Breaking: Foreground service type changed from `dataSync` to `health`**. Apps must update their Play Console FGS declaration from "Data Sync" to "Health" and remove any manual `<service>` declaration with `foregroundServiceType="dataSync"` from their manifest.
* Replaced `FOREGROUND_SERVICE_DATA_SYNC` permission with `FOREGROUND_SERVICE_HEALTH`.
* Added `HIGH_SAMPLING_RATE_SENSORS` permission to satisfy the `health` FGS runtime prerequisite.
* Updated `HealthSyncWorker.getForegroundInfo()` to pass `FOREGROUND_SERVICE_TYPE_HEALTH`.

## 0.7.0

* **Combined payloads**: all health data types are now merged into a single payload per sync round instead of separate requests per type.
* **Interleaved sync**: data is fetched round-robin across all types (newest to oldest) instead of sequentially type-by-type.
* **Streaming JSON serialization**: replaced in-memory `JsonElement` tree with `android.util.JsonWriter` streaming directly to OkHttp `RequestBody`, fixing `OutOfMemoryError` on large datasets.
* **Bearer prefix normalization**: access tokens returned by the refresh endpoint without the `Bearer ` prefix are now handled correctly.
* **Sign-out reliability**: `EncryptedSharedPreferences.clear()` replaced with individual key removal using `.commit()` to work around a known Android bug where `clear()` may not reliably remove all encrypted entries.
* **`setSyncNotification()`**: customize the foreground notification title and text shown during background sync via WorkManager.
* **Cleaned up logging**: removed verbose Samsung Health SDK reflection logs, per-record debug output, and all token/credential values from log output. Logs now show only essential sync lifecycle events, payload summaries, and HTTP statuses.

## 0.6.0

* Initial tracked release.
