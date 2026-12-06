package com.jh270.toolbox.ssh

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import com.jh270.toolbox.R
import com.jh270.toolbox.sshnet.ExecChannel
import com.jh270.toolbox.sshnet.ShellChannel
import com.jh270.toolbox.sshnet.SftpChannel
import com.jh270.toolbox.sshnet.SshPrivateKeys
import com.jh270.toolbox.sshnet.SshSession
import com.jh270.toolbox.data.ArchiveEntryItem
import com.jh270.toolbox.data.AuthType
import com.jh270.toolbox.data.ChecksumResult
import com.jh270.toolbox.data.FilePreview
import com.jh270.toolbox.data.FileType
import com.jh270.toolbox.data.FileVisibility
import com.jh270.toolbox.data.RemoteFile
import com.jh270.toolbox.data.RemotePath
import com.jh270.toolbox.data.RemotePlatform
import com.jh270.toolbox.data.RemotePlatformDetector
import com.jh270.toolbox.data.SshConfig
import com.jh270.toolbox.data.TransferCheck
import com.jh270.toolbox.archive.TarInput
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import com.jh270.toolbox.archive.TarOutput
import com.jh270.toolbox.archive.gzipInput
import com.jh270.toolbox.archive.gzipOutput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.Executors
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

private class NotConnected(message: String) : IllegalStateException(message)

private class LoadedEntry(val bytes: ByteArray, val hitCap: Boolean, val path: String)

private class StreamedBytes(val data: ByteArray, val hitCap: Boolean)

internal class ArchivePasswordRequired(message: String) : IllegalStateException(message)

internal class SevenZipRequired(val command: String, message: String) : IllegalStateException(message)

private class HashingInputStream(
    private val source: InputStream,
    private val digest: MessageDigest,
) : InputStream() {
    override fun read(): Int {
        val value = source.read()
        if (value >= 0) digest.update(value.toByte())
        return value
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val count = source.read(buffer, offset, length)
        if (count > 0) digest.update(buffer, offset, count)
        return count
    }

    override fun close() {
        source.close()
    }
}

private const val IMAGE_PREVIEW_BYTES = 80L * 1024 * 1024

class SshRepository(private val context: Context) {
    private fun text(id: Int, vararg args: Any): String = context.getString(id, *args)

    private fun notConnected(): Nothing = throw NotConnected(text(R.string.err_not_connected))

    private var session: SshSession? = null
    private var sftpChannel: SftpChannel? = null

    private var shellChannel: ShellChannel? = null
    private var shellInputStream: InputStream? = null

    @Volatile
    private var shellOutputStream: OutputStream? = null
    private var shellReadingThread: Thread? = null
    private var shellPending: ByteArray = ByteArray(0)

    private val shellWriter = Executors.newSingleThreadExecutor { task ->
        Thread(task, "ssh-shell-writer").apply { isDaemon = true }
    }

    @Volatile
    private var shellClosingLocally = false

    @Volatile
    private var shellSessionToken = 0

    @Volatile
    private var shellSessionEnded = false

    private val gate = Mutex()
    private var lastConfig: SshConfig? = null
    @Volatile
    private var inflightExec: ExecChannel? = null

    @Volatile
    private var previewSftp: SftpChannel? = null

    @Volatile
    private var previewExec: ExecChannel? = null

    @Volatile
    private var sevenZipBinary: String? = null

    private val previewMark = ThreadLocal<Boolean>()

    @Volatile
    private var reconnectNotified = false

    @Volatile
    var remotePlatform: RemotePlatform = RemotePlatform.UNKNOWN
        private set

    suspend fun connect(config: SshConfig): Result<String> = withContext(Dispatchers.IO) {
        gate.withLock { connectLocked(config, recovering = false) }
    }

    suspend fun reconnect(): Result<String> = withContext(Dispatchers.IO) {
        gate.withLock {
            val config = lastConfig ?: return@withLock Result.failure(IllegalStateException(text(R.string.err_no_session)))
            connectLocked(config, recovering = true)
        }
    }

    suspend fun probeAlive(): Boolean = withContext(Dispatchers.IO) {
        if (session == null || sftpChannel == null) return@withContext false
        gate.withLock {
            try {
                val sess = session ?: return@withLock false
                val channel = sftpChannel ?: return@withLock false
                if (!sess.isConnected || !channel.isConnected) return@withLock false
                channel.pwd()
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    fun consumeReconnectNotice(): Boolean {
        if (!reconnectNotified) return false
        reconnectNotified = false
        return true
    }

    private fun connectLocked(config: SshConfig, recovering: Boolean): Result<String> {
        var openedSession: SshSession? = null
        var openedChannel: SftpChannel? = null
        return try {
            disconnectInternal()
            remotePlatform = RemotePlatform.UNKNOWN
            val privateKey = if (config.authType == AuthType.PRIVATE_KEY && config.privateKey.isNotBlank()) {
                normalizePrivateKey(config.privateKey)
            } else {
                null
            }
            if (privateKey != null) {
                SshPrivateKeys.load(privateKey, config.passphrase.ifBlank { null })
            }

            val newSession = SshSession()
            openedSession = newSession
            newSession.setServerAliveInterval(15_000)
            newSession.setServerAliveCountMax(4)
            newSession.connect(
                username = config.username,
                host = config.host,
                port = config.port,
                password = if (config.authType == AuthType.PASSWORD) config.password else null,
                privateKey = privateKey,
                passphrase = config.passphrase.ifBlank { null },
                timeoutMs = 20000,
                preferPublicKey = config.authType != AuthType.PASSWORD
            )

            val channel = newSession.openChannel("sftp") as SftpChannel
            openedChannel = channel
            channel.connect(20000)
            val pwd = RemotePath.normalize(channel.pwd())
            remotePlatform = detectRemotePlatform(newSession, pwd)

            session = newSession
            sftpChannel = channel
            lastConfig = config
            if (recovering) reconnectNotified = true
            Result.success(pwd)
        } catch (e: Throwable) {
            try {
                openedChannel?.disconnect()
            } catch (_: Throwable) {}
            try {
                openedSession?.disconnect()
            } catch (_: Throwable) {}
            try {
                disconnectInternal()
            } catch (_: Throwable) {}
            Result.failure(Exception(formatSshException(e)))
        }
    }

    suspend fun disconnect() = withContext(Dispatchers.IO) {
        gate.withLock {
            lastConfig = null
            reconnectNotified = false
            disconnectInternal()
        }
    }

    private suspend fun <T> remoteCall(block: () -> Result<T>): Result<T> = withContext(Dispatchers.IO) {
        gate.withLock {
            val first = invokeRemote(block)
            if (first.isSuccess) return@withLock first
            val error = first.exceptionOrNull() ?: return@withLock first
            if (error is CancellationException) throw error
            ensureActive()
            if (!shouldReconnect(error)) return@withLock first
            val config = lastConfig ?: return@withLock first
            val restored = connectLocked(config, recovering = true)
            if (restored.isFailure) {
                val failure = restored.exceptionOrNull() ?: error
                if (failure is CancellationException) throw failure
                return@withLock Result.failure(failure)
            }
            ensureActive()
            invokeRemote(block)
        }
    }

    private fun <T> invokeRemote(block: () -> Result<T>): Result<T> {
        return try {
            val result = block()
            val error = result.exceptionOrNull()
            if (error is CancellationException) throw error
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun shouldReconnect(error: Throwable): Boolean {
        if (isTransportFailure(error)) return true
        return session?.isConnected != true || sftpChannel?.isConnected != true
    }

    private fun isTransportFailure(error: Throwable): Boolean {
        if (generateSequence(error) { it.cause }.any { it is NotConnected }) return true
        val text = generateSequence(error) { it.cause }
            .joinToString(" ") { "${it.javaClass.name} ${it.message}" }
            .lowercase()
        val markers = listOf(
            "session is down",
            "channel is not opened",
            "channel is closed",
            "pipe closed",
            "broken pipe",
            "connection reset",
            "connection abort",
            "socket closed",
            "socket is closed",
            "inputstream is closed",
            "outputstream is closed",
            "end of io stream",
            "not connected",
            "session is not connected",
            "software caused connection abort",
            "connection timed out",
            "sockettimeoutexception",
            "not connected to the ssh server"
        )
        return markers.any { text.contains(it) }
    }

    private fun disconnectInternal() {
        try {
            previewExec?.disconnect()
        } catch (_: Exception) {}
        previewExec = null
        try {
            previewSftp?.disconnect()
        } catch (_: Exception) {}
        previewSftp = null
        sevenZipBinary = null
        closeShellSessionInternal()

        try {
            sftpChannel?.disconnect()
        } catch (_: Exception) {}
        sftpChannel = null

        try {
            session?.disconnect()
        } catch (_: Exception) {}
        session = null

        remotePlatform = RemotePlatform.UNKNOWN
    }

    @Suppress("unused")
    fun isConnected(): Boolean {
        return session?.isConnected == true && sftpChannel?.isConnected == true
    }

    fun isShellRunning(): Boolean {
        return !shellSessionEnded && shellChannel?.isConnected == true && shellOutputStream != null
    }

    @Suppress("BlockingMethodInNonBlockingContext")
    suspend fun startShellSession(cols: Int, rows: Int, onOutput: (String) -> Unit, onExit: () -> Unit): Result<Unit> = remoteCall {
        runCatching {
            val sess = session ?: notConnected()
            val token = ++shellSessionToken
            closeShellSessionInternal()
            shellClosingLocally = false
            shellSessionEnded = false

            val channel = sess.openChannel("shell") as ShellChannel
            channel.setPty(true)
            channel.setPtyType("xterm-256color", cols, rows, 0, 0)
            try {
                channel.setEnv("TERM", "xterm-256color")
            } catch (_: Exception) {}
            try {
                channel.setEnv("LANG", "en_US.UTF-8")
            } catch (_: Exception) {}

            val inStream = channel.inputStream
            val outStream = channel.outputStream

            channel.connect(15000)

            shellChannel = channel
            shellInputStream = inStream
            shellOutputStream = outStream
            shellPending = ByteArray(0)
            if (remotePlatform == RemotePlatform.WINDOWS) {
                outStream.write("chcp 65001\r".toByteArray(Charsets.US_ASCII))
                outStream.flush()
            }

            shellReadingThread = Thread {
                val ended = readShellLoop(
                    read = { buffer -> inStream.read(buffer) },
                    isChannelAlive = { !channel.isClosed && channel.isConnected },
                    decode = { buffer, count -> decodeShell(buffer, count) },
                    onOutput = onOutput
                )
                if (!shouldReportShellExit(ended, token, shellSessionToken, shellClosingLocally)) return@Thread
                shellSessionEnded = true
                onExit()
            }.apply { start() }
        }
    }

    suspend fun sendShellRaw(bytes: ByteArray) {
        shellWriter.execute {
            runCatching {
                shellOutputStream?.let { out ->
                    out.write(bytes)
                    out.flush()
                }
            }
        }
    }

    suspend fun sendShellInput(input: String) = sendShellRaw(input.toByteArray(Charsets.UTF_8))

    suspend fun sendShellControlChar(char: Char) {
        val controlCode = (char.uppercaseChar() - 'A' + 1).toByte()
        sendShellRaw(byteArrayOf(controlCode))
    }

    suspend fun resizeTerminal(cols: Int, rows: Int) = withContext(Dispatchers.IO) {
        runCatching {
            shellChannel?.setPtySize(cols, rows, 0, 0)
        }
    }

    suspend fun closeShellSession() = withContext(Dispatchers.IO) {
        gate.withLock { closeShellSessionInternal() }
    }

    private fun closeShellSessionInternal() {
        shellClosingLocally = true

        try {
            shellReadingThread?.interrupt()
        } catch (_: Exception) {}
        shellReadingThread = null

        try {
            shellOutputStream?.close()
        } catch (_: Exception) {}
        shellOutputStream = null

        try {
            shellInputStream?.close()
        } catch (_: Exception) {}
        shellInputStream = null

        try {
            shellChannel?.disconnect()
        } catch (_: Exception) {}
        shellChannel = null
        shellPending = ByteArray(0)
    }

    suspend fun listFiles(path: String): Result<List<RemoteFile>> = remoteCall {
        runCatching {
            val channel = sftpChannel ?: notConnected()
            val targetPath = RemotePath.normalize(if (path.isBlank()) "/" else path)

            @Suppress("UNCHECKED_CAST")
            val entries = channel.ls(targetPath)
            val windowsAttributes = if (remotePlatform == RemotePlatform.WINDOWS && RemotePath.looksLikeWindows(targetPath)) {
                runCatching {
                    val sess = session ?: notConnected()
                    FileVisibility.parseWindowsAttributes(runExecCapture(sess, FileVisibility.windowsAttributesCommand(targetPath), 5000))
                }.getOrDefault(emptyMap())
            } else {
                emptyMap()
            }

            val fileItems = mutableListOf<RemoteFile>()
            for (entry in entries) {
                val name = entry.filename
                if (name == "." || name == "..") continue

                val attrs = entry.attrs
                val isDir = attrs.isDir
                val size = attrs.size
                val permissions = attrs.permissionsString
                val mTime = attrs.mTime.toLong() * 1000

                val owner = attrs.uId.toString()
                val group = attrs.gId.toString()

                val fullPath = RemotePath.join(targetPath, name)

                val type = determineFileType(name, isDir)

                fileItems.add(
                    RemoteFile(
                        name = name,
                        path = fullPath,
                        isDirectory = isDir,
                        size = size,
                        permissions = permissions,
                        owner = owner,
                        group = group,
                        modifiedTime = mTime,
                        fileType = type,
                        hiddenKind = FileVisibility.classify(name, remotePlatform, windowsAttributes[name])
                    )
                )
            }

            fileItems.sortWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))

            val finalResult = mutableListOf<RemoteFile>()
            if (!RemotePath.isRoot(targetPath)) {
                val parentPath = RemotePath.parent(targetPath)
                finalResult.add(
                    RemoteFile(
                        name = "..",
                        path = parentPath,
                        isDirectory = true,
                        size = 0,
                        permissions = "drwxr-xr-x",
                        owner = "root",
                        group = "root",
                        modifiedTime = 0,
                        fileType = FileType.DIRECTORY
                    )
                )
            }

            finalResult.addAll(fileItems)
            finalResult
        }
    }

    suspend fun createFolder(parentPath: String, folderName: String): Result<Unit> = remoteCall {
        runCatching {
            val channel = sftpChannel ?: notConnected()
            val newFolderPath = RemotePath.join(parentPath, folderName)
            channel.mkdir(newFolderPath)
        }
    }

    suspend fun createFile(parentPath: String, fileName: String): Result<Unit> = remoteCall {
        runCatching {
            val channel = sftpChannel ?: notConnected()
            val newFilePath = RemotePath.join(parentPath, fileName)
            val inputStream = ByteArrayInputStream(ByteArray(0))
            channel.put(inputStream, newFilePath, SftpChannel.OVERWRITE)
        }
    }

    suspend fun directoryTarget(path: String): Result<Boolean> = remoteCall {
        runCatching {
            val channel = sftpChannel ?: notConnected()
            channel.stat(path).isDir
        }
    }

    suspend fun previewFile(file: RemoteFile, maxBytes: Int = TEXT_LOAD_LIMIT): Result<FilePreview> = previewCall { channel ->
        runCatching {
            if (file.isDirectory) return@runCatching failedPreview(file, FileType.DIRECTORY, text(R.string.err_folder_preview))
            val fileType = if (file.fileType == FileType.UNKNOWN) determineFileType(file.name, false) else file.fileType
            val svg = file.name.endsWith(".svg", ignoreCase = true)
            if (fileType == FileType.IMAGE && !svg) {
                val image = previewImage(channel, file, fileType)
                if (image != null) return@runCatching image
            }
            val limit = maxBytes.coerceAtMost(TEXT_LOAD_LIMIT).coerceAtLeast(1)
            val (raw, hitCap) = channel.get(file.path).use { readCapped(it, limit) }
            val (bytes, resumeAt) = clipTextBytes(raw, hitCap)
            editableFilePreview(
                name = file.name,
                path = file.path,
                size = file.size,
                permissions = file.permissions,
                modifiedTime = file.modifiedTime,
                bytes = bytes,
                fileType = if (svg) FileType.TEXT else fileType,
                windows = remotePlatform == RemotePlatform.WINDOWS,
                truncated = hitCap,
                resumeAt = resumeAt,
            )
        }
    }

    suspend fun listArchiveEntries(file: RemoteFile): Result<List<ArchiveEntryItem>> = previewCall { channel ->
        runCatching {
            val lowerName = file.name.lowercase()
            stripArchiveRoot(
                file.name,
                when {
                    lowerName.endsWith(".zip") -> readZipEntries(channel, file.path)
                    lowerName.endsWith(".7z") -> readSevenZEntries(channel, file.path)
                    else -> listTarEntries(channel, file)
                },
            )
        }
    }

    suspend fun previewArchiveEntry(archiveFile: RemoteFile, entryPath: String, openAs: FileType? = null): Result<FilePreview> = previewCall { channel ->
        runCatching {
            val innerName = entryPath.trimEnd('/').substringAfterLast('/').substringAfterLast('\\')
            val innerType = if (openAs == FileType.TEXT || openAs == FileType.IMAGE) openAs else determineFileType(innerName, false)
            val svg = innerName.endsWith(".svg", ignoreCase = true)
            val limit = if (openAs != FileType.TEXT && innerType == FileType.IMAGE && !svg) IMAGE_PREVIEW_BYTES.toInt() else TEXT_LOAD_LIMIT
            val loaded = loadArchiveEntry(channel, archiveFile, entryPath, limit)
            val raw = loaded.bytes
            val innerPath = normalizeEntry(loaded.path).ifBlank { normalizeEntry(entryPath) }
            if (openAs != FileType.TEXT && innerType == FileType.IMAGE && !svg && !loaded.hitCap) {
                val image = decodeImageBytes(innerName, raw)
                if (image != null) {
                    return@runCatching FilePreview(
                        name = innerName,
                        path = innerPath,
                        size = raw.size.toLong(),
                        permissions = "-rw-r--r--",
                        modifiedTime = System.currentTimeMillis(),
                        imageData = image,
                        fileType = innerType,
                        editable = false,
                    )
                }
            }
            val textHit = loaded.hitCap || raw.size > TEXT_LOAD_LIMIT
            val clipped = if (raw.size > TEXT_LOAD_LIMIT) raw.copyOf(TEXT_LOAD_LIMIT) else raw
            val (bytes, resumeAt) = clipTextBytes(clipped, textHit)
            editableFilePreview(
                name = innerName,
                path = innerPath,
                size = raw.size.toLong(),
                permissions = "-rw-r--r--",
                modifiedTime = System.currentTimeMillis(),
                bytes = bytes,
                fileType = if (svg) FileType.TEXT else innerType,
                windows = remotePlatform == RemotePlatform.WINDOWS,
                truncated = textHit,
                resumeAt = resumeAt,
            )
        }
    }

    suspend fun saveArchiveEntry(
        archiveFile: RemoteFile,
        entryPath: String,
        content: String,
        charsetName: String = "UTF-8",
        resumeAt: Long = 0L,
        preserveTail: Boolean = false,
    ): Result<Long> = remoteCall {
        runCatching {
            val channel = sftpChannel ?: notConnected()
            val sess = session ?: notConnected()
            val kind = archiveKind(archiveFile.name)
            if (kind.isEmpty()) throw IllegalArgumentException(text(R.string.err_archive_edit))
            val entry = RemotePath.safeRelative(entryPath) ?: throw IllegalArgumentException(text(R.string.err_archive_missing, entryPath))
            val prefix = encodeEditableText(content, charsetName)
            val scratch = RemotePath.join(RemotePath.parent(archiveFile.path), ".toolbox-" + java.util.UUID.randomUUID().toString())
            val windows = remotePlatform == RemotePlatform.WINDOWS
            val scriptPath = scratch + if (windows) ".ps1" else ".sh"
            try {
                ByteArrayInputStream(prefix).use { channel.put(it, scratch, SftpChannel.OVERWRITE) }
                val script = if (windows) {
                    windowsArchiveScript(kind, archiveFile.path, entry, scratch, resumeAt, preserveTail)
                } else {
                    unixArchiveScript(kind, archiveFile.path, entry, scratch, resumeAt, preserveTail)
                }
                val encoded = script.toByteArray(Charsets.UTF_8)
                val scriptBytes = if (windows) byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + encoded else encoded
                ByteArrayInputStream(scriptBytes).use { channel.put(it, scriptPath, SftpChannel.OVERWRITE) }
                val command = if (windows) {
                    val win = remoteShellPath(scriptPath).replace("\"", "")
                    "powershell.exe -NoProfile -NonInteractive -ExecutionPolicy Bypass -File \"$win\""
                } else {
                    "sh ${shellQuote(scriptPath)}"
                }
                try {
                    executeSshCommand(sess, command)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (isTransportFailure(e)) throw e
                    if (isToolMissing(e) || e.message.isNullOrBlank()) throw IllegalStateException(text(R.string.err_archive_edit))
                    throw e
                }
                if (preserveTail) prefix.size.toLong() else 0L
            } finally {
                try { channel.rm(scriptPath) } catch (_: Exception) {}
                try { channel.rm(scratch) } catch (_: Exception) {}
            }
        }
    }

    suspend fun sendLocalFiles(uris: List<Uri>, remoteDir: String): Result<List<TransferCheck>> = remoteCall {
        runCatching {
            val channel = sftpChannel ?: notConnected()
            val sess = session ?: notConnected()
            val checks = mutableListOf<TransferCheck>()
            for (uri in uris) {
                val name = localDisplayName(uri)
                val remotePath = RemotePath.join(remoteDir, name)
                val input = context.contentResolver.openInputStream(uri) ?: throw IOException(text(R.string.err_transfer_hash))
                val digest = MessageDigest.getInstance("SHA-256")
                val localHash = HashingInputStream(input, digest).use { hashed ->
                    channel.put(hashed, remotePath, SftpChannel.OVERWRITE)
                    sha256Hex(digest)
                }
                val remoteHash = remoteSha256(sess, channel, remotePath)
                val matched = localHash.equals(remoteHash, ignoreCase = true)
                checks += TransferCheck(name, sent = true, localSha256 = localHash, remoteSha256 = remoteHash, matched = matched)
                if (!matched) {
                    try { channel.rm(remotePath) } catch (_: Exception) {}
                    return@runCatching checks
                }
            }
            checks
        }
    }

    suspend fun receiveLocalFile(file: RemoteFile, destination: Uri): Result<TransferCheck> = remoteCall {
        runCatching {
            if (file.isDirectory) throw IllegalArgumentException(text(R.string.err_transfer_dir))
            val channel = sftpChannel ?: notConnected()
            val sess = session ?: notConnected()
            val remoteCommandHash = tryRemoteSha256(sess, file.path)
            val output = context.contentResolver.openOutputStream(destination) ?: throw IOException(text(R.string.err_transfer_hash))
            val digest = MessageDigest.getInstance("SHA-256")
            try {
                output.use { out ->
                    channel.get(file.path).use { input ->
                        val buffer = ByteArray(131072)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            out.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                        }
                    }
                }
            } catch (e: Exception) {
                deleteDocument(destination)
                throw e
            }
            val localHash = sha256Hex(digest)
            val remoteHash = remoteCommandHash ?: sftpSha256(channel, file.path)
            val matched = localHash.equals(remoteHash, ignoreCase = true)
            if (!matched) deleteDocument(destination)
            TransferCheck(file.name, sent = false, localSha256 = localHash, remoteSha256 = remoteHash, matched = matched)
        }
    }

    suspend fun saveFileContent(
        path: String,
        content: String,
        charsetName: String = "UTF-8",
        resumeAt: Long = 0L,
        preserveTail: Boolean = false,
    ): Result<Long> = remoteCall {
        runCatching {
            val channel = sftpChannel ?: notConnected()
            val prefix = encodeEditableText(content, charsetName)
            if (!preserveTail && resumeAt <= 0L) {
                ByteArrayInputStream(prefix).use { channel.put(it, path, SftpChannel.OVERWRITE) }
                0L
            } else {
                val tailAt = resumeAt.coerceAtLeast(0L)
                val temp = File.createTempFile("toolbox_save_", ".bin")
                try {
                    FileOutputStream(temp).use { out ->
                        out.write(prefix)
                        channel.get(path, tailAt).use { input -> input.copyTo(out, 131072) }
                    }
                    FileInputStream(temp).use { channel.put(it, path, SftpChannel.OVERWRITE) }
                    prefix.size.toLong()
                } finally {
                    temp.delete()
                }
            }
        }
    }

    suspend fun deleteFileOrFolder(file: RemoteFile): Result<Unit> = remoteCall {
        runCatching {
            val channel = sftpChannel ?: notConnected()
            if (file.isDirectory) {
                deleteRecursive(channel, file.path)
            } else {
                channel.rm(file.path)
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun deleteRecursive(channel: SftpChannel, path: String) {
        val entries = channel.ls(path)
        for (entry in entries) {
            val name = entry.filename
            if (name == "." || name == "..") continue
            val childPath = RemotePath.join(path, name)
            if (entry.attrs.isDir) {
                deleteRecursive(channel, childPath)
            } else {
                channel.rm(childPath)
            }
        }
        channel.rmdir(path)
    }

    suspend fun renameFileOrFolder(file: RemoteFile, newName: String): Result<Unit> = remoteCall {
        runCatching {
            val channel = sftpChannel ?: notConnected()
            val newPath = RemotePath.join(RemotePath.parent(file.path), newName)
            channel.rename(file.path, newPath)
        }
    }

    suspend fun calculateChecksums(file: RemoteFile): Result<ChecksumResult> = remoteCall {
        runCatching {
            val channel = sftpChannel ?: notConnected()
            val md5Digest = MessageDigest.getInstance("MD5")
            val sha256Digest = MessageDigest.getInstance("SHA-256")

            val inputStream = channel.get(file.path)
            val buffer = ByteArray(16384)
            var read: Int

            while (inputStream.read(buffer).also { read = it } != -1) {
                md5Digest.update(buffer, 0, read)
                sha256Digest.update(buffer, 0, read)
            }
            inputStream.close()

            val md5Hex = md5Digest.digest().joinToString("") { "%02x".format(it) }
            val sha256Hex = sha256Digest.digest().joinToString("") { "%02x".format(it) }

            ChecksumResult(
                fileName = file.name,
                filePath = file.path,
                md5 = md5Hex,
                sha256 = sha256Hex
            )
        }
    }

    private fun normalizePrivateKey(key: String): String {
        var normalized = key.replace("\r\n", "\n").replace('\r', '\n').trim()
        if (normalized.isNotEmpty() && !normalized.endsWith("\n")) {
            normalized += "\n"
        }
        return normalized
    }

    private fun shellQuote(arg: String): String {
        return if (remotePlatform == RemotePlatform.WINDOWS) {
            "\"" + arg.replace("\"", "\"\"") + "\""
        } else {
            "'" + arg.replace("'", "'\\''") + "'"
        }
    }

    private fun remoteShellPath(path: String): String {
        return if (remotePlatform == RemotePlatform.WINDOWS) RemotePath.toWindowsPath(path) else path
    }

    private fun shellArg(path: String): String = shellQuote(remoteShellPath(path))

    private fun runExecCapture(sess: SshSession, command: String, timeoutMs: Int = 120000): String {
        val channel = sess.openChannel("exec") as ExecChannel
        trackExec(channel)
        try {
            channel.setCommand(command)
            val err = ByteArrayOutputStream()
            channel.setErrStream(err)
            val input = channel.inputStream
            channel.connect(15000)
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            val deadline = System.currentTimeMillis() + timeoutMs
            while (true) {
                while (input.available() > 0) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                }
                if (channel.isClosed) {
                    while (input.available() > 0) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                    }
                    break
                }
                if (System.currentTimeMillis() > deadline) break
                Thread.sleep(25)
            }
            val stdout = decodeBytes(out.toByteArray(), remotePlatform == RemotePlatform.WINDOWS)
            if (stdout.isNotBlank()) return stdout
            return decodeBytes(err.toByteArray(), remotePlatform == RemotePlatform.WINDOWS)
        } finally {
            untrackExec(channel)
            try {
                channel.disconnect()
            } catch (_: Exception) {}
        }
    }

    private fun detectRemotePlatform(sess: SshSession, homePath: String): RemotePlatform {
        val banner = sess.serverVersion ?: ""
        val quick = RemotePlatformDetector.fromSignals(banner, homePath, "")
        if (quick == RemotePlatform.WINDOWS) return RemotePlatform.WINDOWS
        val uname = runExecCapture(sess, "uname -s", 8000)
        val fromUname = RemotePlatformDetector.fromSignals(banner, homePath, uname)
        if (fromUname != RemotePlatform.UNKNOWN) return fromUname
        val ver = runExecCapture(sess, "cmd.exe /d /c ver", 8000)
        val fromVer = RemotePlatformDetector.fromSignals(banner, homePath, ver)
        return if (fromVer == RemotePlatform.WINDOWS) RemotePlatform.WINDOWS else RemotePlatform.UNIX
    }

    private fun decodeBytes(bytes: ByteArray, windows: Boolean): String {
        if (bytes.isEmpty()) return ""
        val utf8 = try {
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: Exception) {
            null
        }
        if (utf8 != null && !windows) return utf8
        if (utf8 != null && windows && !utf8.contains('\uFFFD')) return utf8
        return try {
            String(bytes, charset("GBK"))
        } catch (_: Exception) {
            utf8 ?: String(bytes, Charsets.ISO_8859_1)
        }
    }

    private fun decodeShell(buffer: ByteArray, length: Int): String {
        val merged = ByteArray(shellPending.size + length)
        System.arraycopy(shellPending, 0, merged, 0, shellPending.size)
        System.arraycopy(buffer, 0, merged, shellPending.size, length)
        val tail = incompleteUtf8Tail(merged)
        val usable = merged.size - tail
        shellPending = if (tail == 0) ByteArray(0) else merged.copyOfRange(usable, merged.size)
        if (usable <= 0) return ""
        val slice = if (usable == merged.size) merged else merged.copyOf(usable)
        return decodeBytes(slice, remotePlatform == RemotePlatform.WINDOWS)
    }

    private fun incompleteUtf8Tail(bytes: ByteArray): Int {
        var index = bytes.size - 1
        var continuation = 0
        while (index >= 0 && continuation < 3 && (bytes[index].toInt() and 0xC0) == 0x80) {
            index--
            continuation++
        }
        if (index < 0) return 0
        val lead = bytes[index].toInt() and 0xFF
        val need = when {
            lead and 0x80 == 0 -> 0
            lead and 0xE0 == 0xC0 -> 2
            lead and 0xF0 == 0xE0 -> 3
            lead and 0xF8 == 0xF0 -> 4
            else -> 0
        }
        if (need == 0) return 0
        val have = bytes.size - index
        return if (have < need) have else 0
    }

    private fun psQuote(value: String): String = "'" + value.replace("'", "''") + "'"

    private fun ps(script: String): String {
        val body = "[Console]::OutputEncoding = New-Object System.Text.UTF8Encoding \$false; $script"
        return "powershell.exe -NoProfile -NonInteractive -Command ${psQuote(body)}"
    }

    private fun windowsPath(path: String): String = RemotePath.toWindowsPath(path)

    private fun parseUnzipListing(output: String): List<ArchiveEntryItem> {
        val entries = mutableListOf<ArchiveEntryItem>()
        var parsingFiles = false
        output.lines().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.startsWith("----")) {
                parsingFiles = !parsingFiles
                return@forEach
            }
            if (parsingFiles && trimmed.isNotEmpty()) {
                val tokens = trimmed.split(Regex("\\s+"))
                if (tokens.size >= 4) {
                    val size = tokens[0].toLongOrNull() ?: 0L
                    val entryPath = tokens.drop(3).joinToString(" ")
                    val isDir = entryPath.endsWith("/")
                    val rawName = entryPath.trimEnd('/')
                    if (rawName.isNotBlank() && !rawName.startsWith("----")) {
                        entries.add(
                            ArchiveEntryItem(
                                path = entryPath,
                                name = rawName.substringAfterLast('/'),
                                isDirectory = isDir,
                                size = if (isDir) 0L else size
                            )
                        )
                    }
                }
            }
        }
        return entries
    }

    private fun parseTarVerboseListing(output: String): List<ArchiveEntryItem> {
        val entries = mutableListOf<ArchiveEntryItem>()
        output.lines().forEach { line ->
            val cleanLine = line.trim()
            if (cleanLine.isBlank()) return@forEach
            val tokens = cleanLine.split(Regex("\\s+"))
            if (tokens.size < 6) return@forEach

            val perms = tokens[0]
            val size: Long
            val entryPath: String
            if (tokens[1].contains('/')) {
                size = tokens[2].toLongOrNull() ?: 0L
                entryPath = tokens.drop(5).joinToString(" ")
            } else if (tokens.size >= 9) {
                size = tokens[4].toLongOrNull() ?: 0L
                entryPath = tokens.drop(8).joinToString(" ")
            } else {
                return@forEach
            }

            val isDir = perms.startsWith("d") || entryPath.endsWith("/")
            val rawName = entryPath.trimEnd('/')
            if (rawName.isNotBlank()) {
                entries.add(
                    ArchiveEntryItem(
                        path = entryPath,
                        name = rawName.substringAfterLast('/'),
                        isDirectory = isDir,
                        size = if (isDir) 0L else size
                    )
                )
            }
        }
        return entries
    }

    private fun parsePathOnlyListing(output: String): List<ArchiveEntryItem> {
        val entries = mutableListOf<ArchiveEntryItem>()
        output.lines().forEach { line ->
            val cleanLine = line.trim()
            if (cleanLine.isBlank()) return@forEach
            val isDir = cleanLine.endsWith("/")
            val entryName = cleanLine.trimEnd('/')
            if (entryName.isNotBlank()) {
                entries.add(
                    ArchiveEntryItem(
                        path = cleanLine,
                        name = entryName.substringAfterLast('/'),
                        isDirectory = isDir,
                        size = 0L
                    )
                )
            }
        }
        return entries
    }

    private fun normalizeEntry(path: String): String {
        return path.replace('\\', '/').trim().removePrefix("./").trim('/')
    }

    private fun sameEntry(entryName: String, wanted: String): Boolean {
        return normalizeEntry(entryName) == normalizeEntry(wanted)
    }

    private fun stripArchiveRoot(archiveName: String, entries: List<ArchiveEntryItem>): List<ArchiveEntryItem> {
        val root = normalizeEntry(archiveName)
        if (root.isEmpty() || entries.isEmpty()) return entries
        val paths = entries.map { normalizeEntry(it.path) }
        if (paths.any { it.isNotEmpty() && it != root && !it.startsWith("$root/") }) return entries
        return entries.mapNotNull { item ->
            val stripped = normalizeEntry(item.path).removePrefix("$root/").removePrefix(root)
            if (stripped.isEmpty()) null
            else item.copy(
                path = if (item.isDirectory || item.path.endsWith("/") || item.path.endsWith("\\")) "$stripped/" else stripped,
                name = stripped.substringAfterLast('/'),
            )
        }
    }

    private fun readZipEntryContent(channel: SftpChannel, archivePath: String, entryPath: String, limit: Int): LoadedEntry {
        val temp = downloadToTemp(channel, archivePath)
        try {
            openZipFile(temp).use { zip ->
                val entry = findZipEntry(zip, entryPath) ?: throw IllegalStateException(text(R.string.err_archive_missing, entryPath))
                val (bytes, hit) = zip.getInputStream(entry).use { readCapped(it, limit) }
                return LoadedEntry(bytes, hit, normalizeEntry(entry.name))
            }
        } finally {
            temp.delete()
        }
    }

    private fun findZipEntry(zip: ZipFile, entryPath: String): ZipEntry? {
        val wanted = normalizeEntry(entryPath)
        val cursor = zip.entries()
        var nested: ZipEntry? = null
        while (cursor.hasMoreElements()) {
            val entry = cursor.nextElement()
            val name = normalizeEntry(entry.name)
            if (name == wanted) return entry
            if (nested == null && wanted.isNotEmpty() && name.endsWith("/$wanted")) nested = entry
        }
        return nested
    }

    private fun readZipEntries(channel: SftpChannel, path: String): List<ArchiveEntryItem> {
        if (remotePlatform != RemotePlatform.WINDOWS) {
            val sess = session
            if (sess != null) {
                try {
                    val parsed = parseUnzipListing(runExecCapture(sess, "unzip -l ${shellQuote(path)}"))
                    if (parsed.isNotEmpty()) return parsed
                } catch (e: Exception) {
                    if (isTransportFailure(e)) throw e
                }
            }
        }
        val temp = downloadToTemp(channel, path)
        try {
            val entries = mutableListOf<ArchiveEntryItem>()
            openZipFile(temp).use { zip ->
                val cursor = zip.entries()
                while (cursor.hasMoreElements()) {
                    val entry = cursor.nextElement()
                    val rawName = entry.name.trimEnd('/')
                    if (rawName.isNotBlank()) {
                        entries.add(
                            ArchiveEntryItem(
                                path = entry.name,
                                name = rawName.substringAfterLast('/'),
                                isDirectory = entry.isDirectory,
                                size = if (entry.isDirectory) 0L else if (entry.size >= 0) entry.size else 0L
                            )
                        )
                    }
                }
            }
            return entries
        } finally {
            temp.delete()
        }
    }

    private fun downloadToTemp(channel: SftpChannel, path: String, maxBytes: Long = Long.MAX_VALUE): File {
        val tempFile = File.createTempFile("toolbox_archive_", ".tmp")
        try {
            FileOutputStream(tempFile).use { fos ->
                channel.get(path).use { input ->
                    val buffer = ByteArray(131072)
                    var total = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > maxBytes) throw IOException(text(R.string.err_preview_too_large))
                        fos.write(buffer, 0, read)
                    }
                }
            }
            return tempFile
        } catch (e: Exception) {
            tempFile.delete()
            throw e
        }
    }

    private fun readSevenZEntries(channel: SftpChannel, path: String): List<ArchiveEntryItem> {
        val sess = session
        if (sess != null) {
            try {
                val command = if (remotePlatform == RemotePlatform.WINDOWS) {
                    ps("7z l -slt ${psQuote(remoteShellPath(path))}")
                } else {
                    "7z l -slt ${shellQuote(path)}"
                }
                val parsed = parseSevenZListing(runExecCapture(sess, command))
                if (parsed.isNotEmpty()) return parsed
            } catch (e: Exception) {
                if (isTransportFailure(e)) throw e
            }
        }
        val tempFile = downloadToTemp(channel, path)
        try {
            val entries = mutableListOf<ArchiveEntryItem>()
            SevenZFile.Builder().setFile(tempFile).get().use { sevenZ ->
                var entry: SevenZArchiveEntry? = sevenZ.nextEntry
                while (entry != null) {
                    val e = entry
                    val rawName = e.name.trimEnd('/')
                    if (rawName.isNotBlank()) {
                        entries.add(
                            ArchiveEntryItem(
                                path = e.name,
                                name = rawName.substringAfterLast('/'),
                                isDirectory = e.isDirectory,
                                size = if (e.isDirectory) 0L else if (e.size >= 0) e.size else 0L
                            )
                        )
                    }
                    entry = sevenZ.nextEntry
                }
            }
            return entries
        } finally {
            tempFile.delete()
        }
    }

    private fun readSevenZEntryContent(channel: SftpChannel, archivePath: String, entryPath: String, limit: Int): LoadedEntry {
        val tempFile = downloadToTemp(channel, archivePath)
        try {
            SevenZFile.Builder().setFile(tempFile).get().use { sevenZ ->
                var entry: SevenZArchiveEntry? = sevenZ.nextEntry
                while (entry != null) {
                    val name = entry.name
                    if (sameEntry(name, entryPath)) {
                        val (bytes, hit) = readCapped(object : InputStream() {
                            override fun read(): Int {
                                val one = ByteArray(1)
                                val count = read(one, 0, 1)
                                return if (count < 0) -1 else one[0].toInt() and 0xff
                            }
                            override fun read(buffer: ByteArray, off: Int, len: Int): Int = sevenZ.read(buffer, off, len)
                        }, limit)
                        return LoadedEntry(bytes, hit, normalizeEntry(name))
                    }
                    entry = sevenZ.nextEntry
                }
            }
            throw IllegalStateException(text(R.string.err_archive_missing, entryPath))
        } finally {
            tempFile.delete()
        }
    }

    private fun buildCompressCommand(parentDir: String, fileName: String, format: String): String {
        if (remotePlatform == RemotePlatform.WINDOWS) {
            val winDir = windowsPath(parentDir).trimEnd('\\')
            return when (format) {
                "tar.gz" -> ps("tar -czf ${psQuote("$winDir\\$fileName.tar.gz")} -C ${psQuote(winDir)} ${psQuote(fileName)}")
                "tar" -> ps("tar -cf ${psQuote("$winDir\\$fileName.tar")} -C ${psQuote(winDir)} ${psQuote(fileName)}")
                "zip" -> throw IllegalArgumentException(text(R.string.err_zip_windows))
                else -> throw IllegalArgumentException(text(R.string.err_compress_format, format))
            }
        }

        val escapedDir = shellQuote(parentDir)
        val escapedFile = shellQuote(fileName)
        return when (format) {
            "zip" -> "cd $escapedDir && zip -r ${shellQuote("$fileName.zip")} $escapedFile"
            "tar.gz" -> "cd $escapedDir && tar -czf ${shellQuote("$fileName.tar.gz")} $escapedFile"
            "tar" -> "cd $escapedDir && tar -cf ${shellQuote("$fileName.tar")} $escapedFile"
            else -> throw IllegalArgumentException(text(R.string.err_compress_format, format))
        }
    }

    private fun isSimpleArchive(fileName: String): Boolean {
        val lower = fileName.lowercase()
        return lower.endsWith(".zip") ||
            lower.endsWith(".tar.gz") ||
            lower.endsWith(".tgz") ||
            lower.endsWith(".tar.bz2") ||
            lower.endsWith(".tbz2") ||
            lower.endsWith(".tbz") ||
            lower.endsWith(".tar.xz") ||
            lower.endsWith(".txz") ||
            lower.endsWith(".tar")
    }

    private fun cmdQuote(value: String): String {
        return "\"" + value.replace("%", "%%").replace("\"", "\"\"") + "\""
    }

    private fun tarExtractCommand(archivePath: String, destDir: String): String {
        return if (remotePlatform == RemotePlatform.WINDOWS) {
            val archive = cmdQuote(windowsPath(archivePath))
            val dest = cmdQuote(windowsPath(destDir).trimEnd('\\'))
            "tar -xf $archive -C $dest"
        } else {
            "tar -xf ${shellQuote(archivePath)} -C ${shellQuote(destDir)}"
        }
    }

    private fun sevenZipExtractCommand(binary: String, archivePath: String, destDir: String, password: String?): String {
        return if (remotePlatform == RemotePlatform.WINDOWS) {
            val bin = cmdQuote(binary)
            val archive = cmdQuote(windowsPath(archivePath))
            val dest = cmdQuote(windowsPath(destDir).trimEnd('\\'))
            val pass = if (password == null) "" else " -p${cmdQuote(password)}"
            "$bin x -y -aoa -o$dest$pass $archive < NUL"
        } else {
            val bin = shellQuote(binary)
            val archive = shellQuote(archivePath)
            val dest = shellQuote("-o$destDir")
            val pass = if (password == null) "" else " ${shellQuote("-p$password")}"
            "$bin x -y -aoa $dest$pass $archive < /dev/null"
        }
    }

    private fun isPasswordFailure(message: String): Boolean {
        val lower = message.lowercase()
        return lower.contains("password") ||
            lower.contains("passphrase") ||
            lower.contains("encrypted") ||
            lower.contains("wrong pass") ||
            message.contains("密码") ||
            message.contains("加密")
    }

    private fun tarNeedsSevenZip(message: String): Boolean {
        if (isPasswordFailure(message) || isToolMissing(RuntimeException(message))) return true
        val lower = message.lowercase()
        return lower.contains("not a tar") ||
            lower.contains("does not look like a tar") ||
            lower.contains("unrecognized") ||
            lower.contains("not supported") ||
            lower.contains("skipping to next header")
    }

    private fun tarListCommand(file: RemoteFile): String {
        val lower = file.name.lowercase()
        val flags = if (lower.endsWith(".tar.gz") || lower.endsWith(".tgz")) "-tzvf" else "-tvf"
        return if (remotePlatform == RemotePlatform.WINDOWS) {
            ps("tar $flags ${psQuote(windowsPath(file.path))}")
        } else {
            "tar $flags ${shellQuote(file.path)}"
        }
    }

    private fun tarReadCommand(file: RemoteFile, entryPath: String): String {
        val lower = file.name.lowercase()
        val flags = if (lower.endsWith(".tar.gz") || lower.endsWith(".tgz")) "-xzOf" else "-xOf"
        return if (remotePlatform == RemotePlatform.WINDOWS) {
            ps("tar $flags ${psQuote(windowsPath(file.path))} ${psQuote(entryPath)}")
        } else {
            "tar $flags ${shellQuote(file.path)} ${shellQuote(entryPath)}"
        }
    }

    fun buildExecuteInTerminalCommand(file: RemoteFile): String {
        return if (remotePlatform == RemotePlatform.WINDOWS) {
            val winPath = windowsPath(file.path).replace("\"", "")
            if (file.name.lowercase().endsWith(".ps1")) {
                "powershell.exe -NoProfile -ExecutionPolicy Bypass -File \"$winPath\""
            } else {
                "cmd.exe /c \"$winPath\""
            }
        } else {
            "chmod +x ${shellQuote(file.path)} && ${shellQuote(file.path)}"
        }
    }

    suspend fun compressFile(file: RemoteFile, format: String): Result<Unit> = workerCall { channel ->
        val parentDir = RemotePath.parent(file.path)
        val fileName = file.name
        if (format == "zip") {
            compressZipSFTPFallback(channel, file, parentDir)
        } else {
            val cmd = buildCompressCommand(parentDir, fileName, format)
            val sess = session ?: notConnected()
            try {
                executeSshCommand(sess, cmd)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                coroutineContext.ensureActive()
                if (isTransportFailure(e)) throw e
                if (format == "tar" || format == "tar.gz") {
                    compressTarLocal(channel, file, parentDir, format == "tar.gz")
                } else {
                    throw e
                }
            }
        }
    }

    private suspend fun <T> workerCall(block: suspend (SftpChannel) -> T): Result<T> = withContext(Dispatchers.IO) {
        val worker = gate.withLock { openExtraSftp() }
        val hook = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null) {
                try {
                    inflightExec?.disconnect()
                } catch (_: Exception) {}
                try {
                    worker.disconnect()
                } catch (_: Exception) {}
            }
        }
        try {
            ensureActive()
            Result.success(block(worker))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ensureActive()
            Result.failure(e)
        } finally {
            hook?.dispose()
            try {
                worker.disconnect()
            } catch (_: Exception) {}
        }
    }

    private fun openExtraSftp(): SftpChannel {
        val sess = session ?: notConnected()
        if (!sess.isConnected) throw IllegalStateException("session is down")
        val channel = sess.openChannel("sftp") as SftpChannel
        channel.connect(20000)
        return channel
    }

    fun cancelPreviewWork() {
        val exec = previewExec
        val sftp = previewSftp
        try {
            exec?.disconnect()
        } catch (_: Exception) {}
        try {
            sftp?.disconnect()
        } catch (_: Exception) {}
    }

    fun cancelInflightExec() {
        val channel = inflightExec
        try {
            channel?.disconnect()
        } catch (_: Exception) {}
    }

    fun forgetSevenZip() {
        sevenZipBinary = null
    }

    private fun trackExec(channel: ExecChannel) {
        if (previewMark.get() == true) previewExec = channel else inflightExec = channel
    }

    private fun untrackExec(channel: ExecChannel) {
        if (previewExec === channel) previewExec = null
        if (inflightExec === channel) inflightExec = null
    }

    private fun openPreviewSftp(): SftpChannel {
        val sess = session ?: notConnected()
        if (!sess.isConnected) throw IllegalStateException("session is down")
        val channel = sess.openChannel("sftp") as SftpChannel
        previewSftp = channel
        try {
            channel.connect(20000)
        } catch (e: Exception) {
            if (previewSftp === channel) previewSftp = null
            try {
                channel.disconnect()
            } catch (_: Exception) {}
            throw e
        }
        return channel
    }

    private suspend fun <T> previewCall(block: suspend (SftpChannel) -> Result<T>): Result<T> = withContext(Dispatchers.IO) {
        val worker = try {
            gate.withLock { openPreviewSftp() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ensureActive()
            return@withContext Result.failure(e)
        }
        previewMark.set(true)
        try {
            ensureActive()
            val result = block(worker)
            ensureActive()
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ensureActive()
            Result.failure(e)
        } finally {
            previewMark.remove()
            if (previewSftp === worker) previewSftp = null
            try {
                worker.disconnect()
            } catch (_: Exception) {}
        }
    }

    private fun compressZipSFTPFallback(channel: SftpChannel, file: RemoteFile, parentDir: String) {
        val tempZipFile = File.createTempFile("toolbox_compress_", ".zip")
        try {
            val fos = FileOutputStream(tempZipFile)
            val zipOut = ZipOutputStream(fos, Charsets.UTF_8)

            if (file.isDirectory) {
                compressFolderRecursiveSFTP(channel, file.path, file.name, zipOut)
            } else {
                val fileIn = channel.get(file.path)
                zipOut.putNextEntry(ZipEntry(file.name))
                val buffer = ByteArray(4096)
                var read: Int
                while (fileIn.read(buffer).also { read = it } != -1) {
                    zipOut.write(buffer, 0, read)
                }
                fileIn.close()
                zipOut.closeEntry()
            }

            zipOut.close()
            fos.close()

            val targetZipPath = RemotePath.join(parentDir, "${file.name}.zip")
            val fis = FileInputStream(tempZipFile)
            channel.put(fis, targetZipPath, SftpChannel.OVERWRITE)
            fis.close()
        } finally {
            tempZipFile.delete()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun compressFolderRecursiveSFTP(channel: SftpChannel, currentPath: String, zipPathPrefix: String, zipOut: ZipOutputStream) {
        val entries = channel.ls(currentPath)
        for (entry in entries) {
            val name = entry.filename
            if (name == "." || name == "..") continue
            val childFullPath = RemotePath.join(currentPath, name)
            val childZipPath = "$zipPathPrefix/$name"

            if (entry.attrs.isDir) {
                zipOut.putNextEntry(ZipEntry("$childZipPath/"))
                zipOut.closeEntry()
                compressFolderRecursiveSFTP(channel, childFullPath, childZipPath, zipOut)
            } else {
                val fileIn = channel.get(childFullPath)
                zipOut.putNextEntry(ZipEntry(childZipPath))
                val buffer = ByteArray(4096)
                var read: Int
                while (fileIn.read(buffer).also { read = it } != -1) {
                    zipOut.write(buffer, 0, read)
                }
                fileIn.close()
                zipOut.closeEntry()
            }
        }
    }

    suspend fun decompressFile(file: RemoteFile, password: String? = null): Result<Unit> = workerCall { _ ->
        val sess = session ?: notConnected()
        val parentDir = RemotePath.parent(file.path)
        coroutineContext.ensureActive()
        val binary = locateSevenZip(sess)
        if (binary != null) {
            try {
                executeSshCommand(sess, sevenZipExtractCommand(binary, file.path, parentDir, password))
                return@workerCall
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                coroutineContext.ensureActive()
                if (isTransportFailure(e)) throw e
                if (isToolMissing(e)) {
                    sevenZipBinary = null
                } else if (isPasswordFailure(e.message.orEmpty())) {
                    throw ArchivePasswordRequired(text(R.string.err_archive_password))
                } else {
                    throw e
                }
            }
        }
        if (password != null || !isSimpleArchive(file.name)) {
            throw SevenZipRequired(sevenZipInstallCommand(sess), text(R.string.seven_zip_title))
        }
        try {
            executeSshCommand(sess, tarExtractCommand(file.path, parentDir))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            coroutineContext.ensureActive()
            if (isTransportFailure(e)) throw e
            if (tarNeedsSevenZip(e.message.orEmpty())) {
                throw SevenZipRequired(sevenZipInstallCommand(sess), text(R.string.seven_zip_title))
            }
            throw e
        }
    }

    private fun locateSevenZip(sess: SshSession): String? {
        sevenZipBinary?.let { return it }
        val found = probeSevenZip(sess)?.trim()?.trim('"')?.takeIf { it.isNotEmpty() }
        if (found != null) sevenZipBinary = found
        return found
    }

    private fun probeSevenZip(sess: SshSession): String? {
        val command = if (remotePlatform == RemotePlatform.WINDOWS) {
            val script = "if exist \"C:\\Program Files\\7-Zip\\7z.exe\" (echo C:\\Program Files\\7-Zip\\7z.exe) " +
                "else if exist \"C:\\Program Files (x86)\\7-Zip\\7z.exe\" (echo C:\\Program Files (x86)\\7-Zip\\7z.exe) " +
                "else (where 7z 2>nul || where 7za 2>nul)"
            "cmd.exe /d /c ${cmdQuote(script)}"
        } else {
            "command -v 7z || command -v 7za"
        }
        return try {
            firstToolLine(runExecCapture(sess, command, 15000))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isTransportFailure(e)) throw e
            null
        }
    }

    private fun firstToolLine(output: String): String? {
        return output.lineSequence().map { it.trim().trim('"') }.firstOrNull { line ->
            line.isNotEmpty() &&
                !line.contains("not found", ignoreCase = true) &&
                !line.contains("could not find", ignoreCase = true) &&
                !line.startsWith("INFO:", ignoreCase = true)
        }
    }

    private fun sevenZipInstallCommand(sess: SshSession): String {
        if (remotePlatform == RemotePlatform.WINDOWS) {
            return "winget install --id 7zip.7zip -e --accept-package-agreements --accept-source-agreements"
        }
        val manager = try {
            firstToolLine(
                runExecCapture(
                    sess,
                    "if command -v apt-get >/dev/null 2>&1; then echo apt-get; " +
                        "elif command -v dnf >/dev/null 2>&1; then echo dnf; " +
                        "elif command -v yum >/dev/null 2>&1; then echo yum; " +
                        "elif command -v pacman >/dev/null 2>&1; then echo pacman; " +
                        "elif command -v zypper >/dev/null 2>&1; then echo zypper; " +
                        "elif command -v apk >/dev/null 2>&1; then echo apk; " +
                        "elif command -v brew >/dev/null 2>&1; then echo brew; fi",
                    15000,
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isTransportFailure(e)) throw e
            null
        }
        return when (manager) {
            "apt-get" -> "sudo apt-get update && sudo apt-get install -y p7zip-full"
            "dnf" -> "sudo dnf install -y p7zip p7zip-plugins"
            "yum" -> "sudo yum install -y p7zip p7zip-plugins"
            "pacman" -> "sudo pacman -S --noconfirm p7zip"
            "zypper" -> "sudo zypper --non-interactive install p7zip"
            "apk" -> "apk add p7zip"
            "brew" -> "brew install p7zip"
            else -> "echo Install p7zip with your package manager"
        }
    }

    private fun executeSshCommand(sess: SshSession, command: String) {
        val channel = sess.openChannel("exec") as ExecChannel
        trackExec(channel)
        try {
        channel.setCommand(command)
        val errStream = ByteArrayOutputStream()
        channel.setErrStream(errStream)
        val inStream = channel.inputStream
        channel.connect(15000)

        val output = ByteArrayOutputStream()
        val buffer = ByteArray(1024)
        var read: Int
        while (inStream.read(buffer).also { read = it } != -1) {
            output.write(buffer, 0, read)
        }
        channel.disconnect()

        val exitStatus = channel.exitStatus
        if (exitStatus == -1) {
            val errStr = stripAnsiCodes(decodeBytes(errStream.toByteArray(), remotePlatform == RemotePlatform.WINDOWS))
            if (errStr.isNotBlank()) throw RuntimeException(errStr)
            return
        }
        if (exitStatus != 0) {
            val errStr = stripAnsiCodes(decodeBytes(errStream.toByteArray(), remotePlatform == RemotePlatform.WINDOWS))
            val outStr = stripAnsiCodes(decodeBytes(output.toByteArray(), remotePlatform == RemotePlatform.WINDOWS))
            val message = listOf(errStr, outStr).firstOrNull { it.isNotBlank() } ?: "Command exited with status $exitStatus"
            throw RuntimeException(message)
        }
        } finally {
            untrackExec(channel)
            try {
                channel.disconnect()
            } catch (_: Exception) {}
        }
    }

    private fun readCapped(input: InputStream, limit: Int): Pair<ByteArray, Boolean> {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16384)
        var total = 0
        while (total < limit) {
            val read = input.read(buffer, 0, minOf(buffer.size, limit - total))
            if (read < 0) return out.toByteArray() to false
            out.write(buffer, 0, read)
            total += read
        }
        return out.toByteArray() to (input.read() >= 0)
    }

    private fun failedPreview(file: RemoteFile, fileType: FileType, message: String): FilePreview {
        return FilePreview(
            name = file.name,
            path = file.path,
            size = file.size,
            permissions = file.permissions,
            modifiedTime = file.modifiedTime,
            fileType = fileType,
            errorMessage = message,
            editable = false,
        )
    }

    private fun previewImage(channel: SftpChannel, file: RemoteFile, fileType: FileType): FilePreview? {
        if (file.size > IMAGE_PREVIEW_BYTES) return failedPreview(file, fileType, text(R.string.err_preview_too_large))
        val temp = downloadToTemp(channel, file.path, IMAGE_PREVIEW_BYTES)
        try {
            val encoded = decodeImageFile(temp.absolutePath, file.name) ?: return null
            return FilePreview(
                name = file.name,
                path = file.path,
                size = file.size,
                permissions = file.permissions,
                modifiedTime = file.modifiedTime,
                imageData = encoded,
                fileType = fileType,
                editable = false,
            )
        } finally {
            temp.delete()
        }
    }

    private fun decodeImageFile(path: String, name: String): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > 2560 || bounds.outHeight / sample > 2560) sample *= 2
        val bitmap = BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        val jpeg = name.endsWith(".jpg", true) || name.endsWith(".jpeg", true)
        val encoded = ByteArrayOutputStream()
        bitmap.compress(if (jpeg) Bitmap.CompressFormat.JPEG else Bitmap.CompressFormat.PNG, if (jpeg) 85 else 100, encoded)
        bitmap.recycle()
        return encoded.toByteArray()
    }

    private fun decodeImageBytes(name: String, bytes: ByteArray): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > 2560 || bounds.outHeight / sample > 2560) sample *= 2
        val bitmap = BitmapFactory.decodeByteArray(
            bytes,
            0,
            bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample },
        ) ?: return null
        val jpeg = name.endsWith(".jpg", true) || name.endsWith(".jpeg", true)
        val encoded = ByteArrayOutputStream()
        bitmap.compress(if (jpeg) Bitmap.CompressFormat.JPEG else Bitmap.CompressFormat.PNG, if (jpeg) 85 else 100, encoded)
        bitmap.recycle()
        return encoded.toByteArray()
    }

    private fun openZipFile(file: File): ZipFile {
        val utf8 = ZipFile(file, Charsets.UTF_8)
        val broken = try {
            val entries = utf8.entries()
            var count = 0
            var bad = false
            while (entries.hasMoreElements() && count < 48) {
                if ('\uFFFD' in entries.nextElement().name) bad = true
                count++
            }
            bad
        } catch (_: Exception) {
            true
        }
        if (!broken) return utf8
        utf8.close()
        return ZipFile(file, charset("GBK"))
    }

    private fun loadArchiveEntry(channel: SftpChannel, file: RemoteFile, entryPath: String, limit: Int): LoadedEntry {
        val sess = session
        if (sess != null) {
            val kind = archiveKind(file.name)
            val attempts = if (kind == "gz") {
                listOf(normalizeEntry(entryPath).ifBlank { file.name })
            } else {
                listOfNotNull(normalizeEntry(entryPath).ifBlank { null }, rootedEntry(file.name, entryPath)).distinct()
            }
            var last: Exception? = null
            for (candidate in attempts) {
                val command = archiveStreamCommand(file, candidate) ?: continue
                try {
                    val streamed = runExecBytes(sess, command, limit)
                    return LoadedEntry(streamed.data, streamed.hitCap, normalizeEntry(candidate).ifBlank { normalizeEntry(entryPath) })
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (isTransportFailure(e)) throw e
                    last = e
                    if (isToolMissing(e)) break
                    if (candidate != attempts.last()) continue
                }
            }
            if (last != null && isMissingEntry(last) && !isToolMissing(last)) throw last
        }
        return loadArchiveEntryLocal(channel, file, entryPath, limit)
    }

    private fun readTarEntryLocal(channel: SftpChannel, file: RemoteFile, entryPath: String, limit: Int): LoadedEntry {
        val tempFile = downloadToTemp(channel, file.path)
        try {
            openTar(tempFile, file.name).use { tar ->
                var entry = tar.nextEntry()
                while (entry != null) {
                    val name = entry.name
                    if (sameEntry(name, entryPath)) {
                        val (bytes, hit) = readCapped(object : InputStream() {
                            override fun read(): Int {
                                val one = ByteArray(1)
                                val count = read(one, 0, 1)
                                return if (count < 0) -1 else one[0].toInt() and 0xff
                            }
                            override fun read(buffer: ByteArray, off: Int, len: Int): Int = tar.read(buffer, off, len)
                        }, limit)
                        return LoadedEntry(bytes, hit, normalizeEntry(name))
                    }
                    entry = tar.nextEntry()
                }
            }
            throw IllegalStateException(text(R.string.err_archive_missing, entryPath))
        } finally {
            tempFile.delete()
        }
    }

    private fun listTarEntries(channel: SftpChannel, file: RemoteFile): List<ArchiveEntryItem> {
        val sess = session
        if (sess != null) {
            try {
                val output = runExecCapture(sess, tarListCommand(file))
                val parsed = parseTarVerboseListing(output).ifEmpty { parsePathOnlyListing(output) }
                if (parsed.isNotEmpty()) return parsed
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isTransportFailure(e)) throw e
            }
        }
        return listTarLocal(channel, file)
    }

    private fun listTarLocal(channel: SftpChannel, file: RemoteFile): List<ArchiveEntryItem> {
        val tempFile = downloadToTemp(channel, file.path)
        try {
            val entries = mutableListOf<ArchiveEntryItem>()
            openTar(tempFile, file.name).use { tar ->
                var entry = tar.nextEntry()
                while (entry != null) {
                    val rawName = entry.name.trimEnd('/')
                    if (rawName.isNotBlank() && RemotePath.safeRelative(entry.name) != null) {
                        entries.add(
                            ArchiveEntryItem(
                                path = entry.name,
                                name = rawName.substringAfterLast('/'),
                                isDirectory = entry.isDirectory,
                                size = if (entry.isDirectory) 0L else entry.size
                            )
                        )
                    }
                    entry = tar.nextEntry()
                }
            }
            return entries
        } finally {
            tempFile.delete()
        }
    }

    private fun openTar(file: File, archiveName: String): TarInput {
        val raw = FileInputStream(file)
        val lower = archiveName.lowercase()
        val input = if (lower.endsWith(".tar.gz") || lower.endsWith(".tgz")) gzipInput(raw) else raw
        return TarInput(input)
    }

    private fun compressTarLocal(channel: SftpChannel, file: RemoteFile, parentDir: String, gzip: Boolean) {
        val ext = if (gzip) ".tar.gz" else ".tar"
        val tempRoot = File.createTempFile("toolbox_tar_src_", "")
        tempRoot.delete()
        tempRoot.mkdirs()
        val tempArchive = File.createTempFile("toolbox_tar_", if (gzip) ".tgz" else ".tar")
        try {
            downloadRecursive(channel, file.path, File(tempRoot, file.name), file.isDirectory)
            writeTar(tempRoot, tempArchive, gzip)
            FileInputStream(tempArchive).use { input ->
                channel.put(input, RemotePath.join(parentDir, file.name + ext), SftpChannel.OVERWRITE)
            }
        } finally {
            tempArchive.delete()
            tempRoot.deleteRecursively()
        }
    }

    private fun writeTar(root: File, dest: File, gzip: Boolean) {
        val raw = FileOutputStream(dest)
        val compressed = if (gzip) gzipOutput(raw) else raw
        TarOutput(compressed).use { tar ->
            val base = root.absoluteFile
            root.walkTopDown().forEach { child ->
                if (child == root) return@forEach
                val rel = child.absoluteFile.relativeTo(base).invariantSeparatorsPath
                val entryName = if (child.isDirectory) rel.trimEnd('/') + "/" else rel
                tar.putEntry(entryName, if (child.isFile) child.length() else 0L, child.isDirectory)
                if (child.isFile) child.inputStream().use { it.copyTo(tar) }
                tar.closeEntry()
            }
            tar.finish()
        }
    }

    private fun downloadRecursive(channel: SftpChannel, remote: String, local: File, isDir: Boolean) {
        if (isDir) {
            local.mkdirs()
            val entries = channel.ls(remote)
            for (entry in entries) {
                val name = entry.filename
                if (name == "." || name == "..") continue
                downloadRecursive(channel, RemotePath.join(remote, name), File(local, name), entry.attrs.isDir)
            }
        } else {
            local.parentFile?.mkdirs()
            FileOutputStream(local).use { out ->
                channel.get(remote).use { input -> input.copyTo(out) }
            }
        }
    }

    private fun loadArchiveEntryLocal(channel: SftpChannel, file: RemoteFile, entryPath: String, limit: Int): LoadedEntry {
        val lower = file.name.lowercase()
        return when {
            lower.endsWith(".zip") -> readZipEntryContent(channel, file.path, entryPath, limit)
            lower.endsWith(".7z") -> readSevenZEntryContent(channel, file.path, entryPath, limit)
            lower.endsWith(".gz") && !lower.endsWith(".tar.gz") && !lower.endsWith(".tgz") -> readGzipLocal(channel, file, limit)
            else -> readTarEntryLocal(channel, file, entryPath, limit)
        }
    }

    private fun readGzipLocal(channel: SftpChannel, file: RemoteFile, limit: Int): LoadedEntry {
        val temp = downloadToTemp(channel, file.path)
        try {
            gzipInput(FileInputStream(temp)).use { input ->
                val (bytes, hit) = readCapped(input, limit)
                val inner = if (file.name.length > 3 && file.name.endsWith(".gz", true)) file.name.dropLast(3) else file.name
                return LoadedEntry(bytes, hit, normalizeEntry(inner).ifBlank { file.name })
            }
        } finally {
            temp.delete()
        }
    }

    private fun archiveKind(name: String): String {
        val lower = name.lowercase()
        return when {
            lower.endsWith(".tar.gz") || lower.endsWith(".tgz") -> "tar.gz"
            lower.endsWith(".tar") -> "tar"
            lower.endsWith(".zip") -> "zip"
            lower.endsWith(".7z") -> "7z"
            lower.endsWith(".gz") -> "gz"
            else -> ""
        }
    }

    private fun rootedEntry(archiveName: String, entryPath: String): String? {
        val root = normalizeEntry(archiveName)
        val entry = normalizeEntry(entryPath)
        if (root.isEmpty() || entry.isEmpty() || entry == root || entry.startsWith("$root/")) return null
        return "$root/$entry"
    }

    private fun archiveStreamCommand(file: RemoteFile, entryPath: String): String? {
        val kind = archiveKind(file.name)
        if (kind.isEmpty()) return null
        if (remotePlatform == RemotePlatform.WINDOWS) {
            val archive = psQuote(remoteShellPath(file.path))
            if (kind == "gz") return ps("tar -xOf $archive")
            val wanted = psQuote(normalizeEntry(entryPath))
            return when (kind) {
                "7z" -> ps("7z e -so -y $archive $wanted")
                "tar.gz" -> ps("tar -xzOf $archive $wanted")
                else -> ps("tar -xOf $archive $wanted")
            }
        }
        val archive = shellQuote(file.path)
        if (kind == "gz") return "gzip -dc $archive"
        val wanted = shellQuote(normalizeEntry(entryPath))
        return when (kind) {
            "zip" -> "unzip -p $archive $wanted"
            "7z" -> "7z e -so -y $archive $wanted"
            "tar.gz" -> "tar -xzOf $archive $wanted"
            "tar" -> "tar -xOf $archive $wanted"
            else -> null
        }
    }

    private fun runExecBytes(sess: SshSession, command: String, limit: Int): StreamedBytes {
        val channel = sess.openChannel("exec") as ExecChannel
        trackExec(channel)
        try {
            channel.setCommand(command)
            val err = ByteArrayOutputStream()
            channel.setErrStream(err)
            channel.connect(15000)
            val input = channel.inputStream
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(16384)
            val capped = limit.coerceAtLeast(1)
            while (out.size() < capped) {
                val read = input.read(buffer, 0, minOf(buffer.size, capped - out.size()))
                if (read < 0) break
                out.write(buffer, 0, read)
            }
            val hitCap = out.size() >= capped && try {
                input.read() >= 0
            } catch (_: Exception) {
                true
            }
            if (hitCap) {
                try { channel.disconnect() } catch (_: Exception) {}
                return StreamedBytes(out.toByteArray(), true)
            }
            var status = channel.exitStatus
            var spins = 0
            while (status == -1 && spins < 40) {
                Thread.sleep(25)
                status = channel.exitStatus
                spins++
            }
            val message = stripAnsiCodes(decodeBytes(err.toByteArray(), remotePlatform == RemotePlatform.WINDOWS)).trim()
            if (status != 0 && status != -1) {
                if (out.size() == 0 || isMissingText(message)) {
                    throw RuntimeException(message.ifBlank { "Command exited with status $status" })
                }
            } else if (status == -1 && out.size() == 0 && message.isNotBlank()) {
                throw RuntimeException(message)
            }
            return StreamedBytes(out.toByteArray(), false)
        } finally {
            untrackExec(channel)
            try { channel.disconnect() } catch (_: Exception) {}
        }
    }

    private fun isMissingText(message: String): Boolean {
        val lower = message.lowercase()
        return lower.contains("filename not matched") ||
            lower.contains("not found in archive") ||
            lower.contains("cannot find the path") ||
            lower.contains("no entry") ||
            lower.contains("missing entry")
    }

    private fun isMissingEntry(error: Throwable): Boolean = isMissingText(error.message.orEmpty())

    private fun isToolMissing(error: Throwable): Boolean {
        val message = generateSequence(error) { it.cause }.joinToString(" ") { it.message.orEmpty() }.lowercase()
        if (isMissingText(message)) return false
        return message.contains("command not found") ||
            message.contains("not recognized") ||
            message.contains("无法将") ||
            message.contains("不是内部或外部命令") ||
            (message.contains("not found") && Regex("(unzip|7z|7za|7zr|tar|gzip|sha256sum|shasum)\\b").containsMatchIn(message))
    }

    private fun parseSevenZListing(output: String): List<ArchiveEntryItem> {
        val entries = mutableListOf<ArchiveEntryItem>()
        var path = ""
        var size = 0L
        var folder = false
        var active = false
        var sized = false
        fun flush() {
            if (active && sized) {
                val normal = normalizeEntry(path)
                if (normal.isNotEmpty()) {
                    entries.add(
                        ArchiveEntryItem(
                            path = if (folder) "$normal/" else normal,
                            name = normal.substringAfterLast('/'),
                            isDirectory = folder,
                            size = if (folder) 0L else size,
                        )
                    )
                }
            }
            path = ""
            size = 0L
            folder = false
            active = false
            sized = false
        }
        for (line in output.lines()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("---")) {
                flush()
                continue
            }
            val eq = trimmed.indexOf(" = ")
            if (eq <= 0) continue
            val key = trimmed.substring(0, eq)
            val value = trimmed.substring(eq + 3)
            when (key) {
                "Path" -> {
                    path = value
                    active = true
                }
                "Size" -> {
                    size = value.toLongOrNull() ?: 0L
                    sized = true
                }
                "Folder" -> {
                    folder = value == "+"
                    sized = true
                }
            }
        }
        flush()
        return entries
    }

    private fun unixArchiveScript(
        kind: String,
        archivePath: String,
        entryPath: String,
        uploadedPath: String,
        resumeAt: Long,
        preserveTail: Boolean,
    ): String {
        val archive = shellQuote(remoteShellPath(archivePath))
        val entry = shellQuote(normalizeEntry(entryPath))
        val uploaded = shellQuote(remoteShellPath(uploadedPath))
        val resume = resumeAt.coerceAtLeast(0L) + 1L
        val lines = mutableListOf(
            "set -eu",
            "archive=$archive",
            "entry=$entry",
            "uploaded=$uploaded",
            "work=\$(mktemp -d)",
            "trap 'rm -rf \"\$work\" \"\$uploaded\"' EXIT",
        )
        when (kind) {
            "zip" -> {
                if (preserveTail) lines += "unzip -p \"\$archive\" \"\$entry\" > \"\$work/old\""
                lines += unixPlace(preserveTail, resume, "\$work/tree")
                lines += "(cd \"\$work/tree\" && zip -q \"\$archive\" \"\$entry\")"
            }
            "7z" -> {
                if (preserveTail) lines += "7z e -so -y \"\$archive\" \"\$entry\" > \"\$work/old\""
                lines += unixPlace(preserveTail, resume, "\$work/tree")
                lines += "(cd \"\$work/tree\" && 7z u -y \"\$archive\" \"\$entry\")"
            }
            "tar", "tar.gz" -> {
                val readFlags = if (kind == "tar.gz") "-xzf" else "-xf"
                val writeFlags = if (kind == "tar.gz") "-czf" else "-cf"
                lines += "mkdir -p \"\$work/src\""
                lines += "tar $readFlags \"\$archive\" -C \"\$work/src\""
                lines += "mkdir -p \"\$work/src/\$(dirname -- \"\$entry\")\""
                if (preserveTail) {
                    lines += "tail -c +$resume \"\$work/src/\$entry\" > \"\$work/rest\""
                    lines += "cat \"\$uploaded\" \"\$work/rest\" > \"\$work/src/\$entry.new\""
                    lines += "mv \"\$work/src/\$entry.new\" \"\$work/src/\$entry\""
                } else {
                    lines += "cp \"\$uploaded\" \"\$work/src/\$entry\""
                }
                lines += "tar $writeFlags \"\$archive.toolbox-new\" -C \"\$work/src\" ."
                lines += "mv \"\$archive.toolbox-new\" \"\$archive\""
            }
            "gz" -> {
                if (preserveTail) {
                    lines += "gzip -dc \"\$archive\" > \"\$work/old\""
                    lines += "tail -c +$resume \"\$work/old\" > \"\$work/rest\""
                    lines += "cat \"\$uploaded\" \"\$work/rest\" > \"\$work/merged\""
                    lines += "gzip -c \"\$work/merged\" > \"\$archive.toolbox-new\""
                } else {
                    lines += "gzip -c \"\$uploaded\" > \"\$archive.toolbox-new\""
                }
                lines += "mv \"\$archive.toolbox-new\" \"\$archive\""
            }
            else -> throw IllegalArgumentException(text(R.string.err_archive_edit))
        }
        return lines.joinToString("\n")
    }

    private fun unixPlace(preserveTail: Boolean, resume: Long, root: String): List<String> {
        val lines = mutableListOf("mkdir -p \"$root/\$(dirname -- \"\$entry\")\"")
        if (preserveTail) {
            lines += "tail -c +$resume \"\$work/old\" > \"\$work/rest\" && cat \"\$uploaded\" \"\$work/rest\" > \"$root/\$entry\""
        } else {
            lines += "cp \"\$uploaded\" \"$root/\$entry\""
        }
        return lines
    }

    private fun windowsArchiveScript(
        kind: String,
        archivePath: String,
        entryPath: String,
        uploadedPath: String,
        resumeAt: Long,
        preserveTail: Boolean,
    ): String {
        val d = "\$"
        val archive = psQuote(remoteShellPath(archivePath))
        val entry = psQuote(normalizeEntry(entryPath))
        val uploaded = psQuote(remoteShellPath(uploadedPath))
        val lines = mutableListOf<String>()
        lines += "${d}ErrorActionPreference = 'Stop'"
        lines += "${d}archive = $archive"
        lines += "${d}entry = $entry"
        lines += "${d}uploaded = $uploaded"
        lines += "${d}resume = ${resumeAt.coerceAtLeast(0L)}"
        lines += "${d}work = Join-Path ${d}env:TEMP ('toolbox-' + [guid]::NewGuid().ToString('n'))"
        lines += "New-Item -ItemType Directory -Force -Path ${d}work | Out-Null"
        lines += "try {"
        lines += windowsArchiveBody(kind, preserveTail)
        lines += "} finally {"
        lines += "Remove-Item -LiteralPath ${d}uploaded -Force -ErrorAction SilentlyContinue"
        lines += "Remove-Item -LiteralPath ${d}work -Recurse -Force -ErrorAction SilentlyContinue"
        lines += "}"
        return lines.joinToString("\n")
    }

    private fun windowsSplice(): String {
        val d = "\$"
        return """
            ${d}merged = Join-Path ${d}work 'merged'
            ${d}writer = [System.IO.File]::Create(${d}merged)
            try {
              ${d}prefix = [System.IO.File]::OpenRead(${d}uploaded)
              try { ${d}prefix.CopyTo(${d}writer) } finally { ${d}prefix.Dispose() }
              ${d}tail = [System.IO.File]::OpenRead(${d}old)
              try {
                if (${d}resume -gt 0) { [void]${d}tail.Seek(${d}resume, [System.IO.SeekOrigin]::Begin) }
                ${d}tail.CopyTo(${d}writer)
              } finally { ${d}tail.Dispose() }
            } finally { ${d}writer.Dispose() }
        """.trimIndent()
    }

    private fun windowsArchiveBody(kind: String, preserveTail: Boolean): String {
        val d = "\$"
        val splice = if (preserveTail) windowsSplice() else ""
        return when (kind) {
            "zip" -> {
                val prepare = if (preserveTail) """
                    Add-Type -AssemblyName System.IO.Compression.FileSystem
                    ${d}read = [System.IO.Compression.ZipFile]::OpenRead(${d}archive)
                    try {
                      ${d}item = ${d}null
                      foreach (${d}one in ${d}read.Entries) {
                        if (${d}one.FullName.Replace('\','/') -eq ${d}entry) { ${d}item = ${d}one }
                      }
                      if (${d}null -eq ${d}item) { throw 'missing entry' }
                      ${d}old = Join-Path ${d}work 'old'
                      ${d}out = [System.IO.File]::Create(${d}old)
                      try {
                        ${d}stream = ${d}item.Open()
                        try { ${d}stream.CopyTo(${d}out) } finally { ${d}stream.Dispose() }
                      } finally { ${d}out.Dispose() }
                    } finally { ${d}read.Dispose() }
                    $splice
                    ${d}payload = ${d}merged
                """.trimIndent() else "Add-Type -AssemblyName System.IO.Compression.FileSystem\n${d}payload = ${d}uploaded"
                """
                    $prepare
                    ${d}zip = [System.IO.Compression.ZipFile]::Open(${d}archive, [System.IO.Compression.ZipArchiveMode]::Update)
                    try {
                      foreach (${d}one in @(${d}zip.Entries)) {
                        if (${d}one.FullName.Replace('\','/') -eq ${d}entry) { ${d}one.Delete() }
                      }
                      [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile(${d}zip, ${d}payload, ${d}entry) | Out-Null
                    } finally { ${d}zip.Dispose() }
                """.trimIndent()
            }
            "7z" -> {
                val prepare = if (preserveTail) """
                    ${d}pulled = Join-Path ${d}work 'pulled'
                    New-Item -ItemType Directory -Force -Path ${d}pulled | Out-Null
                    & 7z e -y "-o${d}pulled" ${d}archive ${d}entry
                    ${d}found = Get-ChildItem -LiteralPath ${d}pulled -File -Recurse | Select-Object -First 1
                    if (${d}null -eq ${d}found) { throw 'missing entry' }
                    ${d}old = ${d}found.FullName
                    $splice
                    ${d}payload = ${d}merged
                """.trimIndent() else "${d}payload = ${d}uploaded"
                """
                    $prepare
                    ${d}tree = Join-Path ${d}work 'tree'
                    ${d}dest = Join-Path ${d}tree (${d}entry.Replace('/', [char]92))
                    ${d}parent = Split-Path -Parent ${d}dest
                    if (${d}parent) { New-Item -ItemType Directory -Force -Path ${d}parent | Out-Null } else { New-Item -ItemType Directory -Force -Path ${d}tree | Out-Null }
                    Copy-Item -LiteralPath ${d}payload -Destination ${d}dest -Force
                    Push-Location ${d}tree
                    try { & 7z u -y ${d}archive ${d}entry } finally { Pop-Location }
                """.trimIndent()
            }
            "tar", "tar.gz" -> {
                val readFlags = if (kind == "tar.gz") "-xzf" else "-xf"
                val writeFlags = if (kind == "tar.gz") "-czf" else "-cf"
                val replace = if (preserveTail) """
                    ${d}old = ${d}dest
                    $splice
                    Move-Item -LiteralPath ${d}merged -Destination ${d}dest -Force
                """.trimIndent() else "Copy-Item -LiteralPath ${d}uploaded -Destination ${d}dest -Force"
                """
                    ${d}src = Join-Path ${d}work 'src'
                    New-Item -ItemType Directory -Force -Path ${d}src | Out-Null
                    tar $readFlags ${d}archive -C ${d}src
                    ${d}dest = Join-Path ${d}src (${d}entry.Replace('/', [char]92))
                    ${d}parent = Split-Path -Parent ${d}dest
                    if (${d}parent) { New-Item -ItemType Directory -Force -Path ${d}parent | Out-Null }
                    $replace
                    ${d}packed = ${d}archive + '.toolbox-new'
                    tar $writeFlags ${d}packed -C ${d}src .
                    Move-Item -LiteralPath ${d}packed -Destination ${d}archive -Force
                """.trimIndent()
            }
            "gz" -> {
                val plain = if (preserveTail) """
                    Add-Type -AssemblyName System.IO.Compression
                    ${d}old = Join-Path ${d}work 'old'
                    ${d}inputStream = [System.IO.File]::OpenRead(${d}archive)
                    ${d}gzip = New-Object System.IO.Compression.GzipStream(${d}inputStream, [System.IO.Compression.CompressionMode]::Decompress)
                    ${d}out = [System.IO.File]::Create(${d}old)
                    try { ${d}gzip.CopyTo(${d}out) } finally { ${d}out.Dispose(); ${d}gzip.Dispose() }
                    $splice
                    ${d}plain = ${d}merged
                """.trimIndent() else "${d}plain = ${d}uploaded"
                """
                    Add-Type -AssemblyName System.IO.Compression
                    $plain
                    ${d}packed = ${d}archive + '.toolbox-new'
                    ${d}inputStream = [System.IO.File]::OpenRead(${d}plain)
                    ${d}out = [System.IO.File]::Create(${d}packed)
                    ${d}gzip = New-Object System.IO.Compression.GzipStream(${d}out, [System.IO.Compression.CompressionMode]::Compress)
                    try { ${d}inputStream.CopyTo(${d}gzip) } finally { ${d}gzip.Dispose(); ${d}inputStream.Dispose() }
                    Move-Item -LiteralPath ${d}packed -Destination ${d}archive -Force
                """.trimIndent()
            }
            else -> throw IllegalArgumentException(text(R.string.err_archive_edit))
        }
    }

    private fun localDisplayName(uri: Uri): String {
        var name = ""
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) name = cursor.getString(0).orEmpty()
            }
        } catch (_: Exception) {
        }
        if (name.isBlank()) name = uri.lastPathSegment.orEmpty()
        name = name.substringAfterLast('/').substringAfterLast('\\').trim()
        if (name.isBlank() || name == "." || name == "..") return "file"
        return name
    }

    private fun sha256Hex(digest: MessageDigest): String = digest.digest().joinToString("") { "%02x".format(it) }

    private fun sftpSha256(channel: SftpChannel, path: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        channel.get(path).use { input ->
            val buffer = ByteArray(131072)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return sha256Hex(digest)
    }

    private fun sha256Command(path: String): String {
        return if (remotePlatform == RemotePlatform.WINDOWS) {
            ps("(Get-FileHash -Algorithm SHA256 -LiteralPath ${psQuote(remoteShellPath(path))}).Hash")
        } else {
            "sha256sum ${shellQuote(path)} || shasum -a 256 ${shellQuote(path)}"
        }
    }

    private fun tryRemoteSha256(sess: SshSession, path: String): String? {
        return try {
            val output = runExecCapture(sess, sha256Command(path), 180000)
            Regex("(?i)\\b[0-9a-f]{64}\\b").find(output)?.value?.lowercase()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isTransportFailure(e)) throw e
            null
        }
    }

    private fun remoteSha256(sess: SshSession, channel: SftpChannel, path: String): String {
        return tryRemoteSha256(sess, path) ?: sftpSha256(channel, path)
    }

    private fun deleteDocument(uri: Uri) {
        try {
            DocumentsContract.deleteDocument(context.contentResolver, uri)
        } catch (_: Exception) {
        }
    }

    private fun determineFileType(filename: String, isDirectory: Boolean): FileType {
        if (isDirectory) return FileType.DIRECTORY
        val lowerName = filename.lowercase()
        if (lowerName.endsWith(".tar.gz") || lowerName.endsWith(".tgz")) return FileType.ARCHIVE

        val extension = filename.substringAfterLast('.', "").lowercase()
        return when (extension) {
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

    private fun stripAnsiCodes(text: String): String {
        return text.replace("\u001B\\[[;?0-9]*[a-zA-Z]".toRegex(), "")
    }

    private fun formatSshException(e: Throwable): String {
        val msg = e.message ?: ""
        val causeMsg = e.cause?.message ?: ""
        val fullText = "$msg $causeMsg ${e.javaClass.name}".lowercase()

        return when {
            fullText.contains("passphrase") -> text(R.string.err_key_passphrase)
            fullText.contains("encrypted") -> text(R.string.err_key_encrypted)
            fullText.contains("invalid privatekey") || fullText.contains("illegal key") || fullText.contains("failed to load key") || fullText.contains("not a valid") || fullText.contains("keyinvalid") -> {
                text(R.string.err_key_parse)
            }
            fullText.contains("no route to host") || fullText.contains("noroute") || fullText.contains("unknownhost") || fullText.contains("name or service not known") || fullText.contains("no address associated") -> {
                text(R.string.err_host)
            }
            fullText.contains("timeout") || fullText.contains("timed out") || fullText.contains("sockettimeoutexception") -> {
                text(R.string.err_timeout)
            }
            fullText.contains("auth fail") || fullText.contains("authentication failed") || fullText.contains("userauth") -> {
                text(R.string.err_auth)
            }
            fullText.contains("connection refused") || fullText.contains("connectexception") -> {
                text(R.string.err_refused)
            }
            fullText.contains("algorithm negotiation fail") -> text(R.string.err_kex)
            fullText.contains("network is unreachable") -> text(R.string.err_network)
            msg.isNotBlank() -> text(R.string.err_connect_detail, msg)
            else -> text(R.string.err_connect_unknown)
        }
    }

}
