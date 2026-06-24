package com.federatedskyblock.watchdog

import com.federatedskyblock.watchdog.inventory.ItemCodec
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import com.federatedskyblock.watchdog.inventory.InventoryId
import org.bukkit.Material
import org.bukkit.block.Container
import org.bukkit.command.Command
import org.bukkit.command.CommandExecutor
import org.bukkit.command.CommandSender
import org.bukkit.command.TabCompleter
import org.bukkit.entity.Item
import org.bukkit.inventory.ItemStack
import java.util.UUID

/**
 * `/watchdog` admin commands:
 *
 *   `/watchdog dump`        — print this island's tracked inventories and contents *as central holds
 *                             them* (the canonical ledger), with item names resolved client-side.
 *   `/watchdog dump verify` — additionally read the island's *real* inventory contents (chests, online
 *                             players, and loose ground items) and diff them against the ledger
 *                             **locally**, reporting any item the two disagree on. Central is not asked
 *                             to compare — the dump carries each item's bytes, so the reconcile is done
 *                             here from that plus the rendered items.
 *
 * The dump fetch blocks, so it runs off the main thread (via [LedgerClient]); the Bukkit inventory /
 * entity reads for `verify` and all rendering happen on the main thread.
 *
 * Limit: matching is by the items' serialized bytes (NBT-accurate), not central's canonical hash, so
 * an un-upgraded seed item (still stored as world-NBT, never touched by a player) or items from a
 * different Minecraft data version can show as spurious discrepancies until normalized.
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

    /**
     * Gathers each tracked inventory's real contents and diffs them against the ledger (the [dump]),
     * **locally** — no central round-trip. All on the main thread (Bukkit reads).
     */
    private fun startVerify(sender: CommandSender, dump: DumpResponse) {
        val diffs = ArrayList<InventoryDiff>()
        val skipped = ArrayList<String>()
        for (inv in dump.inventories) {
            when (val gathered = gatherReal(inv)) {
                is Gather.Items -> diffs.add(diff(inv, gathered.stacks))
                is Gather.Skip -> skipped.add("${header(inv.kind, inv.locator)} — ${gathered.reason}")
            }
        }
        renderVerify(sender, dump.islandId, diffs, skipped)
    }

    /**
     * Diffs one inventory's ledger contents (from the dump) against its real [real] contents. Both
     * sides are keyed by the items' serialized identity (the ledger item is rendered first via
     * [ItemCodec.render], the real stack encoded via [ItemCodec.encodeIdentity]) so equal items land
     * on the same key. Reports each item whose summed ledger quantity differs from the real one.
     */
    private fun diff(inv: DumpInventory, real: List<ItemStack>): InventoryDiff {
        val ledgerQty = HashMap<String, Long>()
        val realQty = HashMap<String, Long>()
        val labels = LinkedHashMap<String, Component>()

        for (item in inv.items) {
            val rendered = ItemCodec.render(item.itemBytes, item.itemId, 1)
            val key = rendered?.let { ItemCodec.encodeIdentity(it) } ?: "hash:${item.itemHash}"
            ledgerQty.merge(key, item.quantity) { a, b -> a + b }
            labels.putIfAbsent(key, itemName(item.itemId, item.itemHash))
        }
        for (stack in real) {
            val key = ItemCodec.encodeIdentity(stack)
            realQty.merge(key, stack.amount.toLong()) { a, b -> a + b }
            labels.putIfAbsent(key, itemName(stack.type.key.toString(), ""))
        }

        val discrepancies = labels.keys.mapNotNull { key ->
            val central = ledgerQty[key] ?: 0
            val server = realQty[key] ?: 0
            if (central != server) Discrepancy(labels.getValue(key), central, server) else null
        }
        return InventoryDiff(inv.kind, inv.locator, discrepancies)
    }

    private fun renderVerify(sender: CommandSender, islandId: Long, diffs: List<InventoryDiff>, skipped: List<String>) {
        sender.sendMessage(Component.text("Inventory verify — island $islandId", NamedTextColor.GOLD))
        var mismatches = 0
        for (inv in diffs) {
            if (inv.discrepancies.isEmpty()) continue
            mismatches += inv.discrepancies.size
            sender.sendMessage(Component.text(header(inv.kind, inv.locator), NamedTextColor.YELLOW))
            for (d in inv.discrepancies) {
                sender.sendMessage(
                    Component.text("  ✗ ", NamedTextColor.RED)
                        .append(d.label.color(NamedTextColor.WHITE))
                        .append(Component.text("  central=${d.central} server=${d.server}", NamedTextColor.RED)),
                )
            }
        }
        for (skip in skipped) {
            sender.sendMessage(Component.text("  skipped ", NamedTextColor.DARK_GRAY).append(Component.text(skip, NamedTextColor.DARK_GRAY)))
        }
        val summary = if (mismatches == 0) {
            Component.text("✓ ledger matches the server", NamedTextColor.GREEN)
        } else {
            Component.text("✗ $mismatches mismatch(es)", NamedTextColor.RED)
        }
        sender.sendMessage(summary)
    }

    /** Reads the real contents of one tracked inventory, or explains why it can't. */
    private fun gatherReal(inv: DumpInventory): Gather = when (inv.kind) {
        "player" -> {
            val uuid = runCatching { UUID.fromString(inv.locator) }.getOrNull()
            val player = uuid?.let { plugin.server.getPlayer(it) }
            when {
                uuid == null -> Gather.Skip("invalid player id")
                player == null -> Gather.Skip("player offline")
                else -> Gather.Items(stacks(player.inventory.storageContents))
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
                    else -> when (val container = world.getBlockAt(x, y, z).state) {
                        is Container -> Gather.Items(stacks(InventoryId.contentsOf(container).contents))
                        else -> Gather.Skip("not a container")
                    }
                }
            }
        }
        // The ground pool's real contents are every loose item entity across the island's worlds.
        "ground" -> Gather.Items(groundStacks())
        else -> Gather.Skip("unsupported kind '${inv.kind}'")
    }

    private fun stacks(contents: Array<ItemStack?>): List<ItemStack> =
        contents.filterNotNull().filter { !it.type.isAir && it.amount > 0 }

    /** Every loose ground item across the server's worlds (the ground pool is per-island, not per-world). */
    private fun groundStacks(): List<ItemStack> =
        plugin.server.worlds
            .flatMap { it.getEntitiesByClass(Item::class.java) }
            .map { it.itemStack }
            .filter { !it.type.isAir && it.amount > 0 }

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
        data class Items(val stacks: List<ItemStack>) : Gather
        data class Skip(val reason: String) : Gather
    }

    /** One inventory's local diff result: the items whose ledger quantity disagrees with the server. */
    private data class InventoryDiff(val kind: String, val locator: String, val discrepancies: List<Discrepancy>)

    /** A single mismatch: [label] of the item, what the ledger holds ([central]) vs the server ([server]). */
    private data class Discrepancy(val label: Component, val central: Long, val server: Long)
}
