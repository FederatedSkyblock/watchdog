package com.federatedskyblock.watchdog

import com.federatedskyblock.watchdog.inventory.ItemCodec
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.Material
import org.bukkit.block.Chest
import org.bukkit.command.Command
import org.bukkit.command.CommandExecutor
import org.bukkit.command.CommandSender
import org.bukkit.command.TabCompleter
import org.bukkit.inventory.ItemStack
import java.util.UUID

/**
 * `/watchdog` admin commands:
 *
 *   `/watchdog dump`        — print this island's tracked inventories and contents *as central holds
 *                             them* (the canonical ledger), with item names resolved client-side.
 *   `/watchdog dump verify` — additionally read the island's *real* inventory contents and ask central
 *                             to compare, reporting any item the ledger and the server disagree on.
 *
 * Central calls block, so they run off the main thread (via [LedgerClient]); Bukkit inventory reads
 * for `verify` and all rendering happen on the main thread.
 */
class WatchdogCommand(private val plugin: Watchdog) : CommandExecutor, TabCompleter {

    private val client = LedgerClient(plugin)

    override fun onCommand(sender: CommandSender, command: Command, label: String, args: Array<out String>): Boolean {
        if (args.isEmpty() || !args[0].equals("dump", ignoreCase = true)) {
            sender.sendMessage(Component.text("Usage: /watchdog dump [verify]", NamedTextColor.YELLOW))
            return true
        }
        val verify = args.size >= 2 && args[1].equals("verify", ignoreCase = true)

        sender.sendMessage(Component.text("Fetching inventory ledger from central…", NamedTextColor.GRAY))
        runAsync {
            when (val dump = client.fetchDump()) {
                is Outcome.Err -> runMain { sender.sendMessage(error("dump failed: ${dump.message}")) }
                is Outcome.Ok -> runMain {
                    if (verify) startVerify(sender, dump.value) else renderDump(sender, dump.value)
                }
            }
        }
        return true
    }

    override fun onTabComplete(sender: CommandSender, command: Command, label: String, args: Array<out String>): List<String> =
        when {
            args.size == 1 -> listOf("dump").filter { it.startsWith(args[0], true) }
            args.size == 2 && args[0].equals("dump", true) -> listOf("verify").filter { it.startsWith(args[1], true) }
            else -> emptyList()
        }

    // --- dump --------------------------------------------------------------

    private fun renderDump(sender: CommandSender, dump: DumpResponse) {
        sender.sendMessage(Component.text("Inventory dump — island ${dump.islandId} — ${dump.inventories.size} inventory(ies)", NamedTextColor.GOLD))
        if (dump.inventories.isEmpty()) {
            sender.sendMessage(Component.text("  (no tracked inventories yet)", NamedTextColor.GRAY))
            return
        }
        for (inv in dump.inventories) {
            sender.sendMessage(Component.text(header(inv.kind, inv.locator), NamedTextColor.YELLOW))
            if (inv.items.isEmpty()) {
                sender.sendMessage(Component.text("  (empty)", NamedTextColor.DARK_GRAY))
            } else {
                for (item in inv.items.sortedBy { it.slot }) {
                    sender.sendMessage(
                        Component.text("  [${item.slot}] ", NamedTextColor.DARK_GRAY)
                            .append(itemName(item.itemId, item.itemHash).color(NamedTextColor.WHITE))
                            .append(Component.text(" x${item.quantity}", NamedTextColor.GRAY))
                            .append(Component.text("  #${item.itemHash.take(8)}", NamedTextColor.DARK_GRAY)),
                    )
                }
            }
        }
    }

    // --- dump verify -------------------------------------------------------

    /** Gathers real contents for each tracked inventory (main thread), then asks central to compare. */
    private fun startVerify(sender: CommandSender, dump: DumpResponse) {
        val real = ArrayList<VerifyInventory>()
        val skipped = ArrayList<String>()
        for (inv in dump.inventories) {
            when (val gathered = gatherReal(inv)) {
                is Gather.Items -> real.add(VerifyInventory(inv.kind, inv.locator, gathered.items))
                is Gather.Skip -> skipped.add("${header(inv.kind, inv.locator)} — ${gathered.reason}")
            }
        }

        sender.sendMessage(Component.text("Verifying ${real.size} inventory(ies) against the server…", NamedTextColor.GRAY))
        runAsync {
            val result = client.verify(VerifyRequest(real))
            runMain { renderVerify(sender, dump.islandId, result, skipped) }
        }
    }

    private fun renderVerify(sender: CommandSender, islandId: Long, result: Outcome<VerifyResponse>, skipped: List<String>) {
        when (result) {
            is Outcome.Err -> sender.sendMessage(error("verify failed: ${result.message}"))
            is Outcome.Ok -> {
                sender.sendMessage(Component.text("Inventory verify — island $islandId", NamedTextColor.GOLD))
                var mismatches = 0
                for (inv in result.value.inventories) {
                    if (inv.discrepancies.isEmpty()) continue
                    mismatches += inv.discrepancies.size
                    sender.sendMessage(Component.text(header(inv.kind, inv.locator), NamedTextColor.YELLOW))
                    for (d in inv.discrepancies) {
                        sender.sendMessage(
                            Component.text("  ✗ ", NamedTextColor.RED)
                                .append(itemName(d.itemId, d.itemHash).color(NamedTextColor.WHITE))
                                .append(Component.text("  central=${d.central} server=${d.server}", NamedTextColor.RED)),
                        )
                    }
                }
                for (skip in skipped) {
                    sender.sendMessage(Component.text("  skipped ", NamedTextColor.DARK_GRAY).append(Component.text(skip, NamedTextColor.DARK_GRAY)))
                }
                val summary = if (result.value.ok && mismatches == 0) {
                    Component.text("✓ ledger matches the server", NamedTextColor.GREEN)
                } else {
                    Component.text("✗ $mismatches mismatch(es)", NamedTextColor.RED)
                }
                sender.sendMessage(summary)
            }
        }
    }

    /** Reads the real contents of one tracked inventory, or explains why it can't. */
    private fun gatherReal(inv: DumpInventory): Gather = when (inv.kind) {
        "player" -> {
            val uuid = runCatching { UUID.fromString(inv.locator) }.getOrNull()
            val player = uuid?.let { plugin.server.getPlayer(it) }
            when {
                uuid == null -> Gather.Skip("invalid player id")
                player == null -> Gather.Skip("player offline")
                else -> Gather.Items(snapshot(player.inventory.storageContents))
            }
        }
        "container" -> {
            val segs = inv.locator.split(":")
            if (segs.size < 4) {
                Gather.Skip("bad locator")
            } else {
                val z = segs[segs.size - 1].toIntOrNull()
                val y = segs[segs.size - 2].toIntOrNull()
                val x = segs[segs.size - 3].toIntOrNull()
                val world = plugin.server.getWorld(segs.subList(0, segs.size - 3).joinToString(":"))
                when {
                    world == null || x == null || y == null || z == null -> Gather.Skip("bad coords / world")
                    !world.isChunkLoaded(x shr 4, z shr 4) -> Gather.Skip("chunk not loaded")
                    else -> when (val chest = world.getBlockAt(x, y, z).state) {
                        is Chest -> Gather.Items(snapshot(chest.blockInventory.contents))
                        else -> Gather.Skip("not a chest")
                    }
                }
            }
        }
        else -> Gather.Skip("unsupported kind '${inv.kind}'")
    }

    private fun snapshot(stacks: Array<ItemStack?>): List<VerifyItem> =
        stacks.asSequence()
            .filterNotNull()
            .filter { !it.type.isAir }
            .map { VerifyItem(ItemCodec.encodeIdentity(it), it.amount) }
            .toList()

    // --- helpers -----------------------------------------------------------

    /** The item's in-game (translatable) name from its material id, falling back to id/hash. */
    private fun itemName(itemId: String?, itemHash: String): Component {
        val material = itemId?.let { Material.matchMaterial(it) }
        return when {
            material != null -> Component.translatable(material.translationKey())
            itemId != null -> Component.text(itemId)
            else -> Component.text("#${itemHash.take(8)}")
        }
    }

    private fun header(kind: String, locator: String): String = if (locator.isEmpty()) kind else "$kind($locator)"

    private fun error(message: String): Component = Component.text(message, NamedTextColor.RED)

    private fun runAsync(block: () -> Unit) = plugin.server.scheduler.runTaskAsynchronously(plugin, Runnable(block))

    private fun runMain(block: () -> Unit) = plugin.server.scheduler.runTask(plugin, Runnable(block))

    private sealed interface Gather {
        data class Items(val items: List<VerifyItem>) : Gather
        data class Skip(val reason: String) : Gather
    }
}
