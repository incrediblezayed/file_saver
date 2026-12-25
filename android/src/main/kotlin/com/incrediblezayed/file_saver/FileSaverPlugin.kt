package com.incrediblezayed.file_saver

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.embedding.engine.plugins.lifecycle.HiddenLifecycleReference
import java.io.FileNotFoundException
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * Runs [block], turning any unexpected failure into a [FlutterError] with a
 * fixed [message]. The exception's own message can carry file paths, URIs or
 * process ids (CWE-209), so only its class name goes to Dart, as `details`.
 */
private inline fun <T> flutterErrors(code: String, message: String, block: () -> T): T {
    try {
        return block()
    } catch (e: FlutterError) {
        throw e
    } catch (e: Exception) {
        throw FlutterError(code, message, e.javaClass.simpleName)
    }
}

/** FileSaverPlugin */
class FileSaverPlugin : FlutterPlugin, ActivityAware, FileSaverHostApi, LostSaveHostApi {
    private var dialog: Dialog? = null
    private var activity: ActivityPluginBinding? = null
    private var pluginBinding: FlutterPlugin.FlutterPluginBinding? = null
    private val tag: String = "FileSaver"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val applicationContext: Context?
        get() = activity?.activity?.applicationContext
            ?: pluginBinding?.applicationContext

    override fun onAttachedToEngine(flutterPluginBinding: FlutterPlugin.FlutterPluginBinding) {
        pluginBinding = flutterPluginBinding
        FileSaverHostApi.setUp(flutterPluginBinding.binaryMessenger, this)
        LostSaveHostApi.setUp(flutterPluginBinding.binaryMessenger, this)
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        Log.d(tag, "Detached From Engine")
        FileSaverHostApi.setUp(binding.binaryMessenger, null)
        LostSaveHostApi.setUp(binding.binaryMessenger, null)
        // Also when the activity left for a configuration change: this engine
        // is not coming back, and the next one must be able to save.
        dialog?.cancelUnheard()
        dialog = null
        pluginBinding = null
    }

    override suspend fun saveFile(request: SaveRequest): String? {
        val context = applicationContext
            ?: throw FlutterError("NoContext", "Context is unavailable")
        return withContext(Dispatchers.IO) {
            flutterErrors("SaveFileError", "Failed to save the file") {
                val directory = context.getExternalFilesDir(null)
                    ?: throw IllegalStateException("External files directory is unavailable")
                val file = FileNames.safeChild(directory, FileNames.withExtension(request))
                val bytes = request.bytes ?: throw IllegalArgumentException("bytes is null")
                try {
                    file.writeBytes(bytes)
                } catch (e: Exception) {
                    // A FileNotFoundException means it was never opened, so what is there is whole.
                    if (e !is FileNotFoundException) file.delete()
                    throw e
                }
                file.absolutePath
            }
        }
    }

    override suspend fun saveAs(request: SaveRequest): String? {
        val dialog = dialog?.takeIf { activity != null }
            ?: throw FlutterError("NullActivity", "saveAs needs a foreground Activity")
        return dialog.saveAs(request)
    }

    override suspend fun retrieveLostSave(): LostSaveMessage? {
        // The picker's answer reaches a remade activity just before it resumes.
        if (!awaitResumed()) return null
        return dialog?.takeLost()
    }

    /** False when there is no activity, or it goes away first. */
    private suspend fun awaitResumed(): Boolean {
        val lifecycle = (activity?.lifecycle as? HiddenLifecycleReference)?.lifecycle ?: return false
        return suspendCancellableCoroutine { continuation ->
            lifecycle.addObserver(object : LifecycleEventObserver {
                override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
                    if (event != Lifecycle.Event.ON_RESUME && event != Lifecycle.Event.ON_DESTROY) return
                    lifecycle.removeObserver(this)
                    if (continuation.isActive) continuation.resume(event == Lifecycle.Event.ON_RESUME)
                }
            })
        }
    }

    override suspend fun saveToGallery(request: SaveRequest): String? {
        val context = applicationContext
            ?: throw FlutterError("GalleryError", "Context is unavailable")
        return withContext(Dispatchers.IO) {
            flutterErrors("GalleryError", "Failed to save to the gallery") { PublicStorage(context).saveToGallery(request) }
        }
    }

    override suspend fun saveToDownloads(request: SaveRequest): String? {
        val context = applicationContext
            ?: throw FlutterError("DownloadsError", "Context is unavailable")
        return withContext(Dispatchers.IO) {
            flutterErrors("DownloadsError", "Failed to save to Downloads") { PublicStorage(context).saveToDownloads(request) }
        }
    }

    override fun downloadLink(request: DownloadRequest): String = flutterErrors("DownloadError", "Failed to start the download") {
        val context = applicationContext ?: throw IllegalStateException("Context is unavailable")
        val uri = Uri.parse(request.url)
        val fileName = FileNames.sanitizeFileName(
            request.name?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment ?: "download"
        )
        val downloadRequest = DownloadManager.Request(uri)
            .setTitle(fileName)
            .setDescription(request.url)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setAllowedOverMetered(true)
            .setAllowedOverRoaming(true)
            .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
        request.headers.orEmpty().forEach { (key, value) ->
            downloadRequest.addRequestHeader(key, value)
        }
        val downloadManager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        downloadManager.enqueue(downloadRequest).toString()
    }

    override fun onAttachedToActivity(binding: ActivityPluginBinding) = attach(binding)

    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) = attach(binding)

    override fun onDetachedFromActivityForConfigChanges() = detach(cancelPending = false)

    override fun onDetachedFromActivity() = detach(cancelPending = true)

    private fun attach(binding: ActivityPluginBinding) {
        activity = binding
        // Keep the same Dialog across rotation so a picker that is open
        // still delivers its result. Without one, listen from the start: the
        // result may be for a picker opened before the app was killed.
        val dialog = dialog?.also { it.activity = binding.activity }
            ?: Dialog(binding.activity).also { dialog = it }
        binding.addActivityResultListener(dialog)
        scope.launch { if (awaitResumed()) dialog.settle() }
    }

    private fun detach(cancelPending: Boolean) {
        dialog?.let {
            activity?.removeActivityResultListener(it)
            if (cancelPending) {
                it.cancel()
                dialog = null
            }
        }
        activity = null
    }
}
