<?php

declare(strict_types=1);

namespace Pam\Native\Notifications\Contracts;

use BackedEnum;
use Closure;
use InvalidArgumentException;
use LogicException;
use Pam\Native\ModuleResultStatus;
use Pam\Native\Modules\NativeModules;
use Pam\Native\Notifications\NotificationImportance;
use RuntimeException;

use function count;
use function in_array;
use function is_bool;
use function strlen;

/**
 * Declarative native rendering for one data-push type. Placeholders such as
 * {chat_id} are filled from the push data; {_title}, {_body} and {_id} expose
 * the push envelope.
 */
final class PushRenderingRule
{
    private const int CONVERSATION = 1;
    private const int NOTIFICATION = 2;
    private const int DISMISS = 3;

    private ?int $kind = null;

    /** @var array<string, string> */
    private array $conversation = [];

    /** @var array<string, string> */
    private array $message = [];

    private string $self = 'You';
    private string $title = '';
    private string $body = '';
    private string $deepLink = '';

    /** @var array{label: string, endpoint: ?array<string, mixed>}|null */
    private ?array $reply = null;

    /** @var array{label: string, endpoint: ?array<string, mixed>}|null */
    private ?array $markRead = null;

    private NotificationImportance $importance = NotificationImportance::High;
    private string $channelId = '';
    private string $channelName = '';

    /** @var list<array<string, mixed>> */
    private array $suppress = [];

    /** @var array<string, string> extra data fields the push must match */
    private array $where = [];

    /** @var list<string> data fields the push must carry (non-empty) */
    private array $requires = [];

    private ?ReplyFailures $replyFailures = null;

    /** @var list<array<string, mixed>> background (endpoint) and open-app buttons */
    private array $actions = [];

    private ?bool $alertOnce = null;
    private string $key = '';
    private string $subText = '';

    /** @var array{identifier: string, withoutReply: string}|null */
    private ?array $category = null;

    /** @var array{endpoint: array<string, mixed>, key: string, sequence: string}|null */
    private ?array $delivered = null;

    /** @var array<string, mixed> presentation extras: color, largeIcon, image, channel options */
    private array $style = [];

    public function __construct(private readonly string $type, private readonly string $field = 'type')
    {
        if ($type === '' || strlen($type) > 128) {
            throw new InvalidArgumentException('Push rendering types must contain between 1 and 128 bytes.');
        }
        if (preg_match('/^[A-Za-z0-9_.-]{1,64}$/D', $field) !== 1) {
            throw new InvalidArgumentException('Push rendering fields must be simple data keys.');
        }
    }

    /**
     * Also require data[$field] === $value. When several rules match a push,
     * the one with the most conditions wins (e.g. a system push with
     * `system_event` = `post_collaboration_invite` over the generic one).
     */
    public function where(string $field, string $value): self
    {
        if (preg_match('/^[A-Za-z0-9_.-]{1,64}$/D', $field) !== 1 || strlen($value) > 1_024) {
            throw new InvalidArgumentException('Push rendering conditions need a simple data key and a value up to 1024 bytes.');
        }
        if (count($this->where) >= 8 && !isset($this->where[$field])) {
            throw new InvalidArgumentException('Push rendering rules support at most 8 conditions.');
        }
        $this->where[$field] = $value;

        return $this;
    }

    /** Also require these data fields to be present and non-empty (counts toward specificity). */
    public function requires(string ...$fields): self
    {
        foreach ($fields as $field) {
            if (preg_match('/^[A-Za-z0-9_.-]{1,64}$/D', $field) !== 1) {
                throw new InvalidArgumentException('Required push fields must be simple data keys.');
            }
            if (!in_array($field, $this->requires, true)) {
                $this->requires[] = $field;
            }
        }
        if (count($this->requires) > 8) {
            throw new InvalidArgumentException('Push rendering rules require at most 8 fields.');
        }

        return $this;
    }

    /** Render as a MessagingStyle conversation keyed by a template such as '{chat_id}'. */
    public function conversation(string $key, ?string $title = null, string|bool $group = false): self
    {
        $this->kind(self::CONVERSATION);
        $this->conversation = [
            'key' => self::template($key),
            'title' => self::template($title ?? ''),
            'group' => is_bool($group) ? ($group ? 'true' : '') : self::template($group),
        ];

        return $this;
    }

    public function message(
        string $sender,
        string $text = '{_body}',
        ?string $avatar = null,
        ?string $timestamp = null,
        ?string $id = null,
        ?string $senderKey = null,
    ): self {
        $this->message = [
            'sender' => self::template($sender),
            'text' => self::template($text),
            'avatar' => self::template($avatar ?? ''),
            'timestamp' => self::template($timestamp ?? ''),
            'id' => self::template($id ?? ''),
            'senderKey' => self::template($senderKey ?? ''),
        ];

        return $this;
    }

    /** Display name of the device user for inline replies. */
    public function self(string $name): self
    {
        if (trim($name) === '' || strlen($name) > 256) {
            throw new InvalidArgumentException('Self names must contain between 1 and 256 bytes.');
        }
        $this->self = $name;

        return $this;
    }

    /** Render as a standard notification. */
    public function notification(string $title = '{_title}', string $body = '{_body}'): self
    {
        $this->kind(self::NOTIFICATION);
        $this->title = self::template($title);
        $this->body = self::template($body);

        return $this;
    }

    /** Remove a conversation notification, e.g. when it was read on another device. */
    public function dismissConversation(string $key): self
    {
        $this->kind(self::DISMISS);
        $this->conversation = ['key' => self::template($key)];

        return $this;
    }

    public function deepLink(string $template): self
    {
        $this->deepLink = self::template($template);

        return $this;
    }

    /**
     * Inline reply. $hideWhen leaves the action out for pushes whose data
     * matches any field => value pair (e.g. ['can_reply' => '0'] when the
     * server says the recipient may not send).
     *
     * @param array<string, string> $hideWhen
     */
    public function reply(string $label = 'Reply', ?ActionEndpoint $endpoint = null, array $hideWhen = []): self
    {
        $this->reply = ['label' => self::label($label), 'endpoint' => $endpoint?->toArray()];
        if ($hideWhen !== []) {
            foreach ($hideWhen as $field => $value) {
                if (!\is_string($field) || preg_match('/^[A-Za-z0-9_.-]{1,64}$/D', $field) !== 1 || strlen((string) $value) > 1_024) {
                    throw new InvalidArgumentException('Reply conditions need simple data keys.');
                }
            }
            $this->reply['hideWhen'] = array_map('strval', $hideWhen);
        }

        return $this;
    }

    /** Send replies first and keep the ones that fail visible (see ReplyFailures). */
    public function replyFailures(ReplyFailures $failures): self
    {
        $this->replyFailures = $failures;

        return $this;
    }

    /**
     * A background button (no app UI): tapping it sends $endpoint natively,
     * app killed or not, and reports a NotificationActionType::Button action
     * with $id. With $dismiss the notification is removed once the endpoint
     * answers 2xx. At most 3 buttons (Android shows three actions).
     */
    public function action(string $id, string $label, ActionEndpoint $endpoint, bool $dismiss = true): self
    {
        if (preg_match('/^[A-Za-z0-9_.-]{1,64}$/D', $id) !== 1) {
            throw new InvalidArgumentException('Notification button ids must match [A-Za-z0-9_.-]{1,64}.');
        }
        $this->actions = array_values(array_filter($this->actions, static fn (array $action): bool => $action['id'] !== $id));
        if (count($this->actions) >= 3) {
            throw new InvalidArgumentException('Notifications support at most 3 buttons.');
        }
        $this->actions[] = ['id' => $id, 'label' => self::label($label), 'endpoint' => $endpoint->toArray(), 'dismiss' => $dismiss];

        return $this;
    }

    /**
     * A button that opens the app (foreground action), like a tap on the
     * notification but at `$deepLink` (a template such as
     * 'pushin://game-challenge/{game_invitation_id}?accept=1'; empty = the
     * rule's deep link). `$endpoint`, when given, is also sent natively, as
     * for action() (reported as a Button action). `$data` (templates) is
     * merged into the push data of the `Opened` PushMessage. With $dismiss the
     * notification is removed once the app received the tap. Shares the
     * 3-button limit with action(). Android: an activity PendingIntent (no
     * trampoline); iOS: a `.foreground` action of the rule's category().
     *
     * @param array<string, string> $data
     */
    public function openAction(
        string $id,
        string $label,
        string $deepLink = '',
        ?ActionEndpoint $endpoint = null,
        bool $dismiss = true,
        array $data = [],
    ): self {
        if (preg_match('/^[A-Za-z0-9_.-]{1,64}$/D', $id) !== 1) {
            throw new InvalidArgumentException('Notification button ids must match [A-Za-z0-9_.-]{1,64}.');
        }
        foreach ($data as $field => $value) {
            if (!\is_string($field) || preg_match('/^[A-Za-z0-9_.-]{1,64}$/D', $field) !== 1 || strlen((string) $value) > 1_024) {
                throw new InvalidArgumentException('Open button data needs simple keys and values up to 1024 bytes.');
            }
        }
        $this->actions = array_values(array_filter($this->actions, static fn (array $action): bool => $action['id'] !== $id));
        if (count($this->actions) >= 3) {
            throw new InvalidArgumentException('Notifications support at most 3 buttons.');
        }
        $action = [
            'id' => $id,
            'label' => self::label($label),
            'open' => true,
            'deepLink' => self::template($deepLink),
            'data' => (object) array_map(static fn (mixed $value): string => self::template((string) $value), $data),
            'dismiss' => $dismiss,
        ];
        if ($endpoint !== null) {
            $action['endpoint'] = $endpoint->toArray();
        }
        $this->actions[] = $action;

        return $this;
    }

    /**
     * Android: sound, vibration and heads-up only when the notification is not
     * already showing (setOnlyAlertOnce). Default: on for conversation() rules
     * (a burst of messages alerts once, like WhatsApp) and for keyed
     * notification() rules (see key()); off otherwise.
     */
    public function alertOnce(bool $once = true): self
    {
        $this->alertOnce = $once;

        return $this;
    }

    /**
     * Android: a notification() rule posts one notification per key template
     * (e.g. '{user_id}:{thread_id}'): a new push of the same subject replaces
     * the previous one instead of piling up, alerting only once while it is
     * shown (alertOnce(false) to alert on every push).
     */
    public function key(string $template): self
    {
        if (trim($template) === '' || strlen($template) > 1_024) {
            throw new InvalidArgumentException('Notification keys must contain between 1 and 1024 bytes.');
        }
        $this->key = $template;

        return $this;
    }

    /** Android sub text of a notification() rule (template, e.g. '{notification_subtitle}'), shown next to the app name. */
    public function subText(string $template): self
    {
        $this->subText = self::template($template);

        return $this;
    }

    /**
     * iOS: the APNs category the server sets on these pushes. The framework
     * registers it with this rule's reply / mark-as-read / buttons and
     * handles them natively. $withoutReply is the category the server uses
     * when the reply is hidden (iOS cannot drop an action per push).
     */
    public function category(string $identifier, ?string $withoutReply = null): self
    {
        foreach ([$identifier, $withoutReply ?? 'x'] as $value) {
            if (preg_match('/^[A-Za-z0-9_.-]{1,64}$/D', $value) !== 1) {
                throw new InvalidArgumentException('Notification categories must match [A-Za-z0-9_.-]{1,64}.');
            }
        }
        $this->category = ['identifier' => $identifier, 'withoutReply' => $withoutReply ?? ''];

        return $this;
    }

    public function markRead(string $label = 'Mark as read', ?ActionEndpoint $endpoint = null): self
    {
        $this->markRead = ['label' => self::label($label), 'endpoint' => $endpoint?->toArray()];

        return $this;
    }

    /**
     * Delivery receipt: $endpoint is called natively, without PHP, once a push
     * of this rule reaches the device, whether the app is open, in the
     * background or stopped, and even when the notification is suppressed or
     * the user turned notifications off. It never delays the notification.
     *
     * Receipts of the same $key (a template, e.g. '{user_id}:{chat_id}') are
     * merged and only the highest $sequence (a template of a positive integer,
     * e.g. '{message_sequence}') is sent; {sequence} is that value in the
     * endpoint. Without them every push sends its own receipt.
     *
     *     ->deliveredEndpoint(
     *         ActionEndpoint::post('https://api.example.com/chats/{chat_id}/delivered')
     *             ->bearerFromCredential('user_id')
     *             ->json(['up_to' => '{sequence}']),
     *         key: '{user_id}:{chat_id}',
     *         sequence: '{message_sequence}',
     *     )
     *
     * Nothing is sent when a push data field the endpoint, key or sequence uses
     * is missing or empty (the server decides per push whether it wants a
     * receipt) or when the push's account has no credential on the device.
     * No answer, 408, 425, 429 and 5xx are retried a limited number of times;
     * any other status is final. The server must accept repeated receipts.
     *
     * Android: a one-off JobScheduler job that waits for the network. iOS: runs
     * inside the background time of a `content-available` push only, so not for
     * an app the user force-quit.
     */
    public function deliveredEndpoint(ActionEndpoint $endpoint, ?string $key = null, ?string $sequence = null): self
    {
        if (($key === null) !== ($sequence === null)) {
            throw new InvalidArgumentException('Delivery receipts merge by key and sequence: pass both or neither.');
        }
        foreach ([$key, $sequence] as $template) {
            if ($template !== null && (trim($template) === '' || strlen($template) > 1_024 || str_contains($template, '{credential:'))) {
                throw new InvalidArgumentException('Delivery receipt keys and sequences must contain between 1 and 1024 bytes and no credential.');
            }
        }
        $spec = $endpoint->toArray();
        if (strlen(json_encode($spec, JSON_THROW_ON_ERROR | JSON_UNESCAPED_SLASHES | JSON_UNESCAPED_UNICODE)) > 8_192) {
            throw new InvalidArgumentException('Delivery receipt endpoints are limited to 8 KiB.');
        }
        $this->delivered = ['endpoint' => $spec, 'key' => $key ?? '', 'sequence' => $sequence ?? ''];

        return $this;
    }

    public function importance(NotificationImportance $importance): self
    {
        $this->importance = $importance;

        return $this;
    }

    /**
     * Android channel of the notification. Channel settings are fixed by
     * Android once created: description, vibration and lights (in the
     * color() accent) only apply the first time the channel is created.
     * iOS has no channels and ignores the id, the name and the options.
     */
    public function channel(string $id, string $name, string $description = '', bool $vibrate = false, bool $lights = false): self
    {
        if (preg_match('/^[A-Za-z0-9_.-]{1,64}$/D', $id) !== 1 || $name === '' || strlen($name) > 128 || strlen($description) > 512) {
            throw new InvalidArgumentException('Notification channels need a safe id, a name up to 128 bytes and a description up to 512 bytes.');
        }
        $this->channelId = $id;
        $this->channelName = $name;
        $channel = array_filter(['description' => $description, 'vibrate' => $vibrate, 'lights' => $lights], static fn (mixed $value): bool => $value !== '' && $value !== false);
        if ($channel === []) {
            unset($this->style['channel']);
        } else {
            $this->style['channel'] = $channel;
        }

        return $this;
    }

    /**
     * Android accent color (#RRGGBB) of the small icon, the actions and the
     * channel lights. Ignored on iOS, where the system draws the app icon.
     */
    public function color(string $hex): self
    {
        if (preg_match('/^#[0-9A-Fa-f]{6}$/D', $hex) !== 1) {
            throw new InvalidArgumentException('Notification colors must be #RRGGBB.');
        }
        $this->style['color'] = strtoupper($hex);

        return $this;
    }

    /**
     * Android large icon (an HTTPS or private-file image template, e.g. the
     * sender avatar), drawn as a circle. Missing or failing images are skipped.
     * Ignored on iOS: only communication notifications (the conversation
     * option) show a sender image there.
     */
    public function largeIcon(string $template): self
    {
        $this->style['largeIcon'] = self::template($template);

        return $this;
    }

    /**
     * Big picture of a notification() rule (HTTPS or private-file image
     * template, e.g. the post thumbnail): BigPictureStyle on Android (without
     * it the body expands as big text), an image attachment on iOS (thumbnail
     * in the banner, full image when expanded). PNG, JPEG, GIF or HEIC up to
     * 2 MiB; an image that fails to load is skipped, never the notification.
     */
    public function image(string $template): self
    {
        $this->style['image'] = self::template($template);

        return $this;
    }

    /**
     * Skip the notification while the app is in the foreground on a matching route.
     *
     * Pass a deep-link path pattern ('chat/{chat_id}', matched against the
     * route's deep link) or a route name with parameter templates:
     * suppressWhenRoute(AppRoute::Chat, ['chatId' => '{chat_id}']).
     *
     * @param array<string, string> $params
     */
    public function suppressWhenRoute(string|BackedEnum $route, array $params = []): self
    {
        $route = $route instanceof BackedEnum ? (string) $route->value : $route;
        if ($route === '' || strlen($route) > 1_024) {
            throw new InvalidArgumentException('Suppressed routes must contain between 1 and 1024 bytes.');
        }
        if ($params === [] && str_contains($route, '/')) {
            $this->suppress[] = ['path' => self::template($route)];
        } else {
            $this->suppress[] = [
                'route' => $route,
                'params' => (object) array_map(static fn (mixed $value): string => self::template((string) $value), $params),
            ];
        }
        PushRendering::trackRoutes();

        return $this;
    }

    /**
     * Skip the notification whenever the app is in the foreground, e.g.
     * social activity the open app already shows. Rules without it still
     * notify in the foreground unless suppressWhenRoute() matches.
     *
     * Narrow it with `$where` (data field => value, all must match) and
     * `$blank` (data fields that must all be missing or empty), e.g.
     * suppressInForeground(blank: ['user_id', 'recipient_user_id']) skips
     * foreground pushes addressed to nobody, as the RN app did. Each call adds
     * one condition set; any matching set suppresses.
     *
     * @param array<string, string> $where
     * @param list<string> $blank
     */
    public function suppressInForeground(array $where = [], array $blank = []): self
    {
        foreach ([...array_keys($where), ...$blank] as $field) {
            if (!\is_string($field) || preg_match('/^[A-Za-z0-9_.-]{1,64}$/D', $field) !== 1) {
                throw new InvalidArgumentException('Foreground suppression conditions need simple data keys.');
            }
        }
        if (count($where) > 8 || count($blank) > 8) {
            throw new InvalidArgumentException('Foreground suppression supports at most 8 conditions of each kind.');
        }
        $entry = ['foreground' => true];
        if ($where !== []) {
            $entry['where'] = array_map('strval', $where);
        }
        if ($blank !== []) {
            $entry['blank'] = array_values(array_unique($blank));
        }
        if (!in_array($entry, $this->suppress, true)) {
            $this->suppress[] = $entry;
        }

        return $this;
    }

    /**
     * Persists the rule natively. Call it at every boot; registering again replaces it.
     *
     * @param null|Closure(): void $callback
     * @param null|Closure(string): void $failure Receives the reason, e.g. unsupported platform.
     */
    public function register(?Closure $callback = null, ?Closure $failure = null): int
    {
        return NativeModules::call(
            'notifications',
            'registerPushRendering',
            ['rule' => json_encode($this->toArray(), JSON_THROW_ON_ERROR | JSON_UNESCAPED_SLASHES | JSON_UNESCAPED_UNICODE)],
            static function ($result) use ($callback, $failure): void {
                if ($result->status === ModuleResultStatus::Failure) {
                    if ($failure !== null) {
                        $failure($result->payload);

                        return;
                    }
                    throw new RuntimeException($result->payload);
                }
                $callback?->__invoke();
            },
        );
    }

    /** @return array<string, mixed> @internal */
    public function toArray(): array
    {
        if ($this->kind === null) {
            throw new LogicException('Choose conversation(), notification() or dismissConversation() before registering.');
        }
        if ($this->kind === self::CONVERSATION && $this->message === []) {
            throw new LogicException('Conversation rules need message(sender: ...).');
        }

        return [
            'type' => $this->type,
            'field' => $this->field,
            'kind' => $this->kind,
            'conversation' => (object) $this->conversation,
            'message' => (object) $this->message,
            'self' => $this->self,
            'title' => $this->title,
            'body' => $this->body,
            'deepLink' => $this->deepLink,
            'reply' => $this->reply,
            'markRead' => $this->markRead,
            'importance' => $this->importance->value,
            'channelId' => $this->channelId,
            'channelName' => $this->channelName,
            'suppress' => $this->suppress,
            'where' => (object) $this->where,
            'requires' => $this->requires,
            'replyFailures' => $this->replyFailures?->toArray(),
            'actions' => $this->actions,
            'category' => $this->category,
            'style' => (object) $this->style,
            'alertOnce' => $this->alertOnce,
            'key' => $this->key,
            'subText' => $this->subText,
            ...($this->delivered === null ? [] : ['delivered' => $this->delivered]),
        ];
    }

    private function kind(int $kind): void
    {
        if ($this->kind !== null && $this->kind !== $kind) {
            throw new LogicException('A push rendering rule has exactly one presentation.');
        }
        $this->kind = $kind;
    }

    private static function template(string $value): string
    {
        if (strlen($value) > 16_384) {
            throw new InvalidArgumentException('Push rendering templates cannot exceed 16 KiB.');
        }

        return $value;
    }

    private static function label(string $label): string
    {
        if (trim($label) === '' || strlen($label) > 64) {
            throw new InvalidArgumentException('Notification action labels must contain between 1 and 64 bytes.');
        }

        return $label;
    }
}
