package com.wynh.appapp.grants

/** Keys accepted by the legacy setPermission bridge. */
enum class SubappCapability(val key: String) {
    AI("ai"),
    NOTIFICATIONS("notifications"),

    /** Contacting hosts other than the subapp's own origin (remote scripts, APIs, WebSockets). */
    NETWORK("network");

    companion object {
        fun fromKey(key: String): SubappCapability? = entries.firstOrNull { it.key == key }
    }
}
