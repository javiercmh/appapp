package com.wynh.appapp.updates

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.wynh.appapp.workspace.WorkspaceActionController
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Installs accepted subapp updates one after another, surviving rotation, while the library stays
 * usable. It has its own operation controller, so other library actions are neither blocked nor
 * refused; workspace reservations still keep two operations off the same app.
 */
class SubappUpdateQueue(application: Application) : AndroidViewModel(application) {
    sealed interface Status {
        val active: Boolean get() = true
        data object Waiting : Status
        /** [fraction] (0..1) of the download; null while installing. */
        data class Running(val fraction: Float?) : Status
        /** Kept until the update is tried again. */
        data class Failed(val message: String) : Status { override val active get() = false }
    }
    /** A finished update; [error] is null when it succeeded. */
    data class Outcome(val id: String, val name: String, val version: String, val error: String?, val sequence: Long)
    data class State(val apps: Map<String, Status> = emptyMap(), val outcomes: List<Outcome> = emptyList())

    private val value = MutableStateFlow(State())
    val state = value.asStateFlow()
    private val runner = WorkspaceActionController(application)
    private val waiting = ArrayDeque<UpdateController.Installation>()
    private var current: UpdateController.Installation? = null
    private var sequence = 0L

    init { viewModelScope.launch { runner.state.collect { observe() } } }

    fun isActive(id: String) = value.value.apps[id]?.active == true
    fun acknowledge(outcome: Outcome) { value.update { it.copy(outcomes = it.outcomes - outcome) } }

    internal fun enqueue(install: UpdateController.Installation) {
        if (isActive(install.record.id)) { install.cleanup(); return }
        waiting.add(install)
        set(install.record.id, Status.Waiting)
        next()
    }

    private fun set(id: String, status: Status) { value.update { it.copy(apps = it.apps + (id to status)) } }

    private fun next() {
        while (current == null) {
            val install = waiting.removeFirstOrNull() ?: return
            val refusal = install.refusal()
            if (refusal != null) { install.cleanup(); finish(install, refusal); continue }
            current = install
            install.start(runner)
            observe()
        }
    }

    private fun observe() {
        val install = current ?: return
        val state = runner.state.value
        if (state.busy) {
            val fraction = if (state.detail == UpdateReviewCopy.installProgress) null else state.fraction ?: 0f
            set(install.record.id, Status.Running(fraction))
            return
        }
        current = null
        state.completions.forEach { runner.acknowledge(it.id) }
        runner.clear()
        finish(install, if (state.error) state.message else null)
        next()
    }

    private fun finish(install: UpdateController.Installation, error: String?) {
        val id = install.record.id
        // Here rather than on a screen: the queue also finishes while the library is not visible.
        ChainedUpdate.of(getApplication()).done(id)
        value.update {
            it.copy(apps = if (error == null) it.apps - id else it.apps + (id to Status.Failed(error)),
                outcomes = it.outcomes + Outcome(id, install.name, install.version, error, ++sequence))
        }
    }

    /** The running update finishes on its own; the ones still waiting are dropped. */
    override fun onCleared() { waiting.forEach { it.cleanup() }; waiting.clear() }
}
