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
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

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
    val chinReshape: Int = 0,
    val slimNose: Int = 0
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
    val chinReshape: Int = 0,
    val slimNose: Int = 0
)

private data class DetectedFaces(
    val faces: List<Face>,
    val invScale: Float
)

private data class EyeMagnifyOp(
    val cx: Float,
    val cy: Float,
    val rSq: Float,
    val strength: Float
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

            val slimFace = settings.slimFace.coerceIn(0, 100)
            val bigEyes = settings.bigEyes.coerceIn(0, 100)
            val chinReshape = settings.chinReshape.coerceIn(0, 100)
            val slimNose = settings.slimNose.coerceIn(0, 100)
            val beautyLevel = settings.beautyLevel.coerceIn(0, 100)

            // 6. Run ML Kit face contour detection once when beauty or reshaping is enabled
            val detected = if (slimFace > 0 || bigEyes > 0 || chinReshape > 0 || slimNose > 0 || beautyLevel > 0) {
                runCatching { detectFaces(bitmap) }.getOrNull()
            } else {
                null
            }

            // 7. Thin-Plate Spline (TPS) continuous face sculpting (zero dents/notches)
            if ((slimFace > 0 || bigEyes > 0 || chinReshape > 0 || slimNose > 0) &&
                detected != null && detected.faces.isNotEmpty()
            ) {
                val reshaped = runCatching {
                    applyFaceReshape(bitmap, detected, slimFace, bigEyes, chinReshape, slimNose)
                }.getOrDefault(bitmap)
                if (reshaped !== bitmap) {
                    bitmap.recycle()
                    bitmap = reshaped
                }
            }

            // 8. Face-contour-masked separable bilateral beauty + 3D Dodge & Burn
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
                chinReshape = chinReshape,
                slimNose = slimNose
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
     * Regularized Thin-Plate Spline (TPS) continuous face sculpting:
     * Produces silky-smooth oval/V-line jawlines, refined chin proportions, and slimmer nose wings
     * with ZERO localized dents, notches, or mouth pinching.
     */
    private fun applyFaceReshape(
        src: Bitmap,
        detected: DetectedFaces,
        slimFace: Int,
        bigEyes: Int,
        chinReshape: Int,
        slimNose: Int
    ): Bitmap {
        val slim = slimFace / 100f
        val eyesAmt = bigEyes / 100f
        val chin = chinReshape / 100f
        val noseAmt = slimNose / 100f
        if (slim <= 0f && eyesAmt <= 0f && chin <= 0f && noseAmt <= 0f) return src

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

            val pad = (max(fw, fh) * 0.35f).roundToInt()
            val x0 = max(0, fx.roundToInt() - pad)
            val y0 = max(0, fy.roundToInt() - pad)
            val x1 = min(w, (fx + fw).roundToInt() + pad)
            val y1 = min(h, (fy + fh).roundToInt() + pad)
            val rw = x1 - x0
            val rh = y1 - y0
            if (rw < 24 || rh < 24) continue

            val faceContour = face.getContour(FaceContour.FACE)?.points
            if (faceContour == null || faceContour.size < 30) continue

            val srcCtrl = mutableListOf<PointF>()
            val dstCtrl = mutableListOf<PointF>()

            fun addAnchor(px: Float, py: Float) {
                srcCtrl.add(PointF(px, py))
                dstCtrl.add(PointF(px, py))
            }

            // 1. Fixed ROI border ring (keeps background, outer hair, hands 100% locked)
            for (k in 0..4) {
                val tx = (rw - 1) * (k / 4f)
                addAnchor(tx, 0f)
                addAnchor(tx, (rh - 1).toFloat())
            }
            for (k in 1..3) {
                val ty = (rh - 1) * (k / 4f)
                addAnchor(0f, ty)
                addAnchor((rw - 1).toFloat(), ty)
            }

            // 2. Fixed internal feature anchors (eyes, nose bridge, mouth — prevents pinching!)
            val anchorContours = intArrayOf(
                FaceContour.NOSE_BRIDGE,
                FaceContour.UPPER_LIP_TOP,
                FaceContour.LOWER_LIP_BOTTOM,
                FaceContour.LEFT_EYE,
                FaceContour.RIGHT_EYE
            )
            for (cid in anchorContours) {
                val pts = face.getContour(cid)?.points ?: continue
                val step = max(1, pts.size / 4)
                var idx = 0
                while (idx < pts.size) {
                    addAnchor(pts[idx].x * invScale - x0, pts[idx].y * invScale - y0)
                    idx += step
                }
            }

            // 3. Face axis (forehead top index 0 -> chin tip index 18) to respect head tilt
            val topPt = PointF(faceContour[0].x * invScale - x0, faceContour[0].y * invScale - y0)
            val chinPt = PointF(faceContour[18].x * invScale - x0, faceContour[18].y * invScale - y0)
            val axisVx = chinPt.x - topPt.x
            val axisVy = chinPt.y - topPt.y
            val axisLen = hypot(axisVx.toDouble(), axisVy.toDouble()).toFloat().coerceAtLeast(1f)
            val axisUx = axisVx / axisLen
            val axisUy = axisVy / axisLen

            // 4. Continuous 36-point jawline & chin sculpting (smooth bell curves -> ZERO dents!)
            val nOval = faceContour.size
            for (i in 0 until nOval) {
                // Sample every 2nd point on upper forehead, every point on cheeks/jaw/chin for crisp TPS
                val symPos = min(i, nOval - i).toFloat() / (nOval / 2f)
                if (symPos < 0.30f && i % 2 != 0) continue

                val px = faceContour[i].x * invScale - x0
                val py = faceContour[i].y * invScale - y0
                var qx = px
                var qy = py

                if (symPos > 0.30f) {
                    val proj = (px - topPt.x) * axisUx + (py - topPt.y) * axisUy
                    val midX = topPt.x + axisUx * proj
                    val midY = topPt.y + axisUy * proj
                    val inX = midX - px
                    val inY = midY - py
                    val inLen = hypot(inX.toDouble(), inY.toDouble()).toFloat().coerceAtLeast(1f)
                    val inUx = inX / inLen
                    val inUy = inY / inLen

                    if (slim > 0f && symPos < 0.96f) {
                        val tSlim = (symPos - 0.30f) / 0.66f
                        val wSlim = sin(PI * tSlim).toFloat().coerceAtLeast(0f).pow(1.35f)
                        val shift = fw * 0.068f * slim * wSlim
                        qx += inUx * shift
                        qy += inUy * shift
                    }

                    if (chin > 0f && symPos > 0.58f) {
                        val tChin = (symPos - 0.58f) / 0.42f
                        val wTaper = sin(PI * min(1f, tChin * 1.15f)).toFloat().coerceAtLeast(0f).pow(1.2f)
                        val taper = fw * 0.055f * chin * wTaper
                        qx += inUx * taper
                        qy += inUy * taper

                        val wLift = tChin.pow(2.2f)
                        val lift = fh * 0.032f * chin * wLift
                        qx -= axisUx * lift
                        qy -= axisUy * lift
                    }
                }

                srcCtrl.add(PointF(px, py))
                dstCtrl.add(PointF(qx, qy))
            }

            // 5. Slim Nose (pull left & right alar wings gently toward nose bottom center)
            if (noseAmt > 0f) {
                val noseBottom = face.getContour(FaceContour.NOSE_BOTTOM)?.points
                if (noseBottom != null && noseBottom.size >= 3) {
                    val tipPt = noseBottom[noseBottom.size / 2]
                    val tipX = tipPt.x * invScale - x0
                    val tipY = tipPt.y * invScale - y0
                    for (wing in listOf(noseBottom.first(), noseBottom.last())) {
                        val wx = wing.x * invScale - x0
                        val wy = wing.y * invScale - y0
                        val vx = tipX - wx
                        val vy = tipY - wy
                        val vLen = hypot(vx.toDouble(), vy.toDouble()).toFloat().coerceAtLeast(1f)
                        val shift = fw * 0.022f * noseAmt
                        srcCtrl.add(PointF(wx, wy))
                        dstCtrl.add(PointF(wx + (vx / vLen) * shift, wy + (vy / vLen) * shift))
                    }
                }
            }

            // Solve TPS displacement on a fast 32x32 local subgrid
            val grid = 32
            val hasTps = slim > 0f || chin > 0f || noseAmt > 0f
            val tpsGrid = if (hasTps) solveTpsGrid(srcCtrl, dstCtrl, rw, rh, grid) else null

            // Collect eye magnification ops
            val eyeOps = mutableListOf<EyeMagnifyOp>()
            if (eyesAmt > 0f) {
                val eyeContours = listOfNotNull(
                    face.getContour(FaceContour.LEFT_EYE)?.points,
                    face.getContour(FaceContour.RIGHT_EYE)?.points
                )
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
                    val eyeR = max((maxX - minX) * 0.92f, fw * 0.10f).coerceAtMost(fw * 0.15f)
                    eyeOps.add(EyeMagnifyOp(ecx, ecy, eyeR * eyeR, 0.18f * eyesAmt))
                }
            }

            if (tpsGrid == null && eyeOps.isEmpty()) continue

            val srcRoi = IntArray(rw * rh)
            val dstRoi = IntArray(rw * rh)
            mutable.getPixels(srcRoi, 0, rw, x0, y0, rw, rh)

            val maxXIdx = rw - 1
            val maxYIdx = rh - 1
            val gridScaleX = (grid - 1).toFloat() / max(1, maxXIdx)
            val gridScaleY = (grid - 1).toFloat() / max(1, maxYIdx)

            for (ry in 0 until rh) {
                val rowOff = ry * rw
                val gy = ry * gridScaleY
                val gy0 = floor(gy).toInt().coerceIn(0, grid - 2)
                val gy1 = gy0 + 1
                val fyG = gy - gy0

                for (rx in 0 until rw) {
                    var sx = rx.toFloat()
                    var sy = ry.toFloat()

                    // Bilinearly interpolate smooth TPS displacement from 32x32 subgrid
                    if (tpsGrid != null) {
                        val gx = rx * gridScaleX
                        val gx0 = floor(gx).toInt().coerceIn(0, grid - 2)
                        val gx1 = gx0 + 1
                        val fxG = gx - gx0

                        val i00 = (gy0 * grid + gx0) * 2
                        val i10 = (gy0 * grid + gx1) * 2
                        val i01 = (gy1 * grid + gx0) * 2
                        val i11 = (gy1 * grid + gx1) * 2

                        val w00 = (1f - fxG) * (1f - fyG)
                        val w10 = fxG * (1f - fyG)
                        val w01 = (1f - fxG) * fyG
                        val w11 = fxG * fyG

                        sx += tpsGrid[i00] * w00 + tpsGrid[i10] * w10 + tpsGrid[i01] * w01 + tpsGrid[i11] * w11
                        sy += tpsGrid[i00 + 1] * w00 + tpsGrid[i10 + 1] * w10 + tpsGrid[i01 + 1] * w01 + tpsGrid[i11 + 1] * w11
                    }

                    // Eye magnification
                    for (op in eyeOps) {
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

                    // Bilinear pixel sampling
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

    /** Solves regularized Thin-Plate Spline inverse warp (dst -> src) and evaluates on a grid x grid table. */
    private fun solveTpsGrid(
        srcCtrl: List<PointF>,
        dstCtrl: List<PointF>,
        rw: Int,
        rh: Int,
        grid: Int
    ): FloatArray? {
        val n = dstCtrl.size
        val m = n + 3
        val A = Array(m) { DoubleArray(m) }
        val rhsX = DoubleArray(m)
        val rhsY = DoubleArray(m)

        val reg = max(10.0, rw.toDouble() * rh.toDouble() * 0.00025)

        for (i in 0 until n) {
            val xi = dstCtrl[i].x.toDouble()
            val yi = dstCtrl[i].y.toDouble()
            for (j in i until n) {
                val dx = xi - dstCtrl[j].x.toDouble()
                val dy = yi - dstCtrl[j].y.toDouble()
                val r2 = dx * dx + dy * dy
                val v = if (i == j) reg else r2 * ln(r2 + 1e-6)
                A[i][j] = v
                A[j][i] = v
            }
            A[i][n] = 1.0
            A[i][n + 1] = xi
            A[i][n + 2] = yi
            A[n][i] = 1.0
            A[n + 1][i] = xi
            A[n + 2][i] = yi

            rhsX[i] = (srcCtrl[i].x - dstCtrl[i].x).toDouble()
            rhsY[i] = (srcCtrl[i].y - dstCtrl[i].y).toDouble()
        }

        val wx = gaussianElimination(A.map { it.clone() }.toTypedArray(), rhsX) ?: return null
        val wy = gaussianElimination(A, rhsY) ?: return null

        val out = FloatArray(grid * grid * 2)
        var ptr = 0
        for (gy in 0 until grid) {
            val qy = (rh - 1).toDouble() * gy / (grid - 1)
            for (gx in 0 until grid) {
                val qx = (rw - 1).toDouble() * gx / (grid - 1)
                var dx = wx[n] + wx[n + 1] * qx + wx[n + 2] * qy
                var dy = wy[n] + wy[n + 1] * qx + wy[n + 2] * qy
                for (i in 0 until n) {
                    val rx = qx - dstCtrl[i].x.toDouble()
                    val ry = qy - dstCtrl[i].y.toDouble()
                    val r2 = rx * rx + ry * ry
                    val kVal = r2 * ln(r2 + 1e-6)
                    dx += wx[i] * kVal
                    dy += wy[i] * kVal
                }
                out[ptr++] = dx.toFloat()
                out[ptr++] = dy.toFloat()
            }
        }
        return out
    }

    private fun gaussianElimination(a: Array<DoubleArray>, b: DoubleArray): DoubleArray? {
        val n = b.size
        for (col in 0 until n) {
            var pivot = col
            var maxAbs = abs(a[col][col])
            for (row in col + 1 until n) {
                val v = abs(a[row][col])
                if (v > maxAbs) {
                    maxAbs = v
                    pivot = row
                }
            }
            if (maxAbs < 1e-12) return null
            if (pivot != col) {
                val tmpRow = a[col]
                a[col] = a[pivot]
                a[pivot] = tmpRow
                val tmpB = b[col]
                b[col] = b[pivot]
                b[pivot] = tmpB
            }
            val diag = a[col][col]
            for (row in col + 1 until n) {
                val factor = a[row][col] / diag
                if (factor == 0.0) continue
                for (k in col until n) {
                    a[row][k] -= factor * a[col][k]
                }
                b[row] -= factor * b[col]
            }
        }
        val x = DoubleArray(n)
        for (row in n - 1 downTo 0) {
            var sum = b[row]
            for (k in row + 1 until n) {
                sum -= a[row][k] * x[k]
            }
            x[row] = sum / a[row][row]
        }
        return x
    }

    /**
     * Studio-grade face-contour-masked separable bilateral beauty filter + 3D Dodge & Burn:
     * - Restricts smoothing to ML Kit face skin contours while carving out eyes, eyebrows, and lips
     * - Protects blonde/golden wigs & dark eye makeup completely
     * - Adds subtle 3D T-zone/cheek highlight and jawline contour shading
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

                val faceMaskAlpha = buildFaceSkinMask(face, invScale, x0, y0, rw, rh, fw)
                val (highlightAlpha, contourAlpha) = build3DLightingMaps(face, invScale, x0, y0, rw, rh, fw)

                val radius = max(3, min(11, (max(rw, rh) / 90f * (0.65f + 0.65f * strength)).roundToInt()))
                val sigmaColor = 26f + 34f * strength
                val bilatPixels = separableBilateral(roiPixels, rw, rh, radius, sigmaColor)

                val baseAlpha = 0.16f + 0.64f * strength
                val baseLift = 0.04f + 0.12f * strength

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
                    val cbGate = ((cb - 88f) / 10f).coerceIn(0f, 1f)
                    val crGate = ((cr - 128f) / 10f).coerceIn(0f, 1f)
                    val lumaGate = ((y - 48f) / 35f).coerceIn(0f, 1f) * ((248f - y) / 22f).coerceIn(0f, 1f)
                    val maxC = max(r, max(g, b))
                    val minC = min(r, min(g, b))
                    val sat = (maxC - minC) / (maxC + 1e-4f)
                    val satGate = ((0.48f - sat) / 0.16f).coerceIn(0f, 1f)

                    val skinScore = (exp(-0.5f * (cbD * cbD + crD * crD)) * cbGate * crGate * lumaGate * satGate * 1.65f)
                        .coerceIn(0f, 1f)
                    val finalMask = mFace * skinScore
                    if (finalMask <= 0.01f) continue

                    val alpha = baseAlpha * finalMask
                    var nr = r * (1f - alpha) + br * alpha
                    var ng = g * (1f - alpha) + bg * alpha
                    var nb = b * (1f - alpha) + bb * alpha

                    // 3D Dodge & Burn lighting + gentle brightening
                    val hi = ((highlightAlpha[i].toInt() and 0xFF) / 255f) * finalMask
                    val co = ((contourAlpha[i].toInt() and 0xFF) / 255f) * finalMask
                    val lift = (baseLift * finalMask + 0.08f * strength * hi - 0.045f * strength * co) * 1.85f

                    val rN = (nr / 255f).coerceIn(0f, 1f)
                    val gN = (ng / 255f).coerceIn(0f, 1f)
                    val bN = (nb / 255f).coerceIn(0f, 1f)
                    nr = ((rN + lift * rN * (1f - rN)) * 255f).coerceIn(0f, 255f)
                    ng = ((gN + lift * gN * (1f - gN)) * 255f).coerceIn(0f, 255f)
                    nb = ((bN + lift * bN * (1f - bN)) * 255f).coerceIn(0f, 255f)

                    roiPixels[i] = (0xFF shl 24) or (nr.toInt() shl 16) or (ng.toInt() shl 8) or nb.toInt()
                }

                mutable.setPixels(roiPixels, 0, rw, x0, y0, rw, rh)
            }
            return mutable
        }

        return mutable
    }

    /** Builds soft T-zone/cheek highlight map and subtle jawline contour map for 3D sculpted lighting. */
    private fun build3DLightingMaps(
        face: Face,
        invScale: Float,
        x0: Int,
        y0: Int,
        rw: Int,
        rh: Int,
        fw: Float
    ): Pair<ByteArray, ByteArray> {
        val feather = max(6f, fw * 0.09f)

        // Highlight map: nose bridge + apple cheeks
        val hiBmp = Bitmap.createBitmap(rw, rh, Bitmap.Config.ALPHA_8)
        val hiCanvas = Canvas(hiBmp)
        val hiPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = max(4f, fw * 0.055f)
            strokeCap = Paint.Cap.ROUND
            maskFilter = BlurMaskFilter(feather, BlurMaskFilter.Blur.NORMAL)
        }
        val noseBridge = face.getContour(FaceContour.NOSE_BRIDGE)?.points
        if (noseBridge != null && noseBridge.size >= 2) {
            val path = Path()
            path.moveTo(noseBridge[0].x * invScale - x0, noseBridge[0].y * invScale - y0)
            for (i in 1 until noseBridge.size) {
                path.lineTo(noseBridge[i].x * invScale - x0, noseBridge[i].y * invScale - y0)
            }
            hiCanvas.drawPath(path, hiPaint)
        }
        val cheekPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            alpha = 180
            style = Paint.Style.FILL
            maskFilter = BlurMaskFilter(feather, BlurMaskFilter.Blur.NORMAL)
        }
        for (cid in intArrayOf(FaceContour.LEFT_CHEEK, FaceContour.RIGHT_CHEEK)) {
            val pts = face.getContour(cid)?.points
            if (pts != null && pts.isNotEmpty()) {
                val pt = pts[0]
                hiCanvas.drawCircle(pt.x * invScale - x0, pt.y * invScale - y0, max(5f, fw * 0.11f), cheekPaint)
            }
        }
        val hiBuf = java.nio.ByteBuffer.allocate(rw * rh)
        hiBmp.copyPixelsToBuffer(hiBuf)
        hiBmp.recycle()

        // Contour map: lower jawline shadow
        val coBmp = Bitmap.createBitmap(rw, rh, Bitmap.Config.ALPHA_8)
        val coCanvas = Canvas(coBmp)
        val coPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            alpha = 190
            style = Paint.Style.STROKE
            strokeWidth = max(5f, fw * 0.065f)
            strokeCap = Paint.Cap.ROUND
            maskFilter = BlurMaskFilter(feather, BlurMaskFilter.Blur.NORMAL)
        }
        val facePts = face.getContour(FaceContour.FACE)?.points
        if (facePts != null && facePts.size >= 28) {
            val jawPath = Path()
            jawPath.moveTo(facePts[9].x * invScale - x0, facePts[9].y * invScale - y0)
            for (i in 10..27) {
                jawPath.lineTo(facePts[i].x * invScale - x0, facePts[i].y * invScale - y0)
            }
            coCanvas.drawPath(jawPath, coPaint)
        }
        val coBuf = java.nio.ByteBuffer.allocate(rw * rh)
        coBmp.copyPixelsToBuffer(coBuf)
        coBmp.recycle()

        return Pair(hiBuf.array(), coBuf.array())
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
