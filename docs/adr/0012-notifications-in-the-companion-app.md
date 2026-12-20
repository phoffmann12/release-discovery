# ADR-0012: The companion app notifies by polling; ntfy becomes optional

## Status
Accepted (2026-12-20). Amends ADR-0005 (ntfy is no longer mandatory) and ADR-0011
("the app does not receive notifications" no longer holds).

## Context
With the companion app installed (ADR-0011) the user had two apps for one service: the
app to look and steer, ntfy to be told. The wish was to be notified by the app itself.

A real push needs a push service. FCM would add Google services, a Firebase project and
a server-side sender to a single-user home service; UnifiedPush would keep ntfy in the
loop, which is the thing to get rid of. The service also lives on the home network
(ADR-0011), so a phone that is away cannot reach it whatever the mechanism.

## Decision
The app **polls**. A WorkManager job runs about every 15 minutes (Android's minimum
period) when the phone has a network, asks the service what it has announced since the
last poll, and posts one notification per Release/Concert; tapping it opens the same
link the ntfy push did.

- **The cursor is the service's.** `items.notified_at` records when a Notification went
  out; `GET /api/matches?since=<notified_at>` returns everything after it, oldest first.
  The app stores the last `notified_at` it has shown. Switching notifications on starts
  the cursor at the service's current time, so nothing old is replayed; silently seeded
  items have no `notified_at` and are never reported.
- **Nothing is lost while away.** A poll that cannot reach the service does nothing; the
  next one that can picks up from the cursor, so matches arrive late, not never.
- **Service problems are reported too** — a failing scan, an expired Spotify login —
  once per distinct problem, in their own low-importance channel. That is what ntfy
  carried besides matches.
- **ntfy is optional.** With `NTFY_TOPIC` unset, `notify()` reports success without
  sending, which marks the item announced for the app to pick up. The service needs one
  channel: `NTFY_TOPIC`, or `API_TOKEN` (the app), or both.

## Consequences
- Notifications are **late by design**: up to the poll period at home, longer when
  Android defers background work (Doze, battery saver), and until the phone is back on
  the home network or VPN when away. Fine for releases and concert announcements; ntfy
  can stay on alongside for anyone who wants them immediately and everywhere.
- Running both channels yields two notifications per match. The app's switch is off by
  default for that reason.
- With ntfy off, a service that cannot reach anything has no way to say so until the
  app polls — and none at all if the API itself is down. The app's poll stays silent
  when the service is unreachable (that is also what "not at home" looks like).
- One more dependency in the app (`androidx.work`) and the `POST_NOTIFICATIONS`
  permission, requested when the switch is turned on.
