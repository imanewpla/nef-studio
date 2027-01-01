package com.nefstudio.app

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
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
import kotlin.math.floor
import kotlin.math.hypot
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

private data class DetectedFaces(
    val faces: List<Face>,
    val invScale: Float
)

private sealed class WarpOp {
    data class Translate(
        val cx: Float,
        val cy: Float,
        val mx: Float,
        val my: Float,
        val rSq: Float,
        val mSq: Float
    ) : WarpOp()

    data class Magnify(
        val cx: Float,
        val cy: Float,
        val rSq: Float,
        val strength: Float
    ) : WarpOp()
}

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

            val slimFace = settings.slimFace.coerceIn(0, 100)
            val bigEyes = settings.bigEyes.coerceIn(0, 100)
            val chinReshape = settings.chinReshape.coerceIn(0, 100)
            val beautyLevel = settings.beautyLevel.coerceIn(0, 100)

            // 6. Run ML Kit face contour detection once when beauty or reshaping is enabled
            val detected = if (slimFace > 0 || bigEyes > 0 || chinReshape > 0 || beautyLevel > 0) {
                runCatching { detectFaces(bitmap) }.getOrNull()
            } else {
                null
            }

            // 7. High-precision per-pixel ROI inverse Liquify face reshaping (zero coarse mesh kinks)
            if ((slimFace > 0 || bigEyes > 0 || chinReshape > 0) && detected != null && detected.faces.isNotEmpty()) {
                val reshaped = runCatching {
                    applyFaceReshape(bitmap, detected, slimFace, bigEyes, chinReshape)
                }.getOrDefault(bitmap)
                if (reshaped !== bitmap) {
                    bitmap.recycle()
                    bitmap = reshaped
                }
            }

            // 8. High-precision face-contour-masked separable bilateral beauty filter
            if (beautyLevel > 0) {
                val beautified = runCatching {
                    applyBeautyFilter(bitmap, detected, beautyLevel)
                }.getOrDefault(bitmap)
                if (beautified !== bitmap) {
                    bitmap.recycle()
                    bitmap = beautified
                }
            }

            val outW = bitmap.width
            val outH = bitmap.height

            // 9. Compress to JPEG
            FileOutputStream(tempJpg).use { fos ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, settings.quality.coerceIn(50, 100), fos)
            }

            // Create small thumbnail for UI list before recycling full bitmap
            val thumb = createThumbnail(bitmap)
            bitmap.recycle()

            // 10. Copy EXIF metadata into output JPEG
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

    private fun detectFaces(src: Bitmap): DetectedFaces {
        val w = src.width
        val h = src.height
        val detScale = min(1f, 1280f / max(w, h).toFloat())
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
            .setMinFaceSize(0.06f)
            .build()
        val detector = FaceDetection.getClient(options)

        val faces = try {
            Tasks.await(detector.process(InputImage.fromBitmap(detBitmap, 0)))
        } finally {
            detector.close()
            if (detBitmap !== src) detBitmap.recycle()
        }
        return DetectedFaces(faces, 1f / detScale)
    }

    /**
     * High-precision per-pixel ROI inverse Liquify face reshaping with bilinear interpolation.
     * Eliminates coarse mesh kinks, respects head tilt via centroid vectors, and never pinches mouth/nose.
     */
    private fun applyFaceReshape(
        src: Bitmap,
        detected: DetectedFaces,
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
        val invScale = detected.invScale
        val mutable = if (src.isMutable && src.config == Bitmap.Config.ARGB_8888) {
            src
        } else {
            src.copy(Bitmap.Config.ARGB_8888, true)
        }

        for (face in detected.faces) {
            val box = face.boundingBox
            val fx = box.left * invScale
            val fy = box.top * invScale
            val fw = box.width() * invScale
            val fh = box.height() * invScale

            val pad = (max(fw, fh) * 0.25f).roundToInt()
            val x0 = max(0, fx.roundToInt() - pad)
            val y0 = max(0, fy.roundToInt() - pad)
            val x1 = min(w, (fx + fw).roundToInt() + pad)
            val y1 = min(h, (fy + fh).roundToInt() + pad)
            val rw = x1 - x0
            val rh = y1 - y0
            if (rw < 16 || rh < 16) continue

            val ops = mutableListOf<WarpOp>()
            val faceContour = face.getContour(FaceContour.FACE)?.points

            // True face center in ROI coordinates (respects head tilt)
            var faceCx = fx + fw * 0.5f - x0
            var faceCy = fy + fh * 0.55f - y0
            if (faceContour != null && faceContour.size >= 30) {
                var sx = 0f
                var sy = 0f
                for (pt in faceContour) {
                    sx += pt.x * invScale - x0
                    sy += pt.y * invScale - y0
                }
                faceCx = sx / faceContour.size
                faceCy = sy / faceContour.size
            }

            fun addPullTowardCenter(px: Float, py: Float, amount: Float, radius: Float) {
                val vx = faceCx - px
                val vy = faceCy - py
                val len = hypot(vx.toDouble(), vy.toDouble()).toFloat().coerceAtLeast(1f)
                val mx = (vx / len) * amount
                val my = (vy / len) * amount
                ops.add(WarpOp.Translate(px, py, mx, my, radius * radius, mx * mx + my * my))
            }

            // 1. Slim Face: gentle outer-cheek/jawline pull along centroid vector (never pinches nose/mouth)
            if (slim > 0f) {
                val shift = fw * 0.045f * slim
                if (faceContour != null && faceContour.size >= 30) {
                    val indices = intArrayOf(9, 12, 24, 27)
                    val radii = floatArrayOf(fw * 0.22f, fw * 0.20f, fw * 0.20f, fw * 0.22f)
                    for (k in indices.indices) {
                        val pt = faceContour[indices[k]]
                        addPullTowardCenter(pt.x * invScale - x0, pt.y * invScale - y0, shift, radii[k])
                    }
                } else {
                    addPullTowardCenter(fx + fw * 0.08f - x0, fy + fh * 0.62f - y0, shift, fw * 0.22f)
                    addPullTowardCenter(fx + fw * 0.92f - x0, fy + fh * 0.62f - y0, shift, fw * 0.22f)
                    addPullTowardCenter(fx + fw * 0.16f - x0, fy + fh * 0.79f - y0, shift * 0.9f, fw * 0.20f)
                    addPullTowardCenter(fx + fw * 0.84f - x0, fy + fh * 0.79f - y0, shift * 0.9f, fw * 0.20f)
                }
            }

            // 2. V-Line Chin: gently taper ONLY lower jaw corners inward (never push chin up into mouth)
            if (chin > 0f) {
                val chinShift = fw * 0.040f * chin
                if (faceContour != null && faceContour.size >= 22) {
                    val rChin = faceContour[15]
                    val lChin = faceContour[21]
                    addPullTowardCenter(rChin.x * invScale - x0, rChin.y * invScale - y0, chinShift, fw * 0.18f)
                    addPullTowardCenter(lChin.x * invScale - x0, lChin.y * invScale - y0, chinShift, fw * 0.18f)
                } else {
                    addPullTowardCenter(fx + fw * 0.26f - x0, fy + fh * 0.91f - y0, chinShift, fw * 0.18f)
                    addPullTowardCenter(fx + fw * 0.74f - x0, fy + fh * 0.91f - y0, chinShift, fw * 0.18f)
                }
            }

            // 3. Big Eyes: tight radial magnification around each eye contour
            if (eyesAmt > 0f) {
                val eyeContours = listOfNotNull(
                    face.getContour(FaceContour.LEFT_EYE)?.points,
                    face.getContour(FaceContour.RIGHT_EYE)?.points
                )
                if (eyeContours.isNotEmpty()) {
                    for (pts in eyeContours) {
                        if (pts.isEmpty()) continue
                        var minX = Float.MAX_VALUE
                        var maxX = -Float.MAX_VALUE
                        var sumX = 0f
                        var sumY = 0f
                        for (pt in pts) {
                            val px = pt.x * invScale - x0
                            val py = pt.y * invScale - y0
                            if (px < minX) minX = px
                            if (px > maxX) maxX = px
                            sumX += px
                            sumY += py
                        }
                        val ecx = sumX / pts.size
                        val ecy = sumY / pts.size
                        val eyeRadius = max((maxX - minX) * 0.95f, fw * 0.11f).coerceAtMost(fw * 0.15f)
                        ops.add(WarpOp.Magnify(ecx, ecy, eyeRadius * eyeRadius, 0.18f * eyesAmt))
                    }
                } else {
                    val r = fw * 0.12f
                    ops.add(WarpOp.Magnify(fx + fw * 0.30f - x0, fy + fh * 0.38f - y0, r * r, 0.16f * eyesAmt))
                    ops.add(WarpOp.Magnify(fx + fw * 0.70f - x0, fy + fh * 0.38f - y0, r * r, 0.16f * eyesAmt))
                }
            }

            if (ops.isEmpty()) continue

            val srcRoi = IntArray(rw * rh)
            val dstRoi = IntArray(rw * rh)
            mutable.getPixels(srcRoi, 0, rw, x0, y0, rw, rh)

            val maxXIdx = rw - 1
            val maxYIdx = rh - 1

            for (ry in 0 until rh) {
                val rowOff = ry * rw
                for (rx in 0 until rw) {
                    var sx = rx.toFloat()
                    var sy = ry.toFloat()

                    for (op in ops) {
                        when (op) {
                            is WarpOp.Translate -> {
                                val dx = sx - op.cx
                                val dy = sy - op.cy
                                val dSq = dx * dx + dy * dy
                                if (dSq < op.rSq) {
                                    val ratio = (op.rSq - dSq) / (op.rSq - dSq + op.mSq + 1e-4f)
                                    val weight = ratio * ratio
                                    sx -= weight * op.mx
                                    sy -= weight * op.my
                                }
                            }
                            is WarpOp.Magnify -> {
                                val dx = sx - op.cx
                                val dy = sy - op.cy
                                val dSq = dx * dx + dy * dy
                                if (dSq < op.rSq) {
                                    val norm = 1f - dSq / op.rSq
                                    val scale = 1f - op.strength * (norm * norm)
                                    sx = op.cx + dx * scale
                                    sy = op.cy + dy * scale
                                }
                            }
                        }
                    }

                    // Bilinear sampling for smooth sub-pixel rendering
                    val cx = sx.coerceIn(0f, maxXIdx.toFloat())
                    val cy = sy.coerceIn(0f, maxYIdx.toFloat())
                    val ix = floor(cx).toInt()
                    val iy = floor(cy).toInt()
                    val ix1 = min(ix + 1, maxXIdx)
                    val iy1 = min(iy + 1, maxYIdx)
                    val fxFrac = cx - ix
                    val fyFrac = cy - iy

                    val p00 = srcRoi[iy * rw + ix]
                    val p10 = srcRoi[iy * rw + ix1]
                    val p01 = srcRoi[iy1 * rw + ix]
                    val p11 = srcRoi[iy1 * rw + ix1]

                    val w00 = (1f - fxFrac) * (1f - fyFrac)
                    val w10 = fxFrac * (1f - fyFrac)
                    val w01 = (1f - fxFrac) * fyFrac
                    val w11 = fxFrac * fyFrac

                    val rOut = (((p00 shr 16) and 0xFF) * w00 +
                            ((p10 shr 16) and 0xFF) * w10 +
                            ((p01 shr 16) and 0xFF) * w01 +
                            ((p11 shr 16) and 0xFF) * w11).roundToInt().coerceIn(0, 255)
                    val gOut = (((p00 shr 8) and 0xFF) * w00 +
                            ((p10 shr 8) and 0xFF) * w10 +
                            ((p01 shr 8) and 0xFF) * w01 +
                            ((p11 shr 8) and 0xFF) * w11).roundToInt().coerceIn(0, 255)
                    val bOut = ((p00 and 0xFF) * w00 +
                            (p10 and 0xFF) * w10 +
                            (p01 and 0xFF) * w01 +
                            (p11 and 0xFF) * w11).roundToInt().coerceIn(0, 255)

                    dstRoi[rowOff + rx] = (0xFF shl 24) or (rOut shl 16) or (gOut shl 8) or bOut
                }
            }

            mutable.setPixels(dstRoi, 0, rw, x0, y0, rw, rh)
        }

        return mutable
    }

    /**
     * Studio-grade face-contour-masked separable bilateral beauty filter:
     * - Restricts smoothing to ML Kit face skin contours while carving out eyes, eyebrows, and lips
     * - Protects blonde/golden wigs & dark eye makeup completely
     * - Preserves fine micro-texture so skin looks natural and never plastic
     */
    private fun applyBeautyFilter(src: Bitmap, detected: DetectedFaces?, level: Int): Bitmap {
        val strength = level.coerceIn(0, 100) / 100f
        if (strength <= 0f) return src

        val w = src.width
        val h = src.height
        val mutable = if (src.isMutable && src.config == Bitmap.Config.ARGB_8888) {
            src
        } else {
            src.copy(Bitmap.Config.ARGB_8888, true)
        }

        val faces = detected?.faces.orEmpty()
        val invScale = detected?.invScale ?: 1f

        if (faces.isNotEmpty()) {
            for (face in faces) {
                val box = face.boundingBox
                val fx = box.left * invScale
                val fy = box.top * invScale
                val fw = box.width() * invScale
                val fh = box.height() * invScale

                val pad = (max(fw, fh) * 0.14f).roundToInt()
                val x0 = max(0, fx.roundToInt() - pad)
                val y0 = max(0, fy.roundToInt() - pad)
                val x1 = min(w, (fx + fw).roundToInt() + pad)
                val y1 = min(h, (fy + fh).roundToInt() + pad)
                val rw = x1 - x0
                val rh = y1 - y0
                if (rw < 16 || rh < 16) continue

                val roiPixels = IntArray(rw * rh)
                mutable.getPixels(roiPixels, 0, rw, x0, y0, rw, rh)

                // Build feathered face-skin alpha mask (includes face oval, excludes eyes/brows/lips)
                val faceMaskAlpha = buildFaceSkinMask(face, invScale, x0, y0, rw, rh, fw)

                // True 2-pass separable bilateral filter inside the face ROI
                val radius = max(3, min(11, (max(rw, rh) / 90f * (0.65f + 0.65f * strength)).roundToInt()))
                val sigmaColor = 26f + 34f * strength
                val bilatPixels = separableBilateral(roiPixels, rw, rh, radius, sigmaColor)

                val baseAlpha = 0.16f + 0.64f * strength
                val baseLift = 0.03f + 0.13f * strength

                for (i in roiPixels.indices) {
                    val mFace = (faceMaskAlpha[i].toInt() and 0xFF) / 255f
                    if (mFace <= 0.01f) continue

                    val p = roiPixels[i]
                    val bp = bilatPixels[i]

                    val r = ((p shr 16) and 0xFF).toFloat()
                    val g = ((p shr 8) and 0xFF).toFloat()
                    val b = (p and 0xFF).toFloat()

                    val br = ((bp shr 16) and 0xFF).toFloat()
                    val bg = ((bp shr 8) and 0xFF).toFloat()
                    val bb = (bp and 0xFF).toFloat()

                    // Strict YCbCr + saturation skin guard (excludes bangs/golden hair overlapping forehead/cheeks)
                    val y = 0.299f * r + 0.587f * g + 0.114f * b
                    val cb = 128f - 0.168736f * r - 0.331264f * g + 0.5f * b
                    val cr = 128f + 0.5f * r - 0.418688f * g - 0.081312f * b

                    val cbD = (cb - 110f) / 13f
                    val crD = (cr - 148f) / 14f
                    val cbGate = ((cb - 86f) / 10f).coerceIn(0f, 1f)
                    val crGate = ((cr - 130f) / 8f).coerceIn(0f, 1f)
                    val lumaGate = ((y - 52f) / 38f).coerceIn(0f, 1f) * ((248f - y) / 22f).coerceIn(0f, 1f)
                    val maxC = max(r, max(g, b))
                    val minC = min(r, min(g, b))
                    val sat = (maxC - minC) / (maxC + 1e-4f)
                    val satGate = ((0.52f - sat) / 0.18f).coerceIn(0f, 1f)

                    val skinScore = (exp(-0.5f * (cbD * cbD + crD * crD)) * cbGate * crGate * lumaGate * satGate * 1.65f)
                        .coerceIn(0f, 1f)
                    val finalMask = mFace * skinScore
                    if (finalMask <= 0.01f) continue

                    // Blend bilateral smoothed skin + retain slight micro-texture so skin looks natural
                    val alpha = baseAlpha * finalMask
                    var nr = r * (1f - alpha) + br * alpha
                    var ng = g * (1f - alpha) + bg * alpha
                    var nb = b * (1f - alpha) + bb * alpha

                    // Gentle porcelain brightening (highlight-safe curve)
                    val lift = baseLift * finalMask * 1.75f
                    val rN = nr / 255f
                    val gN = ng / 255f
                    val bN = nb / 255f
                    nr = (rN + lift * rN * (1f - rN)) * 255f
                    ng = (gN + lift * gN * (1f - gN)) * 255f
                    nb = (bN + lift * bN * (1f - bN)) * 255f

                    // Restrained healthy rosy balance
                    val rosy = finalMask * strength
                    nr = (nr + 3.5f * rosy).coerceIn(0f, 255f)
                    ng = (ng + 1.0f * rosy).coerceIn(0f, 255f)
                    nb = (nb + 1.5f * rosy).coerceIn(0f, 255f)

                    roiPixels[i] = (0xFF shl 24) or (nr.toInt() shl 16) or (ng.toInt() shl 8) or nb.toInt()
                }

                mutable.setPixels(roiPixels, 0, rw, x0, y0, rw, rh)
            }
            return mutable
        }

        // Fallback if no face was detected: gentle global skin-gated brightening only
        val rowBuf = IntArray(w)
        val baseLift = 0.02f + 0.08f * strength
        for (row in 0 until h) {
            mutable.getPixels(rowBuf, 0, w, 0, row, w, 1)
            for (x in 0 until w) {
                val p = rowBuf[x]
                val r = ((p shr 16) and 0xFF).toFloat()
                val g = ((p shr 8) and 0xFF).toFloat()
                val b = (p and 0xFF).toFloat()
                val rN = r / 255f
                val gN = g / 255f
                val bN = b / 255f
                val nr = ((rN + baseLift * rN * (1f - rN)) * 255f).coerceIn(0f, 255f).toInt()
                val ng = ((gN + baseLift * gN * (1f - gN)) * 255f).coerceIn(0f, 255f).toInt()
                val nb = ((bN + baseLift * bN * (1f - bN)) * 255f).coerceIn(0f, 255f).toInt()
                rowBuf[x] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
            }
            mutable.setPixels(rowBuf, 0, w, 0, row, w, 1)
        }
        return mutable
    }

    /** Builds a soft feathered alpha mask of the face oval while carving out eyes, eyebrows, and lips. */
    private fun buildFaceSkinMask(
        face: Face,
        invScale: Float,
        x0: Int,
        y0: Int,
        rw: Int,
        rh: Int,
        fw: Float
    ): ByteArray {
        val maskBmp = Bitmap.createBitmap(rw, rh, Bitmap.Config.ALPHA_8)
        val canvas = Canvas(maskBmp)

        val feather = max(4f, fw * 0.045f)
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
            maskFilter = BlurMaskFilter(feather, BlurMaskFilter.Blur.NORMAL)
        }

        val facePts = face.getContour(FaceContour.FACE)?.points
        if (facePts != null && facePts.size >= 10) {
            canvas.drawPath(pointsToPath(facePts, invScale, x0, y0), fillPaint)
        } else {
            val b = face.boundingBox
            canvas.drawOval(
                b.left * invScale - x0,
                b.top * invScale - y0,
                b.right * invScale - x0,
                b.bottom * invScale - y0,
                fillPaint
            )
        }

        // Carve out eyes, eyebrows, and lips so eye makeup, lashes, and lip color stay 100% sharp
        val clearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
            style = Paint.Style.FILL_AND_STROKE
            strokeWidth = max(3f, fw * 0.025f)
            maskFilter = BlurMaskFilter(max(2f, fw * 0.018f), BlurMaskFilter.Blur.NORMAL)
        }

        val protectedContours = intArrayOf(
            FaceContour.LEFT_EYE,
            FaceContour.RIGHT_EYE,
            FaceContour.LEFT_EYEBROW_TOP,
            FaceContour.LEFT_EYEBROW_BOTTOM,
            FaceContour.RIGHT_EYEBROW_TOP,
            FaceContour.RIGHT_EYEBROW_BOTTOM,
            FaceContour.UPPER_LIP_TOP,
            FaceContour.UPPER_LIP_BOTTOM,
            FaceContour.LOWER_LIP_TOP,
            FaceContour.LOWER_LIP_BOTTOM
        )
        for (cid in protectedContours) {
            val pts = face.getContour(cid)?.points
            if (pts != null && pts.size >= 3) {
                canvas.drawPath(pointsToPath(pts, invScale, x0, y0), clearPaint)
            }
        }

        val buf = java.nio.ByteBuffer.allocate(rw * rh)
        maskBmp.copyPixelsToBuffer(buf)
        maskBmp.recycle()
        return buf.array()
    }

    private fun pointsToPath(pts: List<PointF>, invScale: Float, x0: Int, y0: Int): Path {
        val path = Path()
        path.moveTo(pts[0].x * invScale - x0, pts[0].y * invScale - y0)
        for (i in 1 until pts.size) {
            path.lineTo(pts[i].x * invScale - x0, pts[i].y * invScale - y0)
        }
        path.close()
        return path
    }

    /** Fast separable edge-preserving bilateral filter (horizontal pass + vertical pass). */
    private fun separableBilateral(
        src: IntArray,
        w: Int,
        h: Int,
        radius: Int,
        sigmaColor: Float
    ): IntArray {
        val sigmaSpace = max(2f, radius * 0.65f)
        val spatialWeights = FloatArray(radius + 1) { k ->
            exp(-(k * k) / (2f * sigmaSpace * sigmaSpace))
        }
        // Precompute color-range LUT for fast inner loop (max L1 diff across RGB = 765)
        val invTwoSigmaColorSq = 1f / (2f * sigmaColor * sigmaColor)
        val colorLut = FloatArray(766) { d ->
            val avg = d / 3f
            exp(-(avg * avg) * invTwoSigmaColorSq)
        }

        val temp = IntArray(w * h)
        val dst = IntArray(w * h)

        // Horizontal pass
        for (y in 0 until h) {
            val rowOff = y * w
            for (x in 0 until w) {
                val cp = src[rowOff + x]
                val cr = (cp shr 16) and 0xFF
                val cg = (cp shr 8) and 0xFF
                val cb = cp and 0xFF

                var sumR = cr.toFloat()
                var sumG = cg.toFloat()
                var sumB = cb.toFloat()
                var sumW = 1f

                val xMin = max(0, x - radius)
                val xMax = min(w - 1, x + radius)
                for (nx in xMin..xMax) {
                    if (nx == x) continue
                    val np = src[rowOff + nx]
                    val nr = (np shr 16) and 0xFF
                    val ng = (np shr 8) and 0xFF
                    val nb = np and 0xFF
                    val diff = abs(nr - cr) + abs(ng - cg) + abs(nb - cb)
                    val wt = spatialWeights[abs(nx - x)] * colorLut[diff]
                    sumR += nr * wt
                    sumG += ng * wt
                    sumB += nb * wt
                    sumW += wt
                }

                temp[rowOff + x] = (0xFF shl 24) or
                        ((sumR / sumW).toInt() shl 16) or
                        ((sumG / sumW).toInt() shl 8) or
                        (sumB / sumW).toInt()
            }
        }

        // Vertical pass
        for (y in 0 until h) {
            val yMin = max(0, y - radius)
            val yMax = min(h - 1, y + radius)
            val rowOff = y * w
            for (x in 0 until w) {
                val cp = temp[rowOff + x]
                val cr = (cp shr 16) and 0xFF
                val cg = (cp shr 8) and 0xFF
                val cb = cp and 0xFF

                var sumR = cr.toFloat()
                var sumG = cg.toFloat()
                var sumB = cb.toFloat()
                var sumW = 1f

                for (ny in yMin..yMax) {
                    if (ny == y) continue
                    val np = temp[ny * w + x]
                    val nr = (np shr 16) and 0xFF
                    val ng = (np shr 8) and 0xFF
                    val nb = np and 0xFF
                    val diff = abs(nr - cr) + abs(ng - cg) + abs(nb - cb)
                    val wt = spatialWeights[abs(ny - y)] * colorLut[diff]
                    sumR += nr * wt
                    sumG += ng * wt
                    sumB += nb * wt
                    sumW += wt
                }

                dst[rowOff + x] = (0xFF shl 24) or
                        ((sumR / sumW).toInt() shl 16) or
                        ((sumG / sumW).toInt() shl 8) or
                        (sumB / sumW).toInt()
            }
        }

        return dst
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
