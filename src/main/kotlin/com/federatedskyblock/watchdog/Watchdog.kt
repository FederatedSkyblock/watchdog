package com.federatedskyblock.watchdog

import com.federatedskyblock.watchdog.inventory.CraftTracker
import com.federatedskyblock.watchdog.inventory.EnvironmentProber
import com.federatedskyblock.watchdog.inventory.EnvironmentReporter
import com.federatedskyblock.watchdog.inventory.EnvironmentTracker
import com.federatedskyblock.watchdog.inventory.InventoryReporter
import com.federatedskyblock.watchdog.inventory.InventoryTracker
import com.federatedskyblock.watchdog.inventory.IslandInventoryLoader
import com.federatedskyblock.watchdog.inventory.MineTracker
import com.federatedskyblock.watchdog.inventory.PlaceTracker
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

    /** Reports player-less world changes (growth, decay, …) to central; started/stopped likewise. */
    private var environmentReporter: EnvironmentReporter? = null

    /** Fetches a fresh temporal probe token from central every game second; started/stopped with the environment reporter. */
    private var environmentProber: EnvironmentProber? = null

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

        // Block-action proxies, all player-authenticated (the acting player's session token is the
        // Bearer credential): central is the sole authority for crafting, mining loot, and placement.
        val ledger = LedgerClient(this)
        // Craft proxy: every crafting-table craft is authorized by central before the result is granted.
        server.pluginManager.registerEvents(CraftTracker(this, ledger, sessions, reporter), this)
        // Mine proxy: a broken block's drops are decided by central's loot table and spawned by us.
        server.pluginManager.registerEvents(MineTracker(this, ledger, sessions), this)
        // Place check: a placed block is verified against the player's ledger, rolled back if unowned.
        server.pluginManager.registerEvents(PlaceTracker(this, ledger, sessions), this)

        // Environment proxy: player-less world changes (crop growth, leaf decay, …) are validated and
        // recorded by central (island-authenticated), so they persist and feed the loot/age authority.
        // The prober fetches a signed temporal token from central every game second; that token anchors
        // elapsed-time calculations so the island can't inflate intervals by delaying batch submissions.
        val prober = EnvironmentProber(this)
        val environment = EnvironmentReporter(this, prober)
        server.pluginManager.registerEvents(EnvironmentTracker(this, environment), this)
        prober.start()
        environment.start()
        environmentProber = prober
        environmentReporter = environment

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
        // Flush any queued transfers + transitions before the HTTP client closes.
        inventoryReporter?.stop()
        environmentReporter?.stop()
        environmentProber?.stop()
        http.close()
    }
}
