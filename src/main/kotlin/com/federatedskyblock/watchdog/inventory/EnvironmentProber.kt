package com.federatedskyblock.watchdog.inventory

import com.federatedskyblock.watchdog.CentralConfig
import com.federatedskyblock.watchdog.Watchdog
import com.google.gson.Gson
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.runBlocking
import org.bukkit.scheduler.BukkitTask
import java.util.concurrent.atomic.AtomicReference

/**
 * Fetches a fresh **temporal probe token** from central every game second (20 ticks) and exposes
 * the latest one via [token].
 *
 * Central's `POST /block/environment` requires a probe token in every batch. The token's `iat`
 * (central's wall-clock second at issue time, HMAC-signed) is the elapsed-time anchor for
 * transition validation rules — so the island cannot inflate growth intervals by batching events
 * and delaying their submission to central. See `GET /block/environment/probe` in central.
 *
 * A side effect: the **call rate** is itself a TPS signal. At 20 TPS this fires once per real
 * second; at 6× TPS it fires six times per real second. Central counts and rejects at > 1.5×
 * normal rate (`429`), detecting tick-rate acceleration regardless of batch content.
 */
class EnvironmentProber(private val plugin: Watchdog) {

    private val latest = AtomicReference<String?>(null)
    private val gson = Gson()
    private var task: BukkitTask? = null

    /** The most recent probe token from central, or `null` if the first fetch hasn't landed yet. */
    val token: String? get() = latest.get()

    /** Starts the 20-tick repeating probe fetch. */
    fun start() {
        task = plugin.server.scheduler.runTaskTimerAsynchronously(
            plugin,
            Runnable { fetchOnce() },
            20L,
            20L,
        )
        plugin.logger.info("[env] probe fetcher started (every 20 ticks)")
    }

    /** Cancels the probe fetch loop. */
    fun stop() {
        task?.cancel()
        task = null
    }

    private fun fetchOnce() {
        val baseUrl = CentralConfig.baseUrl(plugin) ?: return
        val islandToken = CentralConfig.token(plugin) ?: return
        try {
            val (status, body) = runBlocking {
                val response: HttpResponse = plugin.http.get("$baseUrl/block/environment/probe") {
                    header(HttpHeaders.Authorization, "Bearer $islandToken")
                }
                response.status.value to response.bodyAsText()
            }
            when (status) {
                200 -> {
                    val parsed = gson.fromJson(body, ProbeResponse::class.java)
                    if (parsed?.token != null) latest.set(parsed.token)
                }
                429 -> plugin.logger.warning(
                    "[env] central rejected probe (429) — probe call rate too high; possible tick-rate acceleration",
                )
                else -> plugin.logger.warning("[env] probe fetch failed (HTTP $status)")
            }
        } catch (e: Exception) {
            plugin.logger.warning("[env] probe fetch error: ${e.message}")
        }
    }

    private data class ProbeResponse(val token: String? = null)
}
