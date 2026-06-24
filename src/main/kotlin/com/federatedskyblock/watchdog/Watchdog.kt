package com.federatedskyblock.watchdog

import com.federatedskyblock.watchdog.inventory.InventoryReporter
import com.federatedskyblock.watchdog.inventory.InventoryTracker
import com.federatedskyblock.watchdog.inventory.IslandInventoryLoader
import com.federatedskyblock.watchdog.inventory.SessionRegistry
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.runBlocking
import org.bukkit.event.Listener
import org.bukkit.plugin.java.JavaPlugin

class Watchdog : JavaPlugin(), Listener {

    /** Shared Ktor coroutine client for all central API calls. */
    val http: HttpClient = HttpClient(CIO)

    /** Reports tracked item movements to central; started in [onEnable], stopped in [onDisable]. */
    private var inventoryReporter: InventoryReporter? = null

    override fun onLoad() {
        // Runs before any world loads or BentoBox enables. We do all island setup here, blocking,
        // because everything must be on disk before BentoBox loads its worlds — and the server isn't
        // accepting players yet, so hanging startup is harmless.

        saveDefaultConfig()
        WorldConfig.apply(this)
        runBlocking {
            // If unpaired, drive the interactive pairing to completion first (prints the code, polls
            // for the result). This blocks startup until a player runs /pair <code> in the lobby.
            if (CentralConfig.token(this@Watchdog) == null) {
                PairingFlow(this@Watchdog).run()
            }
            // Now download & deploy the island from central — still before BentoBox loads worlds, so
            // no restart is needed.
            IslandSync.provision(this@Watchdog)
        }
    }

    override fun onEnable() {
        // Tracks each online player's session token (read from their transfer cookie on join), used to
        // attribute the item movements they cause.
        val sessions = SessionRegistry()
        server.pluginManager.registerEvents(PlayerJoinListener(this, sessions), this)

        // Inventory tracking: capture item movements and report them to central's item ledger.
        val reporter = InventoryReporter(this)
        server.pluginManager.registerEvents(InventoryTracker(this, reporter, sessions), this)
        reporter.start()
        inventoryReporter = reporter

        // /watchdog admin commands (e.g. `dump` the tracked ledger from central).
        getCommand("watchdog")?.let {
            val handler = WatchdogCommand(this)
            it.setExecutor(handler)
            it.tabCompleter = handler
        }

        // Seed central from the deployed world (first boot) and rebuild chests from the ledger.
        IslandInventoryLoader(this, LedgerClient(this)).scheduleOnBoot()

        val baseUrl = CentralConfig.baseUrl(this)
        val paired = CentralConfig.token(this) != null
        logger.info("FederatedSkyblock: central API = ${baseUrl ?: "<unset>"} (paired = $paired)")
    }

    override fun onDisable() {
        // Flush any queued transfers before the HTTP client closes.
        inventoryReporter?.stop()
        http.close()
    }
}
