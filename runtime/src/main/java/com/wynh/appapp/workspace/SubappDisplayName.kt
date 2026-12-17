package com.wynh.appapp.workspace

import android.content.Context
import com.wynh.appapp.runtime.R
import org.json.JSONObject
import java.io.File

/** The subapp's own manifest name, shortened for dialogs. It is publisher-controlled text. */
internal fun subappDisplayName(context: Context, appId: String): String {
    val name = runCatching {
        JSONObject(File(context.filesDir, "subapps/$appId/workspace/manifest.json").readText()).optString("name")
    }.getOrNull().orEmpty().replace(Regex("\\s+"), " ").trim()
    return if (name.isEmpty()) context.getString(R.string.library_untitled)
    else if (name.length > 60) name.take(60) + "…" else name
}
