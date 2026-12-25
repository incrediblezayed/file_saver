package com.incrediblezayed.file_saver

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.util.Log
import io.flutter.plugin.common.PluginRegistry
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val SAVE_FILE = 886325063
private const val TAG = "Dialog Activity"

/**
 * The system file picker, then the write.
 *
 * Android may destroy the activity or kill the whole process while the picker
 * is open. The picker has made its document by then, and its answer comes to
 * the next activity, where another Dialog receives it with no call waiting.
 * [PendingSaves] is what that one finishes the write from.
 *
 * Every member is used on the main thread; [PendingSaves] runs on IO under [lock].
 */
class Dialog(var activity: Activity) : PluginRegistry.ActivityResultListener {
    private val context = activity.applicationContext

    /** Lazy, because finding its folders is disk work too. */
    private val saves by lazy { pendingSaves(context) }

    /** The call waiting on the picker; null when no dialog is open. */
    private var pending: CancellableContinuation<Uri?>? = null

    /** The activity is gone for good; no picker may be opened from it. */
    private var detached = false

    /** The Dart side is gone; an outcome has nobody left to go to. */
    private var unheard = false

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != SAVE_FILE) {
            return false
        }
        val uri = if (resultCode == Activity.RESULT_OK) data?.data else null
        if (uri == null) Log.d(TAG, "Save dialog cancelled")
        val continuation = pending
        pending = null
        if (continuation != null) {
            if (continuation.isActive) continuation.resume(uri)
        } else {
            // Undispatched: takes its place on the lock before the resumed
            // activity settles what is left.
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                onDisk { answered(uri?.toString()) }
            }
        }
        return true
    }

    /** Shows the picker, then copies the payload to the chosen document. Null when cancelled. */
    suspend fun saveAs(request: SaveRequest): String? {
        if (picking != null) {
            throw FlutterError("Busy", "A saveAs dialog is already open")
        }
        picking = this
        try {
            val save = lock.withLock {
                val kept = withContext(Dispatchers.IO) {
                    try {
                        saves.begin(request)
                    } catch (e: Exception) {
                        saves.clear()
                        throw failure(SaveEnd.WRITE_FAILED, e.javaClass.simpleName)
                    }
                }
                if (detached) {
                    withContext(Dispatchers.IO) { saves.clear() }
                    throw activityDetached()
                }
                kept
            }
            Log.d(TAG, "Opening File Manager")
            val uri = try {
                pick(request)
            } catch (e: FlutterError) {
                // After ActivityDetached the picker may still answer the next activity.
                if (!detached) onDisk { clear() }
                throw e
            }
            return lock.withLock {
                // Only now: until the lock is held, settle must see this save as live.
                release()
                val (end, error) = withContext(Dispatchers.IO) {
                    if (uri == null) Written(SaveEnd.CANCELLED) else saves.write(save, uri.toString(), request)
                }
                withContext(Dispatchers.IO) {
                    if (unheard) saves.finish(save, uri?.toString(), end) else saves.clear()
                }
                when (end) {
                    SaveEnd.SAVED -> uri.toString()
                    SaveEnd.CANCELLED -> null
                    else -> throw failure(end, error)
                }
            }
        } finally {
            release()
        }
    }

    /** Ends what an earlier process left behind. Call once the activity has resumed. */
    suspend fun settle() = onDisk { if (picking == null) settle() }

    /** The outcome of a save whose caller was lost, once; null while a picker is open. */
    suspend fun takeLost(): LostSaveMessage? {
        val lost = onDisk { if (picking == null) take() else null } ?: return null
        val end = lost.end ?: return null
        return LostSaveMessage(lost.fileName, end, lost.chosen.takeIf { end == SaveEnd.SAVED })
    }

    /** Fails the pending call when the activity goes away for good. */
    fun cancel() {
        detached = true
        release()
        val continuation = pending ?: return
        pending = null
        if (continuation.isActive) continuation.resumeWithException(activityDetached())
    }

    /** As [cancel], and nothing is left to hear how a running write ends. */
    fun cancelUnheard() {
        unheard = true
        cancel()
    }

    private fun release() {
        if (picking === this) picking = null
    }

    private suspend fun <T> onDisk(block: PendingSaves.() -> T): T =
        lock.withLock { withContext(Dispatchers.IO) { saves.block() } }

    private suspend fun pick(request: SaveRequest): Uri? {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT)
        intent.addCategory(Intent.CATEGORY_OPENABLE)
        intent.putExtra(Intent.EXTRA_TITLE, FileNames.withExtension(request))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            initialDirectoryUri(request.initialDirectory)?.let {
                intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, it)
            }
        }
        intent.type = request.mimeType

        return suspendCancellableCoroutine { continuation ->
            pending = continuation
            continuation.invokeOnCancellation { pending = null }
            try {
                activity.startActivityForResult(intent, SAVE_FILE)
            } catch (e: Exception) {
                pending = null
                continuation.resumeWithException(
                    FlutterError("NoFileManager", "No app can show the save dialog", e.javaClass.simpleName)
                )
            }
        }
    }

    private fun activityDetached() = FlutterError(
        "ActivityDetached",
        "The activity was destroyed while the save dialog was open"
    )

    /** Fixed messages, never the exception's own: it can carry the URI, pid and uid (CWE-209). */
    private fun failure(end: SaveEnd, details: String?): FlutterError {
        Log.d(TAG, "Failed to save the file: $details")
        return when (end) {
            SaveEnd.PERMISSION_DENIED ->
                FlutterError("Security Exception", "Permission denied while writing the file", details)
            SaveEnd.NO_SPACE ->
                FlutterError("NoSpace", "Not enough space to write the file", details)
            else -> FlutterError("Error", "Failed to write the file", details)
        }
    }

    /**
     * Maps [initialDirectory] to a document URI for [DocumentsContract.EXTRA_INITIAL_URI].
     * A `content://` value is used as-is. An absolute path under external
     * storage is converted to the matching ExternalStorageProvider document URI.
     */
    private fun initialDirectoryUri(initialDirectory: String?): Uri? {
        val value = initialDirectory?.trim().orEmpty()
        if (value.isEmpty()) return null
        if (value.startsWith("content://")) return Uri.parse(value)
        val root = Environment.getExternalStorageDirectory().absolutePath
        val absolute = File(value).absolutePath
        if (!absolute.startsWith(root)) return null
        val relative = absolute.removePrefix(root).trimStart('/')
        return DocumentsContract.buildDocumentUri(
            "com.android.externalstorage.documents",
            "primary:$relative"
        )
    }

    private companion object {
        // Per process, not per Dialog: with "Don't keep activities" a new
        // Dialog takes over while the old one may still be writing.
        val lock = Mutex()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

        /** The Dialog whose picker is open with its caller waiting. */
        @Volatile
        var picking: Dialog? = null

        fun pendingSaves(context: Context) = PendingSaves(
            recordDirectory = File(context.noBackupFilesDir, "file_saver"),
            copyDirectory = File(context.cacheDir, "file_saver_pending")
        ) { uri -> PickedDocument(context.contentResolver, Uri.parse(uri)) }
    }
}
