package com.wynh.appapp.updates

import android.content.Context
import android.content.res.ColorStateList
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.wynh.appapp.BuildConfig
import com.wynh.appapp.R
import com.wynh.appapp.ai.AppAiApplication
import com.wynh.appapp.settings.AppSettingsManager
import com.wynh.appapp.workspace.SubappMetadataLoader
import com.wynh.appapp.workspace.SubappRecord
import com.wynh.appapp.workspace.WorkspaceOperations
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Opt-in automatic update checker for subapps opened inside App².
 * Never runs in Chimera standalone builds; checks both the opened subapp and App² itself
 * at most once per 12-hour interval when enabled by the user.
 */
class SubappAutoUpdateChecker(
    private val activity: AppCompatActivity,
    root: LinearLayout,
    private val uiContextProvider: () -> Context = { activity },
    private val onVisibilityChanged: () -> Unit = {},
    private val notifyPageUpdates: () -> Unit
) {
    private val settings = AppSettingsManager(activity)
    private val indicators = SubappUpdateIndicators.of(activity)
    private val availability = UpdateAvailability.of(activity)
    private val checker = VersionUpdateChecker()
    private val bannerContainer = FrameLayout(activity).apply { visibility = View.GONE }
    private val banner: MaterialCardView = activity.layoutInflater
        .inflate(R.layout.view_subapp_update_banner, bannerContainer, false) as MaterialCardView
    private val bannerText: TextView = banner.findViewById(R.id.subapp_update_banner_text)
    private val bannerAction: MaterialButton = banner.findViewById(R.id.subapp_update_banner_action)
    private val bannerDismiss: ImageButton = banner.findViewById(R.id.subapp_update_banner_dismiss)

    val isBannerVisible: Boolean get() = bannerContainer.visibility == View.VISIBLE

    /** The page draws its own update screens (`updates.drawUpdates()`): checks continue, the banner stays hidden. */
    var pageDrawsUpdates = false
        set(value) { field = value; if (value) setBannerVisible(false) }

    private var activeRecord: SubappRecord? = null
    private var checkJob: Job? = null
    private var insetLeft = 0
    private var insetTop = 0
    private var insetRight = 0

    init {
        banner.visibility = View.VISIBLE
        bannerContainer.addView(
            banner,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        root.addView(
            bannerContainer,
            0,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        updateInsets(0, 0, 0)
    }

    fun updateInsets(left: Int, top: Int, right: Int) {
        insetLeft = left
        insetTop = top
        insetRight = right
        val margin = (12 * activity.resources.displayMetrics.density).toInt()
        val gap = (8 * activity.resources.displayMetrics.density).toInt()
        bannerContainer.setPadding(left + margin, top + gap, right + margin, gap)
    }

    fun applyTheme() {
        val ctx = uiContextProvider()
        bannerContainer.setBackgroundColor(ContextCompat.getColor(ctx, R.color.background))
        banner.setCardBackgroundColor(ContextCompat.getColor(ctx, R.color.surface_trust))
        banner.strokeColor = ContextCompat.getColor(ctx, R.color.chip_sync_border)
        bannerText.setTextColor(ContextCompat.getColor(ctx, R.color.on_surface))
        bannerAction.setTextColor(ContextCompat.getColor(ctx, R.color.accent_blue))
        bannerDismiss.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.on_surface_muted))
    }

    private fun setBannerVisible(visible: Boolean) {
        val next = if (visible) View.VISIBLE else View.GONE
        if (bannerContainer.visibility != next) {
            bannerContainer.visibility = next
            onVisibilityChanged()
        }
    }

    fun clear() {
        activeRecord = null
        checkJob?.cancel()
        checkJob = null
        setBannerVisible(false)
    }

    fun onStart(record: SubappRecord) {
        activeRecord = record
        resumeChainedUpdate(record)
        if (!settings.autoCheckUpdates) {
            setBannerVisible(false)
            return
        }
        renderBanner(record)
        if (checkJob?.isActive == true) return
        val now = System.currentTimeMillis()
        val subappDue = now - settings.lastSubappAutoCheckAtMillis(record.id) >= AppSettingsManager.AUTO_CHECK_INTERVAL_MS
        val hostDue = now - settings.lastHostAutoCheckAtMillis >= AppSettingsManager.AUTO_CHECK_INTERVAL_MS
        if (!subappDue && !hostDue) return

        checkJob = activity.lifecycleScope.launch {
            var changed = false
            val ai = (activity.application as? AppAiApplication)?.ai
            if (subappDue && !WorkspaceOperations.isBusy(record.workspaceDir) && ai?.hasRequest(record.id) != true) {
                try {
                    val result = withContext(Dispatchers.IO) {
                        val updater = WorkspaceUpdater(record.directory)
                        checker.SubappCheckSession(availability).check(record.id, updater)
                    }
                    settings.setLastSubappAutoCheckAtMillis(record.id, System.currentTimeMillis())
                    when (result) {
                        VersionUpdateChecker.SubappCheckResult.UpToDate -> {
                            if (indicators.available(record) != null) changed = true
                            indicators.clear(record.id)
                        }
                        VersionUpdateChecker.SubappCheckResult.Unlinked -> indicators.clear(record.id)
                        is VersionUpdateChecker.SubappCheckResult.Available -> {
                            val available = result.version
                            val stillApplicable = withContext(Dispatchers.IO) {
                                val updater = WorkspaceUpdater(record.directory)
                                val installed = updater.installed()
                                installed?.source == available.source &&
                                    VersionUpdateChecker.isApplicable(available, updater.currentVersion(), installed.commit)
                            }
                            if (stillApplicable) {
                                indicators.record(record.id, available, result.details)
                                UpdatePreloads.start(activity, record, result.details)
                                changed = true
                            } else {
                                indicators.clear(record.id)
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }

            if (hostDue) {
                val devBuild = BuildConfig.BUILD_TYPE == "dev"
                try {
                    val latest = withContext(Dispatchers.IO) { checker.hostRelease(devBuild) }
                    settings.lastHostAutoCheckAtMillis = System.currentTimeMillis()
                    val newer = latest?.isNewer(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE.toLong(), devBuild) == true
                    val prev = settings.cachedHostUpdate()?.tag
                    val nextRelease = if (newer) latest else null
                    settings.setCachedHostUpdate(nextRelease)
                    if (nextRelease?.tag != prev) changed = true
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }

            if (activeRecord?.id == record.id && settings.autoCheckUpdates) {
                renderBanner(record)
                if (changed) notifyPageUpdates()
            }
        }
    }

    /** After "Update both" restarted App², this app's update follows: at once unless something in it needs review. */
    private fun resumeChainedUpdate(record: SubappRecord) {
        val chained = ChainedUpdate.of(activity)
        // The library's queue may be updating it right now.
        if (record.id !in chained.due(only = record.id) || WorkspaceOperations.isBusy(record.workspaceDir)) return
        chained.done(record.id)
        UpdateController(activity, record, uiContext = uiContextProvider(), onClosed = {
            renderBanner(record)
            notifyPageUpdates()
        }).open(installUnlessWarned = true)
    }

    fun renderBanner(record: SubappRecord? = activeRecord) {
        val target = record ?: return
        if (!settings.autoCheckUpdates || pageDrawsUpdates) {
            setBannerVisible(false)
            return
        }
        val devBuild = BuildConfig.BUILD_TYPE == "dev"
        val subappAvailable = indicators.available(target)
            ?.takeIf { settings.dismissedSubappUpdateCommit(target.id) != it.commit }
        val hostRelease = settings.cachedHostUpdate()
            ?.takeIf {
                runCatching { it.isNewer(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE.toLong(), devBuild) }.getOrDefault(false) &&
                    settings.dismissedHostUpdateTag != it.tag
            }

        if (subappAvailable == null && hostRelease == null) {
            setBannerVisible(false)
            return
        }

        applyTheme()
        val uiCtx = uiContextProvider()
        val appName = SubappMetadataLoader.load(target.workspaceDir).name.ifBlank { "App" }
        bannerText.text = when {
            subappAvailable != null && hostRelease != null ->
                uiContextProvider().getString(R.string.subapp_update_banner_both, appName)
            subappAvailable != null ->
                "$appName ${subappAvailable.version} available"
            else -> hostRelease!!.devBuild?.let { uiContextProvider().getString(R.string.updates_banner_host_dev, it) }
                ?: uiContextProvider().getString(R.string.updates_banner_host, hostRelease.version)
        }
        bannerAction.setOnClickListener {
            val freshCtx = uiContextProvider()
            when {
                subappAvailable != null && hostRelease != null ->
                    UpdateBothSheet(activity, target, subappAvailable, hostRelease, checker, uiContext = freshCtx) {
                        UpdateController(activity, target, uiContext = freshCtx, onClosed = {
                            renderBanner(target)
                            notifyPageUpdates()
                        }).open()
                    }.show()
                subappAvailable != null -> UpdateController(activity, target, uiContext = freshCtx, onClosed = {
                    renderBanner(target)
                    notifyPageUpdates()
                }).open()
                hostRelease != null -> HostUpdateSheet(activity, hostRelease, checker, uiContext = freshCtx).show()
            }
        }
        bannerDismiss.setOnClickListener {
            subappAvailable?.let { settings.setDismissedSubappUpdateCommit(target.id, it.commit) }
            hostRelease?.let { settings.dismissedHostUpdateTag = it.tag }
            setBannerVisible(false)
        }
        updateInsets(insetLeft, insetTop, insetRight)
        setBannerVisible(true)
    }
}
