package com.jh270.toolbox.ssh

import android.content.Context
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
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

private class NotConnected(message: String) : IllegalStateException(message)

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

    suspend fun previewFile(file: RemoteFile, maxBytes: Int = TEXT_LOAD_LIMIT): Result<FilePreview> = remoteCall {
        runCatching {
            val channel = sftpChannel ?: notConnected()
            if (file.isDirectory) return@runCatching failedPreview(file, FileType.DIRECTORY, text(R.string.err_folder_preview))
            val fileType = if (file.fileType == FileType.UNKNOWN) determineFileType(file.name, false) else file.fileType
            val svg = file.name.endsWith(".svg", ignoreCase = true)
            if (fileType == FileType.IMAGE && !svg) return@runCatching previewImage(channel, file, fileType)
            val limit = maxBytes.coerceAtMost(TEXT_LOAD_LIMIT).coerceAtLeast(1)
            val (raw, hitCap) = channel.get(file.path).use { readCapped(it, limit) }
            val (bytes, resumeAt) = clipTextBytes(raw, hitCap)
            val namedText = fileType == FileType.TEXT || svg
            if (!namedText && looksBinary(bytes)) return@runCatching failedPreview(file, fileType, text(R.string.err_binary_preview))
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

    suspend fun listArchiveEntries(file: RemoteFile): Result<List<ArchiveEntryItem>> = remoteCall {
        runCatching {
            val channel = sftpChannel ?: notConnected()
            val lowerName = file.name.lowercase()
            when {
                lowerName.endsWith(".zip") -> readZipEntries(channel, file.path)
                lowerName.endsWith(".7z") -> readSevenZEntries(channel, file.path)
                else -> listTarEntries(channel, file)
            }
        }
    }

    suspend fun previewArchiveEntry(archiveFile: RemoteFile, entryPath: String): Result<FilePreview> = remoteCall {
        runCatching {
            val channel = sftpChannel ?: notConnected()
            val lowerName = archiveFile.name.lowercase()
            val outputStream = ByteArrayOutputStream()

            var hitCap = false
            if (lowerName.endsWith(".zip")) {
                val streamed = if (remotePlatform != RemotePlatform.WINDOWS) {
                    runCatching {
                        val sess = session ?: notConnected()
                        val execChan = sess.openChannel("exec") as ExecChannel
                        execChan.setCommand("unzip -p ${shellQuote(archiveFile.path)} ${shellQuote(entryPath)}")
                        execChan.connect(15000)
                        val capped = execChan.inputStream.use { readCapped(it, TEXT_LOAD_LIMIT) }
                        execChan.disconnect()
                        if (capped.first.isEmpty()) throw IllegalStateException("empty zip entry")
                        capped
                    }.getOrElse { error ->
                        if (isTransportFailure(error)) throw error
                        null
                    }
                } else null
                if (streamed != null) {
                    outputStream.write(streamed.first)
                    hitCap = streamed.second
                } else {
                    val inputStream = channel.get(archiveFile.path)
                    val zipIn = openZip(inputStream)
                    var entry: ZipEntry?
                    var found = false
                    while (zipIn.nextEntry.also { entry = it } != null) {
                        val e = entry!!
                        if (e.name == entryPath || e.name.trimEnd('/') == entryPath.trimEnd('/')) {
                            found = true
                            val capped = readCapped(zipIn, TEXT_LOAD_LIMIT)
                            outputStream.write(capped.first)
                            hitCap = capped.second
                            zipIn.closeEntry()
                            break
                        }
                        zipIn.closeEntry()
                    }
                    zipIn.close()
                    inputStream.close()
                    if (!found) throw IllegalStateException(text(R.string.err_archive_missing, entryPath))
                }
            } else if (lowerName.endsWith(".7z")) {
                val capped = readSevenZEntryContent(channel, archiveFile.path, entryPath)
                outputStream.write(capped.first)
                hitCap = capped.second
            } else {
                try {
                    if (remotePlatform == RemotePlatform.WINDOWS) throw IllegalStateException("use local tar")
                    val sess = session ?: notConnected()
                    val execChan = sess.openChannel("exec") as ExecChannel
                    execChan.setCommand(tarReadCommand(archiveFile, entryPath))
                    execChan.connect(15000)
                    val capped = execChan.inputStream.use { readCapped(it, TEXT_LOAD_LIMIT) }
                    execChan.disconnect()
                    if (capped.first.isEmpty()) throw IllegalStateException("empty tar entry")
                    outputStream.write(capped.first)
                    hitCap = capped.second
                } catch (e: Exception) {
                    if (isTransportFailure(e)) throw e
                    outputStream.reset()
                    val capped = readTarEntryLocal(channel, archiveFile, entryPath)
                    outputStream.write(capped.first)
                    hitCap = capped.second
                }
            }

            val raw = outputStream.toByteArray()
            val (bytes, _) = clipTextBytes(raw, hitCap)
            val innerName = entryPath.trimEnd('/').substringAfterLast('/')
            val innerType = determineFileType(innerName, false)
            val entryFile = RemoteFile(innerName, "${archiveFile.name}/$entryPath", false, raw.size.toLong(), "-rw-r--r--", modifiedTime = System.currentTimeMillis(), fileType = innerType)
            if (innerType == FileType.IMAGE && !innerName.endsWith(".svg", true)) {
                if (hitCap) return@runCatching failedPreview(entryFile, innerType, text(R.string.err_preview_too_large))
                val image = decodeImageBytes(innerName, bytes) ?: return@runCatching failedPreview(entryFile, innerType, text(R.string.err_preview))
                return@runCatching FilePreview(
                    name = innerName,
                    path = entryFile.path,
                    size = raw.size.toLong(),
                    permissions = "-rw-r--r--",
                    modifiedTime = entryFile.modifiedTime,
                    imageData = image,
                    fileType = innerType,
                    editable = false,
                )
            }
            if (innerType != FileType.TEXT && innerType != FileType.UNKNOWN && looksBinary(bytes)) {
                failedPreview(entryFile, innerType, text(R.string.err_binary_preview))
            } else editableFilePreview(
                name = innerName,
                path = "${archiveFile.name}/$entryPath",
                size = raw.size.toLong(),
                permissions = "-rw-r--r--",
                modifiedTime = System.currentTimeMillis(),
                bytes = bytes,
                fileType = innerType,
                windows = remotePlatform == RemotePlatform.WINDOWS,
                truncated = hitCap,
            )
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

    private fun openZip(input: InputStream): ZipInputStream {
        val charset = if (remotePlatform == RemotePlatform.WINDOWS) charset("GBK") else Charsets.UTF_8
        return ZipInputStream(input, charset)
    }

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

    private fun readSevenZEntryContent(channel: SftpChannel, archivePath: String, entryPath: String): Pair<ByteArray, Boolean> {
        val tempFile = downloadToTemp(channel, archivePath)
        try {
            SevenZFile.Builder().setFile(tempFile).get().use { sevenZ ->
                var entry: SevenZArchiveEntry? = sevenZ.nextEntry
                while (entry != null) {
                    val name = entry.name
                    if (name == entryPath || name.trimEnd('/') == entryPath.trimEnd('/')) {
                        return readCapped(object : InputStream() {
                            override fun read(): Int {
                                val one = ByteArray(1)
                                val count = read(one, 0, 1)
                                return if (count < 0) -1 else one[0].toInt() and 0xff
                            }
                            override fun read(buffer: ByteArray, off: Int, len: Int): Int = sevenZ.read(buffer, off, len)
                        }, TEXT_LOAD_LIMIT)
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

    private fun buildDecompressCommand(parentDir: String, fileName: String, lowerName: String): String {
        if (remotePlatform == RemotePlatform.WINDOWS) {
            val winDir = windowsPath(parentDir).trimEnd('\\')
            val archive = psQuote("$winDir\\$fileName")
            val folder = psQuote(winDir)
            return when {
                lowerName.endsWith(".tar.gz") || lowerName.endsWith(".tgz") -> ps("tar -xzf $archive -C $folder")
                lowerName.endsWith(".tar") -> ps("tar -xf $archive -C $folder")
                lowerName.endsWith(".zip") -> ps("Expand-Archive -LiteralPath $archive -DestinationPath $folder -Force")
                else -> throw IllegalArgumentException(text(R.string.err_windows_extract))
            }
        }

        val escapedDir = shellQuote(parentDir)
        val escapedFile = shellQuote(fileName)
        return when {
            lowerName.endsWith(".zip") -> "cd $escapedDir && unzip -o $escapedFile"
            lowerName.endsWith(".tar.gz") || lowerName.endsWith(".tgz") -> "cd $escapedDir && tar -xzf $escapedFile"
            lowerName.endsWith(".tar") -> "cd $escapedDir && tar -xf $escapedFile"
            lowerName.endsWith(".gz") -> "cd $escapedDir && gunzip -k $escapedFile"
            lowerName.endsWith(".rar") -> "cd $escapedDir && unrar x -o+ $escapedFile"
            lowerName.endsWith(".7z") -> "cd $escapedDir && 7z x -y $escapedFile"
            else -> throw IllegalArgumentException(text(R.string.err_extract_format, fileName))
        }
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

    suspend fun decompressFile(file: RemoteFile): Result<Unit> = workerCall { channel ->
        val parentDir = RemotePath.parent(file.path)
        val fileName = file.name
        val lowerName = fileName.lowercase()
        var remoteDone = false
        try {
            val sess = session ?: notConnected()
            executeSshCommand(sess, buildDecompressCommand(parentDir, fileName, lowerName))
            remoteDone = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            coroutineContext.ensureActive()
            if (isTransportFailure(e)) throw e
        }
        if (remoteDone) return@workerCall
        when {
            lowerName.endsWith(".zip") -> decompressZipLocal(channel, file, parentDir)
            lowerName.endsWith(".7z") -> decompressSevenZLocal(channel, file, parentDir)
            lowerName.endsWith(".gz") && !lowerName.endsWith(".tar.gz") -> decompressGzipLocal(channel, file, parentDir)
            lowerName.endsWith(".tar") || lowerName.endsWith(".tgz") || lowerName.endsWith(".tar.gz") -> decompressTarLocal(channel, file, parentDir)
            lowerName.endsWith(".rar") -> throw IllegalArgumentException(text(R.string.err_no_unrar))
            else -> throw IllegalArgumentException(text(R.string.err_extract_format, fileName))
        }
    }

    private fun decompressZipLocal(channel: SftpChannel, file: RemoteFile, parentDir: String) {
        val tempZipFile = downloadToTemp(channel, file.path)
        try {
            openZipFile(tempZipFile).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    val relative = RemotePath.safeRelative(entry.name) ?: continue
                    val targetPath = RemotePath.resolveChild(parentDir, relative)
                    if (targetPath.isEmpty()) continue
                    if (entry.isDirectory || entry.name.endsWith("/")) {
                        ensureRemoteDir(channel, targetPath)
                    } else {
                        ensureRemoteDir(channel, RemotePath.parent(targetPath))
                        zip.getInputStream(entry).use { input ->
                            channel.put(input, targetPath, SftpChannel.OVERWRITE)
                        }
                    }
                }
            }
        } finally {
            tempZipFile.delete()
        }
    }

    private fun readTarEntryLocal(channel: SftpChannel, file: RemoteFile, entryPath: String): Pair<ByteArray, Boolean> {
        val tempFile = downloadToTemp(channel, file.path)
        try {
            openTar(tempFile, file.name).use { tar ->
                var entry = tar.nextEntry()
                while (entry != null) {
                    val name = entry.name
                    if (name == entryPath || name.trimEnd('/') == entryPath.trimEnd('/')) {
                        return readCapped(object : InputStream() {
                            override fun read(): Int {
                                val one = ByteArray(1)
                                val count = read(one, 0, 1)
                                return if (count < 0) -1 else one[0].toInt() and 0xff
                            }
                            override fun read(buffer: ByteArray, off: Int, len: Int): Int = tar.read(buffer, off, len)
                        }, TEXT_LOAD_LIMIT)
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

    @Suppress("UNCHECKED_CAST")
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

    private fun decompressTarLocal(channel: SftpChannel, file: RemoteFile, parentDir: String) {
        val tempFile = downloadToTemp(channel, file.path)
        try {
            openTar(tempFile, file.name).use { tar ->
                var entry = tar.nextEntry()
                while (entry != null) {
                    val relative = RemotePath.safeRelative(entry.name)
                    if (relative != null) {
                        val target = RemotePath.resolveChild(parentDir, relative)
                        if (target.isNotEmpty()) {
                            if (entry.isDirectory) {
                                ensureRemoteDir(channel, target)
                            } else {
                                ensureRemoteDir(channel, RemotePath.parent(target))
                                uploadLimited(channel, tar, target)
                            }
                        }
                    }
                    entry = tar.nextEntry()
                }
            }
        } finally {
            tempFile.delete()
        }
    }

    private fun decompressGzipLocal(channel: SftpChannel, file: RemoteFile, parentDir: String) {
        val tempFile = downloadToTemp(channel, file.path)
        val tempOut = File.createTempFile("toolbox_gunzip_", ".bin")
        try {
            gzipInput(FileInputStream(tempFile)).use { input ->
                FileOutputStream(tempOut).use { output -> input.copyTo(output) }
            }
            val outName = file.name.substringBeforeLast('.').ifBlank { "${file.name}.out" }
            FileInputStream(tempOut).use { input ->
                channel.put(input, RemotePath.join(parentDir, outName), SftpChannel.OVERWRITE)
            }
        } finally {
            tempFile.delete()
            tempOut.delete()
        }
    }

    private fun decompressSevenZLocal(channel: SftpChannel, file: RemoteFile, parentDir: String) {
        val tempFile = downloadToTemp(channel, file.path)
        try {
            SevenZFile.Builder().setFile(tempFile).get().use { sevenZ ->
                var entry = sevenZ.nextEntry
                while (entry != null) {
                    val relative = RemotePath.safeRelative(entry.name)
                    if (relative != null) {
                        val target = RemotePath.resolveChild(parentDir, relative)
                        if (target.isNotEmpty()) {
                            if (entry.isDirectory) {
                                ensureRemoteDir(channel, target)
                            } else {
                                ensureRemoteDir(channel, RemotePath.parent(target))
                                val part = File.createTempFile("toolbox_7z_", ".bin")
                                try {
                                    FileOutputStream(part).use { out ->
                                        val buffer = ByteArray(16384)
                                        var read = sevenZ.read(buffer)
                                        while (read != -1) {
                                            out.write(buffer, 0, read)
                                            read = sevenZ.read(buffer)
                                        }
                                    }
                                    FileInputStream(part).use { input ->
                                        channel.put(input, target, SftpChannel.OVERWRITE)
                                    }
                                } finally {
                                    part.delete()
                                }
                            }
                        }
                    }
                    entry = sevenZ.nextEntry
                }
            }
        } finally {
            tempFile.delete()
        }
    }

    private fun uploadLimited(channel: SftpChannel, input: InputStream, target: String) {
        val part = File.createTempFile("toolbox_entry_", ".bin")
        try {
            FileOutputStream(part).use { out ->
                val buffer = ByteArray(16384)
                var read = input.read(buffer)
                while (read != -1) {
                    out.write(buffer, 0, read)
                    read = input.read(buffer)
                }
            }
            FileInputStream(part).use { channel.put(it, target, SftpChannel.OVERWRITE) }
        } finally {
            part.delete()
        }
    }

    private fun ensureRemoteDir(channel: SftpChannel, dir: String) {
        val normalized = RemotePath.normalize(dir)
        if (normalized.isBlank() || RemotePath.isRoot(normalized)) return
        val parent = RemotePath.parent(normalized)
        if (parent != normalized) ensureRemoteDir(channel, parent)
        try {
            channel.mkdir(normalized)
        } catch (_: Exception) {}
    }

    private fun executeSshCommand(sess: SshSession, command: String) {
        val channel = sess.openChannel("exec") as ExecChannel
        inflightExec = channel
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
            if (inflightExec === channel) inflightExec = null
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

    private fun looksBinary(bytes: ByteArray): Boolean {
        if (bytes.size >= 2) {
            val first = bytes[0].toInt() and 0xFF
            val second = bytes[1].toInt() and 0xFF
            if (first == 0xFF && second == 0xFE) return false
            if (first == 0xFE && second == 0xFF) return false
        }
        val sample = minOf(bytes.size, 8192)
        if (sample == 0) return false
        var controls = 0
        for (index in 0 until sample) {
            val value = bytes[index].toInt() and 0xFF
            if (value == 0) return true
            if (value < 9 || value in 14..31) controls++
        }
        return controls * 10 > sample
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

    private fun previewImage(channel: SftpChannel, file: RemoteFile, fileType: FileType): FilePreview {
        if (file.size > IMAGE_PREVIEW_BYTES) return failedPreview(file, fileType, text(R.string.err_preview_too_large))
        val temp = downloadToTemp(channel, file.path, IMAGE_PREVIEW_BYTES)
        try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(temp.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return failedPreview(file, fileType, text(R.string.err_preview))
            var sample = 1
            while (bounds.outWidth / sample > 2560 || bounds.outHeight / sample > 2560) sample *= 2
            val bitmap = BitmapFactory.decodeFile(temp.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
                ?: return failedPreview(file, fileType, text(R.string.err_preview))
            val jpeg = file.name.endsWith(".jpg", true) || file.name.endsWith(".jpeg", true)
            val encoded = ByteArrayOutputStream()
            bitmap.compress(if (jpeg) Bitmap.CompressFormat.JPEG else Bitmap.CompressFormat.PNG, if (jpeg) 85 else 100, encoded)
            bitmap.recycle()
            return FilePreview(
                name = file.name,
                path = file.path,
                size = file.size,
                permissions = file.permissions,
                modifiedTime = file.modifiedTime,
                imageData = encoded.toByteArray(),
                fileType = fileType,
                editable = false,
            )
        } finally {
            temp.delete()
        }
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
