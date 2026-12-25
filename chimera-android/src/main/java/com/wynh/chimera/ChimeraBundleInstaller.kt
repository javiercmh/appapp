package com.wynh.chimera

import android.content.Context
import com.wynh.appapp.host.HostCompatibility
import com.wynh.appapp.updates.UpdatePackage
import com.wynh.appapp.updates.UpdateReviewCopy
import com.wynh.appapp.updates.WorkspaceUpdater
import com.wynh.appapp.updates.safePath
import com.wynh.appapp.workspace.LibraryIndex
import com.wynh.appapp.workspace.LibraryState
import com.wynh.appapp.workspace.SubappRecord
import com.wynh.appapp.workspace.SubappRepository
import com.wynh.appapp.workspace.WorkspaceFiles
import com.wynh.appapp.workspace.WorkspaceHistoryManager
import com.wynh.appapp.workspace.WorkspaceManager
import com.wynh.appapp.workspace.WorkspaceOperations
import java.io.File
import java.io.InputStream

object ChimeraBundleInstaller {
    fun ensureInstalled(context: Context, config: ChimeraConfig = ChimeraConfig.load(context)): SubappRecord {
        val subappsRoot = File(context.filesDir, "subapps")
        val stageDir = File(context.cacheDir, "chimera-bundle-stage")
        return ensureInstalled(
            subappsRoot = subappsRoot,
            stageDir = stageDir,
            config = config,
            openAsset = { path -> context.assets.open("subapp/$path") },
            onFirstInstall = { appDir, workspaceDir ->
                val manager = WorkspaceManager(context, workspaceDir = workspaceDir)
                WorkspaceHistoryManager(context, appDirectory = appDir)
                    .captureInitialVersion(manager, config.name)
            }
        )
    }

    internal fun ensureInstalled(
        subappsRoot: File,
        stageDir: File,
        config: ChimeraConfig,
        openAsset: (String) -> InputStream,
        onFirstInstall: (appDir: File, workspaceDir: File) -> Unit = { _, _ -> }
    ): SubappRecord = synchronized(SubappRepository.operationLock) {
        subappsRoot.mkdirs()
        val appDir = File(subappsRoot, config.subappUuid)
        val workspaceDir = File(appDir, "workspace")
        appDir.mkdirs()

        WorkspaceOperations.recover(workspaceDir)
        val updater = WorkspaceUpdater(appDir)
        updater.recover()

        val installed = updater.installed()
        // A new APK brings a new bundle. Content the user updated in place since is kept when it is
        // newer than that bundle (a later version, or a later commit of the same one), so installing
        // the app never turns the content back.
        val seedMarker = File(appDir, "bundle-seed")
        val seedKey = "${config.version}|${config.commit}"
        val bundleIsNew = !seedMarker.isFile || seedMarker.readText() != seedKey
        val bundleDiffers = installed == null || installed.commit != config.commit || installed.version != config.version
        val bundleIsNotOlder = installed == null ||
            (UpdateReviewCopy.compareVersions(config.version, installed.version) ?: 0) >= 0
        val updatedPast = installed != null && installed.version == config.version && config.commitTime != null &&
            (ContentUpdateRecord.time(appDir, installed.commit) ?: 0) > config.commitTime
        val needsInstall = !File(workspaceDir, "index.html").isFile || installed == null ||
            (bundleDiffers && bundleIsNew && bundleIsNotOlder && !updatedPast)

        if (needsInstall) {
            stageDir.deleteRecursively()
            check(stageDir.mkdirs() || stageDir.isDirectory) { "Could not create bundle staging directory" }
            try {
                for (rawPath in config.files) {
                    val path = safePath(rawPath)
                    val target = File(stageDir, path)
                    check(target.parentFile!!.mkdirs() || target.parentFile!!.isDirectory)
                    openAsset(path).use { input ->
                        target.outputStream().use { output -> input.copyTo(output) }
                    }
                }
                val manifestFile = File(stageDir, "manifest.json")
                require(manifestFile.isFile) { "Bundled subapp is missing manifest.json" }
                val pkg = UpdatePackage.parse(manifestFile.readText(Charsets.UTF_8))

                val firstInstall = !File(workspaceDir, "index.html").isFile
                if (firstInstall) {
                    // Seed minimal files so WorkspaceUpdater's pre-install backup sees a valid workspace.
                    check(workspaceDir.mkdirs() || workspaceDir.isDirectory)
                    File(stageDir, "index.html").copyTo(File(workspaceDir, "index.html"), overwrite = true)
                    manifestFile.copyTo(File(workspaceDir, "manifest.json"), overwrite = true)
                    updater.install(
                        pkg = pkg,
                        files = stageDir,
                        commit = config.commit,
                        hostCompatibilityLevel = HostCompatibility.LEVEL.toLong(),
                        acceptMismatch = true
                    )
                } else {
                    WorkspaceOperations.run(workspaceDir, replacement = true) {
                        updater.install(
                            pkg = pkg,
                            files = stageDir,
                            commit = config.commit,
                            hostCompatibilityLevel = HostCompatibility.LEVEL.toLong(),
                            acceptMismatch = true
                        )
                    }
                }
            } finally {
                stageDir.deleteRecursively()
            }
        }

        if (!seedMarker.isFile || seedMarker.readText() != seedKey) seedMarker.writeText(seedKey)

        publishLibrary(subappsRoot, appDir, workspaceDir, config.subappUuid, onFirstInstall)


        return@synchronized SubappRecord(config.subappUuid, appDir)
    }

    /**
     * Registers the installed app with the shared runtime's library. `migration_complete` is written
     * last and marks the whole step done, so an interrupted first launch repeats every idempotent
     * part on the next launch instead of being skipped because the workspace already exists.
     */
    private fun publishLibrary(
        subappsRoot: File,
        appDir: File,
        workspaceDir: File,
        subappUuid: String,
        onFirstInstall: (appDir: File, workspaceDir: File) -> Unit
    ) {
        val marker = File(subappsRoot, "migration_complete")
        if (marker.isFile) return
        val index = LibraryIndex(File(subappsRoot, "index.json"))
        val state = index.read()
        if (state !is LibraryState.Loaded || subappUuid !in state.ids) {
            // Keeps any readable identities and appends this app; a damaged index is copied aside first.
            index.recover(listOf(subappUuid))
        }
        onFirstInstall(appDir, workspaceDir)
        WorkspaceFiles.atomicWrite(marker, subappUuid.toByteArray(Charsets.UTF_8))
    }
}
