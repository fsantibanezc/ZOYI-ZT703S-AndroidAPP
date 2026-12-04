package app.scopelink.ui

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Saves captures where other apps find them; needs no permission. */
object Captures {
  /** Returns where the file went, for the message on screen. */
  fun save(context: Context, csv: Boolean, write: (OutputStream) -> Unit): String {
    val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss-SSS", Locale.US).format(Date())
    val name = "scope-$stamp" + if (csv) ".csv" else ".png"
    val root = if (csv) Environment.DIRECTORY_DOWNLOADS else Environment.DIRECTORY_PICTURES
    if (Build.VERSION.SDK_INT < 29) { // The shared folders need a permission there: the app's own does not.
      val file = File(context.getExternalFilesDir(root) ?: throw IOException("No shared storage"), name)
      file.outputStream().use(write)
      return file.path
    }
    val resolver = context.contentResolver
    val collection = if (csv) MediaStore.Downloads.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
    val values = ContentValues().apply {
      put(MediaStore.MediaColumns.DISPLAY_NAME, name)
      put(MediaStore.MediaColumns.MIME_TYPE, if (csv) "text/csv" else "image/png")
      put(MediaStore.MediaColumns.RELATIVE_PATH, "$root/ScopeLink")
      put(MediaStore.MediaColumns.IS_PENDING, 1)
    }
    val uri = resolver.insert(collection, values) ?: throw IOException("No shared storage")
    try {
      (resolver.openOutputStream(uri) ?: throw IOException("Could not create $name")).use(write)
      resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
    } catch (e: Exception) {
      resolver.delete(uri, null, null)
      throw e
    }
    return "$root/ScopeLink/$name"
  }
}
