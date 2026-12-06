package com.jh270.toolbox.ui

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.jh270.toolbox.R
import com.jh270.toolbox.data.ArchiveEntryItem
import com.jh270.toolbox.data.AuthType
import com.jh270.toolbox.data.ChecksumResult
import com.jh270.toolbox.data.FilePreview
import com.jh270.toolbox.data.FileType
import com.jh270.toolbox.data.AppSettings
import com.jh270.toolbox.data.ProfileStore
import com.jh270.toolbox.data.ProfileStorageException
import com.jh270.toolbox.data.RemoteFile
import com.jh270.toolbox.data.RemotePath
import com.jh270.toolbox.data.RemotePlatform
import com.jh270.toolbox.data.SshConfig
import com.jh270.toolbox.data.SshProfile
import com.jh270.toolbox.data.TransferCheck
import com.jh270.toolbox.ssh.ArchivePasswordRequired
import com.jh270.toolbox.ssh.SevenZipRequired
import com.jh270.toolbox.ssh.SshRepository
import com.jh270.toolbox.ssh.TerminalEmulator
import com.jh270.toolbox.ssh.TerminalKeepAliveService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class AppScreen {
    HOME,
    SSH_MANAGER
}

data class SshUiState(
    val currentScreen: AppScreen = AppScreen.HOME,
    val config: SshConfig = SshConfig(),
    val backgroundTask: String? = null,
    val savedProfiles: List<SshProfile> = emptyList(),
    val profileStorageError: String? = null,
    val isProfileStorageBusy: Boolean = false,
    val isConnected: Boolean = false,
    val isConnecting: Boolean = false,
    val connectionError: String? = null,
    val remotePlatform: RemotePlatform = RemotePlatform.UNKNOWN,
    val currentPath: String = "/",
    val fileList: List<RemoteFile> = emptyList(),
    val isLoadingFiles: Boolean = false,
    val fileFetchError: String? = null,
    val selectedFilePreview: FilePreview? = null,
    val isPreviewLoading: Boolean = false,
    val previewError: String? = null,
    val isSavingFile: Boolean = false,
    val saveSuccessMessage: String? = null,
    val saveErrorMessage: String? = null,
    val actionTargetFile: RemoteFile? = null,
    val unknownOpenFile: RemoteFile? = null,
    val showActionMenu: Boolean = false,
    val showRenameDialog: Boolean = false,
    val showDeleteConfirmDialog: Boolean = false,
    val showCompressDialog: Boolean = false,
    val showCreateFolderDialog: Boolean = false,
    val showCreateFileDialog: Boolean = false,
    val showFileDetailsDialog: Boolean = false,
    val isInArchiveMode: Boolean = false,
    val archiveFile: RemoteFile? = null,
    val archiveSubPath: String = "",
    val archiveEntries: List<ArchiveEntryItem> = emptyList(),
    val isLoadingArchiveEntries: Boolean = false,
    val archiveError: String? = null,
    val showTerminalScreen: Boolean = false,
    val terminalPath: String = "/",
    val terminalLines: List<TerminalEmulator.TerminalLine> = emptyList(),
    val terminalRevision: Int = 0,
    val terminalSessionStarted: Boolean = false,
    val pendingInitialCommand: String? = null,
    val terminalClosed: Boolean = false,
    val terminalBackground: Int = AppSettings.DEFAULT_TERMINAL_BG,
    val terminalSelection: Int = AppSettings.DEFAULT_TERMINAL_SELECTION,
    val isCtrlActive: Boolean = false,
    val isOperatingFile: Boolean = false,
    val isCalculatingChecksum: Boolean = false,
    val checksumResult: ChecksumResult? = null,
    val actionSuccessMessage: String? = null,
    val actionErrorMessage: String? = null,
    val transferReport: List<TransferCheck> = emptyList(),
    val transferError: String? = null,
    val extractTarget: RemoteFile? = null,
    val showExtractPassword: Boolean = false,
    val extractPasswordError: String? = null,
    val showSevenZipPrompt: Boolean = false,
    val sevenZipCommand: String? = null,
    val searchQuery: String = "",
    val clearClipboardAfterKeyLogin: Boolean = true,
    val hideSystemFiles: Boolean = true,
    val hideUserFiles: Boolean = false,
) {
    val displayPath: String
        get() = if (isInArchiveMode) {
            if (archiveSubPath.isEmpty()) "/" else archiveSubPath
        } else {
            RemotePath.toDisplayPath(currentPath, remotePlatform)
        }
}

class SshViewModel(app: Application) : AndroidViewModel(app) {
    private val repository = SshRepository(app)

    private fun text(id: Int, vararg args: Any): String = getApplication<Application>().getString(id, *args)

    private val _uiState = MutableStateFlow(SshUiState())
    val uiState: StateFlow<SshUiState> = _uiState.asStateFlow()

    @Volatile
    private var terminalEmulator: TerminalEmulator? = null

    private var requestedDirectory: String = "/"
    private var directoryJob: Job? = null
    private var resumeJob: Job? = null
    private var sessionEpoch: Int = 0
    private var terminalCols: Int = 80
    private var terminalRows: Int = 24
    private var backgroundJob: Job? = null
    private var shellStartJob: Job? = null
    private var previewJob: Job? = null
    private var previewToken: Int = 0
    private var archiveJob: Job? = null
    private var archiveToken: Int = 0

    init {
        val app = getApplication<Application>()
        _uiState.update {
            it.copy(
                terminalBackground = AppSettings.terminalBackground(app),
                terminalSelection = AppSettings.terminalSelection(app),
                clearClipboardAfterKeyLogin = AppSettings.clearClipboardAfterKeyLogin(app),
                hideSystemFiles = AppSettings.hideSystemFiles(app),
                hideUserFiles = AppSettings.hideUserFiles(app)
            )
        }
        reloadProfiles()
    }

    fun reloadProfiles() {
        if (uiState.value.isProfileStorageBusy) return
        _uiState.update { it.copy(isProfileStorageBusy = true) }
        viewModelScope.launch {
            try {
                val profiles = withContext(Dispatchers.IO) { ProfileStore.load(getApplication()) }
                _uiState.update { it.copy(savedProfiles = profiles, profileStorageError = null) }
            } catch (_: ProfileStorageException) {
                _uiState.update { it.copy(profileStorageError = text(R.string.profile_storage_error)) }
            } finally {
                _uiState.update { it.copy(isProfileStorageBusy = false) }
            }
        }
    }

    fun setTerminalBackground(color: Int) {
        AppSettings.setTerminalBackground(getApplication(), color)
        _uiState.update { it.copy(terminalBackground = color) }
    }

    fun setTerminalSelection(color: Int) {
        AppSettings.setTerminalSelection(getApplication(), color)
        _uiState.update { it.copy(terminalSelection = color) }
    }

    fun setClearClipboardAfterKeyLogin(enabled: Boolean) {
        AppSettings.setClearClipboardAfterKeyLogin(getApplication(), enabled)
        _uiState.update { it.copy(clearClipboardAfterKeyLogin = enabled) }
    }

    fun setHideSystemFiles(enabled: Boolean) {
        AppSettings.setHideSystemFiles(getApplication(), enabled)
        _uiState.update { it.copy(hideSystemFiles = enabled) }
    }

    fun setHideUserFiles(enabled: Boolean) {
        AppSettings.setHideUserFiles(getApplication(), enabled)
        _uiState.update { it.copy(hideUserFiles = enabled) }
    }

    private fun startKeepAlive() {
        val app = getApplication<Application>()
        val intent = Intent(app, TerminalKeepAliveService::class.java)
        ContextCompat.startForegroundService(app, intent)
    }

    private fun stopKeepAlive() {
        val app = getApplication<Application>()
        app.stopService(Intent(app, TerminalKeepAliveService::class.java))
        TerminalKeepAliveService.releaseWakeLock()
    }

    private suspend fun persistProfiles(profiles: List<SshProfile>): Boolean {
        return try {
            withContext(Dispatchers.IO) { ProfileStore.save(getApplication(), profiles) }
            _uiState.update { it.copy(savedProfiles = profiles, profileStorageError = null) }
            true
        } catch (_: ProfileStorageException) {
            _uiState.update { it.copy(profileStorageError = text(R.string.profile_storage_error)) }
            false
        } finally {
            _uiState.update { it.copy(isProfileStorageBusy = false) }
        }
    }

    fun newConfig() {
        _uiState.update {
            it.copy(
                config = SshConfig(),
                connectionError = null
            )
        }
    }

    fun selectScreen(screen: AppScreen) {
        _uiState.update { it.copy(currentScreen = screen) }
    }

    fun returnToHome() {
        sessionEpoch++
        directoryJob?.cancel()
        backgroundJob?.cancel()
        cancelOpenWork()
        stopKeepAlive()
        requestedDirectory = "/"
        viewModelScope.launch {
            repository.disconnect()
            _uiState.update {
                it.copy(
                    currentScreen = AppScreen.HOME,
                    backgroundTask = null,
                    isConnected = false,
                    isConnecting = false,
                    fileList = emptyList(),
                    selectedFilePreview = null,
                    actionTargetFile = null,
                    showTerminalScreen = false,
                    terminalLines = emptyList(),
                    terminalSessionStarted = false,
                    pendingInitialCommand = null,
                    terminalClosed = false,
                    isInArchiveMode = false,
                    archiveFile = null,
                    archiveSubPath = "",
                    archiveEntries = emptyList(),
                    searchQuery = "",
                    isPreviewLoading = false,
                    previewError = null,
                    extractTarget = null,
                    showExtractPassword = false,
                    extractPasswordError = null,
                    showSevenZipPrompt = false,
                    sevenZipCommand = null,
                )
            }
        }
    }

    fun applyProfile(profile: SshProfile) {
        _uiState.update {
            it.copy(
                config = profile.config,
                connectionError = null
            )
        }
    }

    fun saveCurrentProfile() {
        if (uiState.value.isProfileStorageBusy || uiState.value.profileStorageError != null) return
        val config = uiState.value.config
        if (config.host.isBlank()) return
        val profileName = config.name.ifBlank { "${config.username}@${config.host}" }
        val existing = uiState.value.savedProfiles.find { it.config.host == config.host && it.config.port == config.port }
        val newProfile = SshProfile(
            id = existing?.id ?: java.util.UUID.randomUUID().toString(),
            name = profileName,
            config = config.copy(name = profileName)
        )
        val updated = uiState.value.savedProfiles.filter { it.id != newProfile.id && (it.config.host != config.host || it.config.port != config.port) } + newProfile
        _uiState.update { it.copy(isProfileStorageBusy = true) }
        viewModelScope.launch {
            if (persistProfiles(updated)) {
                _uiState.update {
                    it.copy(
                        config = if (it.config == config) newProfile.config else it.config,
                        actionSuccessMessage = text(R.string.msg_saved)
                    )
                }
            }
        }
    }

    fun deleteProfile(profile: SshProfile) {
        if (uiState.value.isProfileStorageBusy || uiState.value.profileStorageError != null) return
        val updated = uiState.value.savedProfiles.filter { it.id != profile.id }
        _uiState.update { it.copy(isProfileStorageBusy = true) }
        viewModelScope.launch { persistProfiles(updated) }
    }

    fun updateConfigName(name: String) {
        _uiState.update { it.copy(config = it.config.copy(name = name), connectionError = null) }
    }

    fun updateHost(host: String) {
        _uiState.update { it.copy(config = it.config.copy(host = host), connectionError = null) }
    }

    fun updatePort(portStr: String) {
        val port = portStr.toIntOrNull() ?: 22
        _uiState.update { it.copy(config = it.config.copy(port = port), connectionError = null) }
    }

    fun updateUsername(username: String) {
        _uiState.update { it.copy(config = it.config.copy(username = username), connectionError = null) }
    }

    fun updatePassword(password: String) {
        _uiState.update { it.copy(config = it.config.copy(password = password), connectionError = null) }
    }

    fun updateAuthType(authType: AuthType) {
        _uiState.update { it.copy(config = it.config.copy(authType = authType), connectionError = null) }
    }

    fun updatePrivateKey(privateKey: String) {
        _uiState.update { it.copy(config = it.config.copy(privateKey = privateKey), connectionError = null) }
    }

    fun updatePassphrase(passphrase: String) {
        _uiState.update { it.copy(config = it.config.copy(passphrase = passphrase), connectionError = null) }
    }

    fun connect() {
        val config = uiState.value.config
        if (config.host.isBlank()) {
            _uiState.update { it.copy(connectionError = text(R.string.err_host_required)) }
            return
        }

        val epoch = ++sessionEpoch
        directoryJob?.cancel()
        cancelOpenWork()
        viewModelScope.launch {
            _uiState.update { it.copy(isConnecting = true, connectionError = null, searchQuery = "") }
            val result = try {
                repository.connect(config)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                Result.failure(error)
            }
            if (epoch != sessionEpoch) return@launch
            result.onSuccess { pwd ->
                clearPrivateKeyClipboard(config)
                requestedDirectory = pwd
                _uiState.update {
                    it.copy(
                        isConnecting = false,
                        isConnected = true,
                        remotePlatform = repository.remotePlatform,
                        currentPath = pwd,
                        terminalPath = pwd,
                        connectionError = null,
                        isInArchiveMode = false,
                        archiveFile = null,
                        archiveSubPath = "",
                        archiveEntries = emptyList(),
                        searchQuery = "",
                        isPreviewLoading = false,
                        previewError = null,
                        selectedFilePreview = null,
                        extractTarget = null,
                        showExtractPassword = false,
                        extractPasswordError = null,
                        showSevenZipPrompt = false,
                        sevenZipCommand = null,
                    )
                }
                loadDirectory(pwd)
            }.onFailure { error ->
                _uiState.update {
                    it.copy(
                        isConnecting = false,
                        isConnected = false,
                        connectionError = error.message ?: text(R.string.err_connect_ssh)
                    )
                }
            }
        }
    }

    fun disconnect() {
        sessionEpoch++
        directoryJob?.cancel()
        backgroundJob?.cancel()
        cancelOpenWork()
        stopKeepAlive()
        terminalEmulator = null
        requestedDirectory = "/"
        viewModelScope.launch {
            repository.disconnect()
            _uiState.update {
                it.copy(
                    backgroundTask = null,
                    isConnected = false,
                    isConnecting = false,
                    fileList = emptyList(),
                    selectedFilePreview = null,
                    actionTargetFile = null,
                    showTerminalScreen = false,
                    terminalLines = emptyList(),
                    terminalSessionStarted = false,
                    pendingInitialCommand = null,
                    terminalClosed = false,
                    isInArchiveMode = false,
                    archiveFile = null,
                    archiveSubPath = "",
                    archiveEntries = emptyList(),
                    searchQuery = "",
                    isPreviewLoading = false,
                    previewError = null,
                    extractTarget = null,
                    showExtractPassword = false,
                    extractPasswordError = null,
                    showSevenZipPrompt = false,
                    sevenZipCommand = null,
                )
            }
        }
    }

    fun loadDirectory(path: String) {
        val normalized = RemotePath.normalize(path)
        val epoch = sessionEpoch
        requestedDirectory = normalized
        if (_uiState.value.isInArchiveMode || _uiState.value.isLoadingArchiveEntries) {
            archiveJob?.cancel()
            archiveToken++
            previewJob?.cancel()
            previewToken++
            repository.cancelPreviewWork()
        }
        _uiState.update {
            it.copy(
                isLoadingFiles = true,
                fileFetchError = null,
                currentPath = normalized,
                isInArchiveMode = false,
                archiveFile = null,
                archiveSubPath = "",
                archiveEntries = emptyList()
            )
        }
        if (directoryJob?.isActive == true) return
        directoryJob = viewModelScope.launch {
            while (epoch == sessionEpoch) {
                val target = requestedDirectory
                val result = repository.listFiles(target)
                if (epoch != sessionEpoch || requestedDirectory != target) continue
                result.onSuccess { files ->
                    if (epoch != sessionEpoch || requestedDirectory != target) return@onSuccess
                    val restored = repository.consumeReconnectNotice()
                    _uiState.update {
                        it.copy(
                            isLoadingFiles = false,
                            isConnected = true,
                            remotePlatform = repository.remotePlatform,
                            fileList = files,
                            fileFetchError = null,
                            actionSuccessMessage = if (restored) text(R.string.msg_restored) else it.actionSuccessMessage
                        )
                    }
                }.onFailure { error ->
                    if (epoch != sessionEpoch || requestedDirectory != target) return@onFailure
                    if (!repository.isConnected()) {
                        dropToConnection(error.message ?: text(R.string.err_disconnected))
                    } else {
                        _uiState.update {
                            it.copy(
                                isLoadingFiles = false,
                                fileFetchError = error.message ?: text(R.string.err_list)
                            )
                        }
                    }
                }
                if (epoch != sessionEpoch || requestedDirectory == target) break
            }
        }
    }

    fun onHostResume() {
        val state = _uiState.value
        if (!state.isConnected || state.isConnecting) return
        if (resumeJob?.isActive == true) return
        val epoch = sessionEpoch
        resumeJob = viewModelScope.launch {
            val alive = repository.probeAlive()
            if (epoch != sessionEpoch || !_uiState.value.isConnected || alive) return@launch
            _uiState.update { it.copy(isLoadingFiles = true, fileFetchError = null) }
            val result = repository.reconnect()
            if (epoch != sessionEpoch) {
                repository.disconnect()
                return@launch
            }
            result.onSuccess { pwd ->
                repository.consumeReconnectNotice()
                _uiState.update {
                    it.copy(
                        isConnected = true,
                        isLoadingFiles = false,
                        remotePlatform = repository.remotePlatform,
                        actionSuccessMessage = text(R.string.msg_restored)
                    )
                }
                if (_uiState.value.showTerminalScreen) {
                    restartTerminal()
                } else if (_uiState.value.isInArchiveMode && _uiState.value.archiveFile != null) {
                    enterArchiveMode(_uiState.value.archiveFile!!)
                } else {
                    loadDirectory(_uiState.value.currentPath.ifBlank { pwd })
                }
            }.onFailure { error ->
                dropToConnection(error.message ?: text(R.string.err_disconnected))
            }
        }
    }

    fun navigateUp() {
        val state = uiState.value
        if (state.isInArchiveMode) {
            if (state.archiveSubPath.isNotEmpty()) {
                val parentSub = state.archiveSubPath.trimEnd('/').substringBeforeLast('/', "")
                _uiState.update { it.copy(archiveSubPath = parentSub) }
            } else {
                exitArchiveMode()
            }
            return
        }

        val current = requestedDirectory.ifBlank { state.currentPath }
        if (RemotePath.isRoot(current) || current.isBlank()) return

        loadDirectory(RemotePath.parent(current))
    }

    fun refreshDirectory() {
        val state = uiState.value
        if (state.isInArchiveMode && state.archiveFile != null) {
            enterArchiveMode(state.archiveFile)
        } else {
            loadDirectory(state.currentPath)
        }
    }

    fun openCreateFolderDialog() {
        _uiState.update { it.copy(showCreateFolderDialog = true, actionErrorMessage = null) }
    }

    fun closeCreateFolderDialog() {
        _uiState.update { it.copy(showCreateFolderDialog = false) }
    }

    fun openCreateFileDialog() {
        _uiState.update { it.copy(showCreateFileDialog = true, actionErrorMessage = null) }
    }

    fun closeCreateFileDialog() {
        _uiState.update { it.copy(showCreateFileDialog = false) }
    }

    fun openFileDetailsDialog() {
        _uiState.update {
            it.copy(
                showActionMenu = false,
                showFileDetailsDialog = true,
                checksumResult = null,
                actionErrorMessage = null
            )
        }
    }

    fun closeFileDetailsDialog() {
        _uiState.update {
            it.copy(
                showFileDetailsDialog = false,
                checksumResult = null
            )
        }
    }

    fun executeCreateFolder(folderName: String) {
        if (folderName.isBlank()) return
        viewModelScope.launch {
            _uiState.update { it.copy(isOperatingFile = true, actionErrorMessage = null) }
            val parent = uiState.value.currentPath
            val result = repository.createFolder(parent, folderName.trim())
            result.onSuccess {
                _uiState.update {
                    it.copy(
                        isOperatingFile = false,
                        showCreateFolderDialog = false,
                        actionSuccessMessage = noted(text(R.string.msg_folder_created))
                    )
                }
                refreshDirectory()
            }.onFailure { error ->
                failRemote(error, text(R.string.err_folder_create)) {
                    it.copy(
                        isOperatingFile = false,
                        actionErrorMessage = error.message ?: text(R.string.err_folder_create)
                    )
                }
            }
        }
    }

    fun executeCreateFile(fileName: String) {
        if (fileName.isBlank()) return
        viewModelScope.launch {
            _uiState.update { it.copy(isOperatingFile = true, actionErrorMessage = null) }
            val parent = uiState.value.currentPath
            val result = repository.createFile(parent, fileName.trim())
            result.onSuccess {
                _uiState.update {
                    it.copy(
                        isOperatingFile = false,
                        showCreateFileDialog = false,
                        actionSuccessMessage = noted(text(R.string.msg_file_created))
                    )
                }
                refreshDirectory()
            }.onFailure { error ->
                failRemote(error, text(R.string.err_file_create)) {
                    it.copy(
                        isOperatingFile = false,
                        actionErrorMessage = error.message ?: text(R.string.err_file_create)
                    )
                }
            }
        }
    }

    fun previewFile(file: RemoteFile) {
        if (uiState.value.isInArchiveMode) {
            if (file.isDirectory) {
                if (file.name == "..") {
                    navigateUp()
                } else {
                    val currentSub = uiState.value.archiveSubPath
                    val newSub = if (currentSub.isEmpty()) file.name else "$currentSub/${file.name}"
                    _uiState.update { it.copy(archiveSubPath = newSub) }
                }
            } else if (file.fileType == FileType.UNKNOWN) {
                _uiState.update { it.copy(unknownOpenFile = file) }
            } else {
                previewArchiveEntry(file.path)
            }
            return
        }

        if (file.name == ".." || file.isDirectory) {
            if (file.name == "..") navigateUp() else loadDirectory(file.path)
            return
        }

        if (file.permissions.startsWith('l')) {
            viewModelScope.launch {
                val directory = repository.directoryTarget(file.path).getOrNull() == true
                if (directory) loadDirectory(file.path) else openOrAsk(file)
            }
            return
        }
        openOrAsk(file)
    }

    private fun openOrAsk(file: RemoteFile) {
        if (file.fileType == FileType.UNKNOWN) {
            _uiState.update { it.copy(unknownOpenFile = file) }
        } else {
            openListedFile(file)
        }
    }

    fun openUnknownAsText() = openUnknown(FileType.TEXT)

    fun openUnknownAsImage() = openUnknown(FileType.IMAGE)

    fun closeUnknownOpen() {
        _uiState.update { it.copy(unknownOpenFile = null) }
    }

    private fun openUnknown(kind: FileType) {
        val file = _uiState.value.unknownOpenFile ?: return
        val archive = _uiState.value.isInArchiveMode
        _uiState.update { it.copy(unknownOpenFile = null) }
        if (archive) previewArchiveEntry(file.path, kind) else openListedFile(file.copy(fileType = kind))
    }

    private fun openListedFile(file: RemoteFile) {
        if (file.fileType == FileType.ARCHIVE) {
            enterArchiveMode(file)
            return
        }
        startPreview { token ->
            val result = repository.previewFile(file)
            if (!previewAlive(token)) return@startPreview
            result.onSuccess { preview ->
                _uiState.update { state ->
                    if (!previewAlive(token)) state
                    else state.copy(
                        isPreviewLoading = false,
                        selectedFilePreview = preview,
                        previewError = preview.errorMessage
                    )
                }
            }.onFailure { error ->
                if (error is CancellationException || !previewAlive(token)) return@onFailure
                failRemote(error, text(R.string.err_preview)) { state ->
                    if (!previewAlive(token)) state
                    else state.copy(
                        isPreviewLoading = false,
                        previewError = error.message ?: text(R.string.err_preview)
                    )
                }
            }
        }
    }

    fun enterArchiveMode(file: RemoteFile) {
        previewJob?.cancel()
        previewToken++
        archiveJob?.cancel()
        repository.cancelPreviewWork()
        val token = ++archiveToken
        _uiState.update {
            it.copy(
                isInArchiveMode = true,
                archiveFile = file,
                archiveSubPath = "",
                isLoadingArchiveEntries = true,
                archiveError = null,
                archiveEntries = emptyList(),
                isPreviewLoading = false,
                selectedFilePreview = null,
                previewError = null,
                saveSuccessMessage = null,
                saveErrorMessage = null,
            )
        }
        archiveJob = viewModelScope.launch {
            try {
                val result = repository.listArchiveEntries(file)
                if (token != archiveToken) return@launch
                result.onSuccess { entries ->
                    _uiState.update { state ->
                        if (token != archiveToken || !state.isInArchiveMode || state.archiveFile?.path != file.path) state
                        else state.copy(isLoadingArchiveEntries = false, archiveEntries = entries)
                    }
                }.onFailure { error ->
                    if (error is CancellationException || token != archiveToken) return@onFailure
                    failRemote(error, text(R.string.err_archive_parse)) { state ->
                        if (token != archiveToken) state
                        else state.copy(
                            isLoadingArchiveEntries = false,
                            archiveError = error.message ?: text(R.string.err_archive_parse)
                        )
                    }
                }
            } catch (_: CancellationException) {
            }
        }
    }

    fun exitArchiveMode() {
        archiveJob?.cancel()
        archiveToken++
        previewJob?.cancel()
        previewToken++
        repository.cancelPreviewWork()
        _uiState.update {
            it.copy(
                isInArchiveMode = false,
                archiveFile = null,
                archiveSubPath = "",
                archiveEntries = emptyList(),
                archiveError = null,
                isLoadingArchiveEntries = false,
                selectedFilePreview = null,
                previewError = null,
                isPreviewLoading = false,
                saveSuccessMessage = null,
                saveErrorMessage = null,
            )
        }
    }

    fun previewArchiveEntry(entryPath: String, openAs: FileType? = null) {
        val targetArchive = uiState.value.archiveFile ?: return
        startPreview { token ->
            val result = repository.previewArchiveEntry(targetArchive, entryPath, openAs)
            if (!previewAlive(token)) return@startPreview
            result.onSuccess { preview ->
                _uiState.update { state ->
                    if (!previewAlive(token)) state
                    else state.copy(
                        isPreviewLoading = false,
                        selectedFilePreview = preview,
                        previewError = preview.errorMessage
                    )
                }
            }.onFailure { error ->
                if (error is CancellationException || !previewAlive(token)) return@onFailure
                failRemote(error, text(R.string.err_archive_preview)) { state ->
                    if (!previewAlive(token)) state
                    else state.copy(
                        isPreviewLoading = false,
                        previewError = error.message ?: text(R.string.err_archive_preview)
                    )
                }
            }
        }
    }

    fun getActiveFileList(): List<RemoteFile> {
        val state = uiState.value
        if (!state.isInArchiveMode) {
            return state.fileList
        }

        val entries = state.archiveEntries
        val currentSub = state.archiveSubPath.trim('/')

        val subDirPrefix = if (currentSub.isEmpty()) "" else "$currentSub/"

        val result = mutableListOf<RemoteFile>()

        result.add(
            RemoteFile(
                name = "..",
                path = if (currentSub.isEmpty()) state.archiveFile?.path ?: "/" else currentSub.substringBeforeLast('/', ""),
                isDirectory = true,
                size = 0,
                permissions = "drwxr-xr-x",
                owner = "root",
                group = "root",
                modifiedTime = 0,
                fileType = FileType.DIRECTORY
            )
        )

        val directChildrenMap = mutableMapOf<String, RemoteFile>()

        for (e in entries) {
            val ePath = e.path.trim('/')
            if (currentSub.isNotEmpty() && !ePath.startsWith(subDirPrefix)) {
                continue
            }

            val relativePath = if (currentSub.isEmpty()) ePath else ePath.removePrefix(subDirPrefix)
            if (relativePath.isEmpty()) continue

            val parts = relativePath.split('/')
            val childName = parts[0]
            val isDir = e.isDirectory || parts.size > 1

            if (!directChildrenMap.containsKey(childName)) {
                val fullEntryPath = if (currentSub.isEmpty()) childName else "$currentSub/$childName"
                val fType = if (isDir) FileType.DIRECTORY else determineFileTypeByName(childName)

                directChildrenMap[childName] = RemoteFile(
                    name = childName,
                    path = fullEntryPath,
                    isDirectory = isDir,
                    size = if (isDir) 0L else e.size,
                    permissions = if (isDir) "drwxr-xr-x" else "-rw-r--r--",
                    owner = "root",
                    group = "root",
                    modifiedTime = System.currentTimeMillis(),
                    fileType = fType
                )
            }
        }

        val sortedChildren = directChildrenMap.values.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
        result.addAll(sortedChildren)
        return result
    }

    private fun determineFileTypeByName(filename: String): FileType {
        val lowerName = filename.lowercase()
        if (lowerName.endsWith(".tar.gz") || lowerName.endsWith(".tgz")) return FileType.ARCHIVE
        return when (filename.substringAfterLast('.', "").lowercase()) {
            "txt", "log", "json", "xml", "yaml", "yml", "conf", "cfg", "ini",
            "py", "kt", "java", "c", "cpp", "h", "hpp", "html", "css", "js", "ts", "md",
            "env", "properties", "gradle", "kts", "sql", "csv", "pro" -> FileType.TEXT
            "jpg", "jpeg", "png", "gif", "webp", "bmp", "ico", "svg" -> FileType.IMAGE
            "mp3", "wav", "aac", "ogg", "flac", "m4a" -> FileType.AUDIO
            "mp4", "mkv", "avi", "mov", "webm", "3gp" -> FileType.VIDEO
            "zip", "tar", "gz", "rar", "7z", "bz2", "xz" -> FileType.ARCHIVE
            "sh", "rc", "bash", "bin", "exe", "so", "dll", "deb", "apk", "pl" -> FileType.EXECUTABLE
            else -> FileType.UNKNOWN
        }
    }

    fun saveFileContent(path: String, newContent: String) {
        viewModelScope.launch {
            _uiState.update { it.copy(isSavingFile = true, saveSuccessMessage = null, saveErrorMessage = null) }
            val preview = _uiState.value.selectedFilePreview
            val charsetName = preview?.charsetName ?: "UTF-8"
            val resumeAt = preview?.resumeAt ?: 0L
            val preserveTail = resumeAt > 0L || preview?.truncated == true
            val state = _uiState.value
            val archive = state.archiveFile
            val result = if (state.isInArchiveMode && archive != null) {
                repository.saveArchiveEntry(archive, path, newContent, charsetName, resumeAt, preserveTail)
            } else {
                repository.saveFileContent(path, newContent, charsetName, resumeAt, preserveTail)
            }
            result.onSuccess { nextResume ->
                _uiState.update {
                    val updatedPreview = it.selectedFilePreview?.copy(
                        content = newContent,
                        resumeAt = if (preserveTail) nextResume else 0L,
                        truncated = preserveTail,
                    )
                    it.copy(
                        isSavingFile = false,
                        selectedFilePreview = updatedPreview,
                        saveSuccessMessage = noted(text(R.string.msg_saved_file))
                    )
                }
            }.onFailure { error ->
                failRemote(error, text(R.string.err_save)) {
                    it.copy(
                        isSavingFile = false,
                        saveErrorMessage = error.message ?: text(R.string.err_save)
                    )
                }
            }
        }
    }

    fun selectFileForAction(file: RemoteFile) {
        if (file.name == "..") return
        _uiState.update {
            it.copy(
                actionTargetFile = file,
                showActionMenu = true,
                actionErrorMessage = null,
                actionSuccessMessage = null
            )
        }
    }

    fun closeActionMenu() {
        _uiState.update { it.copy(showActionMenu = false) }
    }

    fun openRenameDialog() {
        _uiState.update { it.copy(showActionMenu = false, showRenameDialog = true) }
    }

    fun closeRenameDialog() {
        _uiState.update { it.copy(showRenameDialog = false) }
    }

    fun openDeleteConfirmDialog() {
        _uiState.update { it.copy(showActionMenu = false, showDeleteConfirmDialog = true) }
    }

    fun closeDeleteConfirmDialog() {
        _uiState.update { it.copy(showDeleteConfirmDialog = false) }
    }

    fun openCompressDialog() {
        _uiState.update { it.copy(showActionMenu = false, showCompressDialog = true) }
    }

    fun closeCompressDialog() {
        _uiState.update { it.copy(showCompressDialog = false) }
    }

    fun executeRemoteFileInTerminal(file: RemoteFile) {
        closeActionMenu()
        openTerminal(initialCommand = repository.buildExecuteInTerminalCommand(file))
    }

    fun openTerminal(initialCommand: String? = null) {
        val alive = uiState.value.terminalSessionStarted && repository.isShellRunning() && !uiState.value.terminalClosed
        if (alive) {
            _uiState.update {
                it.copy(
                    showTerminalScreen = true,
                    terminalLines = terminalEmulator?.getLines().orEmpty(),
                    terminalRevision = it.terminalRevision + 1,
                    terminalClosed = false,
                    isCtrlActive = false
                )
            }
            if (!initialCommand.isNullOrBlank()) {
                viewModelScope.launch { repository.sendShellInput(initialCommand + "\r") }
            }
            startKeepAlive()
            return
        }
        terminalEmulator = null
        _uiState.update {
            it.copy(
                showTerminalScreen = true,
                terminalLines = emptyList(),
                terminalRevision = it.terminalRevision + 1,
                terminalSessionStarted = false,
                pendingInitialCommand = initialCommand,
                terminalClosed = false,
                isCtrlActive = false
            )
        }
    }

    fun startTerminalSession(cols: Int, rows: Int) {
        if (repository.isShellRunning()) {
            _uiState.update {
                it.copy(
                    terminalSessionStarted = true,
                    terminalClosed = false,
                    terminalLines = terminalEmulator?.getLines().orEmpty(),
                    terminalRevision = it.terminalRevision + 1
                )
            }
            return
        }
        if (shellStartJob?.isActive == true) return
        val emulator = terminalEmulator ?: TerminalEmulator(cols, rows)
        terminalEmulator = emulator
        _uiState.update {
            it.copy(
                terminalSessionStarted = true,
                terminalClosed = false,
                terminalLines = emulator.getLines(),
                terminalRevision = it.terminalRevision + 1
            )
        }
        shellStartJob = viewModelScope.launch {
            val started = repository.startShellSession(cols, rows, { chunk ->
                feedTerminalOutput(chunk)
            }) {
                stopKeepAlive()
                _uiState.update { it.copy(terminalClosed = true, isCtrlActive = false) }
            }
            if (started.isFailure) {
                stopKeepAlive()
                val reason = started.exceptionOrNull()?.message ?: text(R.string.err_terminal_start)
                feedTerminalOutput("$reason\r\n")
                _uiState.update { it.copy(terminalClosed = true, isCtrlActive = false) }
                return@launch
            }
            startKeepAlive()
            val initial = uiState.value.pendingInitialCommand
            if (!initial.isNullOrBlank()) {
                repository.sendShellInput(initial + "\r")
                _uiState.update { it.copy(pendingInitialCommand = null) }
            }
        }
    }

    fun onTerminalSizeChanged(cols: Int, rows: Int) {
        terminalCols = cols
        terminalRows = rows
        if (uiState.value.terminalSessionStarted) {
            resizeTerminal(cols, rows)
        } else {
            startTerminalSession(cols, rows)
        }
    }

    private fun resizeTerminal(cols: Int, rows: Int) {
        val emulator = terminalEmulator ?: return
        emulator.resize(cols, rows)
        _uiState.update { st ->
            st.copy(
                terminalLines = emulator.getLines(),
                terminalRevision = st.terminalRevision + 1
            )
        }
        viewModelScope.launch {
            repository.resizeTerminal(cols, rows)
        }
    }

    fun hideTerminal() {
        _uiState.update { it.copy(showTerminalScreen = false, isCtrlActive = false) }
        if (repository.isShellRunning()) startKeepAlive()
    }

    fun closeTerminal() {
        shellStartJob?.cancel()
        viewModelScope.launch {
            repository.closeShellSession()
            terminalEmulator = null
            stopKeepAlive()
            _uiState.update {
                it.copy(
                    showTerminalScreen = false,
                    isCtrlActive = false,
                    terminalSessionStarted = false,
                    pendingInitialCommand = null,
                    terminalClosed = false,
                    terminalLines = emptyList()
                )
            }
        }
    }

    private fun feedTerminalOutput(chunk: String) {
        val emulator = terminalEmulator ?: return
        emulator.feed(chunk)
        _uiState.update { st ->
            st.copy(
                terminalLines = emulator.getLines(),
                terminalRevision = st.terminalRevision + 1
            )
        }
    }

    fun toggleCtrlState() {
        _uiState.update { it.copy(isCtrlActive = !it.isCtrlActive) }
    }

    fun clearTerminal() {
        val emulator = terminalEmulator
        if (emulator != null) {
            emulator.clearScreen()
            _uiState.update { st ->
                st.copy(
                    terminalLines = emulator.getLines(),
                    terminalRevision = st.terminalRevision + 1
                )
            }
        }
    }

    fun sendTerminalText(text: String) {
        if (text.isEmpty()) return
        viewModelScope.launch {
            repository.sendShellInput(text)
        }
    }

    fun terminalPlainText(): String = terminalEmulator?.plainText().orEmpty()

    fun pasteTerminalText(text: String) {
        if (text.isEmpty() || uiState.value.terminalClosed) return
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        val payload = if (terminalEmulator?.isBracketedPaste == true) {
            "\u001B[200~$normalized\u001B[201~"
        } else {
            normalized.replace('\n', '\r')
        }
        viewModelScope.launch {
            repository.sendShellInput(payload)
        }
    }

    fun sendTerminalRaw(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        viewModelScope.launch {
            repository.sendShellRaw(bytes)
        }
    }

    fun sendTerminalControlChar(char: Char) {
        viewModelScope.launch {
            repository.sendShellControlChar(char)
            _uiState.update { it.copy(isCtrlActive = false) }
        }
    }

    fun executeDeleteFile() {
        val target = uiState.value.actionTargetFile ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isOperatingFile = true, actionErrorMessage = null) }
            val result = repository.deleteFileOrFolder(target)
            result.onSuccess {
                _uiState.update {
                    val updatedList = it.fileList.filter { file -> file.path != target.path }
                    it.copy(
                        isOperatingFile = false,
                        showDeleteConfirmDialog = false,
                        actionTargetFile = null,
                        fileList = updatedList,
                        actionSuccessMessage = noted(text(R.string.msg_deleted))
                    )
                }
                silentRefreshDirectory()
            }.onFailure { error ->
                failRemote(error, text(R.string.err_delete)) {
                    it.copy(
                        isOperatingFile = false,
                        actionErrorMessage = error.message ?: text(R.string.err_delete)
                    )
                }
            }
        }
    }

    private fun silentRefreshDirectory() {
        val path = uiState.value.currentPath
        val epoch = sessionEpoch
        viewModelScope.launch {
            val result = repository.listFiles(path)
            if (epoch != sessionEpoch || requestedDirectory != path) return@launch
            result.onSuccess { files ->
                _uiState.update { it.copy(fileList = files, fileFetchError = null) }
            }.onFailure { error ->
                failRemote(error, text(R.string.err_disconnected)) {
                    it.copy(fileFetchError = error.message ?: text(R.string.err_list))
                }
            }
        }
    }

    fun executeRenameFile(newName: String) {
        val target = uiState.value.actionTargetFile ?: return
        if (newName.isBlank() || newName == target.name) {
            closeRenameDialog()
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isOperatingFile = true, actionErrorMessage = null) }
            val result = repository.renameFileOrFolder(target, newName)
            result.onSuccess {
                _uiState.update {
                    it.copy(
                        isOperatingFile = false,
                        showRenameDialog = false,
                        actionTargetFile = null,
                        actionSuccessMessage = noted(text(R.string.msg_renamed))
                    )
                }
                refreshDirectory()
            }.onFailure { error ->
                failRemote(error, text(R.string.err_rename)) {
                    it.copy(
                        isOperatingFile = false,
                        actionErrorMessage = error.message ?: text(R.string.err_rename)
                    )
                }
            }
        }
    }

    fun executeCalculateChecksum() {
        val target = uiState.value.actionTargetFile ?: return
        _uiState.update {
            it.copy(
                isCalculatingChecksum = true,
                checksumResult = null,
                actionErrorMessage = null
            )
        }

        viewModelScope.launch {
            val result = repository.calculateChecksums(target)
            result.onSuccess { checksums ->
                _uiState.update {
                    it.copy(
                        isCalculatingChecksum = false,
                        checksumResult = checksums
                    )
                }
            }.onFailure { error ->
                failRemote(error, text(R.string.err_checksum)) {
                    it.copy(
                        isCalculatingChecksum = false,
                        actionErrorMessage = error.message ?: text(R.string.err_checksum)
                    )
                }
            }
        }
    }

    fun sendLocalFiles(uris: List<Uri>) {
        if (uris.isEmpty() || _uiState.value.isInArchiveMode) return
        val directory = _uiState.value.currentPath
        backgroundJob?.cancel()
        _uiState.update {
            it.copy(
                backgroundTask = text(R.string.transfer_sending),
                transferReport = emptyList(),
                transferError = null,
                actionErrorMessage = null,
                actionSuccessMessage = null,
            )
        }
        backgroundJob = viewModelScope.launch {
            try {
                val result = repository.sendLocalFiles(uris, directory)
                if (!isActive) return@launch
                result.onSuccess { checks ->
                    _uiState.update { it.copy(backgroundTask = null, transferReport = checks) }
                    refreshDirectory()
                }.onFailure { error ->
                    if (error is CancellationException) return@onFailure
                    failRemote(error, text(R.string.transfer_sending)) {
                        it.copy(backgroundTask = null, transferError = error.message ?: text(R.string.err_transfer_hash))
                    }
                }
            } catch (_: CancellationException) {
                _uiState.update { it.copy(backgroundTask = null) }
            }
        }
    }

    fun receiveRemoteFile(file: RemoteFile, destination: Uri) {
        if (file.isDirectory) {
            _uiState.update { it.copy(transferError = text(R.string.err_transfer_dir)) }
            return
        }
        backgroundJob?.cancel()
        _uiState.update {
            it.copy(
                backgroundTask = text(R.string.transfer_receiving, file.name),
                transferReport = emptyList(),
                transferError = null,
                actionErrorMessage = null,
                actionSuccessMessage = null,
            )
        }
        backgroundJob = viewModelScope.launch {
            try {
                val result = repository.receiveLocalFile(file, destination)
                if (!isActive) return@launch
                result.onSuccess { check ->
                    _uiState.update { it.copy(backgroundTask = null, transferReport = listOf(check)) }
                }.onFailure { error ->
                    if (error is CancellationException) return@onFailure
                    failRemote(error, text(R.string.transfer_receiving, file.name)) {
                        it.copy(backgroundTask = null, transferError = error.message ?: text(R.string.err_transfer_hash))
                    }
                }
            } catch (_: CancellationException) {
                _uiState.update { it.copy(backgroundTask = null) }
            }
        }
    }

    fun closeTransferReport() {
        _uiState.update { it.copy(transferReport = emptyList(), transferError = null) }
    }

    fun executeCompress(format: String) {
        val target = uiState.value.actionTargetFile ?: return
        startBackgroundTask(text(R.string.msg_compressing, target.name), text(R.string.msg_compressed)) {
            repository.compressFile(target, format)
        }
    }

    fun executeDecompress(password: String? = null) {
        val target = _uiState.value.actionTargetFile ?: _uiState.value.extractTarget ?: return
        backgroundJob?.cancel()
        repository.cancelInflightExec()
        _uiState.update {
            it.copy(
                backgroundTask = text(R.string.msg_extracting, target.name),
                showCompressDialog = false,
                showActionMenu = false,
                actionErrorMessage = null,
                actionTargetFile = null,
                extractTarget = target,
                showExtractPassword = false,
                showSevenZipPrompt = false,
                sevenZipCommand = null,
            )
        }
        backgroundJob = viewModelScope.launch {
            try {
                val result = repository.decompressFile(target, password)
                if (!isActive) return@launch
                result.onSuccess {
                    _uiState.update {
                        it.copy(
                            backgroundTask = null,
                            extractTarget = null,
                            showExtractPassword = false,
                            extractPasswordError = null,
                            actionSuccessMessage = noted(text(R.string.msg_extracted)),
                        )
                    }
                    refreshDirectory()
                }.onFailure { error ->
                    if (error is CancellationException || !isActive) return@onFailure
                    when (error) {
                        is ArchivePasswordRequired -> _uiState.update {
                            it.copy(
                                backgroundTask = null,
                                extractTarget = target,
                                showExtractPassword = true,
                                extractPasswordError = if (password != null) error.message ?: text(R.string.err_archive_password) else null,
                            )
                        }
                        is SevenZipRequired -> _uiState.update {
                            it.copy(
                                backgroundTask = null,
                                extractTarget = null,
                                showSevenZipPrompt = true,
                                sevenZipCommand = error.command,
                                extractPasswordError = null,
                            )
                        }
                        else -> failRemote(error, text(R.string.msg_extracting, target.name)) {
                            it.copy(
                                backgroundTask = null,
                                actionErrorMessage = error.message ?: text(R.string.msg_extracting, target.name),
                            )
                        }
                    }
                }
            } catch (_: CancellationException) {
                _uiState.update { it.copy(backgroundTask = null) }
            }
        }
    }

    fun confirmExtractPassword(password: String) {
        executeDecompress(password)
    }

    fun dismissExtractPassword() {
        _uiState.update {
            it.copy(showExtractPassword = false, extractPasswordError = null, extractTarget = null)
        }
    }

    fun dismissSevenZipPrompt() {
        _uiState.update { it.copy(showSevenZipPrompt = false, sevenZipCommand = null) }
    }

    fun runSevenZipInstall() {
        val command = _uiState.value.sevenZipCommand ?: return
        repository.forgetSevenZip()
        _uiState.update { it.copy(showSevenZipPrompt = false, sevenZipCommand = null) }
        openTerminal(initialCommand = command)
    }

    fun cancelBackgroundTask() {
        backgroundJob?.cancel()
        repository.cancelInflightExec()
        _uiState.update { it.copy(backgroundTask = null, showCompressDialog = false, showActionMenu = false) }
    }

    private fun startBackgroundTask(label: String, success: String, work: suspend () -> Result<Unit>) {
        backgroundJob?.cancel()
        _uiState.update {
            it.copy(
                backgroundTask = label,
                showCompressDialog = false,
                showActionMenu = false,
                actionErrorMessage = null,
                actionTargetFile = null
            )
        }
        backgroundJob = viewModelScope.launch {
            try {
                val result = work()
                if (!isActive) return@launch
                result.onSuccess {
                    _uiState.update {
                        it.copy(
                            backgroundTask = null,
                            actionSuccessMessage = noted(success)
                        )
                    }
                    refreshDirectory()
                }.onFailure { error ->
                    if (error is CancellationException) return@onFailure
                    failRemote(error, label) {
                        it.copy(
                            backgroundTask = null,
                            actionErrorMessage = error.message ?: label
                        )
                    }
                }
            } catch (_: CancellationException) {
                _uiState.update { it.copy(backgroundTask = null) }
            }
        }
    }

    @Suppress("unused")
    fun closeChecksumDialog() {
        _uiState.update { it.copy(checksumResult = null, isCalculatingChecksum = false) }
    }

    fun closePreview() {
        previewJob?.cancel()
        previewToken++
        repository.cancelPreviewWork()
        _uiState.update {
            it.copy(
                selectedFilePreview = null,
                previewError = null,
                isPreviewLoading = false,
                saveSuccessMessage = null,
                saveErrorMessage = null
            )
        }
    }

    private fun cancelOpenWork() {
        previewJob?.cancel()
        previewToken++
        archiveJob?.cancel()
        archiveToken++
        repository.cancelPreviewWork()
    }

    private fun startPreview(block: suspend (Int) -> Unit) {
        previewJob?.cancel()
        repository.cancelPreviewWork()
        val token = ++previewToken
        _uiState.update { it.copy(isPreviewLoading = true, previewError = null, selectedFilePreview = null) }
        previewJob = viewModelScope.launch {
            try {
                block(token)
            } catch (_: CancellationException) {
            }
        }
    }

    private fun previewAlive(token: Int): Boolean = token == previewToken

    fun updateSearchQuery(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
    }

    fun clearActionMessages() {
        _uiState.update { it.copy(actionSuccessMessage = null, actionErrorMessage = null) }
    }

    private fun failRemote(error: Throwable, fallback: String, update: (SshUiState) -> SshUiState) {
        if (!repository.isConnected()) {
            dropToConnection(error.message ?: fallback)
        } else {
            _uiState.update { update(it) }
        }
    }

    private fun dropToConnection(message: String) {
        sessionEpoch++
        directoryJob?.cancel()
        backgroundJob?.cancel()
        cancelOpenWork()
        stopKeepAlive()
        requestedDirectory = "/"
        terminalEmulator = null
        _uiState.update {
            it.copy(
                isConnected = false,
                isConnecting = false,
                isLoadingFiles = false,
                isOperatingFile = false,
                isPreviewLoading = false,
                isSavingFile = false,
                isCalculatingChecksum = false,
                fileList = emptyList(),
                fileFetchError = null,
                previewError = null,
                selectedFilePreview = null,
                showTerminalScreen = false,
                terminalSessionStarted = false,
                terminalClosed = false,
                terminalLines = emptyList(),
                pendingInitialCommand = null,
                isCtrlActive = false,
                remotePlatform = RemotePlatform.UNKNOWN,
                connectionError = message,
                isInArchiveMode = false,
                archiveFile = null,
                archiveSubPath = "",
                archiveEntries = emptyList(),
                archiveError = null,
                backgroundTask = null,
                transferReport = emptyList(),
                transferError = null,
                extractTarget = null,
                showExtractPassword = false,
                extractPasswordError = null,
                showSevenZipPrompt = false,
                sevenZipCommand = null,
                showActionMenu = false,
                showRenameDialog = false,
                showDeleteConfirmDialog = false,
                showCompressDialog = false,
                showCreateFolderDialog = false,
                showCreateFileDialog = false,
                showFileDetailsDialog = false,
                searchQuery = ""
            )
        }
    }

    private fun clearPrivateKeyClipboard(config: SshConfig) {
        if (config.authType != AuthType.PRIVATE_KEY) return
        if (!AppSettings.clearClipboardAfterKeyLogin(getApplication())) return
        val clipboard = getApplication<Application>().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        try {
            clipboard.setPrimaryClip(ClipData.newPlainText("", ""))
        } catch (_: RuntimeException) {
        }
    }

    private fun restartTerminal() {
        val cols = terminalCols
        val rows = terminalRows
        shellStartJob?.cancel()
        shellStartJob = null
        terminalEmulator = null
        _uiState.update {
            it.copy(
                terminalSessionStarted = false,
                terminalClosed = false,
                terminalLines = emptyList(),
                isCtrlActive = false
            )
        }
        startTerminalSession(cols, rows)
    }

    private fun noted(action: String): String {
        return if (repository.consumeReconnectNotice()) text(R.string.msg_restored_action, action) else action
    }
}
