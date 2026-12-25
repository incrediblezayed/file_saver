package com.incrediblezayed.file_saver

import java.io.File
import java.io.IOException
import java.io.OutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Every "restart" is a new PendingSaves over the same folders: only the disk carries over. */
class PendingSavesTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val bytes = ByteArray(200_000) { it.toByte() }
    private lateinit var records: File
    private lateinit var copies: File
    private lateinit var chosen: File
    private var breakWrite: Exception? = null
    private var breakOpen: Exception? = null
    private var breakQuery: Exception? = null
    private var held = 0

    /** A picked document backed by a real file at the "uri". */
    private inner class FakeDocument(private val file: File) : ChosenDocument {
        override fun open(): OutputStream {
            breakOpen?.let { throw it }
            val out = file.outputStream()
            val failure = breakWrite ?: return out
            return object : OutputStream() {
                override fun write(b: Int) = out.write(b)
                override fun write(b: ByteArray, off: Int, len: Int) {
                    out.write(b, off, len / 2)
                    throw failure
                }
                override fun close() = out.close()
            }
        }

        override fun isEmpty(): Boolean {
            breakQuery?.let { throw it }
            return file.exists() && file.length() == 0L
        }
        override fun delete() { file.delete() }
        override fun holdAccess(): Boolean { held++; return true }
        override fun releaseAccess() { held-- }
    }

    @Before
    fun setUp() {
        records = File(folder.root, "records")
        copies = File(folder.root, "copies")
        chosen = folder.newFile("chosen.pdf")
    }

    private fun process() = PendingSaves(records, copies) { FakeDocument(File(it)) }

    private fun request(bytes: ByteArray? = this.bytes, path: String? = null, temporary: Boolean? = null) =
        SaveRequest(
            name = "report", bytes = bytes, sourcePath = path, fileExtension = ".pdf",
            includeExtension = true, mimeType = "application/pdf", sourceIsTemporary = temporary
        )

    private fun assertNothingKept() {
        assertFalse("a cached copy is left", copies.exists())
        assertEquals("access is still held", 0, held)
    }

    @Test
    fun `a pick that reaches a new process is written and told once`() {
        process().begin(request())

        process().answered(chosen.path)
        assertArrayEquals(bytes, chosen.readBytes())
        assertNothingKept()

        val lost = process().take()!!
        assertEquals(SaveEnd.SAVED, lost.end)
        assertEquals("report.pdf", lost.fileName)
        assertEquals(chosen.path, lost.chosen)
        assertNull(process().take())
        assertTrue(records.list().isNullOrEmpty())
    }

    @Test
    fun `a source file deleted after the kill is still written`() {
        val source = folder.newFile().apply { writeBytes(bytes) }
        process().begin(request(bytes = null, path = source.path))
        source.delete()

        process().answered(chosen.path)
        assertArrayEquals(bytes, chosen.readBytes())
    }

    @Test
    fun `the plugin's own temporary file is moved, a caller's file is not`() {
        val temporary = folder.newFile().apply { writeBytes(bytes) }
        process().begin(request(bytes = null, path = temporary.path, temporary = true))
        assertFalse(temporary.exists())

        val source = folder.newFile().apply { writeBytes(bytes) }
        process().begin(request(bytes = null, path = source.path))
        process().answered(chosen.path)
        assertTrue(source.exists())
        assertArrayEquals(bytes, chosen.readBytes())
    }

    @Test
    fun `cancelling in a new process is told as cancelled`() {
        process().begin(request())
        process().answered(null)
        assertNothingKept()
        assertEquals(SaveEnd.CANCELLED, process().take()!!.end)
    }

    @Test
    fun `a write cut short by a kill is done again at the next start`() {
        val save = process().begin(request())
        // Killed half way: the record says where, and the document is partial.
        val dying = PendingSaves(records, copies) {
            object : ChosenDocument by FakeDocument(File(it)) {
                override fun open(): OutputStream {
                    File(it).writeBytes(ByteArray(10))
                    throw Killed()
                }
                override fun releaseAccess() = Unit
            }
        }
        assertThrows(Killed::class.java) { dying.write(save, chosen.path) }
        assertEquals(10L, chosen.length())

        process().settle()
        assertArrayEquals(bytes, chosen.readBytes())
        assertNothingKept()
        assertEquals(SaveEnd.SAVED, process().take()!!.end)
    }

    @Test
    fun `a write cut short whose copy is gone leaves no partial document`() {
        val save = process().begin(request())
        val dying = PendingSaves(records, copies) {
            object : ChosenDocument by FakeDocument(File(it)) {
                override fun open(): OutputStream {
                    File(it).writeBytes(ByteArray(10))
                    throw Killed()
                }
                override fun releaseAccess() = Unit
            }
        }
        assertThrows(Killed::class.java) { dying.write(save, chosen.path) }
        copies.deleteRecursively()

        assertEquals(SaveEnd.SOURCE_MISSING, process().take()!!.end)
        assertFalse(chosen.exists())
        assertNothingKept()
    }

    @Test
    fun `a picker that never answered is told as interrupted and its copy removed`() {
        process().begin(request())
        process().settle()
        assertNothingKept()
        assertEquals(SaveEnd.INTERRUPTED, process().take()!!.end)
    }

    @Test
    fun `an answer after the save was given up leaves no empty document`() {
        process().begin(request())
        process().settle()
        process().answered(chosen.path)
        assertFalse(chosen.exists())
        assertEquals(SaveEnd.INTERRUPTED, process().take()!!.end)
    }

    @Test
    fun `an answer with no record deletes an empty document and keeps a full one`() {
        process().answered(chosen.path)
        assertFalse(chosen.exists())
        chosen.writeBytes(bytes)
        process().answered(chosen.path)
        assertArrayEquals(bytes, chosen.readBytes())
        // Nobody is there to catch what a provider throws.
        breakQuery = SecurityException("no")
        process().answered(chosen.path)
    }

    @Test
    fun `a write that breaks half way deletes the document and says why`() {
        val reasons = listOf(
            IOException("gone") to SaveEnd.WRITE_FAILED,
            IOException("write failed: ENOSPC (No space left on device)") to SaveEnd.NO_SPACE,
            SecurityException("no") to SaveEnd.PERMISSION_DENIED
        )
        for ((error, end) in reasons) {
            chosen.createNewFile()
            breakWrite = error
            val saves = process()
            val written = saves.write(saves.begin(request()), chosen.path, request())
            assertEquals(Written(end, error.javaClass.simpleName), written)
            assertFalse(chosen.exists())
            assertEquals(0, held)
        }
    }

    @Test
    fun `a document that cannot be opened is deleted only when it is empty`() {
        breakOpen = IOException("refused")
        val saves = process()
        saves.write(saves.begin(request()), chosen.path)
        assertFalse(chosen.exists())

        // The user chose to replace this one, and it was never touched.
        chosen.writeBytes(bytes)
        saves.write(saves.begin(request()), chosen.path)
        assertArrayEquals(bytes, chosen.readBytes())
    }

    @Test
    fun `a copy that cannot be kept falls back to what the caller holds`() {
        copies = File(folder.newFile("not a folder"), "copies")
        val saves = process()
        val save = saves.begin(request())
        assertNull(save.source)
        assertEquals(SaveEnd.SAVED, saves.write(save, chosen.path, request()).end)
        assertArrayEquals(bytes, chosen.readBytes())
    }

    @Test
    fun `a missing source fails before the picker opens`() {
        val gone = File(folder.root, "gone").path
        assertThrows(IOException::class.java) { process().begin(request(bytes = null, path = gone)) }
        assertThrows(IllegalArgumentException::class.java) { process().begin(request(bytes = null)) }
    }

    @Test
    fun `an empty file can still be saved on purpose`() {
        process().begin(request(bytes = ByteArray(0)))
        process().answered(chosen.path)
        assertTrue(chosen.exists())
        assertEquals(SaveEnd.SAVED, process().take()!!.end)
    }

    @Test
    fun `a new save removes what an older one left`() {
        process().begin(request())
        process().begin(request())
        assertEquals(1, copies.list()!!.size)
        process().clear()
        assertNothingKept()
        assertNull(process().take())
    }

    /** Stands in for the process dying: nothing catches it on the way out. */
    private class Killed : Error()
}
