package com.nefstudio.app

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.exifinterface.media.ExifInterface
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceContour
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class ResizePreset {
    ORIGINAL,
    LONG_4096,
    LONG_2560,
    LONG_1920,
    PERCENT_50
}

data class ConvertSettings(
    val quality: Int = 92,
    val resizePreset: ResizePreset = ResizePreset.ORIGINAL,
    val keepExif: Boolean = true,
    val stripGps: Boolean = false,
    val beautyLevel: Int = 0,
    val slimFace: Int = 0,
    val bigEyes: Int = 0,
    val chinReshape: Int = 0
)

data class ConvertResult(
    val outputName: String,
    val savedUri: Uri,
    val thumbnail: Bitmap?,
    val width: Int,
    val height: Int,
    val originalSize: Long,
    val outputSize: Long,
    val exifSummary: String,
    val exifPreserved: Boolean,
    val beautyLevel: Int = 0,
    val slimFace: Int = 0,
    val bigEyes: Int = 0,
    val chinReshape: Int = 0
)

object NefConverter {

    private val STANDARD_EXIF_TAGS = listOf(
        ExifInterface.TAG_MAKE,
        ExifInterface.TAG_MODEL,
        ExifInterface.TAG_LENS_MAKE,
        ExifInterface.TAG_LENS_MODEL,
        ExifInterface.TAG_LENS_SPECIFICATION,
        ExifInterface.TAG_FOCAL_LENGTH,
        ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
        ExifInterface.TAG_F_NUMBER,
        ExifInterface.TAG_APERTURE_VALUE,
        ExifInterface.TAG_EXPOSURE_TIME,
        ExifInterface.TAG_SHUTTER_SPEED_VALUE,
        ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
        ExifInterface.TAG_EXPOSURE_BIAS_VALUE,
        ExifInterface.TAG_EXPOSURE_MODE,
        ExifInterface.TAG_EXPOSURE_PROGRAM,
        ExifInterface.TAG_METERING_MODE,
        ExifInterface.TAG_WHITE_BALANCE,
        ExifInterface.TAG_FLASH,
        ExifInterface.TAG_COLOR_SPACE,
        ExifInterface.TAG_DATETIME_ORIGINAL,
        ExifInterface.TAG_DATETIME_DIGITIZED,
        ExifInterface.TAG_DATETIME,
        ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
        ExifInterface.TAG_SOFTWARE,
        ExifInterface.TAG_ARTIST,
        ExifInterface.TAG_COPYRIGHT,
        ExifInterface.TAG_BODY_SERIAL_NUMBER
    )

    private val GPS_EXIF_TAGS = listOf(
        ExifInterface.TAG_GPS_LATITUDE,
        ExifInterface.TAG_GPS_LATITUDE_REF,
        ExifInterface.TAG_GPS_LONGITUDE,
        ExifInterface.TAG_GPS_LONGITUDE_REF,
        ExifInterface.TAG_GPS_ALTITUDE,
        ExifInterface.TAG_GPS_ALTITUDE_REF,
        ExifInterface.TAG_GPS_TIMESTAMP,
        ExifInterface.TAG_GPS_DATESTAMP,
        ExifInterface.TAG_GPS_PROCESSING_METHOD
    )

    fun queryDisplayName(context: Context, uri: Uri): String {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) return c.getString(idx) ?: "photo.NEF"
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "photo.NEF"
    }

    fun convertUri(context: Context, sourceUri: Uri, settings: ConvertSettings): ConvertResult {
        val displayName = queryDisplayName(context, sourceUri)
        val stem = displayName.substringBeforeLast('.', displayName)
        val outputName = "$stem.jpg"

        val tempRaw = File(context.cacheDir, "raw_${System.nanoTime()}.nef")
        val tempJpg = File(context.cacheDir, "out_${System.nanoTime()}.jpg")

        try {
            // 1. Copy source URI to temporary file for reliable EXIF + RAW decoding
            context.contentResolver.openInputStream(sourceUri)?.use { input ->
                FileOutputStream(tempRaw).use { output ->
                    input.copyTo(output)
                }
            } ?: throw IllegalStateException("无法读取所选文件")

            val originalSize = tempRaw.length()

            // 2. Read EXIF from source NEF/NRW
            val sourceExif = runCatching { ExifInterface(tempRaw.absolutePath) }.getOrNull()
            val orientation = sourceExif?.getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            ) ?: ExifInterface.ORIENTATION_NORMAL

            // 3. Decode NEF/NRW using Android RAW decoder + embedded full-res JPEG fallback
            var bitmap = decodeNikonRaw(tempRaw)
                ?: throw IllegalArgumentException("无法解析该文件，请确认是有效的尼康 .NEF / .NRW 文件")

            // 4. Apply EXIF orientation so pixels are upright
            val rotated = applyOrientation(bitmap, orientation)
            if (rotated !== bitmap) {
                bitmap.recycle()
                bitmap = rotated
            }

            // 5. Resize if requested
            val resized = resizeBitmap(bitmap, settings.resizePreset)
            if (resized !== bitmap) {
                bitmap.recycle()
                bitmap = resized
            }

            // 6. Apply ML Kit face contour detection + mesh Liquify reshaping
            val slimFace = settings.slimFace.coerceIn(0, 100)
            val bigEyes = settings.bigEyes.coerceIn(0, 100)
            val chinReshape = settings.chinReshape.coerceIn(0, 100)
            if (slimFace > 0 || bigEyes > 0 || chinReshape > 0) {
                val reshaped = runCatching {
                    applyFaceReshape(bitmap, slimFace, bigEyes, chinReshape)
                }.getOrDefault(bitmap)
                if (reshaped !== bitmap) {
                    bitmap.recycle()
                    bitmap = reshaped
                }
            }

            // 7. Apply portrait beauty filter if enabled
            val beautyLevel = settings.beautyLevel.coerceIn(0, 100)
            if (beautyLevel > 0) {
                val beautified = applyBeautyFilter(bitmap, beautyLevel)
                if (beautified !== bitmap) {
                    bitmap.recycle()
                    bitmap = beautified
                }
            }

            val outW = bitmap.width
            val outH = bitmap.height

            // 8. Compress to JPEG
            FileOutputStream(tempJpg).use { fos ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, settings.quality.coerceIn(50, 100), fos)
            }

            // Create small thumbnail for UI list before recycling full bitmap
            val thumb = createThumbnail(bitmap)
            bitmap.recycle()

            // 9. Copy EXIF metadata into output JPEG
            var exifPreserved = false
            if (settings.keepExif && sourceExif != null) {
                exifPreserved = runCatching {
                    val dstExif = ExifInterface(tempJpg.absolutePath)
                    for (tag in STANDARD_EXIF_TAGS) {
                        val v = sourceExif.getAttribute(tag)
                        if (!v.isNullOrBlank()) {
                            dstExif.setAttribute(tag, v)
                        }
                    }
                    if (!settings.stripGps) {
                        for (tag in GPS_EXIF_TAGS) {
                            val v = sourceExif.getAttribute(tag)
                            if (!v.isNullOrBlank()) {
                                dstExif.setAttribute(tag, v)
                            }
                        }
                    }
                    dstExif.setAttribute(
                        ExifInterface.TAG_ORIENTATION,
                        ExifInterface.ORIENTATION_NORMAL.toString()
                    )
                    dstExif.setAttribute(ExifInterface.TAG_IMAGE_WIDTH, outW.toString())
                    dstExif.setAttribute(ExifInterface.TAG_IMAGE_LENGTH, outH.toString())
                    dstExif.saveAttributes()
                    true
                }.getOrDefault(false)
            }

            val outputSize = tempJpg.length()
            val savedUri = saveJpegToGallery(context, tempJpg, outputName)
            val summary = buildExifSummary(sourceExif)

            return ConvertResult(
                outputName = outputName,
                savedUri = savedUri,
                thumbnail = thumb,
                width = outW,
                height = outH,
                originalSize = originalSize,
                outputSize = outputSize,
                exifSummary = summary,
                exifPreserved = exifPreserved,
                beautyLevel = beautyLevel,
                slimFace = slimFace,
                bigEyes = bigEyes,
                chinReshape = chinReshape
            )
        } finally {
            tempRaw.delete()
            tempJpg.delete()
        }
    }

    /**
     * Detects faces & facial contours via on-device ML Kit and applies smooth
     * hardware-accelerated Canvas.drawBitmapMesh Liquify warps (slim face, big eyes, V-line chin).
     */
    private fun applyFaceReshape(
        src: Bitmap,
        slimFace: Int,
        bigEyes: Int,
        chinReshape: Int
    ): Bitmap {
        val slim = slimFace / 100f
        val eyesAmt = bigEyes / 100f
        val chin = chinReshape / 100f
        if (slim <= 0f && eyesAmt <= 0f && chin <= 0f) return src

        val w = src.width
        val h = src.height

        // Run ML Kit on a fast downscaled image (max 1024px long edge)
        val detScale = min(1f, 1024f / max(w, h).toFloat())
        val detBitmap = if (detScale < 0.99f) {
            Bitmap.createScaledBitmap(
                src,
                max(1, (w * detScale).roundToInt()),
                max(1, (h * detScale).roundToInt()),
                true
            )
        } else {
            src
        }

        val options = FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
            .setContourMode(FaceDetectorOptions.CONTOUR_MODE_ALL)
            .setMinFaceSize(0.08f)
            .build()
        val detector = FaceDetection.getClient(options)

        val faces: List<Face> = try {
            Tasks.await(detector.process(InputImage.fromBitmap(detBitmap, 0)))
        } finally {
            detector.close()
            if (detBitmap !== src) detBitmap.recycle()
        }

        if (faces.isEmpty()) return src

        val invScale = 1f / detScale
        val meshCols = 72
        val meshRows = 72
        val verts = FloatArray((meshCols + 1) * (meshRows + 1) * 2)

        var idx = 0
        for (r in 0..meshRows) {
            val y = h.toFloat() * r / meshRows
            for (c in 0..meshCols) {
                val x = w.toFloat() * c / meshCols
                verts[idx++] = x
                verts[idx++] = y
            }
        }

        for (face in faces) {
            val box = face.boundingBox
            val fx = box.left * invScale
            val fy = box.top * invScale
            val fw = box.width() * invScale
            val fh = box.height() * invScale
            val centerX = fx + fw * 0.5f

            val faceContour = face.getContour(FaceContour.FACE)?.points

            // 1. Slim Face: pull cheek/jaw contours gently inward toward face center
            if (slim > 0f) {
                val shift = fw * 0.085f * slim
                if (faceContour != null && faceContour.size >= 30) {
                    // Right cheek/jaw (indices 9, 13) and left cheek/jaw (indices 27, 23)
                    val rightUpper = faceContour[9]
                    val rightLower = faceContour[13]
                    val leftUpper = faceContour[27]
                    val leftLower = faceContour[23]

                    applyMeshTranslation(verts, rightUpper.x * invScale, rightUpper.y * invScale, rightUpper.x * invScale - shift, rightUpper.y * invScale - shift * 0.15f, fw * 0.34f)
                    applyMeshTranslation(verts, leftUpper.x * invScale, leftUpper.y * invScale, leftUpper.x * invScale + shift, leftUpper.y * invScale - shift * 0.15f, fw * 0.34f)
                    applyMeshTranslation(verts, rightLower.x * invScale, rightLower.y * invScale, rightLower.x * invScale - shift * 0.95f, rightLower.y * invScale - shift * 0.2f, fw * 0.30f)
                    applyMeshTranslation(verts, leftLower.x * invScale, leftLower.y * invScale, leftLower.x * invScale + shift * 0.95f, leftLower.y * invScale - shift * 0.2f, fw * 0.30f)
                } else {
                    applyMeshTranslation(verts, fx + fw * 0.10f, fy + fh * 0.62f, fx + fw * 0.10f + shift, fy + fh * 0.60f, fw * 0.34f)
                    applyMeshTranslation(verts, fx + fw * 0.90f, fy + fh * 0.62f, fx + fw * 0.90f - shift, fy + fh * 0.60f, fw * 0.34f)
                    applyMeshTranslation(verts, fx + fw * 0.18f, fy + fh * 0.80f, fx + fw * 0.18f + shift * 0.95f, fy + fh * 0.78f, fw * 0.30f)
                    applyMeshTranslation(verts, fx + fw * 0.82f, fy + fh * 0.80f, fx + fw * 0.82f - shift * 0.95f, fy + fh * 0.78f, fw * 0.30f)
                }
            }

            // 2. V-Line Chin: gently taper lower chin & lift chin apex slightly
            if (chin > 0f) {
                val chinShift = fw * 0.075f * chin
                if (faceContour != null && faceContour.size >= 22) {
                    val rightChin = faceContour[15]
                    val chinTip = faceContour[18]
                    val leftChin = faceContour[21]
                    applyMeshTranslation(verts, rightChin.x * invScale, rightChin.y * invScale, rightChin.x * invScale - chinShift, rightChin.y * invScale - chinShift * 0.3f, fw * 0.28f)
                    applyMeshTranslation(verts, leftChin.x * invScale, leftChin.y * invScale, leftChin.x * invScale + chinShift, leftChin.y * invScale - chinShift * 0.3f, fw * 0.28f)
                    applyMeshTranslation(verts, chinTip.x * invScale, chinTip.y * invScale, chinTip.x * invScale, chinTip.y * invScale - fh * 0.045f * chin, fw * 0.24f)
                } else {
                    applyMeshTranslation(verts, fx + fw * 0.28f, fy + fh * 0.92f, fx + fw * 0.28f + chinShift, fy + fh * 0.89f, fw * 0.28f)
                    applyMeshTranslation(verts, fx + fw * 0.72f, fy + fh * 0.92f, fx + fw * 0.72f - chinShift, fy + fh * 0.89f, fw * 0.28f)
                    applyMeshTranslation(verts, centerX, fy + fh * 0.98f, centerX, fy + fh * 0.98f - fh * 0.045f * chin, fw * 0.24f)
                }
            }

            // 3. Big Eyes: smooth radial magnification around left & right eye contours
            if (eyesAmt > 0f) {
                val eyeContours = listOfNotNull(
                    face.getContour(FaceContour.LEFT_EYE)?.points,
                    face.getContour(FaceContour.RIGHT_EYE)?.points
                )
                if (eyeContours.isNotEmpty()) {
                    for (pts in eyeContours) {
                        if (pts.isEmpty()) continue
                        var sumX = 0f
                        var sumY = 0f
                        for (pt in pts) {
                            sumX += pt.x * invScale
                            sumY += pt.y * invScale
                        }
                        val ecx = sumX / pts.size
                        val ecy = sumY / pts.size
                        applyMeshMagnify(verts, ecx, ecy, fw * 0.17f, 0.28f * eyesAmt)
                    }
                } else {
                    applyMeshMagnify(verts, fx + fw * 0.30f, fy + fh * 0.38f, fw * 0.16f, 0.26f * eyesAmt)
                    applyMeshMagnify(verts, fx + fw * 0.70f, fy + fh * 0.38f, fw * 0.16f, 0.26f * eyesAmt)
                }
            }
        }

        val output = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        canvas.drawBitmapMesh(src, meshCols, meshRows, verts, 0, null, 0, paint)
        return output
    }

    /** Forward mesh translation: moves destination vertices near (cx, cy) toward (tx, ty). */
    private fun applyMeshTranslation(
        verts: FloatArray,
        cx: Float,
        cy: Float,
        tx: Float,
        ty: Float,
        radius: Float
    ) {
        if (radius <= 1f) return
        val rSq = radius * radius
        val mx = tx - cx
        val my = ty - cy
        val mSq = mx * mx + my * my
        var i = 0
        while (i < verts.size) {
            val vx = verts[i]
            val vy = verts[i + 1]
            val dx = vx - cx
            val dy = vy - cy
            val dSq = dx * dx + dy * dy
            if (dSq < rSq) {
                val ratio = (rSq - dSq) / (rSq - dSq + mSq + 1e-4f)
                val weight = ratio * ratio
                verts[i] = vx + weight * mx
                verts[i + 1] = vy + weight * my
            }
            i += 2
        }
    }

    /** Forward mesh radial magnification: expands destination vertices smoothly outward from (cx, cy). */
    private fun applyMeshMagnify(
        verts: FloatArray,
        cx: Float,
        cy: Float,
        radius: Float,
        strength: Float
    ) {
        if (radius <= 1f || strength <= 0f) return
        val rSq = radius * radius
        var i = 0
        while (i < verts.size) {
            val vx = verts[i]
            val vy = verts[i + 1]
            val dx = vx - cx
            val dy = vy - cy
            val dSq = dx * dx + dy * dy
            if (dSq < rSq) {
                val norm = 1f - dSq / rSq
                val scale = 1f + strength * (norm * norm)
                verts[i] = cx + dx * scale
                verts[i + 1] = cy + dy * scale
            }
            i += 2
        }
    }

    /**
     * Memory-safe scanline skin-aware portrait beauty filter:
     * edge-preserving smoothing + highlight-safe brightening + subtle rosy complexion.
     */
    private fun applyBeautyFilter(src: Bitmap, level: Int): Bitmap {
        val strength = level.coerceIn(0, 100) / 100f
        if (strength <= 0f) return src

        val w = src.width
        val h = src.height
        val mutable = if (src.isMutable && src.config == Bitmap.Config.ARGB_8888) {
            src
        } else {
            src.copy(Bitmap.Config.ARGB_8888, true)
        }

        // Fast low-pass blur via downscale -> upscale (scales smoothly with image resolution)
        val downFactor = (8f + 10f * strength).coerceAtLeast(4f)
        val smallW = max(16, (w / downFactor).roundToInt())
        val smallH = max(16, (h / downFactor).roundToInt())
        val small = Bitmap.createScaledBitmap(mutable, smallW, smallH, true)
        val blurred = Bitmap.createScaledBitmap(small, w, h, true)
        small.recycle()

        val origRow = IntArray(w)
        val blurRow = IntArray(w)
        val edgeDenom = 14f + 18f * strength
        val baseSmooth = 0.12f + 0.68f * strength
        val baseLift = 0.04f + 0.16f * strength

        for (row in 0 until h) {
            mutable.getPixels(origRow, 0, w, 0, row, w, 1)
            blurred.getPixels(blurRow, 0, w, 0, row, w, 1)

            for (x in 0 until w) {
                val p = origRow[x]
                val bp = blurRow[x]

                val r = ((p shr 16) and 0xFF).toFloat()
                val g = ((p shr 8) and 0xFF).toFloat()
                val b = (p and 0xFF).toFloat()

                val br = ((bp shr 16) and 0xFF).toFloat()
                val bg = ((bp shr 8) and 0xFF).toFloat()
                val bb = (bp and 0xFF).toFloat()

                // Soft skin-tone score in YCbCr
                val y = 0.299f * r + 0.587f * g + 0.114f * b
                val cb = 128f - 0.168736f * r - 0.331264f * g + 0.5f * b
                val cr = 128f + 0.5f * r - 0.418688f * g - 0.081312f * b

                val cbD = (cb - 105f) / 18f
                val crD = (cr - 150f) / 18f
                val lumaLow = ((y - 35f) / 40f).coerceIn(0f, 1f)
                val lumaHigh = ((250f - y) / 25f).coerceIn(0f, 1f)
                val skinMask = (exp(-0.5f * (cbD * cbD + crD * crD)) * lumaLow * lumaHigh * 1.45f)
                    .coerceIn(0f, 1f)

                // Edge preservation for eyes, lashes, hair
                val diff = (abs(r - br) + abs(g - bg) + abs(b - bb)) / 3f
                val edgeRatio = diff / edgeDenom
                val edgePreserve = exp(-(edgeRatio * edgeRatio))

                val smoothAlpha = baseSmooth * skinMask * edgePreserve
                var nr = r * (1f - smoothAlpha) + br * smoothAlpha
                var ng = g * (1f - smoothAlpha) + bg * smoothAlpha
                var nb = b * (1f - smoothAlpha) + bb * smoothAlpha

                // Highlight-safe gentle brightening
                val lift = baseLift * (0.25f + 0.75f * skinMask) * 1.85f
                val rN = nr / 255f
                val gN = ng / 255f
                val bN = nb / 255f
                nr = (rN + lift * rN * (1f - rN)) * 255f
                ng = (gN + lift * gN * (1f - gN)) * 255f
                nb = (bN + lift * bN * (1f - bN)) * 255f

                // Subtle healthy rosy complexion on skin
                val rosy = skinMask * strength
                nr = (nr + 6.5f * rosy).coerceIn(0f, 255f)
                ng = (ng + 1.5f * rosy).coerceIn(0f, 255f)
                nb = (nb + 2.0f * rosy).coerceIn(0f, 255f)

                origRow[x] = (0xFF shl 24) or (nr.toInt() shl 16) or (ng.toInt() shl 8) or nb.toInt()
            }
            mutable.setPixels(origRow, 0, w, 0, row, w, 1)
        }

        blurred.recycle()
        return mutable
    }

    /**
     * Decodes a Nikon .NEF / .NRW file by comparing Android's built-in RAW codec against
     * the largest embedded JPEG preview inside the NEF container, selecting the highest-resolution result.
     */
    private fun decodeNikonRaw(rawFile: File): Bitmap? {
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val nativeBmp = runCatching { BitmapFactory.decodeFile(rawFile.absolutePath, opts) }.getOrNull()
        val embeddedJpegBytes = runCatching { extractLargestEmbeddedJpeg(rawFile) }.getOrNull()
        val embeddedBmp = if (embeddedJpegBytes != null) {
            runCatching {
                BitmapFactory.decodeByteArray(embeddedJpegBytes, 0, embeddedJpegBytes.size, opts)
            }.getOrNull()
        } else {
            null
        }

        if (nativeBmp == null) return embeddedBmp
        if (embeddedBmp == null) return nativeBmp

        val nativePixels = nativeBmp.width.toLong() * nativeBmp.height.toLong()
        val embeddedPixels = embeddedBmp.width.toLong() * embeddedBmp.height.toLong()
        return if (embeddedPixels > nativePixels) {
            nativeBmp.recycle()
            embeddedBmp
        } else {
            embeddedBmp.recycle()
            nativeBmp
        }
    }

    /**
     * Scans a Nikon NEF/NRW file for embedded JPEG streams (SOI: FF D8 FF ... EOI: FF D9)
     * and returns the largest valid JPEG payload (Nikon stores full-res previews inside NEF).
     */
    private fun extractLargestEmbeddedJpeg(file: File): ByteArray? {
        val bytes = file.readBytes()
        val n = bytes.size
        var bestStart = -1
        var bestLen = 0
        var i = 0

        while (i < n - 3) {
            if (bytes[i] == 0xFF.toByte() &&
                bytes[i + 1] == 0xD8.toByte() &&
                bytes[i + 2] == 0xFF.toByte()
            ) {
                val start = i
                // Walk JPEG markers to find matching EOI (FF D9)
                var pos = i + 2
                var foundEnd = -1
                while (pos < n - 1) {
                    if (bytes[pos] != 0xFF.toByte()) {
                        pos++
                        continue
                    }
                    val marker = bytes[pos + 1].toInt() and 0xFF
                    if (marker == 0xD9) {
                        foundEnd = pos + 2
                        break
                    }
                    if (marker == 0x00 || marker == 0xFF || (marker in 0xD0..0xD8) || marker == 0x01) {
                        pos += 2
                        continue
                    }
                    if (marker == 0xDA) {
                        // Start of Scan: scan entropy-coded data until unescaped FF D9
                        pos += 2
                        if (pos + 2 <= n) {
                            val sosLen = ((bytes[pos].toInt() and 0xFF) shl 8) or (bytes[pos + 1].toInt() and 0xFF)
                            pos += sosLen
                        }
                        while (pos < n - 1) {
                            if (bytes[pos] == 0xFF.toByte() && bytes[pos + 1] == 0xD9.toByte()) {
                                foundEnd = pos + 2
                                break
                            }
                            pos++
                        }
                        break
                    }
                    if (pos + 3 >= n) break
                    val segLen = ((bytes[pos + 2].toInt() and 0xFF) shl 8) or (bytes[pos + 3].toInt() and 0xFF)
                    if (segLen < 2) break
                    pos += 2 + segLen
                }

                if (foundEnd > start) {
                    val len = foundEnd - start
                    if (len > bestLen && len > 20_000) {
                        bestStart = start
                        bestLen = len
                    }
                    i = foundEnd
                    continue
                }
            }
            i++
        }

        return if (bestStart >= 0 && bestLen > 0) {
            bytes.copyOfRange(bestStart, bestStart + bestLen)
        } else {
            null
        }
    }

    private fun applyOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            else -> return bitmap
        }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    private fun resizeBitmap(bitmap: Bitmap, preset: ResizePreset): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        val longEdge = max(w, h)

        val scale = when (preset) {
            ResizePreset.ORIGINAL -> 1.0
            ResizePreset.LONG_4096 -> if (longEdge > 4096) 4096.0 / longEdge else 1.0
            ResizePreset.LONG_2560 -> if (longEdge > 2560) 2560.0 / longEdge else 1.0
            ResizePreset.LONG_1920 -> if (longEdge > 1920) 1920.0 / longEdge else 1.0
            ResizePreset.PERCENT_50 -> 0.5
        }
        if (scale >= 0.999) return bitmap

        val targetW = max(1, (w * scale).roundToInt())
        val targetH = max(1, (h * scale).roundToInt())
        return Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
    }

    private fun createThumbnail(bitmap: Bitmap): Bitmap {
        val maxSide = 220
        val scale = maxSide.toFloat() / max(bitmap.width, bitmap.height).toFloat()
        if (scale >= 1f) return bitmap.copy(Bitmap.Config.ARGB_8888, false)
        val tw = max(1, (bitmap.width * scale).roundToInt())
        val th = max(1, (bitmap.height * scale).roundToInt())
        return Bitmap.createScaledBitmap(bitmap, tw, th, true)
    }

    private fun saveJpegToGallery(context: Context, jpgFile: File, displayName: String): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/NEF Studio")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }

        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }

        val uri = resolver.insert(collection, values)
            ?: throw IllegalStateException("无法写入系统相册")

        resolver.openOutputStream(uri)?.use { out ->
            FileInputStream(jpgFile).use { input ->
                input.copyTo(out)
            }
        } ?: throw IllegalStateException("无法打开相册输出流")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        }
        return uri
    }

    private fun buildExifSummary(exif: ExifInterface?): String {
        if (exif == null) return "无 EXIF 信息"
        val parts = mutableListOf<String>()
        exif.getAttribute(ExifInterface.TAG_MODEL)?.trim()?.takeIf { it.isNotEmpty() }?.let {
            parts.add(it)
        }
        exif.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, -1.0).takeIf { it > 0 }?.let {
            parts.add("${it.roundToInt()}mm")
        }
        exif.getAttributeDouble(ExifInterface.TAG_F_NUMBER, -1.0).takeIf { it > 0 }?.let {
            val formatted = if (it % 1.0 == 0.0) it.toInt().toString() else String.format("%.1f", it)
            parts.add("f/$formatted")
        }
        exif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, -1.0).takeIf { it > 0 }?.let {
            if (it < 1.0) {
                parts.add("1/${(1.0 / it).roundToInt()}s")
            } else {
                parts.add("${String.format("%.1f", it)}s")
            }
        }
        exif.getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY)?.trim()?.takeIf { it.isNotEmpty() }?.let {
            parts.add("ISO $it")
        }
        return if (parts.isEmpty()) "EXIF 已保留" else parts.joinToString(" · ")
    }
}
