package com.lumina.engine.protocol

import com.lumina.domain.model.Capability
import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.SessionRole
import com.lumina.domain.model.VideoCodec
import com.lumina.engine.files.LocalReceivedFiles
import com.lumina.engine.rust.ConnectionFailureKind
import com.lumina.engine.rust.NativeLibraryLoader
import com.lumina.engine.rust.RustBridgeErrorMapping
import com.lumina.engine.rust.RustEngineBridge
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Opt-in real host test; the caller creates and removes an empty, disposable remote directory. */
class NativeFileTransferAcceptanceTest {
    @Test
    fun rejectedPairingRemainsAnAuthenticationFailure() = runBlocking {
        val address = System.getenv("LUMINA_ACCEPTANCE_HOST")
        val directory = System.getenv("LUMINA_ACCEPTANCE_IDENTITY_DIR")
        assumeTrue(
            "Requires the candidate host's typed pairing-close support",
            System.getenv("LUMINA_ACCEPTANCE_AUTH_CLOSE") == "1" && address != null && directory != null,
        )
        NativeLibraryLoader.ensureLoaded()
        val engine = LuminaProtocolEngine(RustEngineBridge())
        val caps = Capability(videoCodec = VideoCodec.H264)
        try {
            val result = engine.connectDesktopCompanion(
                NegotiatedSession(
                    sessionId = "denied-acceptance-${UUID.randomUUID()}",
                    role = SessionRole.VIEWER,
                    hostCapabilities = caps,
                    clientCapabilities = caps,
                    agreed = caps,
                    hostAddress = requireNotNull(address),
                    certPath = Path.of(requireNotNull(directory)).resolve("cert.der").toString(),
                    e2eeCredential = "lumina-invalid-acceptance-credential",
                ),
            )
            assertEquals(ConnectionFailureKind.Auth, RustBridgeErrorMapping.classify(assertNotNull(result.exceptionOrNull())))
            assertTrue(!engine.isConnected)
            println("native_pairing rejected=auth_failed connected=false")
        } finally {
            engine.disconnect()
        }
    }

    @Test
    fun nativeUploadAndDownloadPreserveBytesAndTheReceiptWorksOffline() = runBlocking {
        val address = System.getenv("LUMINA_ACCEPTANCE_HOST")
        val identityDirectory = System.getenv("LUMINA_ACCEPTANCE_IDENTITY_DIR")
        val remoteDirectory = System.getenv("LUMINA_ACCEPTANCE_TRANSFER_DIRECTORY")
        assumeTrue(
            "Requires an explicitly configured disposable transfer directory",
            address != null && identityDirectory != null && remoteDirectory != null,
        )
        val remote = Path.of(requireNotNull(remoteDirectory))
        require(remote.isAbsolute && remote.fileName.toString().startsWith("Lumina-dogfood-transfer-"))
        val identity = Path.of(requireNotNull(identityDirectory))
        val local = Files.createTempDirectory("lumina-transfer-acceptance-")
        val name = "lumina-roundtrip-${UUID.randomUUID()}.bin"
        val source = local.resolve(name)
        val bytes = ByteArray(512 * 1024) { ((it * 31 + 17) % 251).toByte() }
        Files.write(source, bytes)
        NativeLibraryLoader.ensureLoaded()
        val engine = LuminaProtocolEngine(RustEngineBridge())
        var receipt: String? = null
        try {
            val caps = Capability(videoCodec = VideoCodec.H264)
            engine.connectDesktopCompanion(
                NegotiatedSession(
                    sessionId = "file-acceptance-${UUID.randomUUID()}",
                    role = SessionRole.VIEWER,
                    hostCapabilities = caps,
                    clientCapabilities = caps,
                    agreed = caps,
                    hostAddress = requireNotNull(address),
                    certPath = identity.resolve("cert.der").toString(),
                    e2eeCredential = Files.readString(identity.resolve("credential")).trim(),
                ),
            ).getOrThrow()
            val initial = engine.listRemoteDirectory(remote.toString()).getOrThrow()
            assertTrue(initial.isSuccess && initial.entries.isEmpty(), "Only an empty test directory may be used")
            val upload = engine.uploadFileToRemote(source.toString(), remote.toString()).getOrThrow()
            val uploaded = awaitCompletion(engine, upload)
            assertEquals(bytes.size.toLong(), uploaded.bytesTransferred)
            val listing = engine.listRemoteDirectory(remote.toString()).getOrThrow()
            assertTrue(listing.isSuccess)
            val published = listing.entries.single { it.name == name }
            assertEquals(bytes.size.toLong(), published.sizeBytes)
            val download = engine.downloadRemoteFile(published.path).getOrThrow()
            val downloaded = awaitCompletion(engine, download)
            receipt = assertNotNull(downloaded.receivedFileToken)
            engine.disconnect().getOrThrow()
            assertTrue(!engine.isConnected)
            val received = LocalReceivedFiles.open(receipt).getOrThrow()
            try {
                assertEquals(bytes.size.toLong(), received.size)
                val digest = MessageDigest.getInstance("SHA-256")
                var total = 0
                while (true) {
                    val chunk = received.readChunk(64 * 1024)
                    if (chunk.isEmpty()) break
                    total += chunk.size
                    assertTrue(total <= bytes.size, "Received data must stay bounded")
                    digest.update(chunk)
                }
                received.validate()
                assertEquals(bytes.size, total)
                assertContentEquals(MessageDigest.getInstance("SHA-256").digest(bytes), digest.digest())
                println("native_files upload=completed download=completed bytes=$total offline_receipt=verified sha256=matched")
            } finally {
                received.close()
            }
        } finally {
            engine.disconnect()
            receipt?.let { LocalReceivedFiles.forget(it).getOrThrow() }
            Files.deleteIfExists(source)
            Files.deleteIfExists(local)
        }
    }

    private suspend fun awaitCompletion(engine: ProtocolEngine, handle: FileTransferHandle): FileTransferProgress {
        val updates = withTimeout(20_000) {
            engine.observeFileTransfers().first { items -> items.any { it.transferId == handle.id && it.state.isTerminal } }
        }
        return updates.single { it.transferId == handle.id }.also {
            assertEquals(FileTransferState.Completed, it.state, "Transfer must be confirmed, not just finish sending bytes")
            assertEquals(null, it.error)
        }
    }
}
