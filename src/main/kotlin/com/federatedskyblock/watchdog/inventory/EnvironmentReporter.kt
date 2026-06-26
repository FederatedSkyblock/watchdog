package com.federatedskyblock.watchdog.inventory

import com.federatedskyblock.watchdog.CentralConfig
import com.federatedskyblock.watchdog.Watchdog
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import kotlinx.coroutines.runBlocking
import org.bukkit.scheduler.BukkitTask
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Buffers player-less world changes (a crop growing, leaves decaying, …) and ships them to central's
 * `POST /block/environment` in batches, then applies central's per-transition verdict back in-world.
 *
 * The same shape as [InventoryReporter], and **island-authenticated** for the same reason: no player
 * causes these, so the credential is the island token (not a session token). Central validates each
 * transition against its own map, records the accepted ones, and mints any drops into the ground pool;
 * this reporter then runs the transition's main-thread callback — [PendingTransition.onAccept] (apply
 * the block change, spawn the minted drops) or [PendingTransition.onReject] (revert) — so the *world*
 * change and the *ledger* change are decided by the same authority.
 *
 * Best-effort: if central is unreachable the batch is dropped and **no** callback runs (the world is
 * left exactly as the event left it — vanilla's outcome). Reporting failures never stall the server.
 */
class EnvironmentReporter(private val plugin: Watchdog, private val prober: EnvironmentProber) {

    private val queue = ConcurrentLinkedQueue<PendingTransition>()
    private val gson = Gson()
    private var task: BukkitTask? = null

    private val logEvents: Boolean get() = plugin.config.getBoolean("inventory.log-events", true)

    /** Queues an observed transition for the next flush. Called on the main thread from the tracker. */
    fun enqueue(transition: PendingTransition) {
        queue.add(transition)
    }

    /** Starts the periodic async flush loop (shares the inventory flush interval). */
    fun start() {
        val periodTicks = (plugin.config.getLong("inventory.flush-seconds", 2L).coerceAtLeast(1L)) * 20L
        task = plugin.server.scheduler.runTaskTimerAsynchronously(
            plugin,
            Runnable { flush() },
            periodTicks,
            periodTicks,
        )
        plugin.logger.info("[env] environment reporter started (flushing every ${periodTicks / 20}s)")
    }

    /** Cancels the loop and flushes anything still queued. */
    fun stop() {
        task?.cancel()
        task = null
        flush()
    }

    /** Drains the queue and posts it as one batch, applying central's outcomes back on the main thread. */
    private fun flush() {
        val pending = drain()
        if (pending.isEmpty()) return

        val baseUrl = CentralConfig.baseUrl(plugin)
        val token = CentralConfig.token(plugin)
        if (baseUrl == null || token == null) {
            plugin.logger.warning("[env] dropping ${pending.size} transition(s): central base-url/token not configured")
            return
        }

        // The probe token anchors elapsed-time calculations in central; without it the batch is
        // rejected 401. If the prober hasn't landed its first fetch yet (brief window at startup),
        // drop the batch rather than sending an invalid request.
        val probeToken = prober.token
        if (probeToken == null) {
            plugin.logger.warning("[env] dropping ${pending.size} transition(s): no probe token yet (still warming up)")
            return
        }

        val url = "$baseUrl/block/environment"
        val body = gson.toJson(EnvironmentRequest(probeToken, pending.map { it.toWire() }))
        if (logEvents) {
            plugin.logger.info("[env] POST ${pending.size} transition(s) -> $url")
            pending.forEach { plugin.logger.info("[env]   ${it.render()}") }
        }

        try {
            val (status, responseBody) = runBlocking {
                val response: HttpResponse = plugin.http.post(url) {
                    header(HttpHeaders.Authorization, "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }
                response.status.value to response.bodyAsText()
            }
            when {
                status in 200..299 -> applyOutcomes(pending, parseOutcomes(responseBody))
                status == 401 -> plugin.logger.warning(
                    "[env] central rejected batch 401 (probe token expired or invalid); dropping ${pending.size} transition(s)",
                )
                else -> plugin.logger.warning(
                    "[env] central rejected the batch (HTTP $status); leaving the world as-is",
                )
            }
        } catch (e: Exception) {
            plugin.logger.warning("[env] failed to send ${pending.size} transition(s) (${e.message}); dropping batch")
        }
    }

    /** Schedules each transition's accept/reject callback on the main thread, aligned by index with the
     *  outcomes. A missing/short outcome list (a garbled reply) leaves that transition untouched. */
    private fun applyOutcomes(pending: List<PendingTransition>, outcomes: List<Outcome>) {
        plugin.server.scheduler.runTask(plugin, Runnable {
            for ((i, transition) in pending.withIndex()) {
                val outcome = outcomes.getOrNull(i) ?: continue
                if (outcome.accepted) {
                    transition.onAccept(outcome.drops)
                } else {
                    if (logEvents) {
                        val why = outcome.reason?.let { " ($it)" } ?: ""
                        plugin.logger.info("[env] reverting rejected ${transition.cause} at ${transition.x},${transition.y},${transition.z}$why")
                    }
                    transition.onReject()
                }
            }
        })
    }

    private fun parseOutcomes(body: String): List<Outcome> =
        runCatching { gson.fromJson(body, EnvironmentResponse::class.java)?.outcomes }
            .getOrNull()
            .orEmpty()

    private fun drain(): List<PendingTransition> {
        val out = ArrayList<PendingTransition>()
        while (true) out.add(queue.poll() ?: break)
        return out
    }

    // --- wire shapes (mirror central's JSON) ---------------------------------

    private data class EnvironmentRequest(
        @SerializedName("probe_token") val probeToken: String,
        val transitions: List<TransitionWire>,
    )

    data class TransitionWire(
        val cause: String,
        val world: String,
        val x: Int,
        val y: Int,
        val z: Int,
        @SerializedName("to_block_data") val toBlockData: String?,
        /** Multi-block result (a tree's produced logs/leaves); empty for single-block causes. */
        val blocks: List<ProducedBlockWire> = emptyList(),
    )

    data class ProducedBlockWire(
        val x: Int,
        val y: Int,
        val z: Int,
        @SerializedName("block_data") val blockData: String,
    )

    private data class EnvironmentResponse(val outcomes: List<Outcome>?)

    data class Outcome(
        val accepted: Boolean = false,
        val drops: List<Drop> = emptyList(),
        val reason: String? = null,
    )

    data class Drop(val id: String = "", val count: Int = 0)
}
