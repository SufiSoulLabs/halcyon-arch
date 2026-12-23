package com.sufisoullabs.halcyonarch

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException

/**
 * Read-only ContentProvider serving cached Museum Arch WebP animation frames to the launcher.
 *
 * Bypasses Android's ~1 MB Binder RemoteViews bitmap cap with zero extra permissions:
 * the launcher decodes content://<package>.frames/<version>/<index> directly from disk.
 */
class FrameProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Halcyon widget frames are read-only")
        val ctx = context ?: throw FileNotFoundException(uri.toString())
        val segs = uri.pathSegments
        val version = segs.getOrNull(0)?.toLongOrNull()
        val index = segs.getOrNull(1)?.toIntOrNull()
        if (segs.size != 2 || version == null || index == null || index !in 0 until ArchWidgetRenderer.FRAME_COUNT) {
            throw FileNotFoundException(uri.toString())
        }
        val file = frameFile(ctx, version, index)
        if (!file.isFile) throw FileNotFoundException(uri.toString())
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String = "image/webp"

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    companion object {
        fun authority(context: Context): String = "${context.packageName}.frames"

        fun frameUri(context: Context, version: Long, index: Int): Uri =
            Uri.Builder()
                .scheme("content")
                .authority(authority(context))
                .appendPath(version.toString())
                .appendPath(index.toString())
                .build()

        fun rootDir(context: Context): File = File(context.cacheDir, "arch_frames")

        fun versionDir(context: Context, version: Long): File = File(rootDir(context), version.toString())

        fun frameFile(context: Context, version: Long, index: Int): File =
            File(versionDir(context, version), "f_$index.webp")
    }
}
