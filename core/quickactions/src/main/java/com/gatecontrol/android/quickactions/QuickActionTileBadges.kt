package com.gatecontrol.android.quickactions

/**
 * Which pinned button shows its device's badge (e.g. the battery of a lock or
 * a car) — pure, unit-tested.
 *
 * A plugin puts the badge on one action of a device only (the one carrying
 * its widget, e.g. a car's climate, a lock's switch). A badge with a value
 * („40 %“) says something about the whole device, so every button of that
 * device may show it — „Haustür öffnen“ the lock's battery, „Verriegelt“ the
 * car's charge level. With several buttons of one device in a row it would
 * repeat: only the first of them in the arranged order shows it.
 *
 * A badge without a value (a mere symbol, e.g. a shield or a server) is not
 * passed on to the device's other buttons: it stays on the button whose own
 * action carries it, as before the device rule.
 */
object QuickActionTileBadges {

    /**
     * The badge per shown button ([QuickActionItem.key] → badge) for [tiles]
     * in the arranged order. A button's own badge wins; else, on the first
     * button of each device, the value badge of the first action of its
     * device in [actions] (the server's list), then in [tiles] (pins kept
     * while the list is not loaded) that has one. A value badge shows on the
     * device's first button only; an own badge without a value always shows
     * on its own button.
     */
    fun of(tiles: List<QuickActionItem>, actions: List<QuickActionItem>): Map<String, QuickActionBadgeView> {
        val byDevice = LinkedHashMap<String, QuickActionBadgeView>()
        for (item in actions + tiles) {
            if (item.deviceKey in byDevice) continue
            if (hasValue(item)) QuickActionBadgeView.of(item)?.let { byDevice[item.deviceKey] = it }
        }
        val seen = HashSet<String>()
        val out = LinkedHashMap<String, QuickActionBadgeView>()
        for (tile in tiles) {
            val own = QuickActionBadgeView.of(tile)
            if (!seen.add(tile.deviceKey)) {
                // A symbol without a value is the button's own, not the device's: kept as before.
                if (own != null && !hasValue(tile)) out[tile.key] = own
                continue
            }
            (own ?: byDevice[tile.deviceKey])?.let { out[tile.key] = it }
        }
        return out
    }

    /** The action's badge has a value („40 %“), not just a symbol. */
    private fun hasValue(item: QuickActionItem) = !item.widget?.badge?.value.isNullOrBlank()
}
