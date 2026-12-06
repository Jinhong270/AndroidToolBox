package com.jh270.toolbox.ui

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.automirrored.filled.NoteAdd
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Audiotrack
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOff
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.PowerOff
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SearchOff
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.jh270.toolbox.R
import com.jh270.toolbox.data.FileType
import com.jh270.toolbox.data.FileVisibility
import com.jh270.toolbox.data.RemoteFile
import com.jh270.toolbox.data.RemotePath
import com.jh270.toolbox.data.RemotePlatform
import com.jh270.toolbox.data.TransferCheck

@Composable
fun RemoteFileManagerScreen(
    viewModel: SshViewModel,
    uiState: SshUiState,
) {
    val context = LocalContext.current
    var editingPath by remember(uiState.displayPath) { mutableStateOf(uiState.displayPath) }
    val listState = rememberLazyListState()
    val dismissKeyboard = rememberKeyboardDismisser()
    var showVisibilitySettings by remember { mutableStateOf(false) }
    var receiveTarget by remember { mutableStateOf<RemoteFile?>(null) }
    val sendFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) viewModel.sendLocalFiles(uris)
    }
    val receiveFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val file = receiveTarget
        receiveTarget = null
        if (uri != null && file != null) viewModel.receiveRemoteFile(file, uri)
    }

    val previewOpen = uiState.selectedFilePreview != null || uiState.isPreviewLoading || uiState.previewError != null
    BackHandler(
        enabled = !previewOpen && !uiState.showExtractPassword && !uiState.showSevenZipPrompt &&
            (uiState.isInArchiveMode || !RemotePath.isRoot(uiState.currentPath))
    ) {
        viewModel.navigateUp()
    }

    LaunchedEffect(uiState.displayPath) {
        listState.scrollToItem(0)
    }

    LaunchedEffect(uiState.actionSuccessMessage) {
        if (uiState.actionSuccessMessage != null) {
            Toast.makeText(context, uiState.actionSuccessMessage, Toast.LENGTH_SHORT).show()
            viewModel.clearActionMessages()
        }
    }

    ToolBoxScaffold(
        title = "",
        subtitle = when (uiState.remotePlatform) {
            RemotePlatform.WINDOWS -> stringResource(R.string.platform_windows)
            RemotePlatform.UNIX -> stringResource(R.string.platform_unix)
            RemotePlatform.UNKNOWN -> stringResource(R.string.platform_unknown)
        },
        actions = {
            if (!uiState.isInArchiveMode) {
                IconButton(onClick = { sendFiles.launch(arrayOf("*/*")) }) {
                    Icon(Icons.Default.Upload, contentDescription = stringResource(R.string.cd_send))
                }
            }
            IconButton(onClick = { showVisibilitySettings = true }) {
                Icon(Icons.Default.Tune, contentDescription = stringResource(R.string.file_visibility_settings))
            }
            IconButton(onClick = { viewModel.openTerminal() }) {
                Icon(
                    imageVector = Icons.Default.Terminal,
                    contentDescription = stringResource(R.string.cd_terminal)
                )
            }
            IconButton(onClick = { viewModel.disconnect() }) {
                Icon(
                    imageVector = Icons.Default.PowerOff,
                    contentDescription = stringResource(R.string.cd_disconnect),
                    tint = MaterialTheme.colorScheme.error
                )
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .screenPadding(padding)
                .padding(12.dp)
        ) {
            if (uiState.backgroundTask != null) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = uiState.backgroundTask,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        TextButton(onClick = { viewModel.cancelBackgroundTask() }) {
                            Text(stringResource(R.string.action_cancel))
                        }
                    }
                }
                Spacer(modifier = Modifier.height(10.dp))
            }

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Column(modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        IconButton(
                            onClick = { viewModel.navigateUp() },
                            enabled = uiState.isInArchiveMode || !RemotePath.isRoot(uiState.currentPath)
                        ) {
                            Icon(
                                imageVector = Icons.Default.ArrowUpward,
                                contentDescription = stringResource(R.string.cd_parent)
                            )
                        }

                        OutlinedTextField(
                            value = editingPath,
                            onValueChange = { editingPath = it },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            label = { Text(stringResource(R.string.path_label)) },
                            shape = MaterialTheme.shapes.small,
                            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(
                                onDone = {
                                    dismissKeyboard()
                                    if (!uiState.isInArchiveMode) {
                                        viewModel.loadDirectory(RemotePath.fromDisplayPath(editingPath, uiState.remotePlatform))
                                    }
                                }
                            )
                        )

                        IconButton(
                            onClick = { viewModel.refreshDirectory() },
                            enabled = !uiState.isLoadingFiles && !uiState.isLoadingArchiveEntries
                        ) {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = stringResource(R.string.cd_refresh)
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        OutlinedTextField(
                            value = uiState.searchQuery,
                            onValueChange = { viewModel.updateSearchQuery(it) },
                            placeholder = {
                                Text(
                                    text = stringResource(R.string.search_label),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            },
                            shape = MaterialTheme.shapes.small,
                            leadingIcon = {
                                Icon(imageVector = Icons.Default.Search, contentDescription = null)
                            },
                            trailingIcon = {
                                if (uiState.searchQuery.isNotEmpty()) {
                                    IconButton(onClick = { viewModel.updateSearchQuery("") }) {
                                        Icon(imageVector = Icons.Default.Clear, contentDescription = stringResource(R.string.cd_clear_search))
                                    }
                                }
                            },
                            modifier = Modifier
                                .weight(1f)
                                .height(52.dp),
                            singleLine = true
                        )

                        if (!uiState.isInArchiveMode) {
                            OutlinedButton(
                                onClick = { viewModel.openCreateFolderDialog() },
                                modifier = Modifier.height(52.dp)
                            ) {
                                Icon(imageVector = Icons.Default.CreateNewFolder, contentDescription = stringResource(R.string.cd_new_folder))
                            }

                            OutlinedButton(
                                onClick = { viewModel.openCreateFileDialog() },
                                modifier = Modifier.height(52.dp)
                            ) {
                                Icon(imageVector = Icons.AutoMirrored.Filled.NoteAdd, contentDescription = stringResource(R.string.cd_new_file))
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            if (uiState.fileFetchError != null || uiState.archiveError != null) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.medium
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text(
                            text = stringResource(R.string.read_failed),
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = uiState.fileFetchError ?: uiState.archiveError ?: "",
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Button(onClick = { viewModel.refreshDirectory() }) {
                            Text(stringResource(R.string.action_retry))
                        }
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
            }

            val activeFiles = viewModel.getActiveFileList()
            val isLoading = uiState.isLoadingFiles || uiState.isLoadingArchiveEntries

            if (isLoading && activeFiles.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(strokeWidth = 3.dp)
                        Spacer(modifier = Modifier.height(14.dp))
                        Text(
                            text = stringResource(R.string.loading_directory),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            } else {
                Column(modifier = Modifier.weight(1f)) {
                    if (isLoading) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Spacer(modifier = Modifier.height(4.dp))
                    }

                    val filteredFiles = remember(activeFiles, uiState.hideSystemFiles, uiState.hideUserFiles, uiState.searchQuery) {
                        activeFiles.filter {
                            FileVisibility.isVisible(it, uiState.hideSystemFiles, uiState.hideUserFiles) &&
                                (it.name == ".." || uiState.searchQuery.isBlank() || it.name.contains(uiState.searchQuery, ignoreCase = true))
                        }
                    }

                    if (filteredFiles.isEmpty()) {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Icon(
                                    imageVector = if (uiState.searchQuery.isNotBlank()) {
                                        Icons.Default.SearchOff
                                    } else {
                                        Icons.Default.FolderOff
                                    },
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.outline,
                                    modifier = Modifier.size(38.dp)
                                )
                                Spacer(modifier = Modifier.height(10.dp))
                                Text(
                                    text = if (uiState.searchQuery.isNotBlank()) stringResource(R.string.no_match) else stringResource(R.string.directory_empty),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.bodyMedium
                                )
                            }
                        }
                    } else {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize()
                        ) {
                            items(filteredFiles, key = { "${it.name}|${it.path}" }) { file ->
                                RemoteFileRow(
                                    file = file,
                                    modifier = Modifier.animateItem(),
                                    onClick = { viewModel.previewFile(file) },
                                    onLongClick = {
                                        if (!uiState.isInArchiveMode) {
                                            viewModel.selectFileForAction(file)
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showVisibilitySettings) {
        AlertDialog(
            onDismissRequest = { showVisibilitySettings = false },
            title = { Text(stringResource(R.string.file_visibility_settings)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.hide_system_files), modifier = Modifier.weight(1f))
                        Switch(checked = uiState.hideSystemFiles, onCheckedChange = viewModel::setHideSystemFiles)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.hide_user_files), modifier = Modifier.weight(1f))
                        Switch(checked = uiState.hideUserFiles, onCheckedChange = viewModel::setHideUserFiles)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showVisibilitySettings = false }) {
                    Text(stringResource(R.string.file_visibility_done))
                }
            }
        )
    }

    if (uiState.showCreateFolderDialog) {
        CreateFileDialog(
            title = stringResource(R.string.new_folder_title),
            label = stringResource(R.string.name_label),
            isOperating = uiState.isOperatingFile,
            errorMessage = uiState.actionErrorMessage,
            onConfirm = { name -> viewModel.executeCreateFolder(name) },
            onDismiss = { viewModel.closeCreateFolderDialog() }
        )
    }

    if (uiState.showCreateFileDialog) {
        CreateFileDialog(
            title = stringResource(R.string.new_file_title),
            label = stringResource(R.string.name_label),
            isOperating = uiState.isOperatingFile,
            errorMessage = uiState.actionErrorMessage,
            onConfirm = { name -> viewModel.executeCreateFile(name) },
            onDismiss = { viewModel.closeCreateFileDialog() }
        )
    }

    if (uiState.selectedFilePreview != null || uiState.isPreviewLoading || uiState.previewError != null) {
        FileEditorScreen(
            filePreview = uiState.selectedFilePreview,
            isLoading = uiState.isPreviewLoading,
            errorMessage = uiState.previewError,
            isSaving = uiState.isSavingFile,
            saveSuccessMessage = uiState.saveSuccessMessage,
            saveErrorMessage = uiState.saveErrorMessage,
            allowSave = true,
            onSaveContent = { path, content ->
                viewModel.saveFileContent(path, content)
            },
            onDismiss = { viewModel.closePreview() }
        )
    }

    uiState.unknownOpenFile?.let { file ->
        UnknownOpenDialog(
            file = file,
            onText = { viewModel.openUnknownAsText() },
            onImage = { viewModel.openUnknownAsImage() },
            onDismiss = { viewModel.closeUnknownOpen() },
        )
    }

    if (uiState.showActionMenu && (uiState.actionTargetFile != null)) {
        FileActionMenuDialog(
            targetFile = uiState.actionTargetFile,
            onPreview = {
                val file = uiState.actionTargetFile
                viewModel.closeActionMenu()
                viewModel.previewFile(file)
            },
            onExecuteInTerminal = {
                val file = uiState.actionTargetFile
                viewModel.executeRemoteFileInTerminal(file)
            },
            onDetails = { viewModel.openFileDetailsDialog() },
            onRename = { viewModel.openRenameDialog() },
            onCompress = { viewModel.openCompressDialog() },
            onDecompress = { viewModel.executeDecompress() },
            onDelete = { viewModel.openDeleteConfirmDialog() },
            onReceive = {
                val file = uiState.actionTargetFile
                viewModel.closeActionMenu()
                if (!file.isDirectory) {
                    receiveTarget = file
                    receiveFile.launch(file.name)
                }
            },
            onDismiss = { viewModel.closeActionMenu() }
        )
    }

    if (uiState.showFileDetailsDialog && uiState.actionTargetFile != null) {
        FileDetailDialog(
            targetFile = uiState.actionTargetFile,
            checksumResult = uiState.checksumResult,
            isCalculating = uiState.isCalculatingChecksum,
            errorMessage = uiState.actionErrorMessage,
            displayPath = RemotePath.toDisplayPath(uiState.actionTargetFile.path, uiState.remotePlatform),
            onCalculateChecksum = { viewModel.executeCalculateChecksum() },
            onDismiss = { viewModel.closeFileDetailsDialog() }
        )
    }

    if (uiState.showCompressDialog && uiState.actionTargetFile != null) {
        CompressDialog(
            targetFile = uiState.actionTargetFile,
            isOperating = uiState.isOperatingFile,
            errorMessage = uiState.actionErrorMessage,
            onConfirmCompress = { format -> viewModel.executeCompress(format) },
            onDismiss = { viewModel.closeCompressDialog() }
        )
    }

    if (uiState.showRenameDialog && uiState.actionTargetFile != null) {
        RenameFileDialog(
            targetFile = uiState.actionTargetFile,
            isOperating = uiState.isOperatingFile,
            errorMessage = uiState.actionErrorMessage,
            onConfirmRename = { newName -> viewModel.executeRenameFile(newName) },
            onDismiss = { viewModel.closeRenameDialog() }
        )
    }

    if (uiState.transferReport.isNotEmpty() || uiState.transferError != null) {
        TransferReportDialog(
            checks = uiState.transferReport,
            error = uiState.transferError,
            onDismiss = { viewModel.closeTransferReport() },
        )
    }

    if (uiState.showDeleteConfirmDialog && uiState.actionTargetFile != null) {
        DeleteConfirmDialog(
            targetFile = uiState.actionTargetFile,
            isOperating = uiState.isOperatingFile,
            errorMessage = uiState.actionErrorMessage,
            onConfirmDelete = { viewModel.executeDeleteFile() },
            onDismiss = { viewModel.closeDeleteConfirmDialog() }
        )
    }

    if (uiState.showExtractPassword) {
        ExtractPasswordDialog(
            error = uiState.extractPasswordError,
            onConfirm = { viewModel.confirmExtractPassword(it) },
            onDismiss = { viewModel.dismissExtractPassword() },
        )
    }

    if (uiState.showSevenZipPrompt && uiState.sevenZipCommand != null) {
        SevenZipPromptDialog(
            command = uiState.sevenZipCommand,
            onRun = { viewModel.runSevenZipInstall() },
            onDismiss = { viewModel.dismissSevenZipPrompt() },
        )
    }
}

@Composable
private fun TransferReportDialog(
    checks: List<TransferCheck>,
    error: String?,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.transfer_done), fontWeight = FontWeight.Bold) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (error != null) {
                    Text(error, color = MaterialTheme.colorScheme.error)
                }
                checks.forEach { check ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(check.fileName, fontWeight = FontWeight.Bold)
                        Text(
                            stringResource(if (check.sent) R.string.transfer_send else R.string.transfer_receive),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            stringResource(if (check.matched) R.string.transfer_match else R.string.transfer_mismatch),
                            color = if (check.matched) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                        )
                        Text(stringResource(R.string.transfer_local), style = MaterialTheme.typography.labelSmall)
                        Text(check.localSha256, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                        Text(stringResource(R.string.transfer_remote), style = MaterialTheme.typography.labelSmall)
                        Text(check.remoteSha256, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) }
        },
    )
}

@Composable
private fun ExtractPasswordDialog(
    error: String?,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var password by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.extract_password_title), fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.extract_password_message))
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text(stringResource(R.string.extract_password_label)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { onConfirm(password) }),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (error != null) {
                    Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(password) }) { Text(stringResource(R.string.extract_password_action)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

@Composable
private fun SevenZipPromptDialog(
    command: String,
    onRun: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.seven_zip_title), fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.seven_zip_message))
                SelectionContainer {
                    Text(command, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onRun) { Text(stringResource(R.string.seven_zip_run)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

@Composable
fun RemoteFileRow(
    file: RemoteFile,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp)
            .combinedClickable(
                onClick = onClick,
                onLongClick = if (file.name == "..") null else onLongClick
            ),
        colors = CardDefaults.cardColors(
            containerColor = if (file.isDirectory) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
            } else {
                MaterialTheme.colorScheme.surfaceContainerLow
            }
        ),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shape = MaterialTheme.shapes.medium
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val icon = when (file.fileType) {
                FileType.DIRECTORY -> Icons.Default.Folder
                FileType.TEXT -> Icons.Default.Code
                FileType.IMAGE -> Icons.Default.Image
                FileType.AUDIO -> Icons.Default.Audiotrack
                FileType.VIDEO -> Icons.Default.Videocam
                FileType.ARCHIVE -> Icons.Default.Archive
                FileType.EXECUTABLE -> Icons.Default.Terminal
                FileType.BINARY -> Icons.Default.Terminal
                FileType.UNKNOWN -> Icons.AutoMirrored.Filled.InsertDriveFile
            }

            val tint = when (file.fileType) {
                FileType.DIRECTORY -> Color(0xFFF59E0B)
                FileType.TEXT -> Color(0xFF3B82F6)
                FileType.IMAGE -> Color(0xFF8B5CF6)
                FileType.AUDIO -> Color(0xFF06B6D4)
                FileType.VIDEO -> Color(0xFFEF4444)
                FileType.ARCHIVE -> Color(0xFF10B981)
                FileType.EXECUTABLE -> Color(0xFF10B981)
                FileType.BINARY -> Color(0xFFEF4444)
                FileType.UNKNOWN -> Color(0xFF64748B)
            }

            Surface(
                shape = CircleShape,
                color = tint.copy(alpha = 0.15f),
                modifier = Modifier.size(40.dp)
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = tint,
                    modifier = Modifier.padding(10.dp)
                )
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = file.name,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.height(2.dp))
                if (file.name == "..") {
                    Text(
                        text = stringResource(R.string.go_up),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                } else {
                    Text(
                        text = if (file.isDirectory) stringResource(R.string.type_directory) else formatFileSize(file.size),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}
