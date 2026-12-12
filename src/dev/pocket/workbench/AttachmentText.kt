package dev.pocket.workbench

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.pdf.PdfRenderer
import android.os.Build
import android.os.ParcelFileDescriptor
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Called on a worker thread. Only one decoded page is held while reading a PDF. */
internal object AttachmentText {
    private const val MAX_PAGES = 25
    private const val MAX_CHARS = 128_000

    private fun scale(width: Int, height: Int): Double {
        require(width > 0 && height > 0) { "This page has no readable dimensions." }
        return minOf(4096.0 / maxOf(width, height), sqrt(3_000_000.0 / width / height))
    }

    suspend fun read(file: File, pdf: Boolean): String {
        require(file.length() <= ChatAttachments.MAX_FILE_BYTES) { "The file exceeds 20 MiB." }
        val recognizer = lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }
        fun recognize(bitmap: Bitmap): String = try {
            Tasks.await(recognizer.value.process(InputImage.fromBitmap(bitmap, 0))).text
        } finally {
            bitmap.recycle()
        }
        val result = StringBuilder()
        fun append(text: String) {
            require(result.length + text.length <= MAX_CHARS) { "Too much text. Split the document into smaller files." }
            result.append(text)
        }
        try {
            if (!pdf) {
                val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val size = info.size
                    val ratio = scale(size.width, size.height)
                    if (ratio < 1) decoder.setTargetSize((size.width * ratio).roundToInt().coerceAtLeast(1),
                        (size.height * ratio).roundToInt().coerceAtLeast(1))
                }
                append(recognize(bitmap))
            } else {
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                    PdfRenderer(fd).use { document ->
                        require(document.pageCount <= MAX_PAGES) { "Split this PDF into files of at most $MAX_PAGES pages." }
                        for (index in 0 until document.pageCount) {
                            currentCoroutineContext().ensureActive()
                            document.openPage(index).use { page ->
                                val embedded = if (Build.VERSION.SDK_INT >= 35) page.textContents.joinToString("\n") { it.text } else ""
                                val text = embedded.ifBlank {
                                    val ratio = minOf(3.0, scale(page.width, page.height))
                                    val bitmap = Bitmap.createBitmap((page.width * ratio).roundToInt().coerceAtLeast(1),
                                        (page.height * ratio).roundToInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                                    bitmap.eraseColor(Color.WHITE)
                                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                    recognize(bitmap)
                                }
                                if (index > 0) append("\n\n")
                                append(text.trim())
                            }
                        }
                    }
                }
            }
            require(result.isNotBlank()) { "No readable text found. Try a clearer image or paste the text." }
            return result.toString()
        } finally {
            if (recognizer.isInitialized()) recognizer.value.close()
        }
    }
}
