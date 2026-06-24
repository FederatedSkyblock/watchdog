package com.federatedskyblock.watchdog.inventory

import com.google.gson.annotations.SerializedName
import java.util.UUID

/**
 * A single item movement captured on the island: [amount] of the item identified by [itemBytes]
 * moved from [from] to [to], performed by the player whose session JWT is [actorToken] (null for a
 * system event like an explosion). [label] is a human-readable item name kept only for logging.
 *
 * [actorId] is that player's UUID, kept **only locally** (never sent — central derives the actor from
 * the token): it lets the reporter find and message the player if central rolls this movement back.
 */
data class Transfer(
    val itemBytes: String,
    val amount: Int,
    val from: InventoryId,
    val to: InventoryId,
    val fromSlot: Int?,
    val toSlot: Int?,
    val actorToken: String?,
    val actorId: UUID?,
    val maxStackSize: Int,
    val label: String,
) {
    /** Renders the movement for logs, e.g. `minecraft:redstone x32  self[3] -> container(...)[5]`. */
    fun render(): String {
        val actor = if (actorToken != null) "" else "  [system]"
        return "$label x$amount  ${side(from, fromSlot)} -> ${side(to, toSlot)}$actor"
    }

    private fun side(id: InventoryId, slot: Int?): String = if (slot != null) "$id[$slot]" else "$id"

    fun toWire(): WireTransfer =
        WireTransfer(
            itemBytes = itemBytes,
            amount = amount,
            from = WireLoc(from.kind.wire, from.locator, fromSlot),
            to = WireLoc(to.kind.wire, to.locator, toSlot),
            actorToken = actorToken,
            maxStackSize = maxStackSize,
        )
}

/**
 * An item that left existence (despawn, void, clearlag, explosion, …) — a ground item, so it has no
 * tracked source and doesn't change any inventory total. Reported to central as an audit event with
 * its [cause] (an `EntityRemoveEvent.Cause` name). [label] is for logging only.
 */
data class Removal(
    val itemBytes: String,
    val amount: Int,
    val cause: String,
    val maxStackSize: Int,
    val label: String,
) {
    fun render(): String = "$label x$amount  removed ($cause)"

    fun toWire(): WireRemoval = WireRemoval(itemBytes, amount, cause, maxStackSize)
}

/** Wire shapes matching central's `POST /inventory/transfers` body (snake_case fields). */
data class WireLoc(val kind: String, val locator: String, val slot: Int?)

data class WireTransfer(
    @SerializedName("item_bytes") val itemBytes: String,
    val amount: Int,
    val from: WireLoc,
    val to: WireLoc,
    @SerializedName("actor_token") val actorToken: String?,
    @SerializedName("max_stack_size") val maxStackSize: Int,
)

data class WireRemoval(
    @SerializedName("item_bytes") val itemBytes: String,
    val amount: Int,
    val cause: String,
    @SerializedName("max_stack_size") val maxStackSize: Int,
)

data class WireBatch(
    val transfers: List<WireTransfer>,
    val removals: List<WireRemoval>,
)
