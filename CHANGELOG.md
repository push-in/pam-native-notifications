# Changelog

## Unreleased

### Fixed

- iOS: an APNs push with an `alert` that arrives while the app is open is no
  longer shown as a banner when its rule suppresses it
  (`suppressInForeground()`, `suppressWhenRoute()`), as for data-only pushes.
  The plugin answers the host's `PushEventHandler.presentationOptions(for:)`
  hook, added in PAM Native 1.62.0; an older host keeps showing the banner.

### Tests

- `PushDeliveryRobolectricTest`: the default case of delivery receipts, an app
  that registers no rule. A push stores nothing, schedules no JobScheduler job and
  makes no request. The test for rules without `deliveredEndpoint()` also checks
  that no job is scheduled.

## 0.6.0 - 2026-12-24

### Added

- `deliveryReceipts` option and `deliveryReceiptUrl` value: an iOS Notification Service
  Extension that returns the receipt a push carries (`pam_delivery_receipt`), also when
  the user swiped the app away. The notification is shown untouched, at most 2 seconds
  later, and always once. The address is compiled into the app, redirects are refused,
  prepare fails when it is missing, not `https` or has a user or password, and the
  extension has no access to the app's session, keychain or files. Off by default: apps
  that do not turn it on get no extension and need no new App ID.
  Requires PAM Native 1.61.0.

## 0.5.0 - 2026-12-24

### Added

- `PushRenderingRule::deliveredEndpoint()`: a delivery receipt the plugin sends
  natively when a push of the rule reaches the device, with the app open, in the
  background or stopped, even when the notification is suppressed or notifications
  are off. Receipts of one `key` are merged and only the highest `sequence` is sent,
  with the token of the push's own account. Android uses one network-constrained
  JobScheduler job (expedited on Android 12+, at most 6 attempts in 24 hours, no
  polling); iOS sends it inside the background time of a `content-available` push.
  Removing an account's credential drops its queued receipts.
  Rules without it behave as before.

### Fixed

- iOS: a push with both an APNs `alert` and `content-available: 1` was shown twice
  when a rule matched it, once by the system and once by the rule. The rule now only
  dismisses conversations for such a push. The background completion also has a
  25-second limit.

### Security

- Notification endpoints (replies, mark as read, buttons, token registration and
  receipts) refuse a URL whose rendered path has a `.` or `..` segment, so a push
  value can no longer point the request, and its token, at another route.

## 0.4.0 - 2026-12-23

### Changed

- **The plugin asks PAM Native for Firebase Cloud Messaging**
  (`android.firebaseMessaging` and `ios.firebaseMessaging`).
  From PAM Native 1.60.0 a Firebase client file (`google-services.json`,
  `GoogleService-Info.plist`) no longer adds FCM by itself, so an app that uses
  Firebase only for Analytics or Remote Config gets no push permission, service
  or entitlement. With this plugin, FCM pushes and tokens work as before.
  Requires PAM Native 1.60.0, which refuses older versions of this plugin; update
  both together (`pam composer require -W pushinbr/pam-native:^1.60
  pushinbr/pam-native-notifications:^0.4`; `composer update` alone stays on the
  old pair, as `^0.3` excludes 0.4).

### Added

- iOS: `PushRenderingRule::image()` shows the picture as an image attachment of
  the rendered notification (thumbnail in the banner, full image when expanded),
  the counterpart of Android's `BigPictureStyle`. HTTPS
  (HTTP only in debug builds) or a private `pam-files` image, PNG, JPEG, GIF or
  HEIC up to 2 MiB, detected from the bytes; a download stops past 2 MiB, on a
  redirect to anything but HTTPS, or after about 4 seconds, and the notification
  is shown without the image.

### Security

- iOS: the conversation avatar (`conversation` option) downloads like the
  `image()` picture: HTTPS only in release builds (HTTP in debug, as on
  Android), every redirect re-checked, an ephemeral session that never sends
  the app's cookies, and the 2 MiB cap enforced while streaming instead of after
  the whole body was in memory.

### Documentation

- README: what `image()`, `largeIcon()`, `color()`, the `channel()` options and
  `suppressInForeground()` do on each platform. `largeIcon()`, `color()` and the
  channel options are Android-only; suppression covers the pushes the plugin
  renders, not APNs alert pushes.

### Tests

- `PresentationRobolectricTest`: accent color, large icon, big picture (and the
  big-text fallback when the image is missing), channel options only on channel
  creation, and foreground suppression, on the notification Android posts.

## 0.3.2 - 2026-12-16

### Fixed

- iOS: push messages and notification actions keep reaching PHP after a reload
  (`App::reload()`, hot reload, crash recovery). A reload restarts PHP but not the
  process, so the listener the new PHP request registered failed with "Only one
  push listener can wait at a time" (or, for `Notifications::onAction()`, stopped
  silently) and the next event went to the request that no longer exists. A new
  wait now replaces the stale one, as in PAM Native's `Linking`; Android already
  dropped the stale wait on reload.

## 0.3.1 - 2026-12-15

### Fixed

- Android: a notification scheduled with `Notifications::schedule()` and a delay no longer
  disappears when the device restarts. Android drops an app's alarms on restart and force
  stop; the plugin now records each pending schedule in a private preferences file (deleted
  when it fires or with `cancel()`) and a `BOOT_COMPLETED` / `MY_PACKAGE_REPLACED` receiver
  arms them again. One that came due while the device was off is shown once after the
  restart, and its tap reaches PHP with the new `PushMessage::$missed` set to `true`.
  Force-stopped apps get their future schedules back when they open.
- README: the Android permissions table lists `RECEIVE_BOOT_COMPLETED`, `INTERNET` and
  `ACCESS_NETWORK_STATE` with the reason for each, and the restart behaviour on Android
  and iOS is documented.

## 0.3.0 - 2026-12-15

### Changed

- **Conversations are opt-in**. An app built with only
  push notifications was rejected by App Review under guideline 2.5.19 ("hidden
  features: messaging"): every app got the conversation code, the `Intents`
  framework, `INSendMessageIntent` and text-input notification actions.
  Conversations, inline reply, mark-as-read and failed-reply handling are now the
  `conversation` option (`"plugins": {"notifications": {"conversation": true}}`
  in `pam-native.json`). On iOS that code compiles only with the option
  (`PAM_OPTION_CONVERSATION`), which also adds `NSUserActivityTypes`
  (`INSendMessageIntent`) to the app. On Android the option adds a `<meta-data>`
  entry; without it `Notifications::conversation()`, `cancelGroup()` and
  `PushRendering` rules with conversations, reply, mark-as-read or reply failures
  fail with a message that names the setting, and stored conversation rules stop
  rendering. Requires PAM Native 1.58.0. See "Upgrading to 0.3.0" in the README.

### Tests

- `tests/conversation-option.php` checks that the Swift compiled without the
  option has no messaging API or conversation type and that an app turns it on
  through `pam-native.json`; `ConversationOptionRobolectricTest` checks the
  Android refusals.

## 0.2.2 - 2026-12-15

### Fixed

- iOS: the plugin declares the `remote-notification` background mode
  (`ios/Info.plist`). PAM Native 1.58 stops declaring it in every app's host
  `Info.plist`; with this version, data-only
  pushes keep waking the app in the background on any core.

### Tests

- Robolectric suites for the notification-open launch:
  forged extras sent to the exported launcher, with the app running and with a
  cold start, call no endpoint and reach no PHP; a launch the plugin signed
  still does both. They fail against 0.1.14. No change to the shipped plugin.

## 0.2.1 - 2026-12-10

### Fixed

- Tests: the iOS entitlement test no longer fails with the lowest supported core
  (PAM Native 1.54.x, which has no PHP CLI). It is skipped there with a message and
  still runs against 1.55.0 and later. No change to the shipped plugin.

## 0.2.0 - 2026-12-09

### Fixed

- iOS: the plugin declares the `aps-environment` entitlement, which PAM Native sets
  to `development` in Debug and `production` in Release. Without a
  `GoogleService-Info.plist`, the app was signed without it, so iOS refused
  `registerForRemoteNotifications` and `PushNotifications::register()` never
  reported the APNs token.

### Changed

- The app's signing identity gains the Push Notifications capability. Automatic
  signing (the default) handles it. With manual signing, enable Push Notifications on
  the App ID and regenerate the profiles (see "Upgrading" in the README).

## 0.1.15 - 2026-12-08

### Security

- Android: the extras that open the app from a notification are now signed
  (HMAC-SHA256 with a random per-install key in private app storage) and
  verified before any of them is read. Launch extras that did not come from
  this plugin's own notifications are ignored. Updating is recommended for
  every app that uses the plugin on Android.

### Changed

- Android: a notification posted by an earlier version opens the app without
  reporting the `Opened` event or sending its open-button endpoint.

## 0.1.14 - 2026-11-25

- Android: opt-in native FCM token registration through an application-defined
  endpoint, without an Activity or PHP runtime. Account credentials remain in
  the existing encrypted store.
- Persist the latest token, deduplicate per account and credential, and use a
  one-shot network-constrained job with eight bounded attempts. Logout, token
  rotation and credential changes invalidate stale work. No polling or added
  native dependency.
- Keep registration and receiver persistence off the main thread. Reject stale
  Firebase callbacks before they can replace a fresh queued token after logout.
- Reconcile completed jobs on the worker and keep JobService lifecycle callbacks
  independent of persistence locks; stale completions retain newer job ownership.
- Bound notification endpoint error-response reads to 16 KiB.
- Add PHP, state-machine and Android integration regression coverage.

Requires PAM Native 1.54.16 for the new native token event. Existing notification
APIs remain compatible; iOS accepts the configuration as a no-op.

## 0.1.13 - 2026-11-19

- Fixed: Android below 13: Notifications::requestPermission() reports areNotificationsEnabled() instead of always true (false when the user switched notifications off).

## 0.1.12 - 2026-11-18

- Added: PushRenderingRule::openAction() (foreground button: deep link, optional native endpoint, extra data, dismiss).
- Fixed: conversation rules now render their action() buttons on Android.
- Added: alertOnce() (default on for conversations and keyed rules), key() and subText() on push rendering rules, ConversationNotification::alertOnce().
- Added: suppressInForeground(where:, blank:) conditions.
- Added: PushNotifications::persistRenderedEvents().
- Fixed: a dismissed conversation no longer brings back its old history.
- Changed: avatar downloads are written to pam-images-v1 and memoized, with 1.5 s / 2 s timeouts.
- Changed: rendered push events are no longer written to disk.

## 0.1.11 - 2026-11-18

- `PushRenderingRule::color('#RRGGBB')`: Android accent of the small icon,
  the actions and the channel lights.
- `PushRenderingRule::largeIcon('{avatar_url}')` (conversation and standard
  rules) and `image('{thumbnail_url}')` (standard rules, `BigPictureStyle`;
  big text without it). HTTPS or private-file templates; failures are skipped.
- `channel($id, $name, description:, vibrate:, lights:)`: options applied
  when Android creates the channel.
- `suppressInForeground()`: the rule never notifies while the app is in the
  foreground (Android and iOS rendering).
- Android small icon: a host drawable `pam_notification_icon` wins; otherwise
  the app's adaptive-icon monochrome layer, cropped to its central 88 dp,
  replaces the generic `pam_icon` glyph.

## 0.1.10 - 2026-11-18

- Android 7.x: conversation notifications use the default sound and vibration for importance 2 and above, as the API 26+ channels do (8.0+ ignores builder defaults, so nothing changes there).
- Android lint is clean at minSdk 24 (`NewApi` included): `SharedPreferences` edits go through the KTX `edit {}` (same apply/commit), and the `POST_NOTIFICATIONS` and host-icon lookups carry justified suppressions.
- Added a standalone Gradle harness (`android/settings.gradle.kts`, `android/build.gradle.kts`) for lint, the unit tests and the instrumented tests; local notifications, conversations, inline replies and push rendering pass on API 24 and API 35 emulators. PAM applications ignore it.

## 0.1.9 - 2026-11-17

- Android 7.0/7.1 support: the plugin declares minSdk 24 and every newer Android API it uses has a version check and fallback. Requires PAM Native 1.53.1 or later.

## 0.1.8 - 2026-11-16

- Fixes push registration in R8 release builds: `registerPush` /
  `unregisterPush` reach Firebase Messaging by reflection (it stays an
  optional host dependency), and R8 renamed `FirebaseMessaging.getToken()`,
  `deleteToken()` and the `Task` members, so no token ever reached the app.
  The new `android/consumer-rules.pro` (`android.consumerRules`) keeps them.
- Native failures now name their cause (Firebase missing, a stripped member,
  Firebase's own `Task` exception, the 15 s timeout) and the task is polled
  every 100 ms instead of 50 ms.
- `PushNotifications::register()` / `unregister()` log every native failure
  with `error_log`, also when the caller passes a `$failure` callback.

## 0.1.7 - 2026-11-16

- Republishes 0.1.6: Packagist kept the `v0.1.6` tag on the 0.1.5 commit
  after it was re-pointed, so `^0.1.6` installed code without
  `takeLaunchNotification()`. No code change; require `^0.1.7`.

## 0.1.6 - 2026-11-16

- `PushNotifications::takeLaunchNotification(): ?PushMessage` returns, once
  per process, the notification tap that cold-started the app (an `Opened`
  `PushMessage`), synchronously, so the first frame can already show its
  screen. The host exports it before PHP boots in
  `PAM_NATIVE_NOTIFICATIONS_LAUNCH` (base64 of the `nextPushEvent` wire map
  plus a per-launch `launch` token), like `Linking::takeLaunchUrl()`.
- The same tap is delivered exactly once: when PHP takes it, the new native
  method `consumeLaunchNotification` drops the queued copy and clears the
  export; when `listen()` / `listenAndRoute()` receive it first,
  `takeLaunchNotification()` returns null. Apps that only listen keep the
  previous behaviour.
- Android: `HostEvents.initialIntent` (before PHP boots) captures taps on the
  plugin's notifications (`pam.notification.*` extras). Normal launches never
  touch the environment.
- iOS: `PluginPushNotifications.didLaunch(response:)` /
  `didLaunch(remoteNotification:)` capture the launch tap; the delegate's
  later copy of the same tap is not queued again. `launchOptions[.remoteNotification]`
  is read automatically through `UIApplication.didFinishLaunchingNotification`;
  scene-based hosts need the core to forward
  `UIScene.ConnectionOptions.notificationResponse` before PHP boots (see the
  README). Until then `takeLaunchNotification()` returns null there and the
  tap still arrives through `listen()`.

## 0.1.5 - 2026-11-08

- Every `v*` publication tag is certified by the PAM Native ecosystem gate
  (`push-in/pam` `ecosystem-compatibility.yml`). No code changes.

## 0.1.4 - 2026-10-28

- Android: the plugin compiles as its own Gradle module. Conversation avatars
  from `pam-file:///` paths resolve with the plugin's own private-path helper;
  the core's `resolvePrivateFile` is internal to the app module, so 0.1.2 and
  0.1.3 failed to build in a real app.

## 0.1.3 - 2026-10-28

- iOS: compiles as its own Swift module against pam-native 1.46.0, which
  makes the media disk cache and the private file path resolver public
  (conversation avatars). The capability tests import the core with
  `@testable`, since they also cover core helpers (multipart body, progress
  throttle, screen shield, window module). No change to the plugin code.

## 0.1.2

- Preserve the host notification glyph through resource lookup, without linking the host R class.

## 0.1.1

- Bound background push rendering to one worker and 64 queued messages; release idle workers.

## 0.1.0

- Owns the optional native notifications capability extracted from the 1.46 core.
- Preserves PHP aliases and native contracts during migration.

