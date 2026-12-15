<?php

declare(strict_types=1);

// PAM Native 1.59.0 adds Firebase Cloud Messaging to an app only when a plugin asks for
// it (ADR 0034 of the PAM team): a Firebase client file alone just configures Firebase.
// This plugin receives the pushes, so it asks on both platforms. Load it into a scratch
// app with the installed PAM Native CLI and check what the core decides.

use Pam\Native\Cli\Project\Project;

$descriptor = json_decode((string) file_get_contents(dirname(__DIR__).'/pam-native.plugin.json'), true, flags: JSON_THROW_ON_ERROR);
$assert(($descriptor['android']['firebaseMessaging'] ?? null) === true, 'the plugin asks for Firebase Cloud Messaging on Android');
$assert(($descriptor['ios']['firebaseMessaging'] ?? null) === true, 'the plugin asks for Firebase Cloud Messaging on iOS');

$core = dirname(__DIR__).'/vendor/pushinbr/pam-native';
require_once $core.'/packages/native/cli/bootstrap.php';

$messaging = static function (?bool $appIos) use ($core): array {
    $app = sys_get_temp_dir().'/pam-notifications-fcm-'.getmypid().'-'.hrtime(true);
    mkdir($app.'/vendor/composer', 0700, true);
    mkdir($app.'/vendor/plugin', 0700);
    try {
        // The descriptor and the files it names, where Composer would install them.
        $source = dirname(__DIR__);
        $files = new RecursiveIteratorIterator(new RecursiveCallbackFilterIterator(
            new RecursiveDirectoryIterator($source, FilesystemIterator::SKIP_DOTS),
            static fn (SplFileInfo $file): bool => !in_array($file->getFilename(), ['.git', 'vendor', 'build', '.gradle'], true),
        ), RecursiveIteratorIterator::SELF_FIRST);
        foreach ($files as $file) {
            $target = $app.'/vendor/plugin/'.substr($file->getPathname(), strlen($source) + 1);
            $file->isDir() ? mkdir($target, 0700, true) : copy($file->getPathname(), $target);
        }
        $installed = json_decode((string) file_get_contents(dirname(__DIR__).'/vendor/composer/installed.json'), true, flags: JSON_THROW_ON_ERROR);
        $coreVersion = array_values(array_filter($installed['packages'], static fn (array $package): bool => $package['name'] === 'pushinbr/pam-native'))[0]['version'];
        $manifest = ['version' => 1, 'applicationId' => 'app.pam.push', 'name' => 'Push', 'entry' => 'index.php']
            + ($appIos === null ? [] : ['ios' => ['firebaseMessaging' => $appIos]]);
        file_put_contents($app.'/pam-native.json', json_encode($manifest));
        file_put_contents($app.'/index.php', "<?php\n");
        file_put_contents($app.'/vendor/autoload.php', "<?php\n");
        file_put_contents($app.'/vendor/composer/installed.json', json_encode(['packages' => [
            ['name' => 'pushinbr/pam-native', 'version' => $coreVersion],
            ['name' => 'pushinbr/pam-native-notifications', 'version' => '0.4.0', 'install-path' => '../plugin', 'extra' => ['pam-native' => ['plugin' => 'pam-native.plugin.json']]],
        ]], JSON_UNESCAPED_SLASHES));
        $project = Project::load($app);

        return [$project->firebaseMessaging('android'), $project->firebaseMessaging('ios')];
    } finally {
        $entries = new RecursiveIteratorIterator(new RecursiveDirectoryIterator($app, FilesystemIterator::SKIP_DOTS), RecursiveIteratorIterator::CHILD_FIRST);
        foreach ($entries as $entry) {
            $entry->isDir() && !$entry->isLink() ? rmdir($entry->getPathname()) : unlink($entry->getPathname());
        }
        rmdir($app);
    }
};

$assert($messaging(null) === [true, true], 'with this plugin the core adds Firebase Cloud Messaging on both platforms');
$assert($messaging(false) === [true, false], 'the app still keeps iOS on raw APNs tokens with ios.firebaseMessaging false');
