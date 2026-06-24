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
 * Talks to central's read-side inventory ledger endpoints on behalf of `/watchdog dump[ verify]`.
 * Both calls block, so invoke them off the main thread. Authentication is the island token.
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

    /** `POST /inventory/verify` — compare a real-contents snapshot against the stored ledger. */
    fun verify(request: VerifyRequest): Outcome<VerifyResponse> {
        val (baseUrl, token) = creds() ?: return Outcome.Err("this server isn't paired with central")
        return try {
            runBlocking {
                val response: HttpResponse = plugin.http.post("$baseUrl/inventory/verify") {
                    header(HttpHeaders.Authorization, "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody(gson.toJson(request))
                }
                if (response.status.value != 200) {
                    Outcome.Err("central returned HTTP ${response.status.value}")
                } else {
                    Outcome.Ok(gson.fromJson(response.bodyAsText(), VerifyResponse::class.java))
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
    val quantity: Long = 0,
)

data class VerifyRequest(val inventories: List<VerifyInventory>)

data class VerifyInventory(
    val kind: String,
    val locator: String,
    val items: List<VerifyItem>,
)

data class VerifyItem(
    @SerializedName("item_bytes") val itemBytes: String,
    val amount: Int,
)

data class VerifyResponse(
    val ok: Boolean = false,
    val inventories: List<VerifyInventoryResult> = emptyList(),
)

data class VerifyInventoryResult(
    val kind: String = "",
    val locator: String = "",
    val discrepancies: List<Discrepancy> = emptyList(),
)

data class Discrepancy(
    @SerializedName("item_id") val itemId: String? = null,
    @SerializedName("item_hash") val itemHash: String = "",
    val central: Long = 0,
    val server: Long = 0,
)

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
