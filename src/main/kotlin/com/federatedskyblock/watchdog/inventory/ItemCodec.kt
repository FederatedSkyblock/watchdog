package com.federatedskyblock.watchdog.inventory

import org.bukkit.Material
import org.bukkit.inventory.ItemStack
import java.util.Base64

/**
 * Encodes an [ItemStack] for central. Identity must be *count-independent* — central tracks
 * quantities separately — so we serialise a single-count copy and send the amount as its own field.
 *
 * The bytes are `ItemStack.serializeAsBytes()`, Minecraft's own item codec (material + all NBT:
 * enchants, custom name, components, …). Central re-derives a canonical hash from them, the same way
 * it canonicalises the default world's chest NBT, so a reported item and a seeded item match.
 */
object ItemCodec {

    /** Base64 of a single-count copy's serialized NBT — the item's identity, without its amount. */
    fun encodeIdentity(stack: ItemStack): String {
        val one = stack.clone().also { it.amount = 1 }
        return Base64.getEncoder().encodeToString(one.serializeAsBytes())
    }

    /**
     * Reconstructs an [ItemStack] from the base64 of [encodeIdentity] (central round-trips the same
     * `serializeAsBytes`). The result is a single item; callers set the amount. Returns null if the
     * bytes don't deserialize.
     */
    fun decodeIdentity(base64: String): ItemStack? =
        runCatching { ItemStack.deserializeBytes(Base64.getDecoder().decode(base64)) }.getOrNull()

    /**
     * Renders a ledger item central sent into an [ItemStack] of [amount]. Prefers the full
     * `serializeAsBytes` ([itemBytes]); if those don't deserialize — e.g. central only has the item in
     * raw-world form, before any player touched it — falls back to a plain stack of [itemId]'s material
     * (NBT-less, fine for simple items). Null if neither yields a valid item.
     */
    fun render(itemBytes: String?, itemId: String?, amount: Int): ItemStack? {
        val stack = itemBytes?.takeIf { it.isNotEmpty() }?.let { decodeIdentity(it) }
            ?: itemId?.let { Material.matchMaterial(it) }?.let { ItemStack(it) }
            ?: return null
        stack.amount = amount
        return stack
    }

    /** Short human-readable label for logs, e.g. `minecraft:redstone` or `minecraft:diamond_sword*`. */
    fun describe(stack: ItemStack): String {
        val id = stack.type.key.toString()
        // A trailing '*' hints that the item carries extra NBT (enchants/name/components) beyond a
        // plain material, so identical-looking logs for distinct items are distinguishable at a glance.
        return if (stack.hasItemMeta()) "$id*" else id
    }
}
