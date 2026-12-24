<?php

declare(strict_types=1);

require __DIR__.'/bootstrap.php';
$provider = new \Pam\Native\Notifications\NotificationsPluginProvider();
$provider->register();
$provider->boot();
require __DIR__.'/core-compat.php';
require __DIR__.'/launch-notification.php';
require __DIR__.'/listener-superseded.php';
require __DIR__.'/push-token-registration.php';
require __DIR__.'/ios-entitlements.php';
require __DIR__.'/firebase-messaging.php';
require __DIR__.'/conversation-option.php';
require __DIR__.'/delivery-receipts.php';
require __DIR__.'/notification-service.php';
echo "{$assertions} assertions, 0 failures\n";
