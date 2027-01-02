<div align="center">

<picture>
  <source media="(prefers-color-scheme: dark)" srcset=".github/assets/banner-dark.svg">
  <img src=".github/assets/banner-light.svg" width="880" alt="pam-native-notifications: Local and push notifications, conversation actions and native push rendering.">
</picture>

**Optional native notifications, conversation actions and push rendering for PAM Native.**<br>
Schedule local notifications, receive FCM/APNs tokens and push events, show conversation notifications with inline reply, and render data-only pushes natively while PHP is not running.

[![Packagist](https://img.shields.io/packagist/v/pushinbr/pam-native-notifications?label=packagist&color=f53003)](https://packagist.org/packages/pushinbr/pam-native-notifications)
[![Latest release](https://img.shields.io/github/v/release/push-in/pam-native-notifications?label=release&color=e3a008)](https://github.com/push-in/pam-native-notifications/releases/latest)
![PHP 8.5](https://img.shields.io/badge/php-8.5-777bb4)
[![License](https://img.shields.io/github/license/push-in/pam-native-notifications?color=1f6feb)](LICENSE)

[Install](#install) · [Quick example](#quick-example) · [Platforms](#platform-support) · [Permissions](#requirements) · [Docs](#docs) · [Issues](https://github.com/push-in/pam-native-notifications/issues)

</div>

<a id="install"></a>
## <picture><img src=".github/assets/icons/terminal.svg" width="22" height="22" alt=""></picture> Install

Inside a PAM Native project, add only this capability:

```sh
pam composer require pushinbr/pam-native-notifications
pam doctor --fix
```

Requires `pushinbr/pam-native` 1.61 or newer. New to PAM? Create a project with `pam init my-app --template native` (see the [PAM Native overview](https://pamphp.com/native/overview/)).

Conversation notifications (inline reply, mark-as-read) are opt-in. Turn them on
only in an app that offers messaging, in `pam-native.json`:

```json
{ "plugins": { "notifications": { "conversation": true } } }
```

Without it the app ships no messaging code: no `Intents` framework, no
`INSendMessageIntent`, no text-input notification actions and no
`NSUserActivityTypes` entry. App Review rejects apps with messaging code they do
not use as hidden features (guideline 2.5.19). See [Upgrading to 0.3.0](#to-030).

<a id="quick-example"></a>
## <picture><img src=".github/assets/icons/code.svg" width="22" height="22" alt=""></picture> Quick example

```php
use Pam\Native\Notifications\{NotificationImportance, Notifications, PushNotifications, PushToken};
use Pam\Native\Notifications\Contracts\{NotificationAction, Person};

Notifications::requestPermission(function (bool $granted): void {
    if ($granted) {
        Notifications::schedule('reminder-42', 'Reminder', 'Your order is ready', delaySeconds: 60,
            importance: NotificationImportance::High, deepLink: 'myapp://orders/42');
    }
});

PushNotifications::register(fn (PushToken $token) => saveDeviceToken($token->value, $token->provider));

// Needs "plugins": {"notifications": {"conversation": true}} in pam-native.json.
Notifications::conversation('chat-7')
    ->title('Design team')
    ->group()
    ->message(Person::make('Ana'), 'Can you review the banner?')
    ->reply()
    ->markRead()
    ->deepLink('myapp://chat/7')
    ->show();

Notifications::onAction(function (NotificationAction $action): void {
    if ($action->isReply()) {
        sendMessage($action->conversation, $action->text);
    }
});
```

Inline replies, mark-as-read and button taps performed while PHP was not running are queued natively and delivered on `onAction()`. `PushNotifications::listen()` / `listenAndRoute($navigator)` deliver received and opened pushes (`PushMessage`) and open their deep links.

### Opening the tapped notification on the first frame

A tap that cold-starts the app is available synchronously, before the first
render, so the app opens straight on the conversation instead of showing its
initial screen and navigating afterwards:

```php
use Pam\Native\Notifications\{PushMessage, PushNotifications};

// While building the first screen (before the first frame):
$launch = PushNotifications::takeLaunchNotification(); // ?PushMessage, Opened
if ($launch !== null) {
    $navigator->openInitial($launch->deepLink ?? routeFor($launch->data));
}

// Later taps and received pushes keep arriving asynchronously.
PushNotifications::listen(function (PushMessage $message): void { /* ... */ });
```

- Returns the tap once per process; later calls, hot reloads and crash
  recoveries return null.
- The same tap is never delivered again by `listen()` / `listenAndRoute()`.
  If a listener was armed first and already received it,
  `takeLaunchNotification()` returns null.
- Android: taps on notifications shown by this plugin (`Notifications::schedule()`,
  conversations, `PushRendering`). Notifications that Firebase displays
  itself (notification messages in the background) do not carry the plugin
  extras and are not reported, as before.
- iOS: hosts without a scene delegate are covered through
  `launchOptions[.remoteNotification]`. Scene-based hosts must forward
  `connectionOptions.notificationResponse` to
  `PluginPushNotifications.didLaunch(response:)` before PHP boots; the PAM
  Native host template does not do it yet, so there the tap still arrives
  only through `listen()`.

Host contract: the native side exports `PAM_NATIVE_NOTIFICATIONS_LAUNCH`
(base64 of the `nextPushEvent` wire map with a `launch` token) before PHP
boots, and PHP answers with `consumeLaunchNotification` once it takes it.

### Presentation of rendered pushes

```php
PushRendering::forType('4')
    ->notification('{notification_title}', '{notification_body}')
    ->largeIcon('{actor_avatar_url}')        // circle avatar
    ->image('{post_thumbnail_url}')          // BigPictureStyle when it loads
    ->color('#20B8BD')                       // small icon, actions, lights
    ->channel('messages', 'Messages', description: 'Messages and activity', vibrate: true, lights: true)
    ->suppressInForeground()                 // only while the app is not visible
    ->register();
```

Android fixes a channel's settings when it is first created, so the channel
options only reach new installs (or a new channel id). The Android small icon
is the host drawable `pam_notification_icon` when present, else the app's
`android.icon.monochrome` layer cropped to its central 88 dp, else `pam_icon`.

| Method | Android | iOS |
| --- | --- | --- |
| `image()` | `BigPictureStyle`; without it the body expands as big text | Image attachment: thumbnail in the banner, full image when expanded |
| `largeIcon()` | Large icon, drawn as a circle | Ignored (only communication notifications, the `conversation` option, show a sender image) |
| `color()` | Accent of the small icon, the actions and the channel lights | Ignored (the system draws the app icon) |
| `channel()` options | Applied when the channel is created | Ignored (iOS has no channels) |
| `suppressInForeground()` | Pushes the plugin renders | Pushes the plugin renders, and APNs alerts while the app is open; see below |

Images are HTTPS (HTTP only in debug builds) or a file in the app's private
`pam-files`, up to 2 MiB (PNG, JPEG, GIF or HEIC on iOS). One that does not
load within a few seconds is skipped and the notification is shown without it.

Suppression applies to the pushes this plugin renders: data-only pushes on iOS
(`content-available: 1`, no `alert`), and FCM data messages on Android. An APNs
push with an `alert` is shown by iOS itself: while the app is open, the PAM
Native host asks the plugin how to present it, and the plugin hides it when
its rule's `suppressInForeground()` or `suppressWhenRoute()` matches. With the
app in the background, iOS shows the alert without asking the app, so send
data-only pushes for anything a rule must be able to suppress there too.

### One notification per subject, alerting once

```php
PushRendering::forType('4')
    ->notification('{notification_title}', '{notification_body}')
    ->key('{user_id}:{thread_id}')           // a new like on the post replaces the previous one
    ->subText('{notification_subtitle}')     // "Curtida", "Novo seguidor"... next to the app name
    ->register();
```

- `key()` (Android, `notification()` rules): pushes with the same rendered key
  share one notification, which a new push replaces instead of piling up.
- `alertOnce()` (Android): sound, vibration and heads-up only while the
  notification is not already showing. Default on for `conversation()` rules
  (a burst of messages alerts once) and keyed rules; `alertOnce(false)` alerts
  on every push. `Notifications::conversation()->alertOnce(false)` likewise.
- A conversation the user dismissed starts again with only the new message;
  its older history is not brought back.

### Buttons that open the app

```php
PushRendering::forType('1')
    ->where('message_type', 'game_invite')
    ->conversation('{chat_id}', '{chat_name}')
    ->message('{sender_name}')
    ->deepLink('pushin://chat/{chat_id}')                       // a plain tap opens the chat
    ->action('decline', 'Recusar', ActionEndpoint::post('https://api.example.com/games/{invite_id}/decline'))
    ->openAction('accept', 'Aceitar', 'pushin://game-challenge/{invite_id}?accept=1')
    // optional: also send an endpoint natively, and merge extra data into the Opened push
    // ->openAction('accept', 'Aceitar', 'pushin://game-challenge/{invite_id}', ActionEndpoint::post('...'), data: ['game_invite_action' => '1'])
    ->register();
```

`action()` buttons send their endpoint in the background; `openAction()`
buttons open the app at their deep link (an activity PendingIntent on Android,
a `.foreground` action on iOS), optionally send their endpoint natively too
(reported as a Button action), merge their `data` into the push data of the
`Opened` PushMessage, and remove the notification once the app received the tap. Both work on `conversation()` and
`notification()` rules (at most 3 buttons; on iOS through the rule's
`category()`).

### Avatars and event queue

Downloaded avatars and pictures are written to the renderer's image cache
(`pam-images-v1`, trimmed by the core) and decoded circles are kept in a small
in-memory cache, so the large icon and the sender avatar of a conversation are
fetched once (1.5 s connect / 2 s read bounds).

Pushes a rule already rendered are queued for `listen()` in memory only: a
push rendered with the app closed writes nothing to disk. Call
`PushNotifications::persistRenderedEvents()` when the app needs those
`Received` events after a process restart.

<a id="platform-support"></a>
## <picture><img src=".github/assets/icons/grid.svg" width="22" height="22" alt=""></picture> Platform support

| Platform | Support | Notes |
| --- | --- | --- |
| Android | API 24+ | `androidx.core` 1.17.0; MessagingStyle conversations (opt-in); native push rendering for Firebase data messages |
| iOS | 15.0+ | UserNotifications, UIKit, Security (Keychain); Intents only with the conversation option |
| PAM Native | 1.58.0 to < 2.0.0 | From `pam-native.plugin.json`; PHP 8.5+ |

<a id="requirements"></a>
## <picture><img src=".github/assets/icons/shield.svg" width="22" height="22" alt=""></picture> Permissions and requirements

| Platform | Declared by the plugin |
| --- | --- |
| Android | `android.permission.POST_NOTIFICATIONS`: show notifications (runtime prompt on Android 13+) |
| Android | `android.permission.RECEIVE_BOOT_COMPLETED`: arm the pending `Notifications::schedule()` alarms again after a restart, and resume the push-token registration job |
| Android | `android.permission.INTERNET`, `android.permission.ACCESS_NETWORK_STATE`: Firebase push and the native push-token and action endpoints |
| iOS | `aps-environment` entitlement (Push Notifications capability); `UIBackgroundModes`: `remote-notification` (data-only pushes); no usage description, notification authorization is requested at runtime |
| Android and iOS, with the app's Firebase client file | Firebase Cloud Messaging, which the plugin asks the core for (`firebaseMessaging`): `firebase-messaging`, its service and the C2DM receiver on Android; `FirebaseMessaging` and the FCM token bridge on iOS (unless the app sets `"ios": {"firebaseMessaging": false}`). Without this plugin, PAM Native 1.60.0 adds no push to an app with Firebase |
| iOS, `conversation` option only | `NSUserActivityTypes`: `INSendMessageIntent` (communication notifications) |
| Android, `conversation` option only | `<meta-data android:name="dev.pam.notifications.conversation">`; no permission |

iOS refuses to register for remote notifications, and `PushNotifications::register()`
never gets an APNs token, unless the app is signed with `aps-environment`. The plugin
declares it, with or without Firebase, and PAM Native sets it to `development` in Debug
builds and `production` in Release builds. The generated Xcode project signs
automatically (`pam mobile ios:package` passes `-allowProvisioningUpdates`), so Xcode
enables Push Notifications on the App ID by itself. If you sign manually, enable Push
Notifications on the App ID and regenerate the provisioning profiles; this applies even
to apps that only schedule local notifications.

Ask at runtime with `Notifications::requestPermission()` before scheduling or showing notifications.
The Android permissions other than `POST_NOTIFICATIONS` are install-time permissions: there is
no prompt, but the Play Console may ask you to justify them, with the reasons above.

<a id="scheduled-restarts"></a>
### Scheduled notifications and restarts

iOS keeps pending local notifications across restarts by itself. Android drops every alarm
of an app when the device restarts and when the user force-stops the app, so on Android the
plugin records each pending `Notifications::schedule()` (id, time, title, body, importance,
data and deep link) in a private preferences file of the app. The record is deleted when the
notification fires or with `Notifications::cancel()`.

- **After a restart**, notifications still in the future fire at their time. One that came
  due while the device was off is shown once, right after the restart, and a tap on it
  reaches PHP with `PushMessage::$missed === true` (always `false` on iOS and for
  notifications shown on time).
- **After a force stop**, the future ones are armed again the next time the app opens.
  One that came due while the app was stopped is shown after the next restart, as missed.
- **After an app update**, the future ones are armed again without opening the app.

The record is plain app-private storage, like the alarm itself: do not put secrets in the
title, body or `data` of a scheduled notification.
Below Android 13 there is no prompt: the callback reports whether the app's notifications are switched on (`false` when the user turned them off; only the system Settings can turn them back on).

### Register refreshed FCM tokens while PHP is stopped

Configure the native token endpoint after the account credential store has been
synchronized. The Android Firebase service can then deliver a refreshed token
without an Activity or a running PHP runtime. Android force-stop restrictions still
apply; this does not bypass them. Keep the existing foreground
registration as a compatibility fallback; the server endpoint should be idempotent.

```php
use Pam\Native\Notifications\Contracts\ActionEndpoint;
use Pam\Native\Notifications\Contracts\NotificationCredentials;
use Pam\Native\Notifications\Contracts\PushTokenRegistration;

NotificationCredentials::sync($accountTokens, callback: static function () use ($accountTokens, $registrationUrl, $providerType) {
    PushTokenRegistration::configure(
        ActionEndpoint::post($registrationUrl)
            ->bearerFromCredential('account')
            ->json(['token' => '{token}', 'provider_type' => $providerType->value]),
        array_map('strval', array_keys($accountTokens)),
    );
});
```

`$providerType` is the application's integer-backed enum; the plugin does not
translate or invent the backend's provider values. `{account}` is also available
in the endpoint. Configuration accepts at most 64 account IDs and a 64 KiB
endpoint. Bearers remain in the existing Keystore credential store, not in the
endpoint or job extras. On iOS, `configure()` explicitly succeeds without changing
the existing foreground/APNs registration flow.

Android persists only the latest token and schedules one network-constrained,
one-shot JobScheduler job. Successful deliveries are deduplicated by token,
account, credential and endpoint. Duplicate configuration does not reset retry
budgets. Offline waiting survives process death; network errors, HTTP 408/429 and
5xx retry with exponential delay, at most eight attempts per delivery. Other HTTP
failures stop that delivery until its identity changes. Process boot and foreground
reconcile pending work once, with no polling or periodic jobs. No request is sent
while notification consent is disabled; configuration, a token event, foreground
or `registerPush()` rechecks it.

Credential replacement/removal is checked immediately before each send and before
acknowledging its response. Requests are serialized; a new token or credential is
sent after an older in-flight response instead of being overwritten by it. An
already transmitted HTTP request cannot be recalled. Native unregister invalidates
pending token work before asking Firebase to delete its token. Empty accounts or
missing credentials create no eligible work. A stopped job disconnects its request
and leaves durable retry state; worker threads expire when idle.

<a id="delivery-receipts"></a>
### Delivery receipts

A rule can tell your server that its push reached the device, even while the app is
closed (the second tick of a messaging app). The plugin calls the endpoint natively,
without PHP:

```php
PushRendering::forType('chat.message')
    ->notification('{sender_name}', '{text}')
    ->deliveredEndpoint(
        ActionEndpoint::post('https://api.example.com/chats/{chat_id}/delivered')
            ->bearerFromCredential('user_id')
            ->json(['up_to' => '{sequence}']),
        key: '{user_id}:{chat_id}',
        sequence: '{message_sequence}',
    )
    ->register();
```

- It is sent whether the app is open, in the background or stopped, and also when the
  notification is suppressed or the user turned notifications off. The notification
  never waits for it.
- Receipts with the same `key` are merged: only the highest `sequence` goes out, as
  `{sequence}`. Without both, every push sends its own receipt.
- Nothing is sent when the push lacks a data field the endpoint, key or sequence uses,
  so the server chooses per push whether it wants a receipt. Nothing is sent either
  when the push's account has no `NotificationCredentials` token on the device, and
  removing that token (sign-out) also drops the receipts the account still had queued.
- A push value that would turn a whole URL segment into `.` or `..` is refused, here
  and in every other notification endpoint.
- No answer, HTTP 408, 425, 429 and 5xx are retried; any other status is final. The
  same receipt can arrive twice, so the endpoint must be idempotent.
- A receipt means "reached the device", not "read". If your server derives presence
  from API traffic, leave this endpoint out of it.

| | Android | iOS |
| --- | --- | --- |
| When | Every Firebase data message | Only pushes with `content-available: 1` |
| How | One JobScheduler job (expedited on Android 12+) that waits for the network and survives the process and a restart; at most 6 attempts in 24 hours, 128 receipts queued. The queue holds only the fields the endpoint uses, never a token | Inside the background time of the push, with one retry; nothing is stored |
| Not covered | An app stopped with "Force stop" | An app the user swiped away, and pushes iOS chooses not to wake the app for |

On iOS, `content-available` also launches the app, PHP included, in the background when
it is not in memory. Check what your app does at boot before adding it to every push.
For pushes that show an alert, prefer the extension below.

<a id="receipts-with-the-app-closed-on-ios"></a>
#### With the app closed on iOS

The `deliveryReceipts` option adds a Notification Service Extension. iOS runs it for
every push with an alert and `mutable-content: 1`, whatever the state of the app, and it
returns a receipt your server put in that push:

```json
{ "plugins": { "notifications": {
    "deliveryReceipts": true,
    "deliveryReceiptUrl": "https://api.example.com/push/delivered"
} } }
```

```json
{ "aps": { "alert": { "title": "Alice", "body": "Hello" }, "mutable-content": 1 },
  "pam_delivery_receipt": "<opaque value, up to 1024 bytes>" }
```

The extension sends `POST deliveryReceiptUrl` with `{"receipt": "<that value>"}` and no
other credential, then shows the notification untouched.

- **Make the receipt its own credential.** Seal or sign who, what and until when it is
  valid, so that it can only mark that push as delivered. It never uses the app's
  session, so it cannot answer for another account; have the server check that the
  device is still signed in to the account it sent the push to. The endpoint must be
  idempotent.
- The address is compiled into the app: a push cannot change it. Prepare fails when
  `deliveryReceipts` is on and the address is missing, is not `https` or has a user or
  password in it. Redirects are refused, and nothing is stored or logged.
- The notification waits for the answer for up to 2 seconds, because iOS may suspend the
  extension once it is shown. Without an answer, or if the extension fails, iOS shows it
  anyway.
- A push without the value, or an app without the option, behaves as before. With FCM,
  put the value in `apns.payload`, so Android devices do not receive it.
- iOS does not run it when the user turned the app's notifications off.
- The app needs one more App ID, `<bundle id>.notification-service`, with a
  provisioning profile and no capabilities.

<a id="capabilities"></a>
## <picture><img src=".github/assets/icons/bell.svg" width="22" height="22" alt=""></picture> Capabilities

- `Notifications::schedule()` / `cancel()`: local notifications with importance, data and deep links (id up to 128 bytes, data up to 256 KiB); pending ones survive a device restart on Android too (see [Scheduled notifications and restarts](#scheduled-restarts))
- `Notifications::conversation()` (`conversation` option): MessagingStyle conversation notifications with sender avatars, inline reply and mark-as-read; `cancelGroup()` forgets the history
- `PushNotifications::register()` / `unregister()` / `listen()` / `listenAndRoute()`: FCM and APNs tokens (`PushProvider::Fcm`, `Apns`) and `Received` / `Opened` push events
- `PushNotifications::takeLaunchNotification()`: the tap that cold-started the app, read synchronously once per process and never redelivered by `listen()`
- `Contracts\PushRendering`: Android rules that render Firebase data-only pushes natively while PHP is suspended or not running, with reply and mark-as-read endpoints (`conversation` option) and route-based suppression
- `PushRenderingRule::deliveredEndpoint()`: native delivery receipt when a push reaches the device (see [Delivery receipts](#delivery-receipts))
- `Contracts\NotificationCredentials`: per-account tokens for action endpoints, sealed with an Android Keystore AES-GCM key or kept in the iOS Keychain (this device only, after first unlock)
- Background push rendering is bounded to one worker and 64 queued messages; idle workers are released

<a id="upgrading"></a>
## Upgrading

<a id="to-060"></a>
### To 0.6.0

The plugin needs PAM Native 1.61.0. Update both together:

```bash
pam composer require -W pushinbr/pam-native:^1.61 pushinbr/pam-native-notifications:^0.6
```

No code changes. An app that turns on
[`deliveryReceipts`](#receipts-with-the-app-closed-on-ios) registers one more App ID.

<a id="to-050"></a>
### To 0.5.0

```bash
pam composer require pushinbr/pam-native-notifications:^0.5
```

No code changes. On iOS, a push with both an APNs `alert` and `content-available: 1`
is no longer posted a second time by its rule.

<a id="to-040"></a>
### To 0.4.0

The plugin needs PAM Native 1.60.0, which refuses older versions of this plugin.
Update both together:

```bash
pam composer require -W pushinbr/pam-native:^1.60 pushinbr/pam-native-notifications:^0.4
```

`composer update` alone stays on the old pair, because `^0.3` excludes 0.4. Pushes
and tokens work as before: the plugin now asks PAM Native for Firebase Cloud
Messaging, which a Firebase client file alone no longer adds.

<a id="to-030"></a>
### To 0.3.0

Conversations, inline reply and mark-as-read are now the `conversation` option, and
the plugin needs PAM Native 1.58 or later. An app that uses
`Notifications::conversation()`, `cancelGroup()`, or `PushRendering` rules with
`conversation()`, `dismissConversation()`, `reply()`, `markRead()` or
`replyFailures()` adds this to `pam-native.json` and rebuilds:

```json
{ "plugins": { "notifications": { "conversation": true } } }
```

Without it those calls fail with `Needs "plugins": {"notifications": {"conversation":
true}} in pam-native.json`, and rules stored by an earlier version stop rendering.
Local notifications, push tokens, push events and rendered pushes with buttons work
as before. Apps without messaging no longer ship messaging code, which App Review
reported as hidden features (guideline 2.5.19). PAM Native 1.58 also removed
`INSendMessageIntent` and the `remote-notification` background mode from the
host `Info.plist`: the option adds the first back, and the plugin declares the
second.

### To 0.2.0

The plugin now adds the `aps-environment` entitlement to the iOS app (see
[Permissions and requirements](#requirements)). Before 0.2.0, an app without a
`GoogleService-Info.plist` was signed without it, and APNs registration failed.
With automatic signing nothing changes for you. With manual signing, enable Push
Notifications on the App ID and download new provisioning profiles before the next
release build; otherwise the export fails with a profile that "doesn't include the
aps-environment entitlement". `pam mobile audit` now reports the plugin under
`ios.application-entitlements`; this is the only key it grants.

<a id="core-extraction"></a>
## <picture><img src=".github/assets/icons/layers.svg" width="22" height="22" alt=""></picture> Core extraction (1.46)

Requires `pushinbr/pam-native` ^1.46. The core keeps deprecated PHP aliases through 1.46; they are removed in 1.47. Native wire contracts are retained. Swift compilation and device QA remain pending.

<a id="tests"></a>
## <picture><img src=".github/assets/icons/flask.svg" width="22" height="22" alt=""></picture> Tests

```bash
pam composer test     # php tests/run.php
```

Android (lint, unit and instrumented tests at minSdk 24, with a pam-native checkout for `plugin-api`):

```bash
cd android
../../pam-native/android/gradlew -p . -PpamNativeAndroid=../../pam-native/android \
  lint testDebugUnitTest connectedDebugAndroidTest
```

`PushDeliveryRobolectricTest` covers delivery receipts, from the stored push to the
HTTP request of the job. Two more Robolectric suites run the launch path end to end
without a device: `ForgedLaunchRobolectricTest` starts the exported
launcher with forged notification-open extras, running and cold, and checks
that the stored token reaches no endpoint and nothing reaches PHP;
`SignedLaunchRobolectricControlTest` checks that a launch the plugin signed
still calls its endpoint and reaches PHP. The first run downloads Robolectric's
`android-all-instrumented` jar (about 200 MB) into `~/.m2`.

<a id="evaluated-packages"></a>
### Evaluated packages

| Package | Use | Evaluation |
| --- | --- | --- |
| [`org.robolectric:robolectric`](https://github.com/robolectric/robolectric) 4.18.1 | `testImplementation` only, exact version; never part of the plugin an app builds | Maintained by the Robolectric project at Google, MIT, about 6k GitHub stars, active releases (4.19 in beta). No advisories in OSV (Maven ecosystem). Cost: the ~200 MB `android-all-instrumented` download on the first test run, from Google's Maven Central mirror (`android/build.gradle.kts`). |

<a id="docs"></a>
## <picture><img src=".github/assets/icons/book.svg" width="22" height="22" alt=""></picture> Docs

- [PAM Native overview](https://pamphp.com/native/overview/)
- [Changelog](CHANGELOG.md)
- [Report an issue](https://github.com/push-in/pam-native-notifications/issues)

<a id="pam-ecosystem"></a>
## <picture><img src=".github/assets/icons/plug.svg" width="22" height="22" alt=""></picture> Part of the PAM ecosystem

<p align="center"><picture>
  <source media="(prefers-color-scheme: dark)" srcset=".github/assets/pam-wordmark-dark.svg">
  <img src=".github/assets/pam-wordmark-light.svg" height="56" alt="PAM">
</picture></p>

PAM runs PHP natively on servers, desktops and phones. This repository is one piece of it.

| [**PAM**](https://github.com/push-in/pam) | [**PAM Desktop**](https://github.com/push-in/pam-desktop) | [**PAM Native**](https://github.com/push-in/pam-native) | [**Ecosystem**](https://github.com/push-in/pam#ecosystem) |
| --- | --- | --- | --- |
| the runtime and CLI | native desktop apps in PHP | native Android and iOS apps in PHP | every official package and plugin |

<sub>Docs: [pamphp.com](https://pamphp.com/introduction/) · [Issues](https://github.com/push-in/pam-native-notifications/issues)</sub>

<p align="center"><sub><a href="LICENSE">Apache License 2.0</a> · Made in Brazil by Pushin</sub></p>
