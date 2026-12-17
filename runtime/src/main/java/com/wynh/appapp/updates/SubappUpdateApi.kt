package com.wynh.appapp.updates

import com.google.gson.JsonObject

/**
 * Updates without host screens, behind `updates.review()`, `install()`, `result()`, `hostReview()`,
 * `installHost()` and `setAutoCheck()` (host level 14). The subapp draws the review, the progress and the
 * outcome; every value is data (versions, notes, file lists, codes), never host-written prose.
 */
interface SubappUpdateApi {
    /**
     * Checks the app's source now and describes the update it offers: `{status: "available", token, …}`,
     * `{status: "up_to_date", version}` or `{status: "not_linked"}`.
     */
    suspend fun review(): JsonObject

    /**
     * Installs the update [token] names, with a recovery snapshot in version history. [progress] reports
     * `"download"` with a fraction, then `"install"`. Replacing the files reloads the page, usually before
     * the reply arrives: the reloaded page reads the outcome with [takeResult].
     */
    suspend fun install(token: String, progress: (phase: String, fraction: Float?) -> Unit): JsonObject

    /** The outcome of the last bridged install of this app, once: `{updated, version}`, `{error: {code, message}}` or `{none}`. */
    fun takeResult(): JsonObject

    /** App²'s own pending update: `{available: false}` or `{available: true, version, devBuild?, installed, size?, notes: [{heading, text}]}`. */
    suspend fun hostReview(): JsonObject

    /**
     * Downloads App²'s update ([progress] `"download"` with a fraction) and hands it to Android's package
     * installer, whose confirmation is the system's own screen. Resolves `{installing: true}`.
     */
    suspend fun installHost(progress: (phase: String, fraction: Float?) -> Unit): JsonObject

    fun setAutoCheck(enabled: Boolean)

    /** The page draws updates itself: App² shows no update banner over it for the rest of this session. */
    fun pageDrawsUpdates()
}

/** A bridged update call that cannot complete; [code] is what the page shows its own message for. */
class UpdateApiException(val code: String, message: String) : Exception(message)
