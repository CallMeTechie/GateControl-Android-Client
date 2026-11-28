package com.gatecontrol.android.quickactions

/**
 * Which pinned button shows its device's badge (e.g. the battery of a lock or
 * a car) — pure, unit-tested.
 *
 * A plugin puts the badge on one action of a device only (the one carrying
 * its widget, e.g. a car's climate, a lock's switch). The badge says
 * something about the whole device, so every button of that device may show
 * it — „Haustür öffnen“ the lock's battery, „Verriegelt“ the car's charge
 * level. With several buttons of one device in a row it would repeat: only
 * the first of them in the arranged order shows it.
 */
object QuickActionTileBadges {

    /**
     * The badge per shown button ([QuickActionItem.key] → badge) for [tiles]
     * in the arranged order. A button's own badge wins; else that of the
     * first action of its device in [actions] (the server's list), then in
     * [tiles] (pins kept while the list is not loaded) that has one. Only the
     * first button of each device gets one.
     */
    fun of(tiles: List<QuickActionItem>, actions: List<QuickActionItem>): Map<String, QuickActionBadgeView> {
        val byDevice = LinkedHashMap<String, QuickActionBadgeView>()
        for (item in actions + tiles) {
            if (item.deviceKey in byDevice) continue
            QuickActionBadgeView.of(item)?.let { byDevice[item.deviceKey] = it }
        }
        val seen = HashSet<String>()
        val out = LinkedHashMap<String, QuickActionBadgeView>()
        for (tile in tiles) {
            if (!seen.add(tile.deviceKey)) continue
            (QuickActionBadgeView.of(tile) ?: byDevice[tile.deviceKey])?.let { out[tile.key] = it }
        }
        return out
    }
}
