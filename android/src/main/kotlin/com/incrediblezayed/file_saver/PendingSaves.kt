package com.incrediblezayed.file_saver

import android.system.ErrnoException
import android.system.OsConstants
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Properties
import java.util.UUID

/** The document the picker returned. Behind an interface so the rules below run on the JVM. */
internal interface ChosenDocument {
    fun open(): OutputStream?

    /** True only when the document is known to hold nothing. */
    fun isEmpty(): Boolean
    fun delete()

    /** Keeps write access across an app restart; true when this call obtained it. */
    fun holdAccess(): Boolean
    fun releaseAccess()
}

/**
 * One saveAs, on disk from before the picker opens until its caller has the
 * outcome. [source] is null when no copy could be kept (storage full).
 */
internal data class PendingSave(
    val fileName: String,
    val source: String?,
    val chosen: String? = null,
    val accessHeld: Boolean = false,
    val end: SaveEnd? = null
)

/** How a write ended; [error] is the exception's class name, all that may leave native code. */
internal data class Written(val end: SaveEnd, val error: String? = null)

/**
 * The one pending save, as files. [recordDirectory] must survive low storage
 * and stay out of backups; [copyDirectory] lives in the cache. Everything here
 * blocks: call it off the main thread, one call at a time.
 */
internal class PendingSaves(
    recordDirectory: File,
    private val copyDirectory: File,
    private val document: (String) -> ChosenDocument
) {
    private val record = File(recordDirectory, "pending.properties")

    /** Forgets any older save and keeps what [request] is going to write. */
    fun begin(request: SaveRequest): PendingSave {
        clear()
        val save = PendingSave(FileNames.withExtension(request), keep(request))
        put(save)
        return save
    }

    /**
     * Path of the payload to write. A copy that does not fit is not an error,
     * because the chosen place may have room: the caller's own file is used
     * instead, or null leaves only the bytes in memory.
     */
    private fun keep(request: SaveRequest): String? {
        val bytes = request.bytes
        val source = request.sourcePath?.let(::File)
        if (source == null && bytes == null) throw IllegalArgumentException("bytes is null")
        // Fails here, before the picker can create a document.
        source?.let { FileInputStream(it).close() }

        val copy = File(copyDirectory, UUID.randomUUID().toString())
        try {
            if (!copyDirectory.isDirectory && !copyDirectory.mkdirs()) throw IOException("No cache directory")
            if (source == null) {
                copy.writeBytes(bytes!!)
            } else if (request.sourceIsTemporary != true || !source.renameTo(copy)) {
                source.inputStream().use { input -> copy.outputStream().use { input.copyTo(it) } }
            }
            return copy.path
        } catch (e: IOException) {
            copy.delete()
            return source?.path
        }
    }

    /** Writes [save] into [uri]. [request] stands in when the copy is missing and its caller is still here. */
    fun write(save: PendingSave, uri: String, request: SaveRequest? = null): Written {
        val target = document(uri)
        // Killed during the write before this one: what is there is ours, and partial.
        val resumed = save.chosen != null
        val held = save.accessHeld || (!resumed && target.holdAccess())
        val open: () -> InputStream = {
            val file = listOfNotNull(save.source, request?.sourcePath).map(::File).firstOrNull(File::exists)
            file?.inputStream() ?: request?.bytes?.inputStream() ?: throw SourceMissing(null)
        }
        try {
            put(save.copy(chosen = uri, accessHeld = held))
            return copy(open, target, resumed)
        } finally {
            if (held) runCatching(target::releaseAccess)
        }
    }

    /** The picker answered an app that no longer has the caller. */
    fun answered(uri: String?) {
        val save = read()
        if (save == null || save.end != null) {
            // Nothing left to write, so only the picker's empty document is there.
            uri?.let(document)?.let { runCatching { if (it.isEmpty()) it.delete() } }
            return
        }
        finish(save, uri, if (uri == null) SaveEnd.CANCELLED else write(save, uri).end)
    }

    /**
     * Ends what an earlier process left once the picker can no longer answer:
     * a write cut short is done again, and an unanswered picker wrote nothing.
     */
    fun settle() {
        val save = read()
        when {
            save == null || save.end != null -> dropCopy()
            save.chosen != null -> finish(save, save.chosen, write(save, save.chosen).end)
            else -> finish(save, null, SaveEnd.INTERRUPTED)
        }
    }

    /** Keeps the outcome for [take] and drops the copy. */
    fun finish(save: PendingSave, uri: String?, end: SaveEnd) {
        put(PendingSave(save.fileName, source = null, chosen = uri, end = end))
        dropCopy()
    }

    /** The outcome of a lost save, once. */
    fun take(): PendingSave? {
        settle()
        return read().also { clear() }
    }

    fun clear() {
        record.delete()
        dropCopy()
    }

    private fun dropCopy() {
        copyDirectory.deleteRecursively()
    }

    /** Written beside the record and renamed, so a kill never leaves half of one. */
    private fun put(save: PendingSave) {
        val values = Properties()
        values["fileName"] = save.fileName
        save.source?.let { values["source"] = it }
        save.chosen?.let { values["chosen"] = it }
        values["accessHeld"] = save.accessHeld.toString()
        save.end?.let { values["end"] = it.name }
        record.parentFile?.mkdirs()
        val next = File(record.path + ".new")
        val written = runCatching {
            FileOutputStream(next).use {
                values.store(it, null)
                it.fd.sync()
            }
            next.renameTo(record)
        }.getOrDefault(false)
        if (!written) {
            // No room for the record. The save itself can still succeed; it
            // only loses its cover, so a stale record must not speak for it.
            next.delete()
            record.delete()
        }
    }

    fun read(): PendingSave? {
        if (!record.exists()) return null
        return runCatching {
            val values = Properties().apply { record.inputStream().use(::load) }
            PendingSave(
                fileName = values.getProperty("fileName")!!,
                source = values.getProperty("source"),
                chosen = values.getProperty("chosen"),
                accessHeld = values.getProperty("accessHeld").toBoolean(),
                end = values.getProperty("end")?.let(SaveEnd::valueOf)
            )
        }.getOrNull()
    }

    private class SourceMissing(cause: Throwable?) : IOException("Source is missing", cause)

    companion object {
        /**
         * Copies the whole source into [target]. On any failure the empty or
         * partial document is deleted. An existing document the user chose to
         * replace is left alone while nothing has been written to it yet.
         */
        internal fun copy(open: () -> InputStream, target: ChosenDocument, resumed: Boolean): Written {
            var started = resumed
            try {
                val source = try {
                    open()
                } catch (e: IOException) {
                    throw SourceMissing(e)
                }
                source.use { input ->
                    val output = target.open() ?: throw IOException("Unable to open output stream")
                    started = true
                    output.use {
                        input.copyTo(it)
                        it.flush()
                    }
                }
                return Written(SaveEnd.SAVED)
            } catch (e: Exception) {
                if (started || runCatching(target::isEmpty).getOrDefault(false)) {
                    runCatching(target::delete)
                }
                val error = if (e is SourceMissing) e.cause ?: e else e
                return Written(endOf(e), error.javaClass.simpleName)
            }
        }

        private fun endOf(e: Throwable): SaveEnd {
            val causes = generateSequence(e) { it.cause }.toList()
            return when {
                causes.any(::isNoSpace) -> SaveEnd.NO_SPACE
                causes.any { it is SourceMissing } -> SaveEnd.SOURCE_MISSING
                causes.any { it is SecurityException } -> SaveEnd.PERMISSION_DENIED
                else -> SaveEnd.WRITE_FAILED
            }
        }

        private fun isNoSpace(e: Throwable): Boolean =
            (e is ErrnoException && (e.errno == OsConstants.ENOSPC || e.errno == OsConstants.EDQUOT)) ||
                (e is IOException && e.message?.contains("ENOSPC") == true)
    }
}
