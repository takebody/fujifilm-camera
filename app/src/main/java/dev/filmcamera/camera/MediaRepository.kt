package dev.filmcamera.camera

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.ExifInterface
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.util.Size
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 이 앱이 저장한 사진만 다룬다. 앱이 직접 만든 미디어는 READ_MEDIA_IMAGES 권한 없이 조회할 수 있다.
 */
class MediaRepository(context: Context) {

    private val resolver: ContentResolver = context.contentResolver
    private val cacheDir: File = context.cacheDir

    /**
     * 필름 처리된 비트맵을 JPEG(품질 95)로 DCIM/FilmCamera에 저장한다.
     * 원본 촬영 EXIF(노출, ISO, 초점거리 등)를 옮기고, 사용한 필름 이름을 UserComment에 남긴다.
     */
    suspend fun saveJpeg(bitmap: Bitmap, sourceExif: Map<String, String>, filmLabel: String): Uri =
        withContext(Dispatchers.IO) {
            val now = Date()
            val name = "FC_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(now)
            val temp = File(cacheDir, "$name.jpg")
            try {
                temp.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it) }

                ExifInterface(temp.absolutePath).apply {
                    sourceExif.forEach { (tag, value) -> setAttribute(tag, value) }
                    // 픽셀을 이미 회전했으므로 방향은 기본값
                    setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
                    setAttribute(ExifInterface.TAG_PIXEL_X_DIMENSION, bitmap.width.toString())
                    setAttribute(ExifInterface.TAG_PIXEL_Y_DIMENSION, bitmap.height.toString())
                    setAttribute(ExifInterface.TAG_SOFTWARE, "fujifilm-camera")
                    setAttribute(ExifInterface.TAG_USER_COMMENT, "Film: $filmLabel")
                    saveAttributes()
                }

                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, RELATIVE_PATH)
                    put(MediaStore.Images.Media.DATE_TAKEN, now.time)
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: error("MediaStore에 항목을 만들 수 없습니다")
                try {
                    resolver.openOutputStream(uri)?.use { out -> temp.inputStream().use { it.copyTo(out) } }
                        ?: error("저장 스트림을 열 수 없습니다")
                    resolver.update(
                        uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null,
                    )
                } catch (e: Exception) {
                    resolver.delete(uri, null, null)
                    throw e
                }
                uri
            } finally {
                temp.delete()
            }
        }

    suspend fun latestPhoto(): Uri? = withContext(Dispatchers.IO) {
        val args = Bundle().apply {
            putString(
                ContentResolver.QUERY_ARG_SQL_SELECTION,
                "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?",
            )
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf("$RELATIVE_PATH%"))
            putStringArray(
                ContentResolver.QUERY_ARG_SORT_COLUMNS,
                arrayOf(MediaStore.Images.Media.DATE_ADDED),
            )
            putInt(
                ContentResolver.QUERY_ARG_SORT_DIRECTION,
                ContentResolver.QUERY_SORT_DIRECTION_DESCENDING,
            )
            putInt(ContentResolver.QUERY_ARG_LIMIT, 1)
        }
        resolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Images.Media._ID),
            args,
            null,
        )?.use { c ->
            if (c.moveToFirst()) {
                ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, c.getLong(0))
            } else {
                null
            }
        }
    }

    suspend fun thumbnail(uri: Uri): Bitmap? = withContext(Dispatchers.IO) {
        runCatching { resolver.loadThumbnail(uri, Size(256, 256), null) }.getOrNull()
    }

    companion object {
        const val RELATIVE_PATH = "DCIM/FilmCamera/"
    }
}
