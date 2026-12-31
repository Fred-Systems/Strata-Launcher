package com.supernova.launcher.features.media

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfDocument
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

// The on-device conversion engine behind the chat's converter card:
// attached videos, audio and images are converted here, on the phone —
// extracts, quality changes and trims through Media3's Transformer
// (hardware encoding), image formats and PDFs through the native bitmap
// and PDF APIs. Nothing leaves the device. Results land in the public
// Music / Movies / Pictures / Download folders through MediaStore, the
// way the APK download does, so they are findable afterwards.
@Suppress("TooManyFunctions", "MagicNumber")
object MediaConverter {

    private const val PROGRESS_POLL_MS = 250L
    private const val MAX_IMAGE_PX = 4096
    private const val PDF_PAGE_W = 1240
    private const val PDF_PAGE_H = 1754
    private const val CONVERT_DIR = "converted"
    private const val SOURCE_DIR = "converter-src"

    data class Request(
        val parsed: ConverterIntent.Parsed,
        val source: File,
        val sourceName: String,
        val sourceMime: String
    )

    data class Outcome(
        val fileName: String,
        val mime: String,
        val savedTo: String,
        val sizeBytes: Long,
        val mediaUri: String,
        val cacheFile: File
    )

    // Where picked attachments are staged for conversion (in the app's
    // cache, so the grant on the picked URI is never needed again).
    fun sourceDir(context: Context): File = File(context.cacheDir, SOURCE_DIR).apply { mkdirs() }

    suspend fun convert(
        context: Context,
        request: Request,
        onProgress: (Int) -> Unit
    ): Outcome = withContext(Dispatchers.IO) {
        val base = baseName(request.sourceName)
        when (request.parsed.op) {
            ConverterIntent.Op.EXTRACT_AUDIO -> transform(
                context, request, outputName = "${base}_audio.m4a",
                dir = Environment.DIRECTORY_MUSIC, mime = "audio/mp4",
                removeVideo = true, targetHeight = 0, startMs = -1, endMs = -1, onProgress
            )
            ConverterIntent.Op.CHANGE_QUALITY -> transform(
                context, request, outputName = "${base}_${request.parsed.targetHeight}p.mp4",
                dir = Environment.DIRECTORY_MOVIES, mime = "video/mp4",
                removeVideo = false, targetHeight = request.parsed.targetHeight,
                startMs = -1, endMs = -1, onProgress
            )
            ConverterIntent.Op.TRIM -> trim(context, request, base, onProgress)
            ConverterIntent.Op.CONVERT_IMAGE -> convertImage(context, request, base, onProgress)
            ConverterIntent.Op.TO_PDF -> imagesToPdf(context, request, base, onProgress)
        }
    }

    // A trim keeps the file's kind: video stays a movie, audio (or a
    // trim that also strips the picture) becomes a Music m4a. A "last N
    // seconds" trim is resolved against the file's real duration.
    private suspend fun trim(
        context: Context,
        request: Request,
        base: String,
        onProgress: (Int) -> Unit
    ): Outcome {
        var startMs = request.parsed.startMs
        val endMs = request.parsed.endMs
        if (request.parsed.tailSeconds > 0) {
            val duration = probeDurationMs(request.source)
            if (duration > 0) {
                startMs = (duration - request.parsed.tailSeconds * 1000L).coerceAtLeast(0L)
            }
        }
        val audioOnly = request.parsed.removeVideo || request.sourceMime.startsWith("audio/")
        return if (audioOnly) {
            transform(
                context, request, outputName = "${base}_trim.m4a",
                dir = Environment.DIRECTORY_MUSIC, mime = "audio/mp4",
                removeVideo = request.sourceMime.startsWith("video/"),
                targetHeight = 0, startMs = startMs, endMs = endMs, onProgress
            )
        } else {
            transform(
                context, request, outputName = "${base}_trim.mp4",
                dir = Environment.DIRECTORY_MOVIES, mime = "video/mp4",
                removeVideo = false, targetHeight = 0,
                startMs = startMs, endMs = endMs, onProgress
            )
        }
    }

    // One Media3 Transformer run: the edited item (video stripped,
    // clipped and/or scaled as asked) encoded to a cache file, progress
    // polled for the card's bar, then published to its public folder.
    @Suppress(
        "CyclomaticComplexMethod", "LongParameterList", "TooGenericExceptionCaught", "LongMethod"
    )
    private suspend fun transform(
        context: Context,
        request: Request,
        outputName: String,
        dir: String,
        mime: String,
        removeVideo: Boolean,
        targetHeight: Int,
        startMs: Long,
        endMs: Long,
        onProgress: (Int) -> Unit
    ): Outcome {
        val outDir = File(context.cacheDir, CONVERT_DIR).apply { mkdirs() }
        val outFile = File(outDir, outputName)
        if (outFile.exists()) outFile.delete()
        val mediaItem = MediaItem.Builder()
            .setUri(Uri.fromFile(request.source))
            .apply {
                if (startMs >= 0 || endMs >= 0) {
                    val clip = MediaItem.ClippingConfiguration.Builder()
                    if (startMs >= 0) clip.setStartPositionMs(startMs)
                    if (endMs >= 0) clip.setEndPositionMs(endMs)
                    setClippingConfiguration(clip.build())
                }
            }
            .build()
        val edited = EditedMediaItem.Builder(mediaItem)
            .apply {
                if (removeVideo) setRemoveVideo(true)
                if (targetHeight > 0) {
                    setEffects(Effects(emptyList(), listOf(Presentation.createForHeight(targetHeight))))
                }
            }
            .build()
        onProgress(0)
        // A Transformer is confined to the thread (looper) it was built
        // on: building it here and polling it from a coroutine thread is
        // exactly the "accessed on the wrong thread" failure. So the
        // whole run — build, start, progress polls, cancel — lives on
        // one dedicated thread's handler.
        val thread = android.os.HandlerThread("media-convert").apply { start() }
        val handler = android.os.Handler(thread.looper)
        suspendCancellableCoroutine<Unit> { cont ->
            // The thread is quit by whichever ending the run reaches
            // (completed / error / start refused / cancelled) — never
            // eagerly, which could strand the encoding mid-flight.
            cont.invokeOnCancellation { thread.quitSafely() }
            handler.post {
                // Everything on this thread is guarded: an uncaught
                // throw here (build/start refusing on this ROM) killed
                // the whole app instead of failing the conversion card.
                try {
                    val transformer = Transformer.Builder(context)
                        .setLooper(thread.looper)
                        .apply {
                            if (removeVideo) setAudioMimeType(MimeTypes.AUDIO_AAC)
                            addListener(object : Transformer.Listener {
                                override fun onCompleted(composition: Composition, result: ExportResult) {
                                    if (cont.isActive) cont.resume(Unit)
                                    thread.quitSafely()
                                }

                                override fun onError(
                                    composition: Composition,
                                    result: ExportResult,
                                    exception: ExportException
                                ) {
                                    if (cont.isActive) {
                                        cont.resumeWithException(
                                            IllegalStateException("Conversion failed: ${exception.message}")
                                        )
                                    }
                                    thread.quitSafely()
                                }
                            })
                        }
                        .build()
                    val holder = ProgressHolder()
                    val poll = object : Runnable {
                        override fun run() {
                            if (!cont.isActive) return
                            runCatching {
                                if (transformer.getProgress(holder) ==
                                    Transformer.PROGRESS_STATE_AVAILABLE
                                ) {
                                    onProgress(holder.progress.coerceIn(0, 100))
                                }
                            }
                            handler.postDelayed(this, PROGRESS_POLL_MS)
                        }
                    }
                    handler.postDelayed(poll, PROGRESS_POLL_MS)
                    cont.invokeOnCancellation {
                        handler.post { runCatching { transformer.cancel() } }
                    }
                    transformer.start(edited, outFile.absolutePath)
                } catch (e: RuntimeException) {
                    com.supernova.launcher.Diagnostics.caught("converter start", e)
                    if (cont.isActive) {
                        cont.resumeWithException(
                            IllegalStateException("Conversion failed: ${e.message}")
                        )
                    }
                    thread.quitSafely()
                }
            }
        }
        onProgress(100)
        if (!outFile.exists() || outFile.length() == 0L) {
            error("The conversion produced no file on this phone.")
        }
        val uri = saveToPublic(context, outFile, dir, mime)
            ?: error("Converted, but saving it to $dir failed.")
        return Outcome(outputName, mime, "$dir/$outputName", outFile.length(), uri.toString(), outFile)
    }

    // JPEG / PNG / WebP through Bitmap.compress, at the quality asked.
    private fun convertImage(
        context: Context,
        request: Request,
        base: String,
        onProgress: (Int) -> Unit
    ): Outcome {
        onProgress(15)
        val bitmap = decodeSampled(request.source)
            ?: error("That picture could not be read.")
        val format = request.parsed.targetFormat
        val compressFormat = when (format) {
            "png" -> Bitmap.CompressFormat.PNG
            "webp" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                @Suppress("DEPRECATION") Bitmap.CompressFormat.WEBP
            }
            else -> Bitmap.CompressFormat.JPEG
        }
        val ext = if (format == "jpg") "jpg" else format
        val mime = "image/$ext"
        val outDir = File(context.cacheDir, CONVERT_DIR).apply { mkdirs() }
        val outFile = File(outDir, "$base.$ext")
        if (outFile.exists()) outFile.delete()
        val ok = outFile.outputStream().use { bitmap.compress(compressFormat, request.parsed.quality, it) }
        bitmap.recycle()
        onProgress(80)
        if (!ok || outFile.length() == 0L) {
            error("That picture could not be converted on this phone.")
        }
        val uri = saveToPublic(context, outFile, Environment.DIRECTORY_PICTURES, mime)
            ?: error("Converted, but saving it to Pictures failed.")
        onProgress(100)
        return Outcome(
            outFile.name, mime, "${Environment.DIRECTORY_PICTURES}/${outFile.name}",
            outFile.length(), uri.toString(), outFile
        )
    }

    // One attached picture into a one-page PDF in Downloads.
    private fun imagesToPdf(
        context: Context,
        request: Request,
        base: String,
        onProgress: (Int) -> Unit
    ): Outcome {
        onProgress(15)
        val bitmap = decodeSampled(request.source)
            ?: error("That picture could not be read.")
        val scale = minOf(
            PDF_PAGE_W.toFloat() / bitmap.width,
            PDF_PAGE_H.toFloat() / bitmap.height,
            1f
        )
        val pageW = (bitmap.width * scale).toInt().coerceAtLeast(1)
        val pageH = (bitmap.height * scale).toInt().coerceAtLeast(1)
        val document = PdfDocument()
        val page = document.startPage(
            PdfDocument.PageInfo.Builder(PDF_PAGE_W, PDF_PAGE_H, 1).create()
        )
        val canvas = page.canvas
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(
            bitmap, null,
            android.graphics.RectF(
                ((PDF_PAGE_W - pageW) / 2).toFloat(), ((PDF_PAGE_H - pageH) / 2).toFloat(),
                ((PDF_PAGE_W + pageW) / 2).toFloat(), ((PDF_PAGE_H + pageH) / 2).toFloat()
            ),
            null
        )
        document.finishPage(page)
        bitmap.recycle()
        onProgress(80)
        val outDir = File(context.cacheDir, CONVERT_DIR).apply { mkdirs() }
        val outFile = File(outDir, "$base.pdf")
        if (outFile.exists()) outFile.delete()
        try {
            outFile.outputStream().use { document.writeTo(it) }
        } finally {
            document.close()
        }
        if (outFile.length() == 0L) {
            error("That PDF could not be made on this phone.")
        }
        val uri = saveToPublic(context, outFile, Environment.DIRECTORY_DOWNLOADS, "application/pdf")
            ?: error("Made, but saving it to Download failed.")
        onProgress(100)
        return Outcome(
            outFile.name, "application/pdf",
            "${Environment.DIRECTORY_DOWNLOADS}/${outFile.name}",
            outFile.length(), uri.toString(), outFile
        )
    }

    // Publishes a converted file into a public folder through MediaStore
    // (pending until the copy is whole, on Android 10+). Null when the
    // store refused it.
    @Suppress("ReturnCount")
    private fun saveToPublic(context: Context, file: File, dir: String, mime: String): Uri? {
        val collection = when (dir) {
            Environment.DIRECTORY_MUSIC -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            Environment.DIRECTORY_MOVIES -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            Environment.DIRECTORY_PICTURES -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            else -> MediaStore.Files.getContentUri("external")
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, "$dir/")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }
        val uri = runCatching { context.contentResolver.insert(collection, values) }.getOrNull()
            ?: return null
        val copied = runCatching {
            context.contentResolver.openOutputStream(uri)?.use { out ->
                file.inputStream().use { it.copyTo(out) }
            } ?: return null
            true
        }.getOrDefault(false)
        if (!copied) return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            runCatching { context.contentResolver.update(uri, done, null, null) }
        }
        return uri
    }

    private fun decodeSampled(file: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > MAX_IMAGE_PX || bounds.outHeight / sample > MAX_IMAGE_PX) {
            sample *= 2
        }
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeFile(file.absolutePath, options)
    }

    @Suppress("TooGenericExceptionCaught")
    private fun probeDurationMs(file: File): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: -1L
        } catch (e: RuntimeException) {
            com.supernova.launcher.Diagnostics.caught("converter duration", e)
            -1L
        } finally {
            runCatching { retriever.release() }
        }
    }

    // A display name safe to build a file name from ("My Clip (1).MP4" →
    // "My Clip 1"), falling back when nothing usable remains.
    private fun baseName(name: String): String {
        val stripped = name.substringBeforeLast('.', "")
            .replace(Regex("[^A-Za-z0-9 _-]"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        return stripped.ifBlank { "converted" }
    }
}
