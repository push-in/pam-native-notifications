<?php

declare(strict_types=1);

// The deliveryReceipts option: which apps get the Notification Service
// Extension, and that it can reach nothing but its own receipt.

use Pam\Native\Cli\Project\Plugin;

$root = dirname(__DIR__);
require_once $root.'/vendor/pushinbr/pam-native/packages/native/cli/bootstrap.php';

$plugin = Plugin::fromPackage($root);
$app = static fn (string $flags): array => ['plugins' => [['notifications', Pam\Native\Cli\Json\Deserializer::fromSlice($flags, Pam\Native\Cli\Json\Type::value())]]];
$assert($plugin->manifest['ios']['extensions'] === [], 'the plugin itself adds no extension');
$assert($plugin->iosExtensions($app('{"conversation":true}')) === [], 'an app that does not ask for receipts gets no extension');
$extensions = $plugin->iosExtensions($app('{"deliveryReceipts":true}'));
$assert(count($extensions) === 1 && $extensions[0]['kind'] === 3 && $extensions[0]['bundle_suffix'] === 'notification-service', 'deliveryReceipts adds the notification service');
$assert($extensions[0]['entitlements'] === null, 'the extension has no App Group, keychain group or other capability');
$fields = $plugin->fieldValues($app('{"deliveryReceipts":true,"deliveryReceiptUrl":"https://api.example.com/push/delivered"}'));
$assert(count($fields) === 1 && $fields[0]['plist_key'] === 'PamDeliveryReceiptURL' && $fields[0]['value'] === 'https://api.example.com/push/delivered', 'the address is compiled into the app');
$assert($plugin->fieldValues($app('{}')) === [], 'an app without the option needs no address');

// What prepare says about pam-native.json, before anything is built.
$prepare = static function (string $config) use ($plugin, $app): ?string {
    try {
        (new ReflectionMethod(Plugin::class, 'validateConfig'))->invoke(null, $app($config), [$plugin]);
    } catch (Pam\Native\Cli\Failure $failure) {
        return $failure->getMessage();
    }

    return null;
};
$address = 'pam-native.json plugins.notifications.deliveryReceiptUrl';
foreach ([
    '{}' => null,
    '{"deliveryReceipts":false}' => null,
    '{"deliveryReceipts":true,"deliveryReceiptUrl":"https://api.example.com/push/delivered"}' => null,
    '{"deliveryReceipts":true}' => $address.' is required by plugin pushinbr/pam-native-notifications when deliveryReceipts is true (Address that receives the receipts of deliveryReceipts.)',
    '{"deliveryReceipts":true,"deliveryReceiptUrl":""}' => $address.' must be an https:// URL without user or password, of at most 4096 bytes',
    '{"deliveryReceipts":true,"deliveryReceiptUrl":"http://api.example.com/push/delivered"}' => $address.' must be an https:// URL without user or password, of at most 4096 bytes',
    '{"deliveryReceipts":true,"deliveryReceiptUrl":"https://user:secret@api.example.com/push/delivered"}' => $address.' must be an https:// URL without user or password, of at most 4096 bytes',
    '{"deliveryReceipts":true,"deliveryReceiptUrl":"https://user@api.example.com/push/delivered"}' => $address.' must be an https:// URL without user or password, of at most 4096 bytes',
] as $config => $message) {
    $assert($prepare($config) === $message, 'prepare with '.$config.': '.($prepare($config) ?? 'accepted'));
}

$swift = (string) file_get_contents($root.'/ios/NotificationService/NotificationService.swift');
$assert(str_contains($swift, 'static let addressKey = "PamDeliveryReceiptURL"') && str_contains($swift, 'static let payloadKey = "pam_delivery_receipt"'), 'the extension reads the documented keys');
$assert(preg_match('/\b(print|NSLog|os_log|Logger|debugPrint)\s*\(/', $swift) === 0, 'the extension logs nothing');
$assert(preg_match('/SecItem|UserDefaults|FileManager|containerURL|PamNative\b/', $swift) === 0, 'the extension reads no session, keychain or shared file');
$plist = new DOMDocument();
$assert($plist->load($root.'/ios/NotificationService/Info.plist', LIBXML_NONET) === true
    && str_contains($plist->textContent, 'com.apple.usernotifications.service') && str_contains($plist->textContent, '$(PRODUCT_MODULE_NAME).NotificationService'), 'the extension Info.plist names the service class');
