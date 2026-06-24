package com.federatedskyblock.watchdog

/**
 * Resolves how to reach the central service. Both values come from `config.yml`, overridable at
 * runtime by environment variables (handy in Docker): `CENTRAL_BASE_URL` and `CENTRAL_TOKEN`.
 */
object CentralConfig {

    /** Base URL of the central API (no trailing slash), or null if not configured. */
    fun baseUrl(plugin: Watchdog): String? =
        (env("CENTRAL_BASE_URL") ?: plugin.config.getString("central.base-url"))
            ?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }

    /** The island token issued at pairing, or null if this server is not paired yet. */
    fun token(plugin: Watchdog): String? =
        (env("CENTRAL_TOKEN") ?: plugin.config.getString("central.token"))
            ?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * Reads an environment variable, treating a blank value as *absent* so it falls back to
     * `config.yml`. This matters in Docker: compose sets `CENTRAL_TOKEN: ""` by default, and a plain
     * `getenv` would return that empty string (non-null), shadowing the token saved to config.yml at
     * pairing and making the server look perpetually unpaired.
     */
    private fun env(name: String): String? = System.getenv(name)?.takeIf { it.isNotBlank() }

    /** Persists a freshly obtained island token to `config.yml`. */
    fun saveToken(plugin: Watchdog, token: String) {
        plugin.config.set("central.token", token)
        plugin.saveConfig()
    }
}
