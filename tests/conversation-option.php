<?php

declare(strict_types=1);

// App Review rejected an app that only used push notifications under guideline
// 2.5.19 ("hidden features: messaging"): the plugin shipped conversation code,
// the Intents framework and INSendMessageIntent to every app. Conversations are
// now the "conversation" option (push-in/pam-team#734). This checks, on Linux,
// what an app gets with the option off and on.

use Pam\Native\Cli\Project\PluginPlans;
use Pam\Native\Cli\Project\Project;

$root = dirname(__DIR__);
$descriptor = json_decode((string) file_get_contents($root.'/pam-native.plugin.json'), true, flags: JSON_THROW_ON_ERROR);
$option = $descriptor['options']['flags']['conversation'] ?? null;
$assert(($descriptor['options']['configKey'] ?? null) === 'notifications' && is_array($option), 'the plugin declares plugins.notifications.conversation');

/** Swift sources as compiled with or without PAM_OPTION_CONVERSATION (other #if blocks are kept). */
$swiftFor = static function (bool $on) use ($root): string {
    $compiled = '';
    foreach (glob($root.'/ios/Sources/*.swift') ?: [] as $file) {
        $stack = [];
        foreach (file($file) ?: [] as $line) {
            $directive = trim($line);
            if (preg_match('/^#if\s+(!?)PAM_OPTION_CONVERSATION$/D', $directive, $match) === 1) {
                $stack[] = [true, $on !== ($match[1] === '!')];
                continue;
            }
            if (str_starts_with($directive, '#if')) {
                $stack[] = [false, true];
            } elseif ($directive === '#else' && $stack !== [] && $stack[count($stack) - 1][0]) {
                $stack[count($stack) - 1][1] = !$stack[count($stack) - 1][1];
                continue;
            } elseif ($directive === '#endif') {
                if (array_pop($stack)[0] ?? false) {
                    continue;
                }
            }
            // Comments never reach the binary.
            if (!in_array(false, array_column($stack, 1), true) && !str_starts_with($directive, '//')) {
                $compiled .= $line;
            }
        }
        if ($stack !== []) {
            throw new RuntimeException(basename($file).' has an unterminated #if');
        }
    }

    return $compiled;
};
// What App Review and the IPA check look for, plus every conversation-only type.
$messaging = '/\b(import Intents|INSendMessageIntent\w*|INStartCallIntent|INPerson\w*|INInteraction|INImage|UNTextInputNotification\w*|CallKit|PushKit|PamConversation\w+|PamReplyFailure|PamAvatarMemo)\b/';
$off = $swiftFor(false);
$assert(preg_match_all($messaging, $off, $found) === 0, 'without the option no messaging API or type is compiled: '.implode(', ', array_unique($found[0])));
$assert(str_contains($off, 'enum PamPushRendering') && str_contains($off, 'class NotificationsModule'), 'without the option push and local notifications are compiled');
$on = $swiftFor(true);
foreach (['import Intents', 'INSendMessageIntent(', 'UNTextInputNotificationAction(', 'enum PamConversationNotifications'] as $needle) {
    $assert(str_contains($on, $needle), 'with the option the conversation code is compiled: '.$needle);
}

// Every app with the plugin wakes for data-only pushes; the core host no longer declares it.
$plugin = new DOMDocument();
$assert(($descriptor['ios']['infoPlist'] ?? null) === 'ios/Info.plist' && $plugin->load($root.'/ios/Info.plist', LIBXML_NONET) === true, 'the plugin has an Info.plist');
$assert(preg_replace('/\s+/', '', $plugin->getElementsByTagName('dict')->item(0)?->textContent ?? '') === 'UIBackgroundModesremote-notification', 'the plugin Info.plist declares only the remote-notification background mode');

// The fragments only the option merges.
$plist = new DOMDocument();
$assert($plist->load($root.'/'.$option['ios']['infoPlist'], LIBXML_NONET) === true, 'the option Info.plist is a property list');
$assert(preg_replace('/\s+/', '', $plist->getElementsByTagName('dict')->item(0)?->textContent ?? '') === 'NSUserActivityTypesINSendMessageIntent', 'the option declares the messaging intent');
$manifest = (string) file_get_contents($root.'/'.$option['android']['manifest']);
$assert(str_contains($manifest, '<meta-data android:name="dev.pam.notifications.conversation" android:value="true" />')
    && str_contains((string) file_get_contents($root.'/android/src/main/kotlin/dev/pam/notifications/PamNotificationOptions.kt'), 'const val CONVERSATION = "dev.pam.notifications.conversation"'), 'the Android fragment adds the meta-data the plugin reads');
$assert(!str_contains((string) file_get_contents($root.'/android/src/main/AndroidManifest.xml'), 'dev.pam.notifications.conversation'), 'the plugin manifest does not turn conversations on');
$assert(preg_match('/voip|CallKit|PushKit|INStartCallIntent|NSUserActivityTypes/', $on) === 0, 'no calling code, even with the option, and no activity types declared in code');
foreach ([$root.'/ios/PamNativeNotifications.entitlements', $root.'/android/src/main', $root.'/pam-native.plugin.json'] as $path) {
    $text = is_file($path) ? (string) file_get_contents($path) : implode("\n", array_map(
        static fn (SplFileInfo $file): string => (string) file_get_contents($file->getPathname()),
        iterator_to_array(new RecursiveIteratorIterator(new RecursiveDirectoryIterator($path, FilesystemIterator::SKIP_DOTS)), false),
    ));
    $assert(preg_match('/NSUserActivityTypes|voip|CallKit|PushKit|INStartCallIntent|MANAGE_OWN_CALLS|READ_SMS|SEND_SMS|CALL_PHONE/', $text) === 0, 'no calling or always-on messaging declaration in '.basename($path));
}

$core = $root.'/vendor/pushinbr/pam-native';
require_once $core.'/packages/native/cli/bootstrap.php';
$hostPlist = (string) file_get_contents($core.'/ios-host/App/Info.plist');
$assert(!str_contains($hostPlist, 'NSUserActivityTypes') && !str_contains($hostPlist, 'UIBackgroundModes'), 'the PAM Native host declares no activity types or background modes of its own');

// A scratch app with this plugin, as Composer installs it.
$app = sys_get_temp_dir().'/pam-notifications-conversation-'.getmypid().'-'.hrtime(true);
mkdir($app.'/vendor/composer', 0700, true);
mkdir($app.'/vendor/plugin', 0700);
try {
    $files = new RecursiveIteratorIterator(new RecursiveCallbackFilterIterator(
        new RecursiveDirectoryIterator($root, FilesystemIterator::SKIP_DOTS),
        static fn (SplFileInfo $file): bool => !in_array($file->getFilename(), ['.git', 'vendor', 'build', '.gradle', '.pam-native'], true),
    ), RecursiveIteratorIterator::SELF_FIRST);
    foreach ($files as $file) {
        $target = $app.'/vendor/plugin/'.substr($file->getPathname(), strlen($root) + 1);
        $file->isDir() ? mkdir($target, 0700, true) : copy($file->getPathname(), $target);
    }
    $installed = json_decode((string) file_get_contents($root.'/vendor/composer/installed.json'), true, flags: JSON_THROW_ON_ERROR);
    $coreVersion = array_values(array_filter($installed['packages'], static fn (array $package): bool => $package['name'] === 'pushinbr/pam-native'))[0]['version'];
    file_put_contents($app.'/index.php', "<?php\n");
    file_put_contents($app.'/vendor/autoload.php', "<?php\n");
    file_put_contents($app.'/vendor/composer/installed.json', json_encode(['packages' => [
        ['name' => 'pushinbr/pam-native', 'version' => $coreVersion],
        ['name' => 'pushinbr/pam-native-notifications', 'version' => '0.3.0', 'install-path' => '../plugin', 'extra' => ['pam-native' => ['plugin' => 'pam-native.plugin.json']]],
    ]], JSON_UNESCAPED_SLASHES));

    $build = static function (string $plugins) use ($app, $core): array {
        file_put_contents($app.'/pam-native.json', '{"version":1,"applicationId":"app.pam.push","name":"Push","entry":"index.php","plugins":'.$plugins.'}');
        $project = Project::load($app);
        PluginPlans::writeIosPackage($project, $core);
        $plugin = array_values(array_filter($project->plugins, static fn ($plugin): bool => $plugin->package === 'pushinbr/pam-native-notifications'))[0];

        return [$plugin->enabledOptions($project->manifest), (string) file_get_contents($app.'/.pam-native/ios/PamNativePlugins/Package.swift')];
    };
    [$enabled, $package] = $build('{}');
    $assert($enabled === [] && !str_contains($package, 'PAM_OPTION_CONVERSATION'), 'an app that sets nothing builds without conversations');
    [$enabled, $package] = $build('{"notifications":{"conversation":false}}');
    $assert($enabled === [] && !str_contains($package, 'PAM_OPTION_CONVERSATION'), 'conversation: false builds without conversations');
    [$enabled, $package] = $build('{"notifications":{"conversation":true}}');
    $assert($enabled === ['conversation'] && str_contains($package, 'swiftSettings: [.define("PAM_OPTION_CONVERSATION")]'), 'conversation: true compiles the plugin with PAM_OPTION_CONVERSATION');
} finally {
    $entries = new RecursiveIteratorIterator(new RecursiveDirectoryIterator($app, FilesystemIterator::SKIP_DOTS), RecursiveIteratorIterator::CHILD_FIRST);
    foreach ($entries as $entry) {
        $entry->isDir() && !$entry->isLink() ? rmdir($entry->getPathname()) : unlink($entry->getPathname());
    }
    rmdir($app);
}
