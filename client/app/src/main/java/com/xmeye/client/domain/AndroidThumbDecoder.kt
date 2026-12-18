package com.xmeye.client.domain

import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap

/**
 * The production decode step behind [ThumbCache]'s injected decoder: the device's JPEG bytes in, a
 * drawable image out — null when the bytes are not an image, which the cache treats as a refusal.
 *
 * Kept in its own file on purpose: the JVM unit tests inject a byte-carrying fake decoder and so
 * never load android.graphics through [ThumbCache]'s default argument, which does not exist there.
 */
internal fun decodeJpeg(bytes: ByteArray): ImageBitmap? =
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
