<picture>
  <source media="(prefers-color-scheme: dark)" srcset="brand/readme-banner.svg">
  <img src="brand/readme-banner-light.svg" alt="Flack. Your messages, riding shotgun. Independent app, not affiliated with Slack." width="800">
</picture>

[![CI](https://github.com/jamditis/flack/actions/workflows/ci.yml/badge.svg)](https://github.com/jamditis/flack/actions/workflows/ci.yml)
[![Latest release](https://img.shields.io/github/v/release/jamditis/flack?label=release)](https://github.com/jamditis/flack/releases/latest)
[![License: Apache-2.0](https://img.shields.io/badge/license-Apache--2.0-blue)](LICENSE)

Flack copies new Slack messages into the format Android Auto reads aloud: DMs, group DMs, public and private channels, and thread replies. When a notification provides one safe reply action, you can dictate and confirm a reply. Flack hands your words to that original Slack action, once. With optional Slack sign-in, eligible one-to-one DM notifications without a reply action can receive a reply in the main DM. [Slack sign-in](docs/SLACK_SIGN_IN.md)

**Status:** experimental support for these notification types, with synthetic routing tests. Real Slack and car behavior, including readout without a reply action, still need device tests. See the [device test record](docs/DEVICE_TEST_RECORD.md).

## Download

On your Android phone, open **[flack.apk](https://github.com/jamditis/flack/releases/latest/download/flack.apk)**. This link always gets the newest release. Then follow the [install steps](docs/INSTALL.md), or use the [download page](https://jamditis.github.io/flack/).

Flack is not on Google Play. You install it yourself, and you turn on Android Auto's "Unknown sources" developer setting so it shows Flack's messages.

<p>
  <img src="docs/screenshots/setup-dark.png" alt="Flack setup screen in dark mode, with five setup steps" width="260">
  <img src="docs/screenshots/setup-light.png" alt="Flack setup screen in light mode, with five setup steps" width="260">
</p>

## How it works

1. Flack reads notifications from the official Slack app only. It ignores every other app before reading anything.
2. While Android Auto is connected, it posts a readable copy of each eligible text notification. A child can take over a matching group summary quietly. A summary with its own readable message can still forward. [Notification filtering](docs/NOTIFICATION_FILTER.md)
3. When you confirm a reply in the car, Flack checks a one-time token and passes your text to Slack's reply action. Slack sends the message.

If Flack cannot tell where a reply would go, it keeps a read-only phone copy.
Android Auto requires both reply and mark-as-read actions, so it may hide these
read-only copies. For every conversation type, Flack uses the phone notification's
single free-form action with the REPLY semantic action. When Slack leaves that
semantic unset, Flack accepts an exact "Reply" label only when it is the sole
text action and the notification carries no known thread signal. When Slack
offers both "Reply" and "Reply in thread" with no reply semantic, Flack uses
"Reply" in a one-to-one DM and "Reply in thread" everywhere else, so a reply
never lands in a channel by mistake. Slack's default-true UI hint
does not block this plain reply when its PendingIntent starts no activity.
Flack checks the original action's creator, mutability and actual intent kind
before offering a reply. Ambiguous reply choices,
unknown conversation shape, missing group context, or a shared source action
disable replying. Flack never chooses a destination from a sender or channel
name. The [capability table](docs/ROADMAP.md#notification-capabilities) records
the rules and evidence limits.

When a car copy cannot be posted, the phone status names the failure. The test
report keeps the last 20 posting outcomes, including notification permission
state, channel importance, channel-group blocks and exception class names.
It retains no exception messages or notification content.

After a Slack, Android Auto or Android build change, Flack asks you to recheck
setup and notes the first notification shapes. After three new attempts with no
copies, or three evaluated copies with no reply offers, the phone names the
problem and points to **Copy test report**. Check display and readout in the car.

Flack follows your Slack mobile notification settings. Whatever Slack notifies
you about on your phone can reach the car. For channel messages, Slack must be
set to notify you about mentions or All new messages.

The status screen's **Silence Flack copies on the phone** switch is off by default
so the car can alert. Turning it on silences phone sound, vibration and pop-ups
and keeps Flack's reply button off the phone copy. The copy itself stays. Android
Auto reads the posted phone notification, so the shade shows Flack's copy next
to Slack's own notification, and the copy can have a status bar icon. Both modes use high-importance channels. If the car misses quiet copies
or alerts, turn the switch off and receive a new Slack message. Changing the
switch clears current copies and their reply tokens. Upgrading keeps a saved
switch choice.

## Privacy

- Slack sign-in is optional. Without it, Flack makes no network requests, and the Slack app does the sending.
- If you sign in, Flack talks only to Slack, over HTTPS. Its Slack token is encrypted with an Android Keystore key and is never logged or shown. Sign out deletes it and asks Slack to end the sign-in. See [Slack sign-in](docs/SLACK_SIGN_IN.md).
- New sign-ins request only `chat:write` to post replies as you. Earlier authorizations can retain unused search and user-directory permissions. Updating Flack does not remove those grants; see [Slack app setup](docs/SLACK_APP_SETUP.md#update-an-existing-slack-app).
- Message text stays in memory and is never saved, backed up or logged.
- Flack asks for two permissions: posting notifications, and internet for Slack sign-in. CI fails any build that asks for more.

The full [privacy page](https://jamditis.github.io/flack/privacy.html) covers what Flack reads, keeps and sends.

## Supported phones

The intended test phones are a Samsung Galaxy S24 Ultra and a Samsung Galaxy S21. One car reply through the API is confirmed on the S24 Ultra; native handoff and the full safety matrix remain unverified. Results and exact versions are in the [device test record](docs/DEVICE_TEST_RECORD.md). Flack needs Android 12 or later.

## Documentation

- [Install and test steps](docs/INSTALL.md)
- [Specification](SPEC.md) and [project rules](AGENTS.md)
- [Test plan](docs/TEST_PLAN.md) and [device test record](docs/DEVICE_TEST_RECORD.md)
- [Roadmap](docs/ROADMAP.md)
- [Brand guide](docs/BRAND.md), [design rules](docs/DESIGN_RULES.md) and [writing rules](docs/WRITING_RULES.md)
- [Releasing](docs/RELEASING.md) and [changelog](CHANGELOG.md)
- [Contributing](CONTRIBUTING.md) and [security policy](SECURITY.md)

## Build

```bash
./gradlew testDebugUnitTest lintDebug assembleDebug
```

Needs JDK 21 and the Android SDK. See [CONTRIBUTING.md](CONTRIBUTING.md) for the full checks.

## License

Apache-2.0 for original work. See [LICENSE](LICENSE) and [NOTICE](NOTICE). The Manrope font in `site/fonts/` is under the SIL Open Font License.

Flack is an independent project. It is not made by, affiliated with or endorsed by Slack, Google or Samsung.
