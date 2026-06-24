package com.federatedskyblock.watchdog

import org.bukkit.configuration.file.YamlConfiguration
import java.io.File

/**
 * Applies this server's island world topology to the BSkyBlock addon config.
 *
 * By design this island server only runs the overworld (`bskyblock_world`); the island nether and
 * end are disabled. That choice is expressed per-deployment in `docker-compose.yml` (the
 * `BSKYBLOCK_NETHER` / `BSKYBLOCK_END` env vars), not baked into the generated server data — so we
 * enforce it here, in [Watchdog.onLoad], before BentoBox enables and reads the addon config.
 *
 * Writing in `onLoad` matters: it runs before any addon enables, so the keys are already present
 * when BSkyBlock first generates its config (BentoBox fills in the remaining defaults), and on later
 * boots we just flip the two keys while preserving everything else.
 */
object WorldConfig {

    fun apply(plugin: Watchdog) {
        val netherEnabled = flag("BSKYBLOCK_NETHER", plugin.config.getBoolean("island.nether", false))
        val endEnabled = flag("BSKYBLOCK_END", plugin.config.getBoolean("island.end", false))

        val configFile = File(plugin.dataFolder.parentFile, "BentoBox/addons/BSkyBlock/config.yml")
        // loadConfiguration returns an empty config if the file does not exist yet (first boot).
        val yaml = YamlConfiguration.loadConfiguration(configFile)

        yaml.set("world.nether.generate", netherEnabled)
        yaml.set("world.nether.islands", netherEnabled)
        yaml.set("world.end.generate", endEnabled)
        yaml.set("world.end.islands", endEnabled)

        configFile.parentFile?.mkdirs()
        yaml.save(configFile)
        plugin.logger.info("BSkyBlock world config applied (nether=$netherEnabled, end=$endEnabled).")
    }

    /** Reads a boolean env override, falling back to [default] when unset/blank. */
    private fun flag(env: String, default: Boolean): Boolean =
        System.getenv(env)?.trim()?.takeIf { it.isNotEmpty() }?.toBooleanStrictOrNull() ?: default
}
