package com.lumina.desktop

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.charset.CodingErrorAction
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.attribute.UserPrincipal
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

/** One viewer per OS user. Invitations cross a local authenticated socket only. */
internal class DesktopInvitationInstance private constructor(
    private val server: ServerSocket,
    private val channel: FileChannel,
    private val lock: FileLock,
    private val endpoint: Path,
    private val token: ByteArray,
    private val onActivation: (String?) -> Unit,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)

    private fun listen() {
        Thread({
            while (!closed.get()) {
                try {
                    server.accept().use { socket ->
                        socket.soTimeout = IO_TIMEOUT_MILLIS
                        val input = DataInputStream(socket.getInputStream())
                        if (input.readInt() != PROTOCOL) return@use
                        val presentedToken = ByteArray(TOKEN_BYTES)
                        input.readFully(presentedToken)
                        if (!MessageDigest.isEqual(token, presentedToken)) return@use
                        val size = input.readInt()
                        if (size !in 0..MAX_URI_BYTES) return@use
                        val raw = ByteArray(size)
                        input.readFully(raw)
                        val uri = if (size == 0) null else decodeInvitation(raw) ?: return@use
                        if (closed.get()) return@use
                        onActivation(uri)
                        DataOutputStream(socket.getOutputStream()).apply {
                            writeInt(PROTOCOL)
                            flush()
                        }
                    }
                } catch (_: Exception) {
                    // Bad or abandoned local clients never expose invitation contents to logs.
                    // Closing the server also interrupts accept during normal application shutdown.
                }
            }
        }, "lumina-invitation-listener").apply {
            isDaemon = true
            start()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            server.close()
            // This endpoint belongs to us until the lock is released. A new viewer can
            // then atomically replace any endpoint left behind by a crashed process.
            Files.deleteIfExists(endpoint)
        } finally {
            try {
                lock.release()
            } finally {
                channel.close()
            }
        }
    }

    companion object {
        private const val PROTOCOL = 0x4c554d31
        private const val TOKEN_BYTES = 32
        private const val MAX_URI_BYTES = 16 * 1024
        private const val IO_TIMEOUT_MILLIS = 1000
        private const val START_TIMEOUT_MILLIS = 6000L
        private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

        fun runtimeDirectory(): Path = Path.of(System.getProperty("user.home"), ".lumina", "desktop-invitations")

        /** Returns null after the existing viewer acknowledges delivery. */
        fun launch(directory: Path, arguments: Array<String>, onActivation: (String?) -> Unit): DesktopInvitationInstance? {
            val invitation = arguments.firstNotNullOfOrNull(::parseDesktopInvitation)
            prepareDirectory(directory)
            val lockPath = directory.resolve("viewer.lock")
            checkFile(lockPath)
            val channel = FileChannel.open(lockPath, setOf(CREATE, WRITE, NOFOLLOW_LINKS), *privateAttributes(directory, false))
            try {
                checkFile(lockPath)
                val lock = try {
                    channel.tryLock()
                } catch (_: OverlappingFileLockException) {
                    null
                }
                val endpoint = directory.resolve("viewer.endpoint")
                if (lock == null) {
                    forward(endpoint, invitation)
                    channel.close()
                    return null
                }
                val server = ServerSocket()
                try {
                    server.bind(InetSocketAddress(loopback, 0), 4)
                    val token = ByteArray(TOKEN_BYTES).also(SecureRandom()::nextBytes)
                    checkFile(endpoint)
                    Files.deleteIfExists(endpoint)
                    FileChannel.open(
                        endpoint,
                        setOf(java.nio.file.StandardOpenOption.CREATE_NEW, WRITE),
                        *privateAttributes(directory, false),
                    ).use {
                        val bytes = ByteBuffer.wrap(
                            "${server.localPort}\n${Base64.getEncoder().encodeToString(token)}\n".toByteArray(Charsets.UTF_8),
                        )
                        while (bytes.hasRemaining()) it.write(bytes)
                    }
                    val instance = DesktopInvitationInstance(server, channel, lock, endpoint, token, onActivation)
                    onActivation(invitation)
                    instance.listen()
                    return instance
                } catch (error: Exception) {
                    server.close()
                    lock.release()
                    throw error
                }
            } catch (error: Exception) {
                channel.close()
                throw error
            }
        }

        fun parseDesktopInvitation(raw: String): String? {
            if (raw.toByteArray(Charsets.UTF_8).size > MAX_URI_BYTES || raw.any { it.isWhitespace() || it.isISOControl() }) return null
            if (!raw.startsWith("lumina://connect?", true) &&
                !raw.startsWith("lumina://host?", true) &&
                !raw.startsWith("lumina://pair?", true)
            ) {
                return null
            }
            return runCatching { URI(raw) }.getOrNull()?.takeIf {
                it.userInfo == null && it.port == -1 && it.rawQuery != null
            }?.let { raw }
        }

        private fun decodeInvitation(raw: ByteArray): String? {
            val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(
                CodingErrorAction.REPORT,
            ).onUnmappableCharacter(CodingErrorAction.REPORT)
            return parseDesktopInvitation(decoder.decode(ByteBuffer.wrap(raw)).toString())
        }

        private fun forward(endpoint: Path, invitation: String?) {
            val deadline = System.nanoTime() + START_TIMEOUT_MILLIS * 1_000_000
            do {
                try {
                    checkFile(endpoint)
                    check(Files.size(endpoint) <= 128) { "Invalid local viewer endpoint" }
                    val lines = Files.readAllLines(endpoint)
                    check(lines.size == 2) { "Invalid local viewer endpoint" }
                    val port = lines[0].toInt()
                    check(port in 1..65535) { "Invalid local viewer endpoint" }
                    val token = Base64.getDecoder().decode(lines[1])
                    check(token.size == TOKEN_BYTES) { "Invalid local viewer endpoint" }
                    Socket().use { socket ->
                        socket.connect(InetSocketAddress(loopback, port), IO_TIMEOUT_MILLIS)
                        socket.soTimeout = IO_TIMEOUT_MILLIS
                        DataOutputStream(socket.getOutputStream()).apply {
                            writeInt(PROTOCOL)
                            write(token)
                            val raw = invitation?.toByteArray(Charsets.UTF_8) ?: byteArrayOf()
                            writeInt(raw.size)
                            write(raw)
                            flush()
                        }
                        check(DataInputStream(socket.getInputStream()).readInt() == PROTOCOL) {
                            "Local viewer did not acknowledge invitation"
                        }
                    }
                    return
                } catch (_: Exception) {
                    Thread.sleep(50)
                }
            } while (System.nanoTime() < deadline)
            error("Lumina is already running but could not receive this invitation. Reopen Lumina and try again.")
        }

        private fun prepareDirectory(directory: Path) {
            val parent = directory.parent
            if (!Files.exists(parent, NOFOLLOW_LINKS)) createDirectory(parent)
            check(Files.isDirectory(parent, NOFOLLOW_LINKS)) { "Invalid local viewer directory" }
            checkOwner(parent)
            if (!Files.exists(directory, NOFOLLOW_LINKS)) createDirectory(directory, *privateAttributes(parent, true))
            check(Files.isDirectory(directory, NOFOLLOW_LINKS)) { "Invalid local viewer directory" }
            checkOwner(directory)
            checkPrivate(directory)
        }

        private fun createDirectory(path: Path, vararg attributes: FileAttribute<*>) {
            try {
                Files.createDirectory(path, *attributes)
            } catch (_: FileAlreadyExistsException) {
                // Another launcher can create the same directory while we start.
                // The caller still checks ownership, type, and permissions.
            }
        }

        private fun checkFile(path: Path) {
            if (!Files.exists(path, NOFOLLOW_LINKS)) return
            check(Files.isRegularFile(path, NOFOLLOW_LINKS)) { "Invalid local viewer file" }
            checkOwner(path)
            checkPrivate(path)
        }

        private fun checkOwner(path: Path) {
            check(Files.getOwner(path, NOFOLLOW_LINKS) == currentUser()) { "Local viewer files belong to another user" }
        }

        private fun currentUser(): UserPrincipal = Files.getOwner(Path.of(System.getProperty("user.home")), NOFOLLOW_LINKS)

        private fun privateAttributes(parent: Path, directory: Boolean): Array<FileAttribute<*>> {
            if (Files.getFileStore(parent).supportsFileAttributeView("posix")) {
                return arrayOf(
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(if (directory) "rwx------" else "rw-------")),
                )
            }
            check(Files.getFileStore(parent).supportsFileAttributeView("acl")) {
                "Private local viewer files are unsupported on this filesystem"
            }
            val acl =
                listOf(
                    AclEntry.newBuilder().setType(
                        AclEntryType.ALLOW,
                    ).setPrincipal(currentUser()).setPermissions(*AclEntryPermission.entries.toTypedArray()).build(),
                )
            return arrayOf(object : FileAttribute<List<AclEntry>> {
                override fun name() = "acl:acl"
                override fun value() = acl
            })
        }

        private fun checkPrivate(path: Path) {
            if (Files.getFileStore(path).supportsFileAttributeView("posix")) {
                check(
                    Files.getPosixFilePermissions(path, NOFOLLOW_LINKS).all {
                        it.name.startsWith("OWNER_")
                    },
                ) { "Local viewer files must be private" }
            } else {
                val acl = Files.getFileAttributeView(path, AclFileAttributeView::class.java, NOFOLLOW_LINKS).acl
                check(
                    acl.none {
                        it.type() == AclEntryType.ALLOW && it.principal() != currentUser()
                    },
                ) { "Local viewer files must be private" }
            }
        }
    }
}
