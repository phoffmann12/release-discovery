# ADR-0016: Blocked artists leave the Match list

## Status
Accepted (2026-12-22). Extends ADR-0011 (Overrides).

## Context
A Block override is applied at match time (ADR-0011), so a new match can't come
from a blocked artist. Everything matched *before* the block stayed in the Match
list, though. The user blocked Broilers and Unheilig in the app, and their five
concerts were still listed the next day. Blocking from a match card's menu looked
like it did nothing.

## Decision
The Match list (and its city counts) leaves out a match when a Block override has
taken it away: at least one of its artists is blocked, **and** none of its other
artists still matches, i.e. is in the Taste set or the Similar set without being
blocked itself.

This is computed when the list is read (`rd_blocked` in `api.py`), from the current
overrides and the cached sets. Nothing is deleted or rewritten. Lifting the block
brings the matches back at once.

## Consequences
- A concert with a blocked support act stays when its headliner (or any other act)
  still matches. That is the same rule that decides whether a new show matches.
- `GET /api/matches?since=` (the notification poll) is not filtered: it only ever
  returns new announcements, and a blocked artist produces none.
- The cached Taste and Similar sets are read on every Match-list request. At a few
  thousand names this costs a few milliseconds.

## Alternatives considered
- **Delete the items on block:** unblocking couldn't restore them, and they would
  be notified again as new.
- **Hide only matches whose first artist is blocked:** simpler, but it would hide a
  show by a band the user likes just because a blocked band headlines it.
