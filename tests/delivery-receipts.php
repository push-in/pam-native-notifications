<?php

declare(strict_types=1);

use Pam\Native\Notifications\Contracts\ActionEndpoint;
use Pam\Native\Notifications\Contracts\PushRendering;

// PushRenderingRule::deliveredEndpoint(): the receipt a push sends on arrival.
(static function () use ($assert, $rejects): void {
    $endpoint = ActionEndpoint::post('https://api.example.com/chats/{chat_id}/delivered')
        ->bearerFromCredential('user_id')
        ->json(['up_to' => '{sequence}']);
    $rule = static fn () => PushRendering::forType('message')->notification();

    $assert(!array_key_exists('delivered', $rule()->toArray()), 'Rules without a receipt keep their previous shape.');
    $wire = json_decode(json_encode($rule()->deliveredEndpoint($endpoint, key: '{user_id}:{chat_id}', sequence: '{message_sequence}')->toArray(), JSON_THROW_ON_ERROR), true);
    $assert($wire['delivered'] === [
        'endpoint' => [
            'method' => 'POST',
            'url' => 'https://api.example.com/chats/{chat_id}/delivered',
            'headers' => ['Authorization' => 'Bearer {credential:user_id}'],
            'body' => ['up_to' => '{sequence}'],
        ],
        'key' => '{user_id}:{chat_id}',
        'sequence' => '{message_sequence}',
    ], 'A receipt carries its endpoint, key and sequence templates.');
    $assert($rule()->deliveredEndpoint($endpoint)->toArray()['delivered']['key'] === '', 'Key and sequence are optional.');
    $assert(
        $rejects(static fn () => $rule()->deliveredEndpoint($endpoint, key: '{chat_id}'))
            && $rejects(static fn () => $rule()->deliveredEndpoint($endpoint, sequence: '{message_sequence}'))
            && $rejects(static fn () => $rule()->deliveredEndpoint($endpoint, key: ' ', sequence: '{message_sequence}'))
            && $rejects(static fn () => $rule()->deliveredEndpoint($endpoint, key: '{credential:user_id}', sequence: '{message_sequence}'))
            && $rejects(static fn () => $rule()->deliveredEndpoint(ActionEndpoint::post('https://x.test')->json(['a' => str_repeat('x', 8_192)]))),
        'Incomplete, blank, secret or oversized receipts must be rejected.',
    );

    $root = dirname(__DIR__);
    $assert(
        preg_match('/<service android:name="dev\.pam\.notifications\.PushDeliveryJob" android:permission="android\.permission\.BIND_JOB_SERVICE" android:exported="false" \/>/', (string) file_get_contents($root.'/android/src/main/AndroidManifest.xml')) === 1,
        'Only the system may bind the receipt job.',
    );
})();
