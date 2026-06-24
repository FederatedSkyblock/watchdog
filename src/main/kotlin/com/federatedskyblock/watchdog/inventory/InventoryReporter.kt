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
 * Buffers captured [Transfer]s and ships them to central's `POST /inventory/transfers` in batches.
 *
 * Events fire on the main thread and only [enqueue] (cheap, thread-safe). A repeating **async** task
 * drains the queue and performs the blocking HTTP call off the main thread. Reporting is
 * best-effort: if central is unreachable the batch is logged and dropped (the future reconcile pass
 * is the backstop), so a flaky central never stalls or crashes the island server.
 */
class InventoryReporter(private val plugin: Watchdog) {

    private val transferQueue = ConcurrentLinkedQueue<Transfer>()
    private val removalQueue = ConcurrentLinkedQueue<Removal>()
    private val gson = Gson()
    private val rollback = Rollback(plugin)
    private var task: BukkitTask? = null

    private val logEvents: Boolean get() = plugin.config.getBoolean("inventory.log-events", true)

    /** Queues a captured movement for the next flush. */
    fun enqueue(transfer: Transfer) {
        transferQueue.add(transfer)
    }

    /** Queues a captured item destruction for the next flush. */
    fun enqueue(removal: Removal) {
        removalQueue.add(removal)
    }

    /** Starts the periodic async flush loop. */
    fun start() {
        val periodTicks = (plugin.config.getLong("inventory.flush-seconds", 2L).coerceAtLeast(1L)) * 20L
        task = plugin.server.scheduler.runTaskTimerAsynchronously(
            plugin,
            Runnable { flush() },
            periodTicks,
            periodTicks,
        )
        plugin.logger.info("[inv] inventory reporter started (flushing every ${periodTicks / 20}s)")
    }

    /** Cancels the loop and flushes anything still queued (called from plugin disable). */
    fun stop() {
        task?.cancel()
        task = null
        flush()
    }

    /** Drains both queues and posts them as one batch. Safe to call when empty (no-op). */
    private fun flush() {
        val transfers = drain(transferQueue)
        val removals = drain(removalQueue)
        if (transfers.isEmpty() && removals.isEmpty()) return

        val baseUrl = CentralConfig.baseUrl(plugin)
        val token = CentralConfig.token(plugin)
        if (baseUrl == null || token == null) {
            plugin.logger.warning(
                "[inv] dropping ${transfers.size} transfer(s) + ${removals.size} removal(s): central base-url/token not configured",
            )
            return
        }

        val url = "$baseUrl/inventory/transfers"
        val body = gson.toJson(WireBatch(transfers.map { it.toWire() }, removals.map { it.toWire() }))

        if (logEvents) {
            plugin.logger.info("[inv] POST ${transfers.size} transfer(s) + ${removals.size} removal(s) -> $url")
            transfers.forEach { plugin.logger.info("[inv]   ${it.render()}") }
            removals.forEach { plugin.logger.info("[inv]   ${it.render()}") }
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
            if (status in 200..299) {
                // Central applied the accepted movements and tells us which (if any) it rejected —
                // those items weren't actually tracked, so we destroy them in-world and warn the player.
                val rejected = parseRejected(responseBody)
                if (rejected.isNotEmpty()) {
                    plugin.logger.warning("[inv] central rejected ${rejected.size} transfer(s) (untracked); rolling back: $rejected")
                    rollback.applyRejections(transfers, rejected)
                }
                if (logEvents) {
                    plugin.logger.info("[inv] central accepted ${transfers.size - rejected.size} transfer(s) + ${removals.size} removal(s) (HTTP $status, ${rejected.size} rejected)")
                }
            } else {
                plugin.logger.warning("[inv] central rejected the batch (HTTP $status): $body")
            }
        } catch (e: Exception) {
            plugin.logger.warning(
                "[inv] failed to send ${transfers.size} transfer(s) + ${removals.size} removal(s) to central (${e.message}); dropping batch",
            )
        }
    }

    private fun <T> drain(queue: ConcurrentLinkedQueue<T>): List<T> {
        val out = ArrayList<T>()
        while (true) {
            out.add(queue.poll() ?: break)
        }
        return out
    }

    /** Parses central's `{ "rejected": [{index, amount}, …] }` reply into rejections (empty on a
     *  missing/garbled body — a rollback is never worth crashing the flush over). */
    private fun parseRejected(body: String): List<Rejection> =
        runCatching { gson.fromJson(body, TransfersResponse::class.java)?.rejected }
            .getOrNull()
            .orEmpty()

    /** Central's response to `POST /inventory/transfers`: the transfers it rejected (by position in
     *  the batch we sent) and how much of each to destroy. */
    private data class TransfersResponse(@SerializedName("rejected") val rejected: List<Rejection>?)
}
