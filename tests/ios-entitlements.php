<?php

declare(strict_types=1);

// iOS refuses registerForRemoteNotifications (no "aps-environment" entitlement) unless the
// app is signed with it, and only plugins can add entitlements. Load this plugin into a
// scratch app with the installed PAM Native CLI and check the key reaches the app.

use Pam\Native\Cli\Json\JsonObject;
use Pam\Native\Cli\Project\AppleHost;
use Pam\Native\Cli\Project\Project;

$descriptor = json_decode((string) file_get_contents(dirname(__DIR__).'/pam-native.plugin.json'), true, flags: JSON_THROW_ON_ERROR);
$assert(($descriptor['ios']['entitlements'] ?? null) === 'ios/PamNativeNotifications.entitlements', 'the plugin declares iOS entitlements');
$modes = new DOMDocument();
$assert(($descriptor['ios']['infoPlist'] ?? null) === 'ios/Info.plist' && $modes->load(dirname(__DIR__).'/ios/Info.plist', LIBXML_NONET) === true, 'the plugin has an Info.plist');
$assert(preg_replace('/\s+/', '', $modes->getElementsByTagName('dict')->item(0)?->textContent ?? '') === 'UIBackgroundModesremote-notification', 'the plugin declares the remote-notification background mode, which PAM Native 1.58 hosts no longer do');

$core = dirname(__DIR__).'/vendor/pushinbr/pam-native';
if (!is_file($core.'/packages/native/cli/bootstrap.php')) {
    // The PHP CLI ships from PAM Native 1.55.0. Older cores (the lowest graph, ^1.54.16)
    // merge plugin entitlements in the Rust CLI, which PAM Native tests itself.
    echo "ios-entitlements: skipped, the installed PAM Native core has no PHP CLI (needs 1.55.0+)\n";

    return;
}
require $core.'/packages/native/cli/bootstrap.php';

$app = sys_get_temp_dir().'/pam-notifications-entitlements-'.getmypid().'-'.hrtime(true);
mkdir($app.'/vendor/composer', 0700, true);
mkdir($app.'/vendor/plugin', 0700);
try {
    // A copy, as Composer installs it: the core refuses an install path that leaves vendor/.
    $source = dirname(__DIR__);
    $files = new RecursiveIteratorIterator(new RecursiveCallbackFilterIterator(
        new RecursiveDirectoryIterator($source, FilesystemIterator::SKIP_DOTS),
        static fn (SplFileInfo $file): bool => !in_array($file->getFilename(), ['.git', 'vendor', 'build', '.gradle'], true),
    ), RecursiveIteratorIterator::SELF_FIRST);
    foreach ($files as $file) {
        $target = $app.'/vendor/plugin/'.substr($file->getPathname(), strlen($source) + 1);
        $file->isDir() ? mkdir($target, 0700, true) : copy($file->getPathname(), $target);
    }
    $coreVersion = json_decode((string) file_get_contents(dirname(__DIR__).'/vendor/composer/installed.json'), true, flags: JSON_THROW_ON_ERROR);
    $coreVersion = array_values(array_filter($coreVersion['packages'], static fn (array $package): bool => $package['name'] === 'pushinbr/pam-native'))[0]['version'];
    file_put_contents($app.'/pam-native.json', '{"version":1,"applicationId":"app.pam.push","name":"Push","entry":"index.php"}');
    file_put_contents($app.'/index.php', "<?php\n");
    file_put_contents($app.'/vendor/autoload.php', "<?php\n");
    file_put_contents($app.'/vendor/composer/installed.json', json_encode(['packages' => [
        ['name' => 'pushinbr/pam-native', 'version' => $coreVersion],
        ['name' => 'pushinbr/pam-native-notifications', 'version' => '0.2.0', 'install-path' => '../plugin', 'extra' => ['pam-native' => ['plugin' => 'pam-native.plugin.json']]],
    ]], JSON_UNESCAPED_SLASHES));

    $project = Project::load($app);
    $plugins = array_values(array_filter($project->plugins, static fn ($plugin): bool => $plugin->package === 'pushinbr/pam-native-notifications'));
    $assert(count($plugins) === 1, 'PAM Native '.$coreVersion.' loads the plugin descriptor');
    $path = $plugins[0]->manifest['ios']['entitlements'] ?? null;
    $assert($path === 'ios/PamNativeNotifications.entitlements', 'the core keeps the entitlements path');

    // The same reading ApplePlist does through plutil on macOS, for the one-level dictionary.
    $document = new DOMDocument();
    $assert($document->load(dirname(__DIR__).'/'.$path, LIBXML_NONET) === true, 'the entitlements file is a property list');
    $pairs = [];
    $children = array_values(array_filter(iterator_to_array($document->getElementsByTagName('dict')->item(0)?->childNodes ?? []), static fn (DOMNode $node): bool => $node instanceof DOMElement));
    for ($i = 0; $i + 1 < count($children); $i += 2) {
        $pairs[] = [$children[$i]->textContent, $children[$i + 1]->nodeName === 'string' ? $children[$i + 1]->textContent : null];
    }
    $assert($pairs === [['aps-environment', 'development']], 'the plugin grants only aps-environment');

    // No GoogleService-Info.plist: the key must survive and follow the build configuration.
    $entitlements = JsonObject::sorted($pairs);
    $assert(AppleHost::applyPushEntitlement($entitlements, false), 'the app gets entitlements without Firebase');
    $assert($entitlements->get('aps-environment') === '$(PAM_APS_ENVIRONMENT)', 'aps-environment follows the build configuration');
} finally {
    $entries = new RecursiveIteratorIterator(new RecursiveDirectoryIterator($app, FilesystemIterator::SKIP_DOTS), RecursiveIteratorIterator::CHILD_FIRST);
    foreach ($entries as $entry) {
        $entry->isDir() && !$entry->isLink() ? rmdir($entry->getPathname()) : unlink($entry->getPathname());
    }
    rmdir($app);
}
