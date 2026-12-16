<?php

declare(strict_types=1);

use Pam\Native\Internal\Runtime;
use Pam\Native\Internal\Wire;
use Pam\Native\ModuleResultStatus;
use Pam\Native\Notifications\Notifications;
use Pam\Native\Notifications\PushNotifications;

// The native side ends a stale wait with "superseded" when a newer one
// replaces it: PHP reports no error and the listener stays subscribed.

$armedWait = static fn (): Closure => (new ReflectionProperty(Runtime::class, 'moduleCallbacks'))->getValue()[
    TestDiagnostics::$moduleCall['requestId'] ?? throw new RuntimeException('No native module call was recorded.')
];
$failure = static function (Closure $wait, string $payload): ?string {
    try {
        $wait(ModuleResultStatus::Failure, $payload);
    } catch (RuntimeException $error) {
        return $error->getMessage();
    }

    return null;
};

PushNotifications::resetRuntime();
Notifications::resetRuntime();

$pushes = [];
PushNotifications::listen(static function ($message) use (&$pushes): void { $pushes[] = $message->id; });
$wait = $armedWait();
$assert($failure($wait, 'superseded') === null, 'A superseded push wait must not be reported as an error.');
$wait(ModuleResultStatus::Success, Wire::map(['event' => 1, 'id' => 'after', 'data' => '{}']));
$assert($pushes === ['after'], 'A superseded wait must not remove the push listener.');
$assert(
    $failure($armedWait(), 'Notifications module closed') === 'Notifications module closed',
    'Any other push listener failure must still be reported.',
);

$actions = [];
Notifications::onAction(static function ($action) use (&$actions): void { $actions[] = $action->action; });
$wait = $armedWait();
$assert($failure($wait, 'superseded') === null, 'A superseded action wait must not be reported as an error.');
$wait(ModuleResultStatus::Success, Wire::map(['type' => 3, 'data' => '{}', 'action' => 'after']));
$assert($actions === ['after'], 'A superseded wait must not remove the action listener.');

PushNotifications::resetRuntime();
Notifications::resetRuntime();
