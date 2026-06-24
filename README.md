# Watchdog

* When starting up, fetches the island world from the central server.
* Tracks every item movement (pickup/drop, chest ↔ player, container automation) and reports it to
  central's item ledger, which verifies it and rolls back (destroys) untracked/duped items.
* **Proxies player block actions to central, which is the sole authority** (the island has no recipes
  and decides no loot itself):
  * **Crafting** — the watchdog removes the server's crafting recipes; every craft is previewed and
    committed through central (`POST /inventory/craft`), which identifies the recipe and mints the
    result.
  * **Mining** — a broken block's natural drops are cancelled; central reads the block from its **own
    synced map** (so a block conjured via `/setblock` can't be mined for loot), evaluates the canonical
    vanilla loot table for *its* block (`POST /block/mine`), mints the drops into the ground pool, and
    the watchdog spawns them. A claimed tool must be in the player's tracked inventory, and its
    enchantments are read from those verified bytes (Fortune/Silk can't be forged); otherwise the mine
    is rejected and the block restored.
  * **Placing** — a placed block is verified against the player's ledger (`POST /block/place`); an
    unowned (duped) block is rolled back (un-placed and removed from the player).
* **Block persistence** — every legitimated placement/break is recorded by central as a per-island
  terrain overlay, which it materializes into the world it serves, so the island's blocks survive a
  restart (the watchdog stays a stateless renderer).
* These three proxies are **player-authenticated**: the acting player's session token is the `Bearer`
  credential, so it both authenticates the request and names the actor + island.