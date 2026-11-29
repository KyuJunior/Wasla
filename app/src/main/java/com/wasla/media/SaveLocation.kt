package com.wasla.media

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import java.io.File

/**
 * Where finished downloads go. Default: the phone's Movies/Wasla and Music/Wasla (MediaStore).
 * Custom: a folder the user picked, with videos in "Videos" and audio in "Audio" inside it.
 */
object SaveLocation {
    const val VIDEO_DIR = "Videos"
    const val AUDIO_DIR = "Audio"
    private const val KEY = "save_tree"
    private const val RW = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

    private fun prefs(context: Context) = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** The picked folder, or null for the default (also null if the permission was revoked). */
    fun tree(context: Context): Uri? {
        val uri = prefs(context).getString(KEY, null)?.let(Uri::parse) ?: return null
        val granted = context.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission }
        return if (granted) uri else null
    }

    fun set(context: Context, tree: Uri) {
        clear(context)
        context.contentResolver.takePersistableUriPermission(tree, RW)
        prefs(context).edit().putString(KEY, tree.toString()).apply()
    }

    fun clear(context: Context) {
        prefs(context).getString(KEY, null)?.let { old ->
            runCatching { context.contentResolver.releasePersistableUriPermission(Uri.parse(old), RW) }
        }
        prefs(context).edit().remove(KEY).apply()
    }

    /** Human-readable folder, e.g. "Download/Wasla" for "primary:Download/Wasla". */
    fun label(context: Context): String {
        val tree = tree(context) ?: return "الافتراضي: Movies/Wasla للفيديو و Music/Wasla للصوت (كل مغنٍ بمجلد)"
        val path = DocumentsContract.getTreeDocumentId(tree).substringAfter(':').ifEmpty { "الذاكرة الرئيسية" }
        return "$path  (الفيديو في $VIDEO_DIR والصوت في $AUDIO_DIR، كل مغنٍ بمجلد)"
    }

    /** Copies [file] into the picked folder's Videos/Audio subfolder; returns the new document URI. */
    fun saveToTree(context: Context, tree: Uri, file: File, name: String, mime: String, audio: Boolean, subDir: String? = null): Uri {
        val root = DocumentFile.fromTreeUri(context, tree) ?: error("تعذّر فتح مجلد الحفظ")
        var dir = folder(root, if (audio) AUDIO_DIR else VIDEO_DIR)
        if (subDir != null) dir = folder(dir, subDir)
        val doc = dir.createFile(mime, name) ?: error("تعذّر إنشاء الملف في مجلد الحفظ")
        try {
            (context.contentResolver.openOutputStream(doc.uri) ?: error("تعذّر الكتابة في مجلد الحفظ")).use { out ->
                file.inputStream().use { it.copyTo(out) }
            }
        } catch (e: Exception) {
            doc.delete()
            throw e
        }
        return doc.uri
    }

    private fun folder(parent: DocumentFile, name: String): DocumentFile =
        parent.findFile(name)?.takeIf { it.isDirectory } ?: parent.createDirectory(name)
            ?: error("تعذّر إنشاء المجلد $name")
}
