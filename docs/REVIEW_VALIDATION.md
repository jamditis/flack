# Parked checks for the review fixes

Track this run in [#88](https://github.com/jamditis/flack/issues/88). The related fixes are account recovery [#85](https://github.com/jamditis/flack/issues/85), baseline notifications [#86](https://github.com/jamditis/flack/issues/86), and Slack permissions [#87](https://github.com/jamditis/flack/issues/87).

This is a test worksheet. No case below has a recorded pass. Use the [device test record](DEVICE_TEST_RECORD.md) for completed observations and the [full test plan](TEST_PLAN.md) for the release criteria. A unit test, an emulator result or a successful local notification post does not prove what the car displays or says.

## Prepare the run

Park the car. Use test workspaces, invented people and message text, and a consenting second tester. Keep ordinary work conversations out of the test. Start with quiet phone copies off; repeat the relevant cases with quiet copies on and the phone locked.

Record the following for each target phone. Repeat the run for each connection mode that will be claimed as supported.

| Field | Recorded value |
| --- | --- |
| Date and tester | Pending |
| Flack version and commit | Pending |
| Phone model, Android, One UI and security patch | Pending |
| Slack and Android Auto versions | Pending |
| Assistant and version | Pending |
| Head-unit model and software | Pending |
| Wired or wireless connection | Pending |
| Phone lock state and quiet-copy setting | Pending |
| Notification access, battery setting and Samsung sleep lists | Pending |

Use synthetic labels such as **Workspace A**, **DM Riley**, **DM Sam** and **Thread A** in the public record. Record exact private identifiers only in local notes if needed. Do not attach raw notification dumps, tokens, real message text or unreviewed screenshots.

## Run the checks

Keep the original Slack-action route and the optional API route separate in the results. The API route supports eligible top-level one-to-one DMs; channels, group DMs and known thread notifications need a safe original Slack action or must remain read-only.

| Check | Steps | Pass condition | Result |
| --- | --- | --- | --- |
| Readback and cancellation | Receive a new test DM, dictate a unique reply, then cancel after readback. Repeat and confirm a different reply. Exercise each available reply route separately. | Cancel creates no Slack message. Confirmation creates exactly one message in the intended DM. Record the car's wording. | Not run |
| Competing destinations | Receive messages in DM Riley and DM Sam, then reply in reverse arrival order. Repeat with matching display names in two workspaces and with two native threads. | Each confirmed reply reaches only its selected destination, or the route is explicitly unavailable. | Not run |
| Source update during dictation | Begin a reply, then have the other tester update or remove its source notification before confirmation. | The old interaction cannot use a newer destination or token. A refused reply gets clear feedback and sends nothing. | Not run |
| Existing-message baseline | Leave a test message in the shade before connecting or resuming Flack. Observe a same-message metadata/history update, then receive a distinct new message. If Slack does not produce the required metadata update, mark that part not exercised. | The old message creates no new car alert. The distinct incoming message alerts. A summary and child do not duplicate it. | Not run |
| Revoked sign-in | In an isolated test workspace, revoke Flack's authorization. Try an eligible API reply, inspect the phone status, then sign in again and receive a new message. | No reply is posted with revoked credentials. The phone requests sign-in, the car explains the failure, and a new sign-in restores the eligible route. | Not run |
| Refresh and restart | Use an expiring test sign-in and exercise a reply around a normal refresh. Restart Flack after refresh and receive a new message. Controlled interruptions during cleanup belong in automated tests or a private debug run; do not expose tokens to time them. | Saved credentials still work after restart. Any failed or uncertain cleanup is reported honestly. Record whether refresh was actually exercised. | Not run |
| Reduced Slack consent | Follow the rollout in [Slack app setup](SLACK_APP_SETUP.md). After updating the live app's scopes, authorize it in a fresh test workspace and verify a main-DM API reply. Test an existing broader sign-in separately. | New authorization asks for the message-posting permission only. The current route works, and older grants remain usable. This does not prove old permissions were revoked. | Not run |
| Network loss | Try an API reply with data and Wi-Fi off. Separately interrupt connectivity after a request may have begun. Check Slack after reconnecting. | A definite pre-send failure says not sent. An uncertain attempt is not retried or described as confirmed. Record message count and the car's feedback. | Not run |
| Listener/process interruption | During a test reply, disconnect the car or stop the app process in a controlled private test. Reopen Flack and receive a new message. | Old actions cannot send again. No automatic retry occurs. Record any missing or misleading result feedback as a failure requiring investigation. | Not run |
| Locked phone and quiet copies | Repeat readback, cancel, confirmation and a refused reply with the phone locked and with each quiet-copy setting. | Record display, sound and readout separately. An unread or unheard failure notice does not pass because it exists in the phone shade. | Not run |
| Speech formatting | Send synthetic mentions, links, quoted text, code punctuation and custom emoji. Compare the phone notification with what the car reads. | Meaning is preserved. Record each awkward form and its actual readout before proposing a text transformation. | Not run |

## Record the outcome

For every exercised case, add a dated entry to DEVICE_TEST_RECORD.md with the environment above and these fields:

| Field | Value |
| --- | --- |
| Check and reply route | Pending |
| Pass, fail, inconclusive or not run | Pending |
| Expected and observed destination, using synthetic labels | Pending |
| Number of messages actually posted | Pending |
| Readback, cancel and confirmation behavior | Pending |
| Car display, sound and spoken feedback | Pending |
| Phone status and content-free report categories | Pending |
| Follow-up issue for a failure | Pending |

Keep **Handed to Slack** separate from **Posted to Slack (Slack confirmed)**. Check the actual destination and message count in the synthetic Slack conversation. An Android callback or a disappearing notification is not delivery evidence.

Any wrong destination, duplicate dispatch, cancel-that-sends, sensitive diagnostic output or false success after a known refusal blocks the pilot. Leave unexercised cases open in #88. Only record a pass after observing it on the stated phone and head unit.
