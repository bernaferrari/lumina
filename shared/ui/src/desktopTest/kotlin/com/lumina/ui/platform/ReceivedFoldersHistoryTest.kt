package com.lumina.ui.platform

import com.lumina.engine.files.ReceivedFileSource
import com.lumina.engine.files.ReceivedFolderSave
import com.lumina.engine.files.ReceivedFolderSource
import com.lumina.engine.protocol.FileTransferProgress
import com.lumina.engine.protocol.FileTransferState
import com.lumina.engine.protocol.TransferDirection
import com.lumina.engine.protocol.TransferItemKind
import com.lumina.engine.rust.FfiException
import com.lumina.ui.res.Res
import com.lumina.ui.res.pio_couldn_t_save_folder_choose_another_location
import com.lumina.ui.res.pio_couldn_t_save_this_file_try_again
import com.lumina.ui.res.pio_couldn_t_save_this_folder_try_again
import com.lumina.ui.res.pio_folder_access_removed_cleanup_unconfirmed
import com.lumina.ui.res.pio_folder_saved_unconfirmed
import com.lumina.ui.text.UiText
import com.lumina.ui.text.describe
import com.lumina.ui.text.isText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Typed history seam only; genuine native folder EOF/FD/export authority is tested separately in Rust. */
@OptIn(ExperimentalCoroutinesApi::class)
class ReceivedFoldersHistoryTest {
    private class Receipt(val label: String) {
        var active = true
        var closed = 0
        fun folder(): ReceivedFolderSource = object : ReceivedFolderSource {
            private var open = true
            override val name = label
            override val size = 23L
            override fun validate() {
                check(open && active)
            }
            override fun saveTo(parentPath: String, folderName: String): ReceivedFolderSave = error("Not used by history seam")
            override fun close() {
                if (open) {
                    open = false
                    closed++
                }
            }
        }
        fun file(): ReceivedFileSource = object : ReceivedFileSource {
            private var open = true
            override val name = label
            override val size = 7L
            override fun validate() {
                check(open && active)
            }
            override fun readChunk(maxBytes: Int): ByteArray = error("Not used by history seam")
            override fun close() {
                if (open) {
                    open = false
                    closed++
                }
            }
        }
    }
    private fun completed(token: String, folder: Boolean) = FileTransferProgress(
        transferId = "wire-$token", bytesTransferred = 999, totalBytes = 999, state = FileTransferState.Completed,
        fileName = "untrusted wire display", direction = TransferDirection.DOWNLOAD,
        receivedFileToken = token.takeUnless { folder }, itemKind = if (folder) TransferItemKind.Folder else TransferItemKind.File,
        receivedFolderToken = token.takeIf { folder },
    )
    private fun history(
        scope: CoroutineScope,
        files: Map<String, Receipt> = emptyMap(),
        folders: Map<String, Receipt>,
        forgottenFiles: MutableList<String> = mutableListOf(),
        forgottenFolders: MutableList<String> = mutableListOf(),
        cleanupFailure: Boolean = false,
        exportFolder: suspend (ReceivedFolderSource, () -> Boolean) -> Result<ReceivedFolderExportOutcome> = { source, available ->
            check(available())
            source.validate()
            source.close()
            Result.success(ReceivedFolderExportOutcome.Saved)
        },
    ) = ReceivedFilesHistory(
        scope,
        open = { token ->
            files[token]?.takeIf { it.active }?.let { Result.success(it.file()) }
                ?: Result.failure(FfiException("Absent", "FileTransfer"))
        },
        forget = { token ->
            forgottenFiles += token
            files[token]?.active = false
            Result.success(Unit)
        },
        export = { source, _ ->
            source.close()
            Result.success(ReceivedFileExportOutcome.Saved)
        },
        openFolder = { token ->
            folders[token]?.takeIf { it.active }?.let { Result.success(it.folder()) }
                ?: Result.failure(FfiException("Absent", "LuminaReceivedFolderAbsent"))
        },
        forgetFolder = { token ->
            forgottenFolders += token
            folders[token]?.active = false
            if (cleanupFailure) Result.failure(FfiException("Cleanup unconfirmed", "InvalidInput")) else Result.success(Unit)
        },
        exportFolder = exportFolder,
        folderSaveSupported = true,
    )

    @Test fun fileAndFolderShareBoundedHistoryAndUseOnlyTheirTypedValidatedMetadata() = runTest {
        val files = (0..63).associate { "f$it" to Receipt("file$it") }
        val folders = mapOf("folder" to Receipt("旅行 📁"))
        val forgotten = mutableListOf<String>()
        val history = history(backgroundScope, files, folders, forgottenFiles = forgotten)
        history.recordCompleted("box", "Office", files.keys.map { completed(it, false) }, { true })
        history.recordCompleted("box", "Office", listOf(completed("folder", true)), { true })
        assertEquals(64, history.entries.value.size)
        assertEquals(listOf("f0"), forgotten)
        val entry = history.entries.value.last()
        assertEquals(TransferItemKind.Folder, entry.itemKind)
        assertEquals("旅行 📁", entry.fileName)
        assertEquals(23L, entry.size)
        assertEquals(1, folders.getValue("folder").closed)
        history.close().join()
        assertTrue(folders.values.none { it.active })
    }

    @Test fun wrongKindAndAmbiguousWireTokensCannotEnterOrRevokeOtherLocalData() = runTest {
        val file = Receipt("ordinary.txt")
        val folder = Receipt("authentic folder")
        val forgotten = mutableListOf<String>()
        val history = history(backgroundScope, mapOf("file" to file), mapOf("folder" to folder), forgottenFolders = forgotten)
        history.recordCompleted(
            "a",
            "A",
            listOf(
                completed("file", false),
                completed("file", true),
                completed("folder", true).copy(receivedFileToken = "file"),
            ),
            {
                true
            },
        )
        assertEquals(listOf("file"), history.entries.value.map { it.token })
        history.dismiss("folder").join()
        assertTrue(folder.active)
        assertTrue(forgotten.isEmpty())
        history.close().join()
        assertTrue(folder.active, "Only genuinely admitted typed receipts belong to this history")
    }

    @Test fun genuineFolderReceiptSavesAfterOwnerLeavesAndForgetsOnlyFolderKind() = runTest {
        val folder = Receipt("empty ü 📁")
        val forgottenFiles = mutableListOf<String>()
        val forgottenFolders = mutableListOf<String>()
        var current = true
        var saves = 0
        val history =
            history(
                backgroundScope,
                folders = mapOf("folder" to folder),
                forgottenFiles = forgottenFiles,
                forgottenFolders = forgottenFolders,
            ) {
                    source,
                    available,
                ->
                assertTrue(available())
                source.validate()
                saves++
                source.close()
                Result.success(ReceivedFolderExportOutcome.Saved)
            }
        history.recordCompleted("a", "A", listOf(completed("folder", true)), { current })
        current = false
        history.save("folder").join()
        assertEquals(1, saves)
        history.dismiss("folder").join()
        assertEquals(listOf("folder"), forgottenFolders)
        assertTrue(forgottenFiles.isEmpty())
        assertTrue(history.entries.value.isEmpty())
        history.close().join()
    }

    @Test fun cleanupUncertaintyRetiresAccessButEmitsWarningWithoutRetryingAsAbsent() = runTest {
        val folder = Receipt("folder")
        val forgotten = mutableListOf<String>()
        val history = history(backgroundScope, folders = mapOf("folder" to folder), forgottenFolders = forgotten, cleanupFailure = true)
        val messages = mutableListOf<UiText>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { history.messages.collect { messages += it } }
        history.recordCompleted("a", "A", listOf(completed("folder", true)), { true })
        history.dismiss("folder").join()
        assertEquals(listOf("folder"), forgotten)
        assertTrue(messages.single().isText(Res.string.pio_folder_access_removed_cleanup_unconfirmed))
        assertTrue(history.entries.value.isEmpty())
        assertTrue(!folder.active)
        history.close().join()
    }

    @Test fun actualPublishedConfirmationWarningIsNotReportedAsCancelled() = runTest {
        val folder = Receipt("folder")
        val history =
            history(backgroundScope, folders = mapOf("folder" to folder)) { source, _ ->
                source.close()
                Result.success(ReceivedFolderExportOutcome.PublishedUnconfirmed)
            }
        val messages = mutableListOf<UiText>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { history.messages.collect { messages += it } }
        history.recordCompleted("a", "A", listOf(completed("folder", true)), { true })
        history.save("folder").join()
        assertTrue(messages.single().isText(Res.string.pio_folder_saved_unconfirmed))
        assertEquals(1, history.entries.value.size)
        history.close().join()
    }

    @Test fun folderValidationFailureDuringReopenPreservesReceiptForAnotherSave() = runTest {
        val folder = Receipt("folder")
        val forgotten = mutableListOf<String>()
        var validationFails = false
        var exports = 0
        val history = ReceivedFilesHistory(
            backgroundScope,
            open = { error("Folder token cannot enter the file reader") },
            forget = { error("Folder token cannot revoke a file") },
            export = { _, _ -> error("Folder source cannot enter the file exporter") },
            openFolder = {
                if (validationFails) {
                    Result.failure(FfiException("Folder validation failed", "InvalidInput"))
                } else {
                    Result.success(folder.folder())
                }
            },
            forgetFolder = { token ->
                forgotten += token
                folder.active = false
                Result.success(Unit)
            },
            exportFolder = { source, available ->
                check(available())
                source.validate()
                exports++
                source.close()
                Result.success(ReceivedFolderExportOutcome.Saved)
            },
            folderSaveSupported = true,
        )
        val messages = mutableListOf<UiText>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { history.messages.collect { messages += it } }
        try {
            history.recordCompleted("a", "A", listOf(completed("folder", true)), { true })
            validationFails = true
            history.save("folder").join()
            assertEquals(listOf("folder"), history.entries.value.map { it.token })
            assertTrue(forgotten.isEmpty(), "A validation failure cannot claim that genuine local access was absent")
            assertTrue(folder.active)
            assertEquals(0, exports)
            assertTrue(
                messages.single().let { message ->
                    listOf(
                        Res.string.pio_couldn_t_save_this_file_try_again,
                        Res.string.pio_couldn_t_save_this_folder_try_again,
                        Res.string.pio_couldn_t_save_folder_choose_another_location,
                    ).any(message::isText)
                },
                "A failed Save says so: ${messages.single().describe()}",
            )
            validationFails = false
            history.save("folder").join()
            assertEquals(1, exports)
            assertEquals(listOf("folder"), history.entries.value.map { it.token })
        } finally {
            history.close().join()
        }
        assertEquals(listOf("folder"), forgotten)
    }
}
