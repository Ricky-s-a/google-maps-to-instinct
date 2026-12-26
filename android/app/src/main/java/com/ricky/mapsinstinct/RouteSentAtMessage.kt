package com.ricky.mapsinstinct

/**
 * Sent-time message for a route transfer (issue #64).
 *
 * Route chunks queued in the watch app mailbox while the app
 * is closed are delivered when it next opens, however old
 * they are; without a sent time the watch cannot tell a
 * route shared minutes ago from one shared yesterday, and
 * it used to auto-start recording for both. This message
 * carries the share time, bound to the transfer id, ahead of
 * the chunks (like the reroute key message). The watch
 * auto-starts recording only for a fresh sent time (30
 * minutes, 5 minutes of clock-skew allowance); a stale or
 * unknown sent time shows OLD ROUTE and waits for a manual
 * start from the route menu.
 *
 * Wire format: `[5, 1, transferId, sentAtEpochSec]`, exactly
 * four ints. Route chunks use versions 1-4 as their first
 * element and are always longer, and the reroute key message
 * is type 4, so this cannot be confused with either; an
 * older watch app rejects type 5 in its chunk version check
 * and route reception is unaffected.
 */
internal object RouteSentAtMessage {

    const val MESSAGE_TYPE = 5
    private const val SUBTYPE_SET = 1

    /**
     * The sent-time message for [transferId], or null when
     * the values cannot be trusted (the watch then treats
     * the route as unknown-age and does not auto-record).
     */
    fun encode(transferId: Int, sentAtEpochSec: Long): List<Int>? {
        if (transferId <= 0) return null
        if (sentAtEpochSec <= 0 || sentAtEpochSec > Int.MAX_VALUE) {
            return null
        }
        return listOf(
            MESSAGE_TYPE,
            SUBTYPE_SET,
            transferId,
            sentAtEpochSec.toInt(),
        )
    }
}
