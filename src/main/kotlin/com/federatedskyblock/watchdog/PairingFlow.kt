package com.federatedskyblock.watchdog

import com.google.gson.JsonParser
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.coroutines.coroutineContext

/**
 * Drives the interactive pairing of an unpaired island server, as a coroutine.
 *
 * Launched from [Watchdog.onEnable] when no token is configured. It is fault-tolerant: if central
 * isn't reachable yet (it may still be starting), it keeps retrying once a second until it can open
 * a pairing request. Then, once a second, it (1) prints the pairing code to the console so the
 * operator can't miss it, and (2) polls central for the result. The poll is authenticated with the
 * short-lived pairing-session token from `/pair/init`, so only this server — not anyone who happens
 * to see the code — can collect the resulting island token.
 *
 * It runs until paired: a player runs `/pair <code>` in the lobby, we save the island token, and
 * announce success in the console, then return. If the 5-minute pairing window lapses first, a fresh
 * code is issued automatically and prompting continues.
 *
 * This is driven (blocking) from [Watchdog.onLoad], before any world loads, so once it returns the
 * caller can deploy the island in the same pre-world window — no server restart required.
 */
class PairingFlow(private val plugin: Watchdog) {

    suspend fun run() {
        val baseUrl = CentralConfig.baseUrl(plugin)
        if (baseUrl == null) {
            plugin.logger.warning("FederatedSkyblock: no central base-url configured; cannot pair this server.")
            return
        }

        var session: Session? = null
        var deadline = 0L

        while (coroutineContext.isActive) {
            // Ensure we hold a live pairing session, (re)opening it if missing or expired. While
            // central is unreachable this just keeps retrying every second.
            if (session == null || System.currentTimeMillis() >= deadline) {
                if (session != null) {
                    plugin.logger.info("FederatedSkyblock: pairing code expired; issuing a new one…")
                }
                session = openPairingRequest(baseUrl)
                if (session == null) {
                    plugin.logger.info("FederatedSkyblock: waiting for the central API to become reachable…")
                    delay(POLL_INTERVAL_MILLIS)
                    continue
                }
                deadline = System.currentTimeMillis() + PAIRING_WINDOW_MILLIS
            }

            plugin.logger.info("FederatedSkyblock: Use /pair ${session.code} in the lobby to pair this server with your account !")

            when (val outcome = poll(baseUrl, session.sessionToken)) {
                PollOutcome.Pending -> { /* keep waiting */ }
                PollOutcome.Expired -> session = null // force a fresh request next iteration
                is PollOutcome.Paired -> {
                    CentralConfig.saveToken(plugin, outcome.islandToken)
                    plugin.logger.info("FederatedSkyblock: Pairing complete! Downloading and loading your island from central…")
                    return
                }
            }

            delay(POLL_INTERVAL_MILLIS)
        }
    }

    /**
     * POSTs /island/pair/init, returning the new code and pairing-session token, or null if central
     * is unreachable or replies with an error. Connection failures are intentionally quiet (the
     * caller logs a single "waiting…" line per retry) so a down API doesn't spam the console.
     */
    private suspend fun openPairingRequest(baseUrl: String): Session? = try {
        val response = plugin.http.post("$baseUrl/island/pair/init") {
            contentType(ContentType.Application.Json)
            setBody("""{"port":${plugin.server.port}}""")
        }
        if (response.status.value != 200) {
            plugin.logger.warning("FederatedSkyblock: central returned HTTP ${response.status.value} opening a pairing request.")
            null
        } else {
            val json = JsonParser.parseString(response.bodyAsText()).asJsonObject
            Session(json.get("code").asString, json.get("session_token").asString)
        }
    } catch (e: Exception) {
        null
    }

    /** GETs /island/pair/poll with the session token. */
    private suspend fun poll(baseUrl: String, sessionToken: String): PollOutcome = try {
        val response = plugin.http.get("$baseUrl/island/pair/poll") {
            header(HttpHeaders.Authorization, "Bearer $sessionToken")
        }
        when (response.status.value) {
            200 -> PollOutcome.Paired(JsonParser.parseString(response.bodyAsText()).asJsonObject.get("token").asString)
            204 -> PollOutcome.Pending
            401, 404 -> PollOutcome.Expired
            else -> {
                plugin.logger.warning("FederatedSkyblock: central returned HTTP ${response.status.value} while polling.")
                PollOutcome.Pending
            }
        }
    } catch (e: Exception) {
        plugin.logger.warning("FederatedSkyblock: pairing poll failed (${e.message}); retrying…")
        PollOutcome.Pending
    }

    private data class Session(val code: String, val sessionToken: String)

    private sealed interface PollOutcome {
        data object Pending : PollOutcome
        data object Expired : PollOutcome
        data class Paired(val islandToken: String) : PollOutcome
    }

    private companion object {
        const val POLL_INTERVAL_MILLIS = 1_000L
        const val PAIRING_WINDOW_MILLIS = 5 * 60 * 1_000L
    }
}
