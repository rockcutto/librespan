# MAM correction recovery

LibreSpan keeps a correction obligation when an admitted MUC MAM 2 correction
cannot be applied until its original arrives or the current revision's archive
order is known. The journal lives in SQLCipher. Account, room, MAM namespace and
archive UID identify the entry. Its evidence includes the full MUC sender,
replacement target, server delay, room SID if present, and the archived
Occupant ID and real bare JID when available. At least one of those last two
author proofs is required. Current presence for a nickname supplies no archived
author proof.

1. **Obligation.** Commit the evidence under the current recovery owner before
   attempting SCS publication. An unavailable SCS leaves the obligation pending
   and lets exact archive replay supply the body. An unsupported correction or
   missing author evidence fails the current page without creating a pending
   record. Missing author evidence reports `EDIT_AUTHOR_UNVERIFIED`. Before
   looking up an original, acknowledge a correction strictly below the
   confirmed retention or history-clear floor as a policy skip. Its UID
   still participates in page-boundary validation. A correction exactly on
   the floor follows normal admission.
2. **Checkpoint barrier.** Load obligations when a range starts and carry them
   through query replacement and restart. A previously seen UID missing from a
   valid replay leaves the range open. In the same SQLCipher transaction as a
   checkpoint advance or clear, compare the old recovery state and recheck
   for pending obligations in the retained window. Only the validated history
   clear and retention policy define that window. A time used merely to bound
   a MAM query cannot expire an obligation. The journal is read in pages of
   128 rows, including pending and settled entries and expired payload
   cleanup. The transactional checkpoint barrier covers every pending row.
3. **MAM replay.** Compare UID and the immutable archive and author evidence
   before treating the result as an existing correction. Then verify the
   original and its revision order. A manual retry can look for the missing
   dependency, sharing its request budget across ranges and directions.
   Lookup, readiness and application require at least one matching stable
   author field. A contradictory Occupant ID or real bare JID rules out the
   candidate even when another field matches. The original can use a
   different nickname. The correction's full sender JID still belongs to its
   exact replay identity. An original can use a verified MAM UID as archive
   identity when Room SID is absent and the existing MAM admission accepts
   the stanza. Confirmation of a stored revision requires its exact Room
   SID. Re-registration preserves a known SID when the new caller has no
   SID. A different SID must match the current durable, unconfirmed revision
   of the same original. A matching already settled event is acknowledged
   directly.
4. **SCS payload recovery.** Store an available body under the correction's
   dedicated UUID. The metadata row is hidden from the timeline and search.
   If the protected body survives a restart, reload and authenticate it
   before applying the correction through the ordinary protected edit path.
   An unfinished publication stays under the SCS publication journal. A
   bodyless obligation still needs replay unless durable evidence settles it.
5. **Settlement and retirement.** A durable application, verified duplicate,
   or superseded correction settles the obligation. An authenticated room
   moderation or author retraction settles it as withdrawn. A hidden event
   can authenticate an otherwise unassociated retraction using the stored SID
   and the existing MUC retraction policy. A stored Occupant ID must match.
   The policy permits the same full MUC JID in a non-anonymous room without
   Occupant ID support. The withdrawn marker prevents the same archived event
   from being reapplied.
   Retention expires entries strictly below the validated floor. It does not
   record an applied-edit receipt. Release SCS references before deleting the
   hidden row. An interrupted publication or retirement keeps the backing row
   hidden for a later cleanup attempt.

The recovery owner fences journal writes, payload publication and replay
with room membership, connection, privacy and retention checks. Staging,
dependency lookup and replay share the generation captured by that recovery.
A failed checkpoint write leaves the previous cursor authoritative.

## Reconnect gaps without a usable boundary

The reverse boundary search validates room identity and RSM without
publishing messages. After three unmatched pages, or a complete search
without an anchor, a checked marker write switches that gap to chronological
content recovery. The marker stores the number and time of lookup caps along
with the fallback floor. A restart resumes the forward checkpoint or starts
again at that floor, skipping the reverse search for the same scope.

On entry and restart the forward query uses the latest of the retention and
clear floors, a nonfuture anchor, a valid saved floor and a 7-day cutoff.
Archive UTC takes precedence. Without it, device time limits automatic work
only. The cutoff grants no retention or coverage proof. Older messages remain
eligible for manual paging under the existing retention policy.
The normal archive identity and persistence checks deduplicate
results. A stable final FIN and a durable checkpoint transaction are required
before clearing the gap. Diagnostics record degraded coverage because the
original cursor is still unverified.

Preview replay IDs and correction obligations are separate. The retry
action shows the count of durable corrections still waiting for originals.
The next recovery expires obligations outside the confirmed retention
window before evaluating its checkpoint barrier.
