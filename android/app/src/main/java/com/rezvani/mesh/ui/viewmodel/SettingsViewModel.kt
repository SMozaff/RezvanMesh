package com.rezvani.mesh.ui.viewmodel

import android.app.Application
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.net.Uri
import com.rezvani.mesh.data.repositories.HistoryArchive
import kotlinx.coroutines.CancellationException
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.rezvani.mesh.BuildConfig
import com.rezvani.mesh.MeshServiceConnection
import com.rezvani.mesh.data.DbKeyProvider
import com.rezvani.mesh.data.repositories.MessageRepository
import com.rezvani.mesh.ui.components.PowerState
import com.rezvani.mesh.utils.LocaleHelper
import com.rezvani.mesh.utils.PowerProfileManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

class SettingsViewModel(application: Application) : AndroidViewModel(application) {

    private val context: Context = application.applicationContext

    // Per-install, Keystore-backed key -- see DbKeyProvider. Every ViewModel
    // that opens AppDatabase calls the same provider, so there is exactly one
    // source of truth for the passphrase instead of a literal repeated at
    // each call site.
    private val dbPassphrase = DbKeyProvider.getOrCreateKey(application)
    private val messageRepo = MessageRepository(application, dbPassphrase)

    private val _uiState = MutableStateFlow(SettingsUiState())
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

    init {
        loadSettings()
        observeAutoPowerState()
    }

    private fun loadSettings() {
        val prefs = context.getSharedPreferences("rezvan_settings", Context.MODE_PRIVATE)
        _uiState.value = _uiState.value.copy(
            darkMode = prefs.getBoolean("dark_mode", true),
            currentLanguage = LocaleHelper.getSavedLanguage(context),
            nodeId = "Unknown", // populated once the engine is up -- see observeAutoPowerState
            powerOverride = prefs.getString("power_override", null)?.let {
                runCatching { PowerState.valueOf(it) }.getOrNull()
            },
            autoExpireIncompleteMedia = prefs.getBoolean("auto_expire_incomplete_media", false),
            versionName = BuildConfig.VERSION_NAME,
            versionCode = BuildConfig.VERSION_CODE,
            buildVariant = BuildConfig.BUILD_VARIANT
        )
        refreshStorageUsed()
    }

    /**
     * Polls the live engine power state so the "Auto" row reflects what the
     * radio is actually doing (battery-driven, possibly overridden), instead
     * of a fixed placeholder. Cancels automatically with viewModelScope.
     *
     * Also picks up the canonical Node ID (SHA-256 of the derived Ed25519
     * public key, from the engine itself) the first time the engine becomes
     * available, rather than independently recomputing it in Kotlin from the
     * raw seed -- that used to produce a *different* value than the one the
     * engine actually puts on the wire (security audit finding #8).
     */
    private fun observeAutoPowerState() {
        viewModelScope.launch {
            var nodeIdLoaded = false
            while (true) {
                val ptr = MeshServiceConnection.meshCorePtr.value
                if (ptr != null && ptr != 0L) {
                    val raw = com.rezvani.mesh.MeshCore.nativeGetPowerState(ptr)
                    PowerState.values().getOrNull(raw)?.let { live ->
                        if (_uiState.value.autoPowerState != live) {
                            _uiState.value = _uiState.value.copy(autoPowerState = live)
                        }
                    }
                    if (!nodeIdLoaded) {
                        com.rezvani.mesh.MeshCore.nativeGetNodeId(ptr)?.let { bytes ->
                            val hex = bytes.joinToString("") { "%02x".format(it) }
                            _uiState.value = _uiState.value.copy(nodeId = hex)
                            nodeIdLoaded = true
                        }
                    }
                }
                delay(2000L)
            }
        }
    }

    /**
     * Real on-disk usage includes the encrypted message database and the app
     * cache directory. Cache files are included so this remains accurate if a
     * future feature writes temporary media or diagnostics outside the DB.
     */
    fun refreshStorageUsed() {
        viewModelScope.launch {
            val bytes = withContext(Dispatchers.IO) {
                val dbFile = context.getDatabasePath("rezvan_mesh.db")
                val dbBytes = if (dbFile.exists()) dbFile.length() else 0L
                val cacheBytes = runCatching {
                    context.cacheDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                }.getOrDefault(0L)
                dbBytes + cacheBytes
            }
            val receipts = withContext(Dispatchers.IO) { runCatching { messageRepo.receiptLedgerUsage() }.getOrNull() }
            val media = withContext(Dispatchers.IO) { runCatching { messageRepo.mediaUsage() }.getOrNull() }
            _uiState.value = _uiState.value.copy(storageUsed = formatBytes(bytes), receiptUsage = receipts, mediaUsage = media)
        }
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1L shl 30 -> String.format("%.1f GB", bytes / (1L shl 30).toDouble())
        bytes >= 1L shl 20 -> String.format("%.1f MB", bytes / (1L shl 20).toDouble())
        bytes >= 1L shl 10 -> String.format("%.1f KB", bytes / (1L shl 10).toDouble())
        else -> "$bytes B"
    }

    fun exportIdentity(uri: Uri, password: CharArray) {
        if (_uiState.value.archiveBusy) {
            password.fill('\u0000')
            return
        }
        _uiState.value = _uiState.value.copy(archiveBusy = true, archiveStatus = null)
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val seed = com.rezvani.mesh.backup.IdentityBackupHelper.loadSeed(context)
                        ?: error("Identity unavailable")
                    try {
                        val node = com.rezvani.mesh.MeshCore.nativeIdentityNodeId(seed)
                            ?: error("Cannot derive mesh identity")
                        val output = context.contentResolver.openOutputStream(uri, "w")
                            ?: error("Cannot open identity archive destination")
                        output.use { com.rezvani.mesh.backup.IdentityArchive.write(seed, node, password, it) }
                    } finally {
                        seed.fill(0)
                    }
                }
                _uiState.value = _uiState.value.copy(archiveStatus = "Encrypted identity file saved. Keep the file and password separate.")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _uiState.value = _uiState.value.copy(archiveStatus = "Identity export failed. Discard any partial file.")
            } catch (_: UnsatisfiedLinkError) {
                _uiState.value = _uiState.value.copy(archiveStatus = "Native identity support is unavailable.")
            } finally {
                password.fill('\u0000')
                _uiState.value = _uiState.value.copy(archiveBusy = false)
            }
        }
    }

    fun historyArchive(uri: Uri, password: CharArray, restore: Boolean) {
        if (_uiState.value.archiveBusy) {
            password.fill('\u0000')
            return
        }
        _uiState.value = _uiState.value.copy(archiveBusy = true, archiveStatus = null)
        viewModelScope.launch {
            try {
                val status = withContext(Dispatchers.IO) {
                    val seed = com.rezvani.mesh.backup.IdentityBackupHelper.loadSeed(context)
                        ?: error("Original mesh identity unavailable")
                    val owner = try {
                        com.rezvani.mesh.MeshCore.nativeIdentityNodeId(seed)?.joinToString("") { "%02x".format(it) }
                            ?: error("Cannot derive mesh identity")
                    } finally {
                        seed.fill(0)
                    }
                    if (restore) {
                        val input = context.contentResolver.openInputStream(uri) ?: error("Cannot open archive")
                        val snapshot = input.use { HistoryArchive.read(it, password) }
                        val count = messageRepo.restoreHistory(snapshot, owner)
                        "History restored: $count new rows. Existing records unchanged."
                    } else {
                        val snapshot = messageRepo.snapshotHistory(owner)
                        val output = context.contentResolver.openOutputStream(uri, "w") ?: error("Cannot open archive destination")
                        output.use { HistoryArchive.write(snapshot, password, it) }
                        "Encrypted history archive saved."
                    }
                }
                _uiState.value = _uiState.value.copy(archiveStatus = status)
                refreshStorageUsed()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _uiState.value = _uiState.value.copy(archiveStatus =
                    if (restore) "Restore rejected: wrong password, identity, capacity, conflict or invalid archive. Existing history is unchanged."
                    else "Export failed: history may exceed capacity or contain unsupported records. Discard any partial archive.")
            } finally {
                password.fill('\u0000')
                _uiState.value = _uiState.value.copy(archiveBusy = false)
            }
        }
    }

    fun toggleDarkMode() {
        val newMode = !_uiState.value.darkMode
        _uiState.value = _uiState.value.copy(darkMode = newMode)
        context.getSharedPreferences("rezvan_settings", Context.MODE_PRIVATE)
            .edit().putBoolean("dark_mode", newMode).apply()
    }

    fun setLanguage(code: String) {
        LocaleHelper.saveLanguage(context, code)
        _uiState.value = _uiState.value.copy(currentLanguage = code)
    }

    fun setPowerOverride(state: PowerState) {
        context.getSharedPreferences("rezvan_settings", Context.MODE_PRIVATE)
            .edit().putString("power_override", state.name).apply()
        _uiState.value = _uiState.value.copy(powerOverride = state)
    }

    fun clearPowerOverride() {
        context.getSharedPreferences("rezvan_settings", Context.MODE_PRIVATE)
            .edit().remove("power_override").apply()
        _uiState.value = _uiState.value.copy(powerOverride = null)
    }

    fun openSystemPowerSettings() {
        PowerProfileManager.openBatterySaverSettings(context)
    }

    fun setAutoExpireIncompleteMedia(enabled: Boolean) {
        context.getSharedPreferences("rezvan_settings", Context.MODE_PRIVATE)
            .edit().putBoolean("auto_expire_incomplete_media", enabled).apply()
        _uiState.value = _uiState.value.copy(autoExpireIncompleteMedia = enabled)
    }

    /** Deletes messages older than 30 days, then refreshes the storage figure. */
    fun clearOldMessages() {
        viewModelScope.launch {
            val cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(30)
            try {
                val count = withContext(Dispatchers.IO) { messageRepo.cleanupOldMessages(cutoff) }
                _uiState.value = _uiState.value.copy(archiveStatus = "$count old rows removed; receipt history retained. Database space is reusable.")
                refreshStorageUsed()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _uiState.value = _uiState.value.copy(archiveStatus = "Retention failed; no partial group was removed.")
            }
        }
    }
}

data class SettingsUiState(
    val darkMode: Boolean = true,
    val currentLanguage: String = "fa",
    val nodeId: String = "Unknown",
    val powerOverride: PowerState? = null,
    val autoPowerState: PowerState = PowerState.BALANCED,
    val storageUsed: String = "Calculating...",
    val receiptUsage: Int? = null,
    val mediaUsage: Int? = null,
    val autoExpireIncompleteMedia: Boolean = false,
    val archiveBusy: Boolean = false,
    val archiveStatus: String? = null,
    val versionName: String = "",
    val versionCode: Int = 0,
    val buildVariant: String = ""
)