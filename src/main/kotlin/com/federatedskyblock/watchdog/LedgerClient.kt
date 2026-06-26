package com.federatedskyblock.watchdog

import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import kotlinx.coroutines.runBlocking

/**
 * Talks to central's inventory-ledger endpoints: the read side for `/watchdog dump[ verify]` and the
 * craft proxy (`POST /inventory/craft`). All calls block, so invoke them off the main thread.
 * Authentication is the island token (the craft also carries the acting player's session token).
 */
class LedgerClient(private val plugin: Watchdog) {

    private val gson = Gson()

    /** `GET /inventory/dump` — the island's tracked inventories and their stored contents. */
    fun fetchDump(): Outcome<DumpResponse> {
        val (baseUrl, token) = creds() ?: return Outcome.Err("this server isn't paired with central")
        return try {
            runBlocking {
                val response: HttpResponse = plugin.http.get("$baseUrl/inventory/dump") {
                    header(HttpHeaders.Authorization, "Bearer $token")
                }
                if (response.status.value != 200) {
                    Outcome.Err("central returned HTTP ${response.status.value}")
                } else {
                    Outcome.Ok(gson.fromJson(response.bodyAsText(), DumpResponse::class.java))
                }
            }
        } catch (e: Exception) {
            Outcome.Err(e.message ?: e.toString())
        }
    }

    /** `GET /inventory/player?uuid=` — a player's ledger inventory, to rebuild on join. */
    fun fetchPlayerInventory(uuid: java.util.UUID): Outcome<PlayerInventoryResponse> {
        val (baseUrl, token) = creds() ?: return Outcome.Err("this server isn't paired with central")
        return try {
            runBlocking {
                val response: HttpResponse = plugin.http.get("$baseUrl/inventory/player?uuid=$uuid") {
                    header(HttpHeaders.Authorization, "Bearer $token")
                }
                if (response.status.value != 200) {
                    Outcome.Err("central returned HTTP ${response.status.value}")
                } else {
                    Outcome.Ok(gson.fromJson(response.bodyAsText(), PlayerInventoryResponse::class.java))
                }
            }
        } catch (e: Exception) {
            Outcome.Err(e.message ?: e.toString())
        }
    }

    /** `GET /inventory/containers` — container contents to rebuild chests in-world on boot. */
    fun fetchContainers(): Outcome<ContainersResponse> {
        val (baseUrl, token) = creds() ?: return Outcome.Err("this server isn't paired with central")
        return try {
            runBlocking {
                val response: HttpResponse = plugin.http.get("$baseUrl/inventory/containers") {
                    header(HttpHeaders.Authorization, "Bearer $token")
                }
                if (response.status.value != 200) {
                    Outcome.Err("central returned HTTP ${response.status.value}")
                } else {
                    Outcome.Ok(gson.fromJson(response.bodyAsText(), ContainersResponse::class.java))
                }
            }
        } catch (e: Exception) {
            Outcome.Err(e.message ?: e.toString())
        }
    }

    /** `POST /inventory/craft` — ask central to authorize a craft (verify ingredients + mint result),
     *  returning how many crafts it approved and the per-craft result count. */
    fun craft(request: CraftRequest, sessionToken: String): Outcome<CraftResponse> =
        playerPost("/inventory/craft", request, sessionToken, CraftResponse::class.java)

    /** `POST /block/mine` — ask central what the broken block's loot table drops (it mints them into
     *  the ground pool); the watchdog spawns the returned drops in-world. */
    fun mine(request: MineRequest, sessionToken: String): Outcome<MineResponse> =
        playerPost("/block/mine", request, sessionToken, MineResponse::class.java)

    /** `POST /block/place` — ask central whether the player owned the block they placed (and debit it).
     *  A rejected place is rolled back by un-placing the block + removing it from the player. */
    fun place(request: PlaceRequest, sessionToken: String): Outcome<PlaceResponse> =
        playerPost("/block/place", request, sessionToken, PlaceResponse::class.java)

    /**
     * POSTs [body] to a **player-authenticated** central route: the player's session token is the
     * `Bearer` credential (it both authenticates the request and names the actor + island), so these
     * actions carry no island token. Blocks; call off the main thread.
     */
    private fun <T> playerPost(path: String, body: Any, sessionToken: String, type: Class<T>): Outcome<T> {
        val baseUrl = CentralConfig.baseUrl(plugin) ?: return Outcome.Err("this server isn't paired with central")
        return try {
            runBlocking {
                val response: HttpResponse = plugin.http.post("$baseUrl$path") {
                    header(HttpHeaders.Authorization, "Bearer $sessionToken")
                    contentType(ContentType.Application.Json)
                    setBody(gson.toJson(body))
                }
                if (response.status.value != 200) {
                    Outcome.Err("central returned HTTP ${response.status.value}")
                } else {
                    Outcome.Ok(gson.fromJson(response.bodyAsText(), type))
                }
            }
        } catch (e: Exception) {
            Outcome.Err(e.message ?: e.toString())
        }
    }

    private fun creds(): Pair<String, String>? {
        val baseUrl = CentralConfig.baseUrl(plugin) ?: return null
        val token = CentralConfig.token(plugin) ?: return null
        return baseUrl to token
    }
}

/** Success or a human-readable error, for rendering back to the command sender. */
sealed interface Outcome<out T> {
    data class Ok<T>(val value: T) : Outcome<T>
    data class Err(val message: String) : Outcome<Nothing>
}

// --- Wire shapes (mirror central's JSON) -----------------------------------

data class DumpResponse(
    @SerializedName("island_id") val islandId: Long = 0,
    val inventories: List<DumpInventory> = emptyList(),
)

data class DumpInventory(
    val kind: String = "",
    val locator: String = "",
    val items: List<DumpItem> = emptyList(),
)

data class DumpItem(
    val slot: Int = 0,
    @SerializedName("item_id") val itemId: String? = null,
    @SerializedName("item_hash") val itemHash: String = "",
    @SerializedName("item_bytes") val itemBytes: String = "",
    val quantity: Long = 0,
)

// --- Craft proxy (POST /inventory/craft) -----------------------------------
// Central is the sole crafting authority: it identifies the recipe from the grid, decides the result,
// and (on commit) burns the ingredients + mints the result. The island sends no recipe id or result.
// Player-authenticated: the acting player's session token is the Bearer credential, not in the body.

data class CraftRequest(
    /** Grid dimensions: 2×2 (the inventory grid) or 3×3 (a crafting table). */
    val width: Int,
    val height: Int,
    /** The crafting grid **row-major**, position-preserving: `width*height` cells, each the item in
     *  that slot or `null` for an empty slot. Shape is load-bearing (a stick vs. a pressure plate),
     *  so the layout is sent verbatim rather than collapsed to a list of occupied stacks. */
    val grid: List<CraftGridItem?>,
    @SerializedName("requested_crafts") val requestedCrafts: Int,
    /** false = preview (decide the result, change nothing); true = the take (apply to the ledger). */
    val commit: Boolean,
)

data class CraftGridItem(
    @SerializedName("item_bytes") val itemBytes: String,
)

data class CraftResponse(
    @SerializedName("authorized_crafts") val authorizedCrafts: Int = 0,
    /** The item to show/grant (the recipe's result), or `minecraft:barrier` when central denies it. */
    @SerializedName("result_id") val resultId: String = "minecraft:barrier",
    @SerializedName("result_count") val resultCount: Int = 0,
)

// --- Mine proxy (POST /block/mine) -----------------------------------------
// Central is the sole loot AND block authority: it reads the block at the coordinate from its own
// synced map (so a command-placed block can't be mined for loot), evaluates the canonical loot table
// for ITS block, mints the drops, and records the break. The tool is sent as bytes so central can
// confirm it's in the player's tracked inventory and read its real enchantments. Player-authenticated.

data class MineRequest(
    val world: String,
    val x: Int,
    val y: Int,
    val z: Int,
    /** Base64 of the mining tool's serializeAsBytes (single-count), or null for bare hand. */
    @SerializedName("tool_bytes") val toolBytes: String?,
    /** Block-state properties (`age` -> `7`) — for `block_state_property` loot conditions. */
    @SerializedName("block_states") val blockStates: Map<String, String>,
    /** Whether the tool was adequate to drop anything (vanilla's "correct tool for drops" gate). */
    @SerializedName("correct_tool") val correctTool: Boolean,
)

/** [restoreBlock] = central rejected the mine but the block was legit (untracked tool) — put it back.
 *  [containerDrops] = a mined container's contents, which central moved to the ground pool and we spawn
 *  (carried with full item bytes, so enchanted/named contents render correctly). */
data class MineResponse(
    val drops: List<MineDrop> = emptyList(),
    @SerializedName("container_drops") val containerDrops: List<ContainerDrop> = emptyList(),
    @SerializedName("restore_block") val restoreBlock: Boolean = false,
    val reason: String? = null,
)

data class MineDrop(val id: String = "", val count: Int = 0)

data class ContainerDrop(
    @SerializedName("item_bytes") val itemBytes: String = "",
    @SerializedName("item_id") val itemId: String? = null,
    val count: Int = 0,
)

// --- Place check (POST /block/place) ---------------------------------------
// A placed block is a verified pure debit: central checks the player owned it, debits one, and records
// the placement (so it persists + a later mine is legitimate), else rejects so the watchdog un-places
// it. Player-authenticated.

data class PlaceRequest(
    @SerializedName("item_bytes") val itemBytes: String,
    @SerializedName("max_stack_size") val maxStackSize: Int,
    val world: String,
    val x: Int,
    val y: Int,
    val z: Int,
    /** The placed block's full state string (`minecraft:oak_stairs[facing=east]`). */
    @SerializedName("block_data") val blockData: String,
)

data class PlaceResponse(val accepted: Boolean = true, val reason: String? = null)

data class PlayerInventoryResponse(val items: List<PlayerItem> = emptyList())

data class PlayerItem(
    val slot: Int = 0,
    @SerializedName("item_id") val itemId: String? = null,
    @SerializedName("item_bytes") val itemBytes: String = "",
    val quantity: Int = 0,
)

// Containers feed (GET /inventory/containers) — chest rendering.
data class ContainersResponse(val containers: List<ContainerData> = emptyList())

data class ContainerData(
    val locator: String = "",
    val items: List<ContainerItem> = emptyList(),
)

data class ContainerItem(
    val slot: Int = 0,
    @SerializedName("item_id") val itemId: String? = null,
    @SerializedName("item_bytes") val itemBytes: String = "",
    val quantity: Int = 0,
)
