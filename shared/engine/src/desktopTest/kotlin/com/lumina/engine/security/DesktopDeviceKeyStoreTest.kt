package com.lumina.engine.security

import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Real private disk custody only. Never calls DeviceKey.get or changes user.home. */
class DesktopDeviceKeyStoreTest {
    @Test
    fun firstCreationAndLaterOpenReturnTheSameActualFileWithoutRegeneration() {
        val scratch = Scratch()
        var made = 0
        var size = -1
        var correct = false
        var stable = false
        var mode = emptySet<PosixFilePermission>()
        var noTemporary = false
        try {
            val first = loadOrCreateDesktopDeviceKey(scratch.key) {
                made++
                fixtureBytes(19)
            }
            val before = fingerprint(scratch.key)
            val second = loadOrCreateDesktopDeviceKey(scratch.key) { error("Existing custody must not generate") }
            size = first.size
            correct = first.contentEquals(fixtureBytes(19)) && second.contentEquals(first)
            stable = before == fingerprint(scratch.key)
            mode = Files.getPosixFilePermissions(scratch.key, LinkOption.NOFOLLOW_LINKS)
            noTemporary = scratch.children().map { it.fileName.toString() } == listOf("credential.key")
        } finally {
            scratch.close()
        }
        assertEquals(1, made)
        assertEquals(32, size)
        assertTrue(correct && stable && noTemporary, "The actual new key must be reused unchanged")
        assertEquals(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), mode)
    }

    @Test
    fun wrongSizeExistingArtifactsAreKeptWithoutGeneratingAnotherKey() {
        val observations = mutableListOf<InvalidObservation>()
        for (size in listOf(0, 31, 33)) {
            val scratch = Scratch()
            var made = 0
            try {
                val original = ByteArray(size) { 41 }
                Files.write(scratch.key, original, StandardOpenOption.CREATE_NEW)
                val before = fingerprint(scratch.key)
                val result = runCatching {
                    loadOrCreateDesktopDeviceKey(scratch.key) {
                        made++
                        fixtureBytes(23)
                    }
                }
                observations += InvalidObservation(
                    result.exceptionOrNull(),
                    made,
                    before == fingerprint(scratch.key),
                    Files.readAllBytes(scratch.key).contentEquals(original),
                )
            } finally {
                scratch.close()
            }
        }
        observations.forEach(::assertPreservedFailure)
    }

    @Test
    fun existingDirectoryAndItsActualContentsArePreserved() {
        val scratch = Scratch()
        var observation: InvalidObservation? = null
        try {
            Files.createDirectory(scratch.key)
            val child = scratch.key.resolve("keep.txt")
            Files.write(child, fixtureBytes(31), StandardOpenOption.CREATE_NEW)
            val before = fingerprint(scratch.key)
            var made = 0
            val result = runCatching {
                loadOrCreateDesktopDeviceKey(scratch.key) {
                    made++
                    fixtureBytes(27)
                }
            }
            observation = InvalidObservation(
                result.exceptionOrNull(),
                made,
                before == fingerprint(scratch.key),
                Files.readAllBytes(child).contentEquals(fixtureBytes(31)),
            )
        } finally {
            scratch.close()
        }
        assertPreservedFailure(requireNotNull(observation))
    }

    @Test
    fun validSizeSymlinkCannotAdoptForeignCustodyOrReplaceItsLink() {
        val scratch = Scratch()
        var observation: InvalidObservation? = null
        try {
            Files.write(scratch.foreign, fixtureBytes(37), StandardOpenOption.CREATE_NEW)
            Files.createSymbolicLink(scratch.key, scratch.foreign.fileName)
            val before = fingerprint(scratch.key)
            var made = 0
            val result = runCatching {
                loadOrCreateDesktopDeviceKey(scratch.key) {
                    made++
                    fixtureBytes(41)
                }
            }
            observation = InvalidObservation(
                result.exceptionOrNull(),
                made,
                before == fingerprint(scratch.key) && Files.isSymbolicLink(scratch.key),
                Files.readAllBytes(scratch.foreign).contentEquals(fixtureBytes(37)) &&
                    Files.readSymbolicLink(scratch.key) == scratch.foreign.fileName,
            )
        } finally {
            scratch.close()
        }
        assertPreservedFailure(requireNotNull(observation))
    }

    @Test
    fun danglingSymlinkIsExistingDataAndCannotBeReplacedByFreshCustody() {
        val scratch = Scratch()
        var observation: InvalidObservation? = null
        try {
            Files.createSymbolicLink(scratch.key, scratch.foreign.fileName)
            val before = fingerprint(scratch.key)
            var made = 0
            val result = runCatching {
                loadOrCreateDesktopDeviceKey(scratch.key) {
                    made++
                    fixtureBytes(43)
                }
            }
            val preserved = Files.isSymbolicLink(scratch.key) && before == fingerprint(scratch.key)
            observation = InvalidObservation(
                result.exceptionOrNull(),
                made,
                preserved,
                preserved &&
                    Files.readSymbolicLink(scratch.key) == scratch.foreign.fileName &&
                    !Files.exists(scratch.foreign, LinkOption.NOFOLLOW_LINKS),
            )
        } finally {
            scratch.close()
        }
        assertPreservedFailure(requireNotNull(observation))
    }

    @Test
    fun aRealCompetingCompleteCreatorBetweenAbsenceAndCreationIsNeverReplaced() {
        val scratch = Scratch()
        var observed = false
        var namedUnchanged = false
        var diskUnchanged = false
        var resultMatchesWinner = false
        try {
            var winner: Fingerprint? = null
            val result = loadOrCreateDesktopDeviceKey(scratch.key) {
                // This is a genuine exclusive local writer in the normal creation window.
                FileChannel.open(scratch.key, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { writer ->
                    val data = java.nio.ByteBuffer.wrap(fixtureBytes(47))
                    while (data.hasRemaining()) writer.write(data)
                    writer.force(true)
                }
                winner = fingerprint(scratch.key)
                observed = true
                fixtureBytes(53)
            }
            namedUnchanged = winner == fingerprint(scratch.key)
            diskUnchanged = Files.readAllBytes(scratch.key).contentEquals(fixtureBytes(47))
            resultMatchesWinner = result.contentEquals(fixtureBytes(47))
        } finally {
            scratch.close()
        }
        assertTrue(
            observed && namedUnchanged && diskUnchanged && resultMatchesWinner,
            "A racing real complete creator must remain the same named custody",
        )
    }

    @Test
    fun aRealCompetingPartialCreatorRemainsOwnedAndFailureNeverErasesItsNode() {
        val scratch = Scratch()
        var held: FileChannel? = null
        var failure: Throwable? = null
        var winner: Fingerprint? = null
        var namedUnchanged = false
        var empty = false
        var actualWriterClosed = false
        try {
            val result = runCatching {
                loadOrCreateDesktopDeviceKey(scratch.key) {
                    held = FileChannel.open(scratch.key, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
                    winner = fingerprint(scratch.key)
                    fixtureBytes(59)
                }
            }
            failure = result.exceptionOrNull()
            namedUnchanged = winner == fingerprint(scratch.key)
            empty = Files.size(scratch.key) == 0L
        } finally {
            held?.close()
            actualWriterClosed = held?.isOpen == false
            scratch.close()
        }
        assertTrue(
            actualWriterClosed && namedUnchanged && empty,
            "Actual partial creator must be closed and its node preserved before assertions",
        )
        assertActionableFailure(failure)
    }

    @Test
    fun actualReadDenialDoesNotRegenerateAndRestoredCustodyUsesTheSameNode() {
        val scratch = Scratch()
        var actualDenial = false
        var observation: InvalidObservation? = null
        var restored = false
        try {
            Files.write(scratch.key, fixtureBytes(61), StandardOpenOption.CREATE_NEW)
            Files.setPosixFilePermissions(scratch.key, emptySet())
            // Require real access denial; no fake exception, skip, or root privilege assumption.
            actualDenial = runCatching {
                FileChannel.open(scratch.key, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use {
                    it.read(java.nio.ByteBuffer.allocate(1))
                }
            }.exceptionOrNull() is java.nio.file.AccessDeniedException
            val before = fingerprint(scratch.key)
            var made = 0
            val result = runCatching {
                loadOrCreateDesktopDeviceKey(scratch.key) {
                    made++
                    fixtureBytes(67)
                }
            }
            observation = InvalidObservation(result.exceptionOrNull(), made, before == fingerprint(scratch.key), true)
            Files.setPosixFilePermissions(scratch.key, ownerOnly)
            val retry = loadOrCreateDesktopDeviceKey(scratch.key) { error("Restored custody must not generate") }
            restored = before.identity == fingerprint(scratch.key).identity && retry.contentEquals(fixtureBytes(61))
        } finally {
            if (Files.isRegularFile(scratch.key, LinkOption.NOFOLLOW_LINKS)) Files.setPosixFilePermissions(scratch.key, ownerOnly)
            scratch.close()
        }
        assertTrue(actualDenial, "The private disk control must actually deny read access")
        assertPreservedFailure(requireNotNull(observation))
        assertTrue(restored, "Restoring access must preserve and load the same actual key")
    }

    private data class InvalidObservation(val failure: Throwable?, val generated: Int, val identityKept: Boolean, val bytesKept: Boolean)
    private data class Fingerprint(
        val identity: Any?,
        val directory: Boolean,
        val regular: Boolean,
        val link: Boolean,
        val size: Long,
        val modified: java.nio.file.attribute.FileTime,
    )
    private fun fingerprint(path: Path): Fingerprint {
        val metadata = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        return Fingerprint(
            metadata.fileKey(),
            metadata.isDirectory,
            metadata.isRegularFile,
            metadata.isSymbolicLink,
            metadata.size(),
            metadata.lastModifiedTime(),
        )
    }
    private fun assertPreservedFailure(observation: InvalidObservation) {
        assertActionableFailure(observation.failure)
        assertEquals(0, observation.generated)
        assertTrue(observation.identityKept && observation.bytesKept, "Existing private artifact must remain unchanged")
    }
    private fun assertActionableFailure(failure: Throwable?) {
        assertTrue(
            failure is IOException &&
                failure.message.orEmpty().contains("No existing key was replaced") &&
                failure.message.orEmpty().contains("Restore"),
            "Failure must be actionable and preserve existing custody",
        )
    }
    private fun fixtureBytes(seed: Int) = ByteArray(32) { ((it * 7 + seed) and 255).toByte() }

    private class Scratch {
        val root: Path = Files.createTempDirectory("lumina-key-custody-").toRealPath()
        val key: Path = root.resolve("credential.key")
        val foreign: Path = root.resolve("foreign.key")
        private val identity = Files.readAttributes(root, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey()
        init {
            Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------"))
        }
        fun children(): List<Path> = Files.list(root).use { it.toList() }
        fun close() {
            check(Files.readAttributes(root, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey() == identity)
            for (path in children()) {
                val leaf = path.fileName.toString()
                check(
                    leaf == "credential.key" ||
                        leaf == "foreign.key" ||
                        (leaf.startsWith("credential-key-") && leaf.endsWith(".tmp")),
                )
                val before = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                if (before.isDirectory) {
                    val child = path.resolve("keep.txt")
                    check(Files.list(path).use { it.toList() } == listOf(child))
                    check(Files.isRegularFile(child, LinkOption.NOFOLLOW_LINKS))
                    check(Files.readAllBytes(child).contentEquals(ByteArray(32) { ((it * 7 + 31) and 255).toByte() }))
                    Files.delete(child)
                }
                check(before.fileKey() == Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey())
                // Delete this exact fixture-created leaf; never follow its symlink target.
                Files.delete(path)
            }
            Files.delete(root)
        }
    }
    private companion object {
        val ownerOnly = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
    }
}
