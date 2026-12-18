package com.xmeye.client.domain

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The real [CaptureSaver]: the capture lands in the user's own gallery through the media store, not
 * in a directory we manage — so it survives the app and is visible to whatever they open pictures
 * and videos with.
 *
 * It is an insert-plus-stream, deliberately not a `File` write to a storage path: the bytes go into
 * the store through [MediaStore], which owns the file from the first byte. `RELATIVE_PATH` asks for
 * the kind's subdirectory ([CaptureKind.directory] — `Pictures/Xmeye`, `Movies/Xmeye`) and
 * `IS_PENDING` keeps the half-written entry out of the gallery until the bytes are in — both are API
 * 29+, and both are gated on it rather than assumed: on 26–28 the entry is inserted the same way,
 * just without the subdirectory and without the pending flag. That is also the only range where the
 * insert needs a permission — `WRITE_EXTERNAL_STORAGE`, declared in the manifest with
 * `maxSdkVersion="28"` and *dangerous* there, so it has to be granted at runtime; on 29+ the app
 * contributes its own files with no permission at all. No path of ours ever reaches a storage
 * volume.
 *
 * Never constructed in unit tests: the JVM's stubbed android.jar has no media provider behind it, so
 * this class is compile-checked only, and the capture logic it serves is tested through [Captures]
 * with a fake saver.
 */
class MediaStoreCaptureSaver(
    private val resolver: ContentResolver,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : CaptureSaver {

    override suspend fun save(kind: CaptureKind, bytes: ByteArray): String = withContext(ioDispatcher) {
        val pending = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName(kind))
            put(MediaStore.MediaColumns.MIME_TYPE, kind.mime)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, kind.directory)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }
        val uri = resolver.insert(collectionOf(kind), pending) ?: throw IOException(
            "the media store refused the ${kind.title.lowercase()} insert",
        )
        resolver.openOutputStream(uri)?.use { it.write(bytes) }
            ?: throw IOException("the media store opened no stream for the ${kind.title.lowercase()}")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        }
        uri.toString()
    }

    /** The gallery section the kind belongs in: pictures for snapshots, movies for clips. */
    private fun collectionOf(kind: CaptureKind): Uri = when (kind) {
        CaptureKind.SNAPSHOT -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        CaptureKind.CLIP -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
    }

    /**
     * `Snapshot-20261218-143022.jpg`. Two captures in the same second share a name and the store
     * numbers the second one — the sequence counter lives in [Captures], not here, because a name is
     * the saver's own convention.
     */
    private fun displayName(kind: CaptureKind): String =
        "${kind.title}-${STAMP.format(LocalDateTime.now())}.${kind.extension}"

    /** The constructor a composition root calls: the application context's resolver is enough. */
    companion object {
        fun from(context: Context, ioDispatcher: CoroutineDispatcher = Dispatchers.IO): MediaStoreCaptureSaver =
            MediaStoreCaptureSaver(context.contentResolver, ioDispatcher)

        private val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
    }
}
