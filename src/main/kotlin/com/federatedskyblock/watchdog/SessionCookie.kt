package com.federatedskyblock.watchdog

import org.bukkit.NamespacedKey

/**
 * The transfer cookie the lobby stashes a player's island-session token under before transferring
 * them here. Minecraft carries cookies across a server transfer (1.20.5+), so we read this same key
 * back when the player joins.
 *
 * The namespace/key pair MUST stay identical to the lobby's copy or the cookie won't be found.
 */
object SessionCookie {
    val KEY: NamespacedKey = NamespacedKey("federatedskyblock", "session")
}
