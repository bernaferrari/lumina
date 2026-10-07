package com.lumina.ui.platform

import android.content.Context
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.AtomicFile
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException

/** Exactly one store/journal owner per app process, independent of Activity initialization. */
internal object AndroidReceivedSaveJournal {
    private var owner: ReceivedSaveIntentJournal? = null

    @Synchronized
    fun get(context: Context): ReceivedSaveIntentJournal = owner ?: ReceivedSaveIntentJournal(
        AndroidReceivedSaveIntentStore(context.applicationContext),
    ).also { owner = it }
}

/** Private notice metadata only. No URI grants or foreign/provider file operations exist. */
private class AndroidReceivedSaveIntentStore(context: Context) : ReceivedSaveIntentStore {
    private val parent = context.noBackupFilesDir.canonicalFile
    private val root = File(parent, "received-save-intents")
    private val base = File(root, "journal.json")
    private val atomic = AtomicFile(base)
    private var rootIdentity: Pair<Long, Long>? = null

    override fun read(): ByteArray? {
        verifyRootAndNodes()
        val input = try {
            atomic.openRead()
        } catch (_: FileNotFoundException) {
            // Only genuine absence is empty; access/structure failures stay actionable.
            if (statOrNull(base) != null ||
                statOrNull(File(root, "journal.json.bak")) != null
            ) {
                throw IllegalStateException("Save notices are unreadable.")
            }
            return null
        }
        return input.use {
            verifyRootAndNodes()
            val opened = Os.fstat(input.fd)
            val current = Os.lstat(base.absolutePath)
            check(opened.st_dev == current.st_dev && opened.st_ino == current.st_ino)
            check(OsConstants.S_ISREG(opened.st_mode) && opened.st_uid == Process.myUid() && opened.st_nlink == 1L)
            check((opened.st_mode and 0x1ff) == 0x180 && opened.st_size in 0..MAX_RECEIVED_SAVE_JOURNAL_BYTES.toLong())
            val result = ByteArrayOutputStream()
            val buffer = ByteArray(4_096)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                check(count <= MAX_RECEIVED_SAVE_JOURNAL_BYTES - result.size())
                result.write(buffer, 0, count)
            }
            verifyRootAndNodes()
            result.toByteArray()
        }
    }

    override fun replace(bytes: ByteArray) {
        check(bytes.size <= MAX_RECEIVED_SAVE_JOURNAL_BYTES)
        verifyRootAndNodes()
        // Public Android flags omit O_DIRECTORY. Avoid a raced FIFO block, then verify the exact directory FD.
        val directory = Os.open(
            root.absolutePath,
            OsConstants.O_RDONLY or OsConstants.O_NONBLOCK or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC,
            0,
        )
        var primaryFailure: Throwable? = null
        try {
            val held = Os.fstat(directory)
            check(OsConstants.S_ISDIR(held.st_mode) && held.st_uid == Process.myUid() && (held.st_mode and 0x1ff) == 0x1c0)
            check(rootIdentity == (held.st_dev to held.st_ino))
            verifyRootAndNodes()
            val output = atomic.startWrite()
            var finishing = false
            try {
                Os.fchmod(output.fd, 0x180)
                output.write(bytes)
                output.fd.sync()
                finishing = true
                atomic.finishWrite(output)
            } catch (failure: Throwable) {
                if (!finishing) {
                    try {
                        atomic.failWrite(output)
                    } catch (cleanup: Throwable) {
                        if (cleanup !== failure) failure.addSuppressed(cleanup)
                    }
                }
                throw failure
            }
            // Sync the exact directory held before replacement; never reopen for durability.
            // A commit or sync failure leaves an inspection notice, not document authority.
            verifyRootAndNodes()
            val current = Os.lstat(root.absolutePath)
            check(current.st_dev == held.st_dev && current.st_ino == held.st_ino)
            Os.fsync(directory)
            // AtomicFile's void commit cannot silently permit a picker/writer on old bytes.
            check(read()?.contentEquals(bytes) == true) { "Save notices were not committed." }
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            try {
                Os.close(directory)
            } catch (closeFailure: Throwable) {
                val failure = primaryFailure
                if (failure != null) {
                    if (closeFailure !== failure) failure.addSuppressed(closeFailure)
                } else {
                    throw closeFailure
                }
            }
        }
    }

    private fun verifyRootAndNodes() {
        check(parent.isDirectory && root.canonicalFile == root)
        if (statOrNull(root) == null) {
            try {
                Os.mkdir(root.absolutePath, 0x1c0)
            } catch (failure: ErrnoException) {
                if (failure.errno != OsConstants.EEXIST) throw failure
            }
        }
        val directory = Os.lstat(root.absolutePath)
        check(OsConstants.S_ISDIR(directory.st_mode) && directory.st_uid == Process.myUid() && (directory.st_mode and 0x1ff) == 0x1c0)
        val identity = directory.st_dev to directory.st_ino
        rootIdentity?.let { check(it == identity) }
        rootIdentity = identity
        val allowed = setOf("journal.json", "journal.json.new", "journal.json.bak")
        check(root.list()?.all { it in allowed } == true)
        for (name in allowed) {
            val file = File(root, name)
            val stat = statOrNull(file) ?: continue
            check(file.canonicalFile == file && OsConstants.S_ISREG(stat.st_mode) && stat.st_uid == Process.myUid())
            check(stat.st_nlink == 1L && (stat.st_mode and 0x1ff) == 0x180 && stat.st_size in 0..MAX_RECEIVED_SAVE_JOURNAL_BYTES.toLong())
        }
    }

    private fun statOrNull(file: File) = try {
        Os.lstat(file.absolutePath)
    } catch (failure: ErrnoException) {
        if (failure.errno == OsConstants.ENOENT) null else throw failure
    }
}
