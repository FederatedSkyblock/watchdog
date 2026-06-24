package com.federatedskyblock.watchdog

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
 * Asks central whether a joining player's island-session token is valid for *this* island. The
 * island server can't verify the token itself (it doesn't hold central's signing secret and can't
 * check the revocation epoch), so it presents the token to central — authenticated by its own island
 * token — and central answers yes/no (see `POST /island/session/verify`).
 */
object SessionValidator {

    /** Outcome of a session check. */
    enum class Result {
        /** Token is well-signed, unexpired, current, and bound to this island/owner. */
        VALID,

        /** Token is missing, malformed, expired, revoked, or for a different island. Kick the player. */
        INVALID,

        /** Central couldn't be reached / errored. We can't confirm validity — fail closed (kick). */
        ERROR,
    }

    /**
     * Validates [sessionToken] (null = no cookie) against central. Performs a blocking HTTP call, so
     * call it off the main thread.
     */
    fun validate(plugin: Watchdog, sessionToken: String?): Result {
        if (sessionToken.isNullOrBlank()) return Result.INVALID

        val baseUrl = CentralConfig.baseUrl(plugin)
        val islandToken = CentralConfig.token(plugin)
        if (baseUrl == null || islandToken == null) {
            plugin.logger.warning("[session] cannot verify a session: central base-url/token not configured")
            return Result.ERROR
        }

        val url = "$baseUrl/island/session/verify"
        val body = """{"session_token":${quote(sessionToken)}}"""

        return try {
            runBlocking {
                val response: HttpResponse = plugin.http.post(url) {
                    header(HttpHeaders.Authorization, "Bearer $islandToken")
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }
                if (response.status.value != 200) {
                    plugin.logger.warning("[session] central returned HTTP ${response.status.value} verifying a session")
                    Result.ERROR
                } else if (response.bodyAsText().contains("\"valid\":true")) {
                    Result.VALID
                } else {
                    Result.INVALID
                }
            }
        } catch (e: Exception) {
            plugin.logger.warning("[session] failed to reach central to verify a session (${e.message})")
            Result.ERROR
        }
    }

    /** Minimal JSON string escaping for the token value. */
    private fun quote(value: String): String {
        val escaped = value.replace("\\", "\\\\").replace("\"", "\\\"")
        return "\"$escaped\""
    }
}
