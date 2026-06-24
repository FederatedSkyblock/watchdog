package com.federatedskyblock.watchdog.inventory

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Holds each online player's island-session JWT — the token the lobby stashed in their transfer
 * cookie, read on join (see `PlayerJoinListener`). The [InventoryTracker] attaches the acting
 * player's token to every transfer so central can verify *who* performed it.
 *
 * Thread-safe: populated/cleared from the main thread on join/quit, read from the same thread when
 * capturing events.
 */
class SessionRegistry {

    private val tokens = ConcurrentHashMap<UUID, String>()

    fun put(playerId: UUID, token: String) {
        tokens[playerId] = token
    }

    fun remove(playerId: UUID) {
        tokens.remove(playerId)
    }

    /** The session token for [playerId], or null if none was captured (e.g. cookie not yet read). */
    fun tokenFor(playerId: UUID): String? = tokens[playerId]
}
