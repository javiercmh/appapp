package com.wynh.appapp.ai

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.wynh.appapp.ai.network.ApiFailure
import com.wynh.appapp.ai.network.CustomEndpoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.InetAddress
import kotlin.coroutines.resume

/**
 * Android 17 lets an app reach the local network only with [PERMISSION]; without it a connection just times out.
 * App² needs it for one thing: a custom AI endpoint on the learner's own network.
 */
object LocalNetworkAccess {
    const val PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"

    fun restricted(context: Context): Boolean =
        Build.VERSION.SDK_INT >= 37 && context.checkSelfPermission(PERMISSION) != PackageManager.PERMISSION_GRANTED

    /** Whether [baseUrl] is on the local network. Loopback stays on the device. Blocking DNS: call off the main thread. */
    fun needed(baseUrl: String): Boolean {
        val host = baseUrl.toHttpUrlOrNull()?.host ?: return false
        if (host.endsWith(".local")) return true // Resolving it already needs the permission.
        val addresses = runCatching { InetAddress.getAllByName(host).toList() }.getOrDefault(emptyList())
        return addresses.any { !it.isLoopbackAddress && CustomEndpoint.isPrivateAddress(it) }
    }

    fun denied() = ApiFailure(ApiFailure.Kind.PERMISSION,
        "This server is on your local network. Allow Nearby devices for this app in Android settings, or save the service again and allow it.")

    /** Before saving a custom endpoint: asks for the permission when its address needs it, or throws [denied]. */
    suspend fun ensure(activity: ComponentActivity, url: String) {
        val base = CustomEndpoint.normalizeUrl(url) ?: return
        if (!restricted(activity) || !withContext(Dispatchers.IO) { needed(base) }) return
        if (!withContext(Dispatchers.Main) { request(activity) }) throw denied()
    }

    private suspend fun request(activity: ComponentActivity): Boolean = suspendCancellableCoroutine { continuation ->
        var launcher: androidx.activity.result.ActivityResultLauncher<String>? = null
        launcher = activity.activityResultRegistry.register("app2-local-network", ActivityResultContracts.RequestPermission()) { granted ->
            launcher?.unregister()
            if (continuation.isActive) continuation.resume(granted)
        }
        continuation.invokeOnCancellation { launcher.unregister() }
        launcher.launch(PERMISSION)
    }
}
