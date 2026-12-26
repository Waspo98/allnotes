package app.overbay.allnotes.ui.workspace

import app.overbay.allnotes.data.HttpSyncProvider
import app.overbay.allnotes.data.LocalLoopbackSyncProvider
import app.overbay.allnotes.data.NoteRepository
import app.overbay.allnotes.data.SyncStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Coordinates manual, startup, and debounced background synchronization for [WorkspaceViewModel].
 */
internal class WorkspaceSyncController(
    private val repository: NoteRepository,
    private val scope: CoroutineScope,
    private val onStatusChange: (SyncStatus) -> Unit,
    private val onSettingsSaved: (endpointUrl: String, useRemoteHttp: Boolean) -> Unit
) {
    private val syncMutex = Mutex()
    private var debounceJob: Job? = null
    private var syncQueued = false

    fun syncOnLaunchIfEnabled() {
        if (!repository.isRemoteSyncEnabled) {
            onStatusChange(SyncStatus.LOCAL_READY)
            return
        }
        enqueueSync {
            repository.syncOnLaunch(
                pushLocalIfAhead = repository.preferences.value.autoSyncOnEdit
            )
        }
    }

    fun scheduleAutoSyncIfEnabled(preferences: app.overbay.allnotes.model.WorkspacePreferences) {
        if (!preferences.autoSyncOnEdit || !repository.isRemoteSyncEnabled) return
        debounceJob?.cancel()
        debounceJob = scope.launch {
            delay(1500L)
            enqueueSync { repository.syncWithServer() }
        }
    }

    fun saveSettingsAndSync(
        endpointUrl: String,
        useRemoteHttp: Boolean,
        authToken: String,
        autoSync: Boolean
    ) {
        debounceJob?.cancel()
        val cleanUrl = endpointUrl.trim().ifEmpty { DEFAULT_SYNC_ENDPOINT }
        val cleanToken = authToken.trim()
        repository.updatePreferences {
            it.copy(
                syncEndpointUrl = cleanUrl,
                useRemoteHttpSync = useRemoteHttp,
                syncAuthToken = cleanToken,
                autoSyncOnEdit = autoSync,
                syncDefaultsMigrated = true
            )
        }
        val provider = if (useRemoteHttp) {
            HttpSyncProvider(cleanUrl, authTokenProvider = { repository.preferences.value.syncAuthToken })
        } else {
            LocalLoopbackSyncProvider(cleanUrl)
        }
        repository.configureSyncProvider(provider)
        onSettingsSaved(cleanUrl, useRemoteHttp)
        triggerManualSync()
    }

    fun triggerManualSync() {
        debounceJob?.cancel()
        if (!repository.isRemoteSyncEnabled) {
            repository.flushPendingWrites()
            onStatusChange(SyncStatus.LOCAL_READY)
            return
        }
        enqueueSync { repository.syncWithServer() }
    }

    private fun enqueueSync(run: suspend () -> Result<*>) {
        if (syncMutex.isLocked) {
            syncQueued = true
            return
        }
        scope.launch {
            syncMutex.withLock {
                onStatusChange(SyncStatus.SYNCING)
                var result = run()
                while (syncQueued) {
                    syncQueued = false
                    result = repository.syncWithServer()
                }
                onStatusChange(if (result.isSuccess) SyncStatus.SYNCED else SyncStatus.OFFLINE)
            }
        }
    }

    companion object {
        const val DEFAULT_SYNC_ENDPOINT = "https://notes.overbay.app/api/v1/sync"
    }
}
