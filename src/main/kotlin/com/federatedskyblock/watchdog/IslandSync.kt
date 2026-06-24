package com.federatedskyblock.watchdog

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpHeaders
import java.io.File
import java.util.zip.ZipInputStream
import kotlin.system.exitProcess

/**
 * Downloads this server's island from the central service and deploys it to disk **before** BentoBox
 * loads its worlds.
 *
 * Run from [Watchdog.onLoad]: at that point all plugins' `onLoad` have run but no worlds are loaded
 * and no addon has enabled yet, so we can freely replace the `bskyblock_world` folder and seed the
 * BentoBox JSON database. When BentoBox enables (POSTWORLD) it then loads the island we placed.
 *
 * Identity is derived from pairing: central reads the owning player from the signed JWT we send as a
 * `Bearer` token, so this server only ever needs the token, not the player's UUID. If no token is
 * configured, or central has no island for this player yet (HTTP 404), we do nothing and let
 * BSkyBlock generate a fresh "classic" island.
 */
object IslandSync {

    suspend fun provision(plugin: Watchdog) {
        val baseUrl = CentralConfig.baseUrl(plugin)
        val token = CentralConfig.token(plugin)
        val worldName = plugin.config.getString("island.world-name")?.trim()?.takeIf { it.isNotEmpty() }
            ?: "bskyblock_world"

        if (baseUrl == null) {
            plugin.logger.warning("No central base-url configured; skipping island provisioning.")
            return
        }
        if (token == null) {
            plugin.logger.info("No central token configured — new/unpaired island; BSkyBlock will generate a classic island.")
            return
        }

        // This server is paired (it has a token), so it *must* load its island from central. A 404 is
        // the one benign case — central has no island for this player yet — and yields a fresh classic
        // island (handled below). Any other failure (401 bad/expired token, 5xx, central unreachable)
        // is fatal: starting anyway would generate or serve the wrong island and risk overwriting the
        // real one on save-back. We hard-exit so the misconfiguration is loud and unmissable rather
        // than silently booting a broken island. Fix CENTRAL_TOKEN / central, then restart.
        val worldBytes = try {
            fetch(plugin, "$baseUrl/island/world", token)
        } catch (e: Exception) {
            plugin.logger.severe(
                "FATAL: could not load the island world from central (${e.message}). This server is paired, " +
                    "so refusing to start without its island. Check CENTRAL_TOKEN and that central is reachable. " +
                    "Shutting down.",
            )
            exitProcess(1)
        }

        if (worldBytes == null) {
            plugin.logger.info("Central has no island for this player yet — BSkyBlock will generate a fresh classic island.")
            return
        }

        // Deploy the overworld: replace any existing folder so we mirror central exactly.
        val worldDir = File(plugin.server.worldContainer, worldName)
        plugin.logger.info("Deploying island world '$worldName' from central (${worldBytes.size} bytes)…")
        deleteRecursively(worldDir)
        worldDir.mkdirs()
        unzipInto(worldBytes, worldDir)

        // Deploy the matching BentoBox JSON database (island/player records). Overlaid onto the
        // existing database dir so BentoBox's own bootstrap files are preserved.
        val bentoBytes = try {
            fetch(plugin, "$baseUrl/island/bentobox", token)
        } catch (e: Exception) {
            plugin.logger.warning("Failed to fetch BentoBox data from central (${e.message}); the deployed world may have no island record.")
            null
        }
        if (bentoBytes != null) {
            val databaseDir = File(plugin.dataFolder.parentFile, "BentoBox/database")
            databaseDir.mkdirs()
            unzipInto(bentoBytes, databaseDir)
            plugin.logger.info("Deployed BentoBox island data (${bentoBytes.size} bytes).")
        } else {
            plugin.logger.warning("Island world deployed but central returned no BentoBox data.")
        }

        plugin.logger.info("Island provisioning complete.")
    }

    /** GETs [url] with a bearer [token]. Returns the body on 200, null on 404, throws otherwise. */
    private suspend fun fetch(plugin: Watchdog, url: String, token: String): ByteArray? {
        val response: HttpResponse = plugin.http.get(url) {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        return when (response.status.value) {
            200 -> response.readRawBytes()
            404 -> null
            else -> throw RuntimeException("central returned HTTP ${response.status.value} for $url")
        }
    }

    /** Extracts a zip [bytes] into [targetDir], guarding against zip-slip path traversal. */
    private fun unzipInto(bytes: ByteArray, targetDir: File) {
        val targetRoot = targetDir.canonicalFile
        ZipInputStream(bytes.inputStream()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                val outFile = File(targetRoot, entry.name).canonicalFile
                if (!outFile.path.startsWith(targetRoot.path + File.separator)) {
                    throw SecurityException("Zip entry escapes target directory: ${entry.name}")
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    outFile.outputStream().use { zip.copyTo(it) }
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
    }

    private fun deleteRecursively(file: File) {
        if (file.exists()) file.walkBottomUp().forEach { it.delete() }
    }
}
