package com.example.chat.core.utils

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

object CloudinaryUploader {
    private const val MAX_IMAGE_DIMENSION = 800
    private const val MAX_IMAGE_BYTES = 150 * 1024
    private const val TAG = "CloudinaryUploader"

    suspend fun uploadToCloudinary(
        context: Context,
        imageUri: Uri,
        cloudName: String,
        uploadPreset: String,
        onProgress: ((Int) -> Unit)? = null
    ): String? = withContext(Dispatchers.IO) {
        var compressedImage: File? = null
        var connection: HttpURLConnection? = null
        try {
            val resolver = context.contentResolver
            val originalMimeType = resolver.getType(imageUri) ?: when {
                imageUri.toString().endsWith(".m4a", true) -> "audio/mp4"
                imageUri.toString().endsWith(".3gp", true) -> "audio/3gpp"
                imageUri.toString().endsWith(".ogg", true) -> "audio/ogg"
                imageUri.toString().endsWith(".mp3", true) -> "audio/mpeg"
                imageUri.toString().endsWith(".mp4", true) -> "video/mp4"
                imageUri.toString().endsWith(".jpg", true) ||
                    imageUri.toString().endsWith(".png", true) -> "image/jpeg"
                else -> "application/octet-stream"
            }
            val uploadUri = if (originalMimeType.startsWith("image/")) {
                compressedImage = compressImage(context, imageUri)
                Uri.fromFile(compressedImage)
            } else {
                imageUri
            }
            val mimeType = if (compressedImage != null) "image/webp" else originalMimeType
            val extension = when {
                mimeType == "image/webp" -> "webp"
                mimeType.startsWith("image/") -> "jpg"
                mimeType.startsWith("video/") -> "mp4"
                mimeType == "audio/ogg" -> "ogg"
                mimeType.startsWith("audio/") -> "m4a"
                else -> "bin"
            }
            val fileName = "upload_${System.currentTimeMillis()}.$extension"
            val totalBytes = resolver.openAssetFileDescriptor(uploadUri, "r")?.use { it.length }
                ?.takeIf { it > 0L } ?: -1L
            val boundary = "Boundary-${System.currentTimeMillis()}"

            connection = URL("https://api.cloudinary.com/v1_1/$cloudName/auto/upload")
                .openConnection() as HttpURLConnection
            connection.requestMethod = "POST"
            connection.connectTimeout = 30_000
            connection.readTimeout = 90_000
            connection.doOutput = true
            connection.setChunkedStreamingMode(64 * 1024)
            connection.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")

            connection.outputStream.use { output ->
                output.write("--$boundary\r\n".toByteArray(Charsets.UTF_8))
                output.write("Content-Disposition: form-data; name=\"upload_preset\"\r\n\r\n".toByteArray(Charsets.UTF_8))
                output.write("$uploadPreset\r\n".toByteArray(Charsets.UTF_8))
                output.write("--$boundary\r\n".toByteArray(Charsets.UTF_8))
                output.write("Content-Disposition: form-data; name=\"file\"; filename=\"$fileName\"\r\n".toByteArray(Charsets.UTF_8))
                output.write("Content-Type: $mimeType\r\n\r\n".toByteArray(Charsets.UTF_8))

                resolver.openInputStream(uploadUri)?.use { input ->
                    val buffer = ByteArray(16 * 1024)
                    var totalWritten = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        totalWritten += read
                        if (totalBytes > 0 && onProgress != null) {
                            onProgress(((totalWritten * 100) / totalBytes).toInt().coerceIn(0, 100))
                        }
                    }
                } ?: throw IOException("Unable to read selected media")

                output.write("\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8))
            }

            if (connection.responseCode == HttpURLConnection.HTTP_OK) {
                connection.inputStream.bufferedReader().use { response ->
                    val urlRegex = """"secure_url"\s*:\s*"([^"]+)"""".toRegex()
                    urlRegex.find(response.readText())
                        ?.groupValues
                        ?.get(1)
                        ?.replace("\\/", "/")
                }
            } else {
                val errorBody = connection.errorStream?.bufferedReader()?.use { it.readText() }
                Log.e(TAG, "Cloudinary upload failed (${connection.responseCode}): $errorBody")
                null
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.e(TAG, "Cloudinary upload failed", error)
            null
        } finally {
            connection?.disconnect()
            compressedImage?.let { file ->
                if (file.exists() && !file.delete()) {
                    Log.w(TAG, "Unable to remove temporary compressed image: ${file.name}")
                }
            }
        }
    }

    private fun compressImage(context: Context, uri: Uri): File {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val boundsStream = resolver.openInputStream(uri)
            ?: throw IOException("Unable to read selected image")
        boundsStream.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw IOException("Selected image has invalid dimensions")
        }

        var sampleSize = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sampleSize * 2) >= MAX_IMAGE_DIMENSION) {
            sampleSize *= 2
        }
        val decodeOptions = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        var bitmap = resolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, decodeOptions)
        } ?: throw IOException("Unable to decode selected image")

        try {
            if (maxOf(bitmap.width, bitmap.height) > MAX_IMAGE_DIMENSION) {
                val scale = MAX_IMAGE_DIMENSION.toFloat() / maxOf(bitmap.width, bitmap.height)
                val resized = Bitmap.createScaledBitmap(
                    bitmap,
                    (bitmap.width * scale).toInt().coerceAtLeast(1),
                    (bitmap.height * scale).toInt().coerceAtLeast(1),
                    true
                )
                if (resized !== bitmap) bitmap.recycle()
                bitmap = resized
            }

            val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                @Suppress("DEPRECATION")
                Bitmap.CompressFormat.WEBP
            }
            while (true) {
                for (quality in intArrayOf(85, 75, 65, 55, 45, 35)) {
                    val encoded = ByteArrayOutputStream()
                    bitmap.compress(format, quality, encoded)
                    if (encoded.size() <= MAX_IMAGE_BYTES) {
                        val file = File.createTempFile("talky_image_", ".webp", context.cacheDir)
                        try {
                            file.writeBytes(encoded.toByteArray())
                            return file
                        } catch (error: Exception) {
                            file.delete()
                            throw error
                        }
                    }
                }

                if (bitmap.width <= 200 || bitmap.height <= 200) {
                    throw IOException("Unable to compress image below 150 KB")
                }
                val smaller = Bitmap.createScaledBitmap(
                    bitmap,
                    (bitmap.width * 0.8f).toInt().coerceAtLeast(1),
                    (bitmap.height * 0.8f).toInt().coerceAtLeast(1),
                    true
                )
                bitmap.recycle()
                bitmap = smaller
            }
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }
}
