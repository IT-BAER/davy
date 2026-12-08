package com.davy.ui.viewmodels

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.davy.R
import com.davy.data.local.entity.FileEntryEntity
import com.davy.data.local.entity.FilePinEntity
import com.davy.data.remote.webdav.DavPaths
import com.davy.data.repository.AccountRepository
import com.davy.data.repository.FileRepository
import com.davy.files.FileCacheSettings
import com.davy.files.PinSyncWorker
import com.davy.sync.AccountSyncConfigurationManager
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.IOException
import java.time.LocalDate
import javax.inject.Inject

/** Folder browser, pins and cache settings of one account's files (R19). */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class FilesViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repository: FileRepository,
    private val accountRepository: AccountRepository,
    private val syncConfiguration: AccountSyncConfigurationManager,
) : ViewModel() {

    /** [size] is null while it is being calculated and negative when it could not be read. */
    data class PinPrompt(val entry: FileEntryEntity, val size: Long?)

    data class UiState(
        val path: String = "",
        val children: List<FileEntryEntity> = emptyList(),
        val loading: Boolean = false,
        val error: String? = null,
        val pinPrompt: PinPrompt? = null,
        /** File or folder without a public link, waiting for password and expiry. */
        val sharePrompt: FileEntryEntity? = null,
        val sharing: Boolean = false,
        val message: String? = null,
    )

    private val accountId = MutableStateFlow<Long?>(null)
    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val _cacheLimitMb = MutableStateFlow(FileCacheSettings.limitMb(context))
    val cacheLimitMb: StateFlow<Int> = _cacheLimitMb.asStateFlow()

    val pins: StateFlow<List<FilePinEntity>> = accountId.filterNotNull()
        .flatMapLatest { repository.pins(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val cacheSize: StateFlow<Long> = accountId.filterNotNull()
        .flatMapLatest { repository.cacheSize(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0L)
    val pinnedSize: StateFlow<Long> = accountId.filterNotNull()
        .flatMapLatest { repository.pinnedSize(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0L)
    val pinsWifiOnly: StateFlow<Boolean> = accountId.filterNotNull()
        .flatMapLatest { id -> accountRepository.getByIdFlow(id).map { it?.filesPinsWifiOnly == true } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** Share links exist only on Nextcloud (R21). */
    val isNextcloud: StateFlow<Boolean> = accountId.filterNotNull()
        .map { runCatching { repository.isNextcloud(it) }.getOrDefault(false) }
        .flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    private val id get() = accountId.value ?: -1L

    fun load(accountId: Long) {
        if (this.accountId.value == accountId) return
        this.accountId.value = accountId
        open("")
    }

    fun open(path: String) {
        _state.update { it.copy(path = path, children = emptyList(), loading = true, error = null) }
        viewModelScope.launch(Dispatchers.IO) {
            val listing = repository.listChildren(id, path)
            _state.update { if (it.path == path) it.copy(children = listing.children) else it }
            if (listing.needsRefresh) refreshFolder(path) else _state.update { it.copy(loading = false) }
        }
    }

    /** Back to the parent folder; false at the root, so the caller can leave the screen. */
    fun up(): Boolean {
        val path = _state.value.path
        if (path.isEmpty()) return false
        open(DavPaths.parentPath(path))
        return true
    }

    fun refresh() {
        val path = _state.value.path
        _state.update { it.copy(loading = true, error = null) }
        viewModelScope.launch(Dispatchers.IO) { refreshFolder(path) }
    }

    private suspend fun refreshFolder(path: String) {
        try {
            val children = repository.refreshChildren(id, path)
            _state.update { if (it.path == path) it.copy(children = children, loading = false) else it }
        } catch (e: IOException) {
            Timber.w(e, "Listing %s failed", path)
            _state.update { if (it.path == path) it.copy(loading = false, error = e.message ?: e.javaClass.simpleName) else it }
        }
    }

    /** Files pin at once; folders first show their total size, because a folder can be large. */
    fun togglePin(entry: FileEntryEntity, pinnedDirectly: Boolean) {
        if (pinnedDirectly) {
            viewModelScope.launch(Dispatchers.IO) {
                repository.unpin(id, entry.path)
                repository.evict()
            }
            return
        }
        if (!entry.isDir) {
            pinNow(entry)
            return
        }
        _state.update { it.copy(pinPrompt = PinPrompt(entry, null)) }
        viewModelScope.launch(Dispatchers.IO) {
            val size = try {
                repository.folderSize(id, entry.path)
            } catch (e: IOException) {
                Timber.w(e, "Size of %s unknown", entry.path)
                -1L
            }
            _state.update { if (it.pinPrompt?.entry == entry) it.copy(pinPrompt = PinPrompt(entry, size)) else it }
        }
    }

    fun confirmPin() {
        val prompt = _state.value.pinPrompt ?: return
        _state.update { it.copy(pinPrompt = null) }
        pinNow(prompt.entry)
    }

    fun dismissPin() = _state.update { it.copy(pinPrompt = null) }

    private fun pinNow(entry: FileEntryEntity) {
        val accountId = id
        viewModelScope.launch(Dispatchers.IO) {
            repository.pin(accountId, entry.path, entry.isDir)
            PinSyncWorker.runNow(context, accountId, wifiOnly = pinsWifiOnly.value, resendRefused = false)
            syncConfiguration.scheduleServiceSpecificSync(accountId, preserve = true)
        }
    }

    fun clearCache() {
        viewModelScope.launch(Dispatchers.IO) {
            repository.clearCache(id)
            _state.update { it.copy(message = context.getString(R.string.files_cache_cleared)) }
        }
    }

    fun setCacheLimit(megabytes: Int) {
        FileCacheSettings.setLimitMb(context, megabytes)
        _cacheLimitMb.value = megabytes
        viewModelScope.launch(Dispatchers.IO) { repository.evict() }
    }

    fun setPinsWifiOnly(enabled: Boolean) {
        val accountId = id
        viewModelScope.launch(Dispatchers.IO) {
            val account = accountRepository.getById(accountId) ?: return@launch
            accountRepository.update(account.copy(filesPinsWifiOnly = enabled))
            syncConfiguration.scheduleServiceSpecificSync(accountId)
        }
    }

    /** An existing read-only link is copied at once; only a new link asks for password and expiry. */
    fun share(entry: FileEntryEntity) {
        if (_state.value.sharing) return
        _state.update { it.copy(sharing = true) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val existing = repository.existingPublicLink(id, entry.path)
                if (existing != null) copyLink(existing) else _state.update { it.copy(sharePrompt = entry) }
            } catch (e: IOException) {
                shareFailed(e)
            } finally {
                _state.update { it.copy(sharing = false) }
            }
        }
    }

    fun createShare(password: String, expireDays: Int?) {
        val entry = _state.value.sharePrompt ?: return
        _state.update { it.copy(sharePrompt = null, sharing = true) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val expires = expireDays?.let { LocalDate.now().plusDays(it.toLong()) }
                copyLink(repository.createPublicLink(id, entry.path, password.ifBlank { null }, expires))
            } catch (e: IOException) {
                shareFailed(e)
            } finally {
                _state.update { it.copy(sharing = false) }
            }
        }
    }

    fun dismissShare() = _state.update { it.copy(sharePrompt = null) }

    private suspend fun copyLink(url: String) = withContext(Dispatchers.Main) {
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText(context.getString(R.string.files_share_link), url))
        // Android 13 and later confirm a copy themselves.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            _state.update { it.copy(message = context.getString(R.string.files_share_copied)) }
        }
    }

    private fun shareFailed(e: IOException) {
        Timber.w(e, "Share link failed")
        _state.update { it.copy(message = context.getString(R.string.files_share_failed, e.message ?: e.javaClass.simpleName)) }
    }

    fun messageShown() = _state.update { it.copy(message = null) }
}
