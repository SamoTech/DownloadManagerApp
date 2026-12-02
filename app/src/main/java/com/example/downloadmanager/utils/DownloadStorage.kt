package com.example.downloadmanager.utils

import android.content.ContentValues
import android.content.Context
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.preference.PreferenceManager
import com.example.downloadmanager.model.DownloadItem
import com.example.downloadmanager.model.DownloadStatus
import com.example.downloadmanager.model.DownloadType
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import kotlin.coroutines.coroutineContext

object DownloadStorage {
    const val PUBLIC_FOLDER = "Download/Luca"
    const val DEFAULT_PATH_KEY = "default_save_path"

    private fun managedRoots(context: Context): List<File> = listOfNotNull(
        context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)?.resolve("Luca"),
        File(context.filesDir, PUBLIC_FOLDER)
    )

    fun isBuiltInPreference(context: Context, value: String?): Boolean {
        if (value.isNullOrBlank() || value.trim() == PUBLIC_FOLDER) return true
        val path = File(value.trim()).absoluteFile
        return managedRoots(context).any { it.absoluteFile == path } ||
            context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)?.absoluteFile == path ||
            File(context.filesDir, "Downloads").absoluteFile == path
    }

    fun defaultDirectory(context: Context?): File {
        if (context == null) return File(System.getProperty("java.io.tmpdir"), PUBLIC_FOLDER).apply { mkdirs() }
        val value = PreferenceManager.getDefaultSharedPreferences(context).getString(DEFAULT_PATH_KEY, null)
        if (!isBuiltInPreference(context, value) && value != null) {
            File(value.trim()).let { if ((it.isDirectory || it.mkdirs()) && it.canWrite()) return it }
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            val public = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).resolve("Luca")
            if ((public.isDirectory || public.mkdirs()) && public.canWrite()) return public
        }
        val roots = managedRoots(context)
        return roots.firstOrNull { (it.isDirectory || it.mkdirs()) && it.canWrite() } ?: roots.last()
    }

    private fun managedRelativePath(context: Context, directory: File): String? {
        val path = directory.canonicalFile
        return managedRoots(context).firstNotNullOfOrNull { relativeDirectory(it, path) }
    }

    internal fun relativeDirectory(root: File, directory: File): String? {
        val base = root.canonicalFile
        val path = directory.canonicalFile
        return if (path == base || path.path.startsWith(base.path + File.separator)) {
            path.relativeTo(base).invariantSeparatorsPath
        } else null
    }

    fun displayPath(context: Context, path: String): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return path
        val relative = managedRelativePath(context, File(path)) ?: return path
        return listOf(PUBLIC_FOLDER, relative).filter(String::isNotEmpty).joinToString("/")
    }

    fun resolveEnteredPath(context: Context, path: String): String {
        if (path != PUBLIC_FOLDER && !path.startsWith("$PUBLIC_FOLDER/")) return path
        val managed = managedRoots(context)
        val base = managed.firstOrNull { (it.isDirectory || it.mkdirs()) && it.canWrite() } ?: managed.last()
        if (path == PUBLIC_FOLDER) return base.absolutePath
        val relative = path.removePrefix("$PUBLIC_FOLDER/")
        return runCatching { TorrentPathSafety.resolveContainedFile(base, relative).absolutePath }
            .getOrDefault(base.absolutePath)
    }

    private fun exports(context: Context) = context.getSharedPreferences("shared_downloads", Context.MODE_PRIVATE)

    private fun keepsWorkingCopy(item: DownloadItem): Boolean =
        item.downloadType == DownloadType.TORRENT || item.downloadType == DownloadType.MAGNET

    fun sharedFileUri(context: Context, item: DownloadItem): Uri? {
        if (item.status != DownloadStatus.COMPLETED || keepsWorkingCopy(item)) return null
        return exports(context).getStringSet(item.id.toString(), emptySet())
            ?.singleOrNull()?.let(Uri::parse)
    }

    fun sharedFileIntent(context: Context, item: DownloadItem, action: String): Intent? {
        val uri = sharedFileUri(context, item) ?: return null
        val mime = context.contentResolver.getType(uri) ?: item.mimeType.ifBlank { "*/*" }
        return Intent(action).apply {
            if (action == Intent.ACTION_VIEW) setDataAndType(uri, mime)
            else {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_TITLE, item.filename)
            }
            clipData = ClipData.newRawUri(item.filename, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    suspend fun publishCompleted(context: Context, item: DownloadItem) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val parent = File(item.savePath)
        val relativeParent = managedRelativePath(context, parent) ?: return
        val root = TorrentPathSafety.resolveContainedFile(parent, item.filename)
        TorrentPathSafety.ensureNotSymlink(root)
        check(root.exists()) { "Completed download is missing" }

        val key = item.id.toString()
        val records = exports(context)
        if (records.contains(key)) return
        val resolver = context.contentResolver
        val pending = mutableListOf<Uri>()
        try {
            val files = if (root.isDirectory) {
                root.walkTopDown().onEnter {
                    TorrentPathSafety.ensureNotSymlink(it)
                    it.name != TorrentPathSafety.STAGING_DIR_NAME
                }.filter { it.isFile && it.name != TorrentPathSafety.TORRENT_IDENTITY_MARKER }
            } else sequenceOf(root)

            for (file in files) {
                coroutineContext.ensureActive()
                TorrentPathSafety.ensureNotSymlink(file)
                val subfolder = file.parentFile?.relativeTo(parent)?.invariantSeparatorsPath.orEmpty()
                val destination = if (root.isDirectory) subfolder else relativeParent
                val relativePath = listOf(PUBLIC_FOLDER, destination).filter(String::isNotEmpty).joinToString("/")
                val mime = if (root.isFile && item.mimeType.contains('/')) {
                    item.mimeType
                } else {
                    MediaAssetHelper.getMimeTypeForAnyFile(file)
                }
                val uri = resolver.insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, file.name)
                        put(MediaStore.Downloads.MIME_TYPE, mime)
                        put(MediaStore.Downloads.RELATIVE_PATH, "$relativePath/")
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }
                ) ?: throw IOException("Could not create a file in $relativePath")
                pending += uri
                val expectedSize = file.length()
                var copied = 0L
                val output = resolver.openOutputStream(uri, "w") ?: throw IOException("Could not open $relativePath")
                output.use { sink ->
                    file.inputStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            coroutineContext.ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            sink.write(buffer, 0, count)
                            copied += count
                        }
                    }
                }
                if (copied != expectedSize) throw IOException("The completed file changed during publication")
            }
            if (pending.isEmpty()) throw IOException("No completed files to publish")
            for (uri in pending) {
                coroutineContext.ensureActive()
                val published = resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
                if (published != 1) throw IOException("Could not publish the downloaded file")
            }
            check(records.edit().putStringSet(key, pending.map(Uri::toString).toSet()).commit()) {
                "Could not record the published downloads"
            }
        } catch (failure: Exception) {
            pending.forEach { uri -> runCatching { resolver.delete(uri, null, null) } }
            throw failure
        }
        // The URI is durable before the private copy is removed. Keep torrent payloads for seeding.
        if (root.isFile && !keepsWorkingCopy(item)) root.delete()
    }

    fun removeRecord(context: Context, id: Long, deleteFiles: Boolean) {
        val records = exports(context)
        val key = id.toString()
        if (deleteFiles) {
            records.getStringSet(key, emptySet()).orEmpty().forEach { value ->
                runCatching { context.contentResolver.delete(Uri.parse(value), null, null) }
            }
        }
        records.edit().remove(key).apply()
    }
}
