package app.overbay.allnotes.ui.workspace

import app.overbay.allnotes.data.HttpSyncProvider
import app.overbay.allnotes.data.LocalLoopbackSyncProvider
import app.overbay.allnotes.data.NoteRepository
import app.overbay.allnotes.data.SyncStatus
import app.overbay.allnotes.data.platformSynchronized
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
    private val queueLock = Any()
    private var debounceJob: Job? = null
    private var syncRunning = false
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
        if (!useRemoteHttp) {
            platformSynchronized(queueLock) { syncQueued = false }
        }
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
        val shouldStart = platformSynchronized(queueLock) {
            if (syncRunning) {
                syncQueued = true
                false
            } else {
                syncRunning = true
                true
            }
        }
        if (!shouldStart) return
        scope.launch {
            var released = false
            try {
                syncMutex.withLock {
                    onStatusChange(SyncStatus.SYNCING)
                    var result = run()
                    while (true) {
                        val runAgain = platformSynchronized(queueLock) {
                            if (syncQueued && repository.isRemoteSyncEnabled) {
                                syncQueued = false
                                true
                            } else {
                                syncQueued = false
                                syncRunning = false
                                released = true
                                false
                            }
                        }
                        if (!runAgain) break
                        result = repository.syncWithServer()
                    }
                    val finalStatus = when {
                        !repository.isRemoteSyncEnabled -> SyncStatus.LOCAL_READY
                        result.isSuccess -> SyncStatus.SYNCED
                        else -> SyncStatus.OFFLINE
                    }
                    onStatusChange(finalStatus)
                }
            } finally {
                if (!released) {
                    platformSynchronized(queueLock) {
                        syncRunning = false
                        syncQueued = false
                    }
                }
            }
        }
    }

    companion object {
        const val DEFAULT_SYNC_ENDPOINT = "https://notes.overbay.app/api/v1/sync"
    }
}
