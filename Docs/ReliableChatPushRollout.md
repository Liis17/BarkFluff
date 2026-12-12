# Reliable chat push rollout

`Messages:ReliablePushEnabled` is additive and defaults to false. When enabled, Messages marks `NewMessageEvent` with `PushDeliveryVersion=1`; Updates suppresses its legacy delayed push, while CloudMessaging persists the Rabbit event in Messages and dispatches per-recipient/device work from PostgreSQL. Existing `PushNotificationEvent` handling remains available for other push types and legacy events.

## Deployment order

1. Apply the additive migration `20261130164302_AddReliableChatPushPersistence` through the normal database release process.
2. Deploy the new Messages binary with `Messages:ReliablePushEnabled` absent or false to every replica. Confirm the internal `MessagesServerApi` reliable-push RPCs and dispatcher are available.
3. Deploy the new Updates binary to every replica so `PushDeliveryVersion>0` events do not schedule the legacy delayed push.
4. Deploy Users to every replica and verify that its internal `ClearFirebaseTokenIfMatches` RPC is available.
5. Deploy CloudMessaging to every replica. The fixed `reliable-chat-push-enqueue-handler` queue is durable, shared by competing consumers, and expires broker messages after 15 minutes. Verify the binding to `NewMessageEvent` and monitor the ready, unacknowledged, and error queue depths. A transient Messages outage triggers bounded attempts while the consumer holds the delivery.
6. Enable `Messages:ReliablePushEnabled=true`. Confirm marked events are persisted and the end-to-end metrics below advance. The dispatcher waits at least five seconds from the message’s local origin timestamp and stops attempting after the 15-minute absolute window. Firebase’s existing message TTL is preserved.

## Rollback order

1. Set `Messages:ReliablePushEnabled=false` on every Messages replica to stop creating new reliable-push events.
2. Keep Messages, Updates, and CloudMessaging versions running while the durable Rabbit queue is consumed and persisted work reaches terminal states. Inspect pending, retry, expiry, and error metrics. Do not remove the binding or roll back the Messages RPC/schema consumer while broker events or recipient rows still need processing.
3. Keep the compatible CloudMessaging binary for the legacy route so installed Web workers continue to receive account-scoped pushes. If retiring the consumer, remove the reliable queue binding after both queues have drained. Leave the additive database tables in place for routine flag rollback.

## Stand capture and metrics

Use an isolated stand with synchronized clocks, disposable test accounts, Firebase and Web VAPID configuration, an Android test device, and a browser with Web Push enabled. Capture message IDs, event IDs and UTC timestamps from the Messages outbox through Updates and CloudMessaging. A crash after Firebase accepts a request but before the result is persisted can cause another send on retry.

Send repeated messages with a foreground client subscribed to Updates. Capture the time Web or Android receives the stream event. Repeat with the receiving client in the background and record when the notification appears in the browser or Android notification list. Compute p50 and p95 per platform and scenario from the message's local origin time. Record the number of messages sent, accepted by Firebase, shown and missing separately. Use the browser debugger and Android debug logs on the stand to match receipt and display to their message IDs.

Correlate the event logs with `message_outbox_new_message_commit_to_rabbit_ms_p50/p95`, `updates_new_message_origin_to_stream_write_ms_p50/p95`, `reliable_chat_push_rabbit_to_messages_ms_p50/p95`, `reliable_chat_push_queue_wait_ms_p50/p95`, `reliable_chat_push_fcm_call_ms_p50/p95`, and `reliable_chat_push_origin_to_fcm_accepted_ms_p50/p95`. Also watch the pending outbox rows, recipient depth, retry, expiry, and suppression counters. Percentiles are bounded log-scale estimates exported as gauges.

Cover a read during the grace period, read or access changes before send, muted or disabled recipients, and token rotation. Use a controlled provider substitute for the 501-device audience, mixed failures, and a whole-call failure. Verify that legacy secret invitations still use the legacy route and that system events preserve their designated audience.
