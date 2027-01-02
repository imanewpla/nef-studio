package com.nefstudio.app

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.exifinterface.media.ExifInterface
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cbrt
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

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
    val skinTone: String = "clear", // "clear" | "natural" | "warm"
    val eyeBright: Int = 0,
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
    val skinTone: String = "clear",
    val eyeBright: Int = 0,
    val slimFace: Int = 0,
    val bigEyes: Int = 0,
    val chinReshape: Int = 0,
    val slimNose: Int = 0,
    val facesDetected: Int = 0
)

data class FolderImageItem(
    val uri: Uri,
    val name: String,
    val size: Long,
    val isRaw: Boolean,
    val ext: String,
    var selected: Boolean = false
)

private data class NeckZone(
    val cx: Float,
    val cy: Float,
    val rx: Float,
    val ry: Float
)

private data class EyeWarpOp(
    val cx: Float,
    val cy: Float,
    val ux: Float,
    val uy: Float,
    val vx: Float,
    val vy: Float,
    val rSq: Float,
    val eyesAmt: Float
)

object NefConverter {

    // MediaPipe 478 Face + Iris Mesh anatomical landmark subsets (identical to Python backend)
    private val MP_FACE_OVAL = intArrayOf(
        10, 338, 297, 332, 284, 251, 389, 356, 454, 323, 361, 288,
        397, 365, 379, 378, 400, 377, 152, 148, 176, 149, 150, 136,
        172, 58, 132, 93, 234, 127, 162, 21, 54, 103, 67, 109
    )
    private val MP_LEFT_EYE = intArrayOf(33, 7, 163, 144, 145, 153, 154, 155, 133, 173, 157, 158, 159, 160, 161, 246)
    private val MP_RIGHT_EYE = intArrayOf(362, 382, 381, 380, 374, 373, 390, 249, 263, 466, 388, 387, 386, 385, 384, 398)
    private val MP_LEFT_BROW = intArrayOf(70, 63, 105, 66, 107, 55, 65, 52, 53, 46)
    private val MP_RIGHT_BROW = intArrayOf(300, 293, 334, 296, 336, 285, 295, 282, 283, 276)
    private val MP_LIPS = intArrayOf(61, 146, 91, 181, 84, 17, 314, 405, 321, 375, 291, 409, 270, 269, 267, 0, 37, 39, 40, 185)
    private val MP_LIPS_INNER = intArrayOf(78, 95, 88, 178, 87, 14, 317, 402, 318, 324, 308, 415, 310, 311, 312, 13, 82, 81, 80, 191)

    private val MP_LEFT_TEAR_TROUGH = intArrayOf(130, 226, 111, 117, 118, 119, 120, 121, 128, 245)
    private val MP_RIGHT_TEAR_TROUGH = intArrayOf(359, 446, 340, 346, 347, 348, 349, 350, 357, 465)
    private val MP_LEFT_NASOLABIAL = intArrayOf(203, 206, 216, 212, 202, 57, 43)
    private val MP_RIGHT_NASOLABIAL = intArrayOf(423, 426, 436, 432, 422, 287, 273)
    private val MP_PERIORAL_RING = intArrayOf(
        57, 186, 92, 165, 167, 164, 393, 391, 322, 410, 287,
        432, 436, 426, 423, 327, 326, 2, 97, 98, 203, 206, 216, 212
    )
    private val MP_MENTOLABIAL_CREASE = intArrayOf(57, 43, 106, 182, 83, 18, 313, 406, 335, 273, 287)
    private val MP_CHEEK_SAMPLES = intArrayOf(
        117, 118, 119, 101, 36, 205, 187, 123,
        346, 347, 348, 330, 266, 425, 411, 352,
        6, 197, 195, 151, 9
    )
    private val MP_NOSTRIL_ZONE = intArrayOf(48, 64, 98, 2, 327, 294, 278, 1)

    // Precomputed sRGB -> Linear LUT for fast CIE LAB conversions
    private val SRGB_TO_LIN = FloatArray(256) { c ->
        val u = c / 255f
        if (u <= 0.04045f) u / 12.92f else ((u + 0.055f) / 1.055f).pow(2.4f)
    }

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
        val rawExt = displayName.substringAfterLast('.', "nef").lowercase().ifBlank { "nef" }
        val outputName = "$stem.jpg"

        val tempRaw = File(context.cacheDir, "raw_${System.nanoTime()}.$rawExt")
        val tempJpg = File(context.cacheDir, "out_${System.nanoTime()}.jpg")

        try {
            // 1. Copy source URI to temporary file for reliable EXIF + RAW decoding
            context.contentResolver.openInputStream(sourceUri)?.use { input ->
                FileOutputStream(tempRaw).use { output ->
                    input.copyTo(output)
                }
            } ?: throw IllegalStateException("无法读取所选文件")

            val originalSize = tempRaw.length()

            // 2. Read EXIF from source RAW
            val sourceExif = runCatching { ExifInterface(tempRaw.absolutePath) }.getOrNull()
            val orientation = sourceExif?.getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            ) ?: ExifInterface.ORIENTATION_NORMAL

            // 3. Decode camera RAW using Android RAW codec + embedded full-res JPEG fallback
            var bitmap = decodeNikonRaw(tempRaw)
                ?: throw IllegalArgumentException("无法解析该文件，请确认是有效的相机 RAW 文件（支持 NEF/CR2/CR3/ARW/RAF/ORF/RW2/DNG 等）")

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

            val beautyLevel = settings.beautyLevel.coerceIn(0, 100)
            val skinTone = if (settings.skinTone in listOf("clear", "natural", "warm")) settings.skinTone else "clear"
            val eyeBright = settings.eyeBright.coerceIn(0, 100)
            val slimFace = settings.slimFace.coerceIn(0, 100)
            val bigEyes = settings.bigEyes.coerceIn(0, 100)
            val chinReshape = settings.chinReshape.coerceIn(0, 100)
            val slimNose = settings.slimNose.coerceIn(0, 100)

            // 6. Super Beauty v2.0 8-Stage Commercial Portrait Engine (478-pt MediaPipe Face + Iris Mesh)
            var facesDetected = 0
            if (beautyLevel > 0 || eyeBright > 0 || slimFace > 0 || bigEyes > 0 || chinReshape > 0 || slimNose > 0) {
                val (processed, fCount) = runCatching {
                    applyPortraitStudio(
                        context = context,
                        src = bitmap,
                        beautyLevel = beautyLevel,
                        skinTone = skinTone,
                        eyeBright = eyeBright,
                        slimFace = slimFace,
                        bigEyes = bigEyes,
                        chinReshape = chinReshape,
                        slimNose = slimNose
                    )
                }.getOrElse { Pair(bitmap, 0) }
                facesDetected = fCount
                if (processed !== bitmap) {
                    bitmap.recycle()
                    bitmap = processed
                }
            }

            val outW = bitmap.width
            val outH = bitmap.height

            // 7. Compress to JPEG
            FileOutputStream(tempJpg).use { fos ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, settings.quality.coerceIn(50, 100), fos)
            }

            // Create small thumbnail for UI list before recycling full bitmap
            val thumb = createThumbnail(bitmap)
            bitmap.recycle()

            // 8. Copy EXIF metadata into output JPEG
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
                skinTone = skinTone,
                eyeBright = eyeBright,
                slimFace = slimFace,
                bigEyes = bigEyes,
                chinReshape = chinReshape,
                slimNose = slimNose,
                facesDetected = facesDetected
            )
        } finally {
            tempRaw.delete()
            tempJpg.delete()
        }
    }

    /** Detects 478 2D pixel landmarks (0..477 including 10 iris points) per face via MediaPipe FaceLandmarker. */
    private fun detectFaces478(context: Context, src: Bitmap): List<FloatArray> {
        val w = src.width
        val h = src.height
        val detScale = min(1f, 1600f / max(w, h).toFloat())
        var detBitmap = if (detScale < 0.99f) {
            Bitmap.createScaledBitmap(
                src,
                max(1, (w * detScale).roundToInt()),
                max(1, (h * detScale).roundToInt()),
                true
            )
        } else {
            src
        }
        if (detBitmap.config != Bitmap.Config.ARGB_8888) {
            val copy = detBitmap.copy(Bitmap.Config.ARGB_8888, false)
            if (detBitmap !== src) detBitmap.recycle()
            detBitmap = copy
        }

        val baseOpts = BaseOptions.builder()
            .setModelAssetPath("face_landmarker.task")
            .build()
        val options = FaceLandmarker.FaceLandmarkerOptions.builder()
            .setBaseOptions(baseOpts)
            .setRunningMode(RunningMode.IMAGE)
            .setNumFaces(8)
            .setMinFaceDetectionConfidence(0.3f)
            .setMinFacePresenceConfidence(0.3f)
            .build()

        val landmarker = FaceLandmarker.createFromOptions(context, options)
        try {
            val mpImage = BitmapImageBuilder(detBitmap).build()
            val result = landmarker.detect(mpImage)
            val landmarksList = result.faceLandmarks()
            val out = ArrayList<FloatArray>(landmarksList.size)
            for (faceLms in landmarksList) {
                if (faceLms.size < 468) continue
                val arr = FloatArray(faceLms.size * 2)
                for (i in faceLms.indices) {
                    val lm = faceLms[i]
                    arr[i * 2] = lm.x() * w
                    arr[i * 2 + 1] = lm.y() * h
                }
                out.add(arr)
            }
            return out
        } finally {
            runCatching { landmarker.close() }
            if (detBitmap !== src) detBitmap.recycle()
        }
    }

    /**
     * Super Beauty v2.0 Commercial 8-Stage Portrait Pipeline:
     * Stage A (pre-warp at 100% landmark alignment):
     *   1. Per-person CIE LAB skin segmentation (protects blonde wigs, white lace, dark hats, eyeliner/lips)
     *   2. Automatic spot/acne/blemish healing
     *   3. Tear-trough, nasolabial fold, chin crease & upper-lip greenish mustache cast eraser
     *   4. 3-band normalized wavelet frequency separation (retains real pores, removes blotches)
     *   5. 3D Dodge & Burn contouring + selectable skin tone (clear / natural / warm)
     *   6. 478-pt iris ring brightening, limbal ring, catchlight pop, sclera clarifying & hydrated lip gloss
     * Stage B:
     *   7. 5-tap circularly smoothed Heart/Oval Aesthetic Envelope + 3D small-face + golden 3-thirds TPS warp + upper-arch awakened eyes
     * Stage C:
     *   8. Fast multi-scale neck & exposed body skin harmonization
     */
    private fun applyPortraitStudio(
        context: Context,
        src: Bitmap,
        beautyLevel: Int,
        skinTone: String,
        eyeBright: Int,
        slimFace: Int,
        bigEyes: Int,
        chinReshape: Int,
        slimNose: Int
    ): Pair<Bitmap, Int> {
        val bStr = beautyLevel / 100f
        val eStr = eyeBright / 100f
        val slim = slimFace / 100f
        val eyesAmt = bigEyes / 100f
        val chin = chinReshape / 100f
        val noseAmt = slimNose / 100f

        val mutable = if (src.isMutable && src.config == Bitmap.Config.ARGB_8888) {
            src
        } else {
            src.copy(Bitmap.Config.ARGB_8888, true)
        }

        val faces = runCatching { detectFaces478(context, mutable) }.getOrDefault(emptyList())
        if (faces.isEmpty()) {
            if (bStr > 0f) {
                applyGlobalSkinFallback(mutable, bStr, skinTone)
            }
            return Pair(mutable, 0)
        }

        val w = mutable.width
        val h = mutable.height
        val neckZones = ArrayList<NeckZone>(faces.size)
        var anyFaceRetouched = false

        for (pts in faces) {
            val nPts = pts.size / 2
            var minX = Float.MAX_VALUE
            var minY = Float.MAX_VALUE
            var maxX = -Float.MAX_VALUE
            var maxY = -Float.MAX_VALUE
            for (idx in MP_FACE_OVAL) {
                val px = pts[idx * 2]
                val py = pts[idx * 2 + 1]
                if (px < minX) minX = px
                if (py < minY) minY = py
                if (px > maxX) maxX = px
                if (py > maxY) maxY = py
            }
            val fw = maxX - minX
            val fh = maxY - minY
            val pad = (max(fw, fh) * 0.45f).roundToInt()
            val x0 = max(0, minX.toInt() - pad)
            val y0 = max(0, minY.toInt() - pad)
            val x1 = min(w, maxX.toInt() + pad)
            val y1 = min(h, maxY.toInt() + pad)
            val rw = x1 - x0
            val rh = y1 - y0
            if (rw < 32 || rh < 32) continue

            val lx = FloatArray(nPts) { i -> pts[i * 2] - x0 }
            val ly = FloatArray(nPts) { i -> pts[i * 2 + 1] - y0 }

            val topX = lx[10]
            val topY = ly[10]
            val chinX = lx[152]
            val chinY = ly[152]
            val axisVx = chinX - topX
            val axisVy = chinY - topY
            val axisLen = hypot(axisVx.toDouble(), axisVy.toDouble()).toFloat() + 1e-5f
            val vx = axisVx / axisLen
            val vy = axisVy / axisLen
            val ux = -vy
            val uy = vx

            neckZones.add(
                NeckZone(
                    cx = pts[152 * 2] + vx * (fh * 0.36f),
                    cy = pts[152 * 2 + 1] + vy * (fh * 0.36f),
                    rx = fw * 0.62f,
                    ry = fh * 0.55f
                )
            )

            var roiPixels = IntArray(rw * rh)
            mutable.getPixels(roiPixels, 0, rw, x0, y0, rw, rh)

            // STAGE A: Pre-warp Skin Retouching, Groove/Mustache Eraser, 3D Dodge & Burn, Eye/Lip Brilliance
            if (bStr > 0f || eStr > 0f) {
                retouchRoiStageA(
                    roiPixels = roiPixels,
                    rw = rw,
                    rh = rh,
                    lx = lx,
                    ly = ly,
                    fw = fw,
                    bStr = bStr,
                    eStr = eStr,
                    skinTone = skinTone
                )
                anyFaceRetouched = true
            }

            // STAGE B: Craniofacial Heart/Oval Envelope & Golden 3-Thirds TPS Sculpting
            if (slim > 0f || chin > 0f || noseAmt > 0f || eyesAmt > 0f) {
                roiPixels = sculptRoiStageB(
                    srcRoi = roiPixels,
                    rw = rw,
                    rh = rh,
                    lx = lx,
                    ly = ly,
                    fw = fw,
                    fh = fh,
                    topX = topX,
                    topY = topY,
                    axisLen = axisLen,
                    ux = ux,
                    uy = uy,
                    vx = vx,
                    vy = vy,
                    slim = slim,
                    chin = chin,
                    noseAmt = noseAmt,
                    eyesAmt = eyesAmt
                )
            }

            mutable.setPixels(roiPixels, 0, rw, x0, y0, rw, rh)
        }

        // STAGE C: Fast Row-Streamed Multi-Scale Neck & Exposed Body Skin Harmonization
        if (bStr > 0f && anyFaceRetouched) {
            harmonizeNeckBodyStageC(mutable, faces, neckZones, bStr, skinTone)
        }

        return Pair(mutable, faces.size)
    }

    /** Executes Stage A directly on ROI (or detail-preserving 1440px pyramid on huge 45MP close-up ROIs). */
    private fun retouchRoiStageA(
        roiPixels: IntArray,
        rw: Int,
        rh: Int,
        lx: FloatArray,
        ly: FloatArray,
        fw: Float,
        bStr: Float,
        eStr: Float,
        skinTone: String
    ) {
        val maxDim = max(rw, rh)
        if (maxDim <= 1440) {
            val n = rw * rh
            val LCh = FloatArray(n)
            val ACh = FloatArray(n)
            val BCh = FloatArray(n)
            rgbPixelsToLab(roiPixels, LCh, ACh, BCh)
            runStageACore(LCh, ACh, BCh, rw, rh, lx, ly, fw, bStr, eStr, skinTone)
            labToRgbPixels(LCh, ACh, BCh, roiPixels)
            return
        }

        // Memory-safe 45MP close-up pyramid path: run smooth Stage A on <=1440px grid & keep 100% native 45MP micro-pores
        val scale = 1440f / maxDim.toFloat()
        val ww = max(32, (rw * scale).roundToInt())
        val wh = max(32, (rh * scale).roundToInt())
        val smallBmp = Bitmap.createBitmap(rw, rh, Bitmap.Config.ARGB_8888)
        smallBmp.setPixels(roiPixels, 0, rw, 0, 0, rw, rh)
        val scaledBmp = Bitmap.createScaledBitmap(smallBmp, ww, wh, true)
        smallBmp.recycle()

        val wn = ww * wh
        val wPixels = IntArray(wn)
        scaledBmp.getPixels(wPixels, 0, ww, 0, 0, ww, wh)
        scaledBmp.recycle()

        val LOrigW = FloatArray(wn)
        val AOrigW = FloatArray(wn)
        val BOrigW = FloatArray(wn)
        rgbPixelsToLab(wPixels, LOrigW, AOrigW, BOrigW)

        val LWork = LOrigW.copyOf()
        val AWork = AOrigW.copyOf()
        val BWork = BOrigW.copyOf()
        val wlx = FloatArray(lx.size) { i -> lx[i] * scale }
        val wly = FloatArray(ly.size) { i -> ly[i] * scale }

        runStageACore(LWork, AWork, BWork, ww, wh, wlx, wly, fw * scale, bStr, eStr, skinTone)

        val deltaLW = FloatArray(wn) { i -> LWork[i] - LOrigW[i] }
        val deltaAW = FloatArray(wn) { i -> AWork[i] - AOrigW[i] }
        val deltaBW = FloatArray(wn) { i -> BWork[i] - BOrigW[i] }

        // Apply smooth LAB retouch deltas onto native full-resolution pixels
        val sxScale = (ww - 1).toFloat() / max(1, rw - 1)
        val syScale = (wh - 1).toFloat() / max(1, rh - 1)
        val labTmp = FloatArray(3)
        for (y in 0 until rh) {
            val gy = y * syScale
            val y0i = floor(gy).toInt().coerceIn(0, wh - 2)
            val fy = gy - y0i
            val rowOff = y * rw
            for (x in 0 until rw) {
                val gx = x * sxScale
                val x0i = floor(gx).toInt().coerceIn(0, ww - 2)
                val fx = gx - x0i

                val dL = bilerp(deltaLW, ww, x0i, y0i, fx, fy)
                val dA = bilerp(deltaAW, ww, x0i, y0i, fx, fy)
                val dB = bilerp(deltaBW, ww, x0i, y0i, fx, fy)
                if (abs(dL) < 0.08f && abs(dA) < 0.08f && abs(dB) < 0.08f) continue

                rgbIntToLabSingle(roiPixels[rowOff + x], labTmp)
                val nl = (labTmp[0] + dL).coerceIn(0f, 255f)
                val na = (labTmp[1] + dA).coerceIn(0f, 255f)
                val nb = (labTmp[2] + dB).coerceIn(0f, 255f)
                roiPixels[rowOff + x] = labSingleToRgbInt(nl, na, nb)
            }
        }
    }

    /** Core 478-landmark Stage A LAB retouching engine (1:1 mathematical match with Python v2.0). */
    private fun runStageACore(
        LCh: FloatArray,
        ACh: FloatArray,
        BCh: FloatArray,
        rw: Int,
        rh: Int,
        lx: FloatArray,
        ly: FloatArray,
        fw: Float,
        bStr: Float,
        eStr: Float,
        skinTone: String
    ) {
        val n = rw * rh

        // 1. Sample per-person clean cheek/forehead LAB skin reference
        val sampleLs = ArrayList<Float>(MP_CHEEK_SAMPLES.size)
        val sampleAs = ArrayList<Float>(MP_CHEEK_SAMPLES.size)
        val sampleBs = ArrayList<Float>(MP_CHEEK_SAMPLES.size)
        val sr = max(2, (fw * 0.025f).roundToInt())
        for (sIdx in MP_CHEEK_SAMPLES) {
            if (sIdx >= lx.size) continue
            val sxi = lx[sIdx].roundToInt()
            val syi = ly[sIdx].roundToInt()
            if (sxi in sr until (rw - sr) && syi in sr until (rh - sr)) {
                var sumL = 0f
                var sumA = 0f
                var sumB = 0f
                var cnt = 0
                for (py in (syi - sr)..(syi + sr)) {
                    val off = py * rw
                    for (px in (sxi - sr)..(sxi + sr)) {
                        val lv = LCh[off + px]
                        val av = ACh[off + px]
                        val bv = BCh[off + px]
                        val chr = hypot((av - 128f).toDouble(), (bv - 128f).toDouble()).toFloat()
                        if (lv > 55f && lv < 238f && bv < 156f && chr > 4.5f) {
                            sumL += lv
                            sumA += av
                            sumB += bv
                            cnt++
                        }
                    }
                }
                if (cnt > 0) {
                    sampleLs.add(sumL / cnt)
                    sampleAs.add(sumA / cnt)
                    sampleBs.add(sumB / cnt)
                }
            }
        }
        val LRef = if (sampleLs.isNotEmpty()) medianOf(sampleLs) else 165f
        val ARef = if (sampleAs.isNotEmpty()) medianOf(sampleAs) else 138f
        val BRef = if (sampleBs.isNotEmpty()) medianOf(sampleBs) else 140f

        // 2. Build precision skin & feature protection masks
        val ovalSoft = rasterizeMask(rw, rh) { canvas, paint ->
            paint.style = Paint.Style.FILL
            paint.alpha = 255
            canvas.drawPath(buildPolyPath(lx, ly, MP_FACE_OVAL, true), paint)
        }
        fastBlurInPlace(ovalSoft, rw, rh, oddK(min(45f, fw * 0.055f), 5))

        val eyeBrowProtect = rasterizeMask(rw, rh) { canvas, paint ->
            paint.style = Paint.Style.FILL_AND_STROKE
            paint.strokeWidth = max(2f, fw * 0.016f)
            paint.alpha = 255
            canvas.drawPath(buildPolyPath(lx, ly, MP_LEFT_EYE, true), paint)
            canvas.drawPath(buildPolyPath(lx, ly, MP_RIGHT_EYE, true), paint)
            paint.style = Paint.Style.FILL
            canvas.drawPath(buildPolyPath(lx, ly, MP_LEFT_BROW, true), paint)
            canvas.drawPath(buildPolyPath(lx, ly, MP_RIGHT_BROW, true), paint)
        }
        fastBlurInPlace(eyeBrowProtect, rw, rh, oddK(min(25f, fw * 0.018f), 3))

        val lipProtect = rasterizeMask(rw, rh) { canvas, paint ->
            paint.style = Paint.Style.FILL
            paint.alpha = 255
            canvas.drawPath(buildPolyPath(lx, ly, MP_LIPS, true), paint)
        }
        fastBlurInPlace(lipProtect, rw, rh, oddK(min(19f, fw * 0.012f), 3))

        val nostrilZone = rasterizeMask(rw, rh) { canvas, paint ->
            paint.style = Paint.Style.FILL
            paint.alpha = 255
            canvas.drawPath(buildPolyPath(lx, ly, MP_NOSTRIL_ZONE, true), paint)
        }

        val refChroma = max(6f, hypot((ARef - 128f).toDouble(), (BRef - 128f).toDouble()).toFloat())
        val darkFloor = max(42f, LRef - 80f)
        val skinGuard = FloatArray(n)
        for (i in 0 until n) {
            val lv = LCh[i]
            val av = ACh[i]
            val bv = BCh[i]
            val dA = av - ARef
            val dB = bv - BRef
            val chr = hypot((av - 128f).toDouble(), (bv - 128f).toDouble()).toFloat()

            val yellowWigGuard = (1f - max(0f, dB - 9.5f) / 8.5f).coerceIn(0f, 1f)
            val whiteLaceGuard = (1f - ((refChroma * 0.44f - chr) / 3.2f).coerceIn(0f, 1f) *
                    ((lv - LRef - 6f) / 16f).coerceIn(0f, 1f)).coerceIn(0f, 1f)
            val darkObjGuard = ((lv - darkFloor) / 24f).coerceIn(0f, 1f)
            val colorDist = hypot((dA / 18f).toDouble(), (dB / 18f).toDouble()).toFloat()
            val chromaGuard = (1.50f - 0.55f * colorDist).coerceIn(0f, 1f)

            skinGuard[i] = yellowWigGuard * whiteLaceGuard * darkObjGuard * chromaGuard
        }
        fastBlurInPlace(skinGuard, rw, rh, oddK(min(25f, fw * 0.018f), 3))

        val mSkin = FloatArray(n)
        for (i in 0 until n) {
            val nostrilDark = nostrilZone[i] * ((95f - LCh[i]) / 22f).coerceIn(0f, 1f)
            val protect = (max(eyeBrowProtect[i], lipProtect[i]) + nostrilDark).coerceIn(0f, 1f)
            mSkin[i] = (ovalSoft[i] * skinGuard[i] * (1f - protect)).coerceIn(0f, 1f)
        }

        if (bStr > 0f) {
            // Step A1: Automatic spot / acne / blemish healing
            val kSpot = oddK(fw * 0.042f, 5)
            val LSpot = normBlur(LCh, mSkin, rw, rh, kSpot)
            val ASpot = normBlur(ACh, mSkin, rw, rh, kSpot)
            val BSpot = normBlur(BCh, mSkin, rw, rh, kSpot)
            val bMult = min(1f, bStr * 1.35f)
            for (i in 0 until n) {
                val ms = mSkin[i]
                if (ms <= 0.005f) continue
                val diffL = LSpot[i] - LCh[i]
                val darkBlem = ((diffL - 3.2f) / 9.5f).coerceIn(0f, 1f) * ((26f - diffL) / 12f).coerceIn(0f, 1f)
                val redBlem = ((ACh[i] - ASpot[i] - 2.8f) / 6.5f).coerceIn(0f, 1f)
                val bw = (max(darkBlem, redBlem) * ms * bMult).coerceIn(0f, 0.92f)
                if (bw > 0.001f) {
                    LCh[i] = LCh[i] * (1f - bw) + LSpot[i] * bw
                    ACh[i] = ACh[i] * (1f - bw * 0.85f) + ASpot[i] * (bw * 0.85f)
                    BCh[i] = BCh[i] * (1f - bw * 0.65f) + BSpot[i] * (bw * 0.65f)
                }
            }

            // Step A2: Tear troughs, nasolabial folds, mentolabial crease & upper-lip mustache cast eraser
            val troughTh = max(2f, fw * 0.050f)
            val nasoTh = max(3f, fw * 0.062f)
            val grooveMask = rasterizeMask(rw, rh) { canvas, paint ->
                paint.style = Paint.Style.STROKE
                paint.strokeCap = Paint.Cap.ROUND
                paint.strokeJoin = Paint.Join.ROUND
                paint.strokeWidth = troughTh
                paint.alpha = 235
                canvas.drawPath(buildPolyPath(lx, ly, MP_LEFT_TEAR_TROUGH, false), paint)
                canvas.drawPath(buildPolyPath(lx, ly, MP_RIGHT_TEAR_TROUGH, false), paint)
                paint.alpha = 204
                canvas.drawPath(buildPolyPath(lx, ly, MP_MENTOLABIAL_CREASE, false), paint)
                paint.strokeWidth = nasoTh
                paint.alpha = 242
                canvas.drawPath(buildPolyPath(lx, ly, MP_LEFT_NASOLABIAL, false), paint)
                canvas.drawPath(buildPolyPath(lx, ly, MP_RIGHT_NASOLABIAL, false), paint)
            }
            fastBlurInPlace(grooveMask, rw, rh, oddK(fw * 0.08f, 7))

            val perioralMask = rasterizeMask(rw, rh) { canvas, paint ->
                paint.style = Paint.Style.FILL
                paint.alpha = 230
                canvas.drawPath(buildPolyPath(lx, ly, MP_PERIORAL_RING, true), paint)
            }
            fastBlurInPlace(perioralMask, rw, rh, oddK(fw * 0.055f, 5))

            val kEnv = oddK(fw * 0.21f, 13)
            val LEnv = normBlur(LCh, mSkin, rw, rh, kEnv)
            val AEnv = normBlur(ACh, mSkin, rw, rh, kEnv)
            val BEnv = normBlur(BCh, mSkin, rw, rh, kEnv)

            for (i in 0 until n) {
                val ms = mSkin[i]
                if (ms <= 0.005f) continue
                val gTot = max(grooveMask[i], perioralMask[i]) * ms
                if (gTot <= 0.005f) continue

                val targetLGroove = max(LEnv[i], min(LRef - 2f, LEnv[i] + 9f))
                val shadowDip = max(0f, targetLGroove - LCh[i])
                val fillAmt = (0.85f * bStr * gTot).coerceIn(0f, 0.86f)
                LCh[i] += shadowDip * fillAmt

                val targetA = max(AEnv[i], ARef - 1f)
                val coolCastDip = max(0f, targetA - ACh[i])
                ACh[i] += coolCastDip * (0.85f * bStr * gTot).coerceIn(0f, 0.88f)
                BCh[i] += (BEnv[i] - BCh[i]) * (0.45f * bStr * gTot).coerceIn(0f, 0.55f)
            }

            // Step A3: 3-Band Normalized Wavelet Frequency Separation + Chroma Unification
            val kFine = oddK(fw * 0.020f, 3)
            val kMid = oddK(fw * 0.10f, 7)
            val LLow1 = normBlur(LCh, mSkin, rw, rh, kFine)
            val LLow2 = normBlur(LLow1, mSkin, rw, rh, kMid)
            val ASmooth = normBlur(ACh, mSkin, rw, rh, kMid)
            val BSmooth = normBlur(BCh, mSkin, rw, rh, kMid)

            val invEdgeDen = 1f / (11.5f + 10f * bStr)
            val baseMidAtt = 0.22f + 0.66f * bStr
            val baseHighAtt = 0.10f + 0.22f * bStr
            val baseEvenW = 0.20f + 0.48f * bStr

            for (i in 0 until n) {
                val ms = mSkin[i]
                if (ms <= 0.005f) continue
                val bandHigh = LCh[i] - LLow1[i]
                val bandMid = LLow1[i] - LLow2[i]
                val tEdge = bandMid * invEdgeDen
                val edgeGuard = exp(-(tEdge * tEdge))
                val midAtt = baseMidAtt * ms * edgeGuard
                val highAtt = baseHighAtt * ms
                LCh[i] = LLow2[i] + bandMid * (1f - midAtt) + bandHigh * (1f - highAtt)

                val ew = baseEvenW * ms
                ACh[i] = ACh[i] * (1f - ew) + ASmooth[i] * ew
                BCh[i] = BCh[i] * (1f - ew) + BSmooth[i] * ew
            }

            // Step A4: Studio 3D Dodge & Burn Contouring + Selectable Skin Tone Style
            val hiMap = rasterizeMask(rw, rh) { canvas, paint ->
                paint.style = Paint.Style.STROKE
                paint.strokeCap = Paint.Cap.ROUND
                paint.strokeWidth = max(2f, fw * 0.030f)
                paint.alpha = 242
                canvas.drawPath(buildPolyPath(lx, ly, intArrayOf(168, 6, 197, 195, 5), false), paint)
                paint.style = Paint.Style.FILL
                paint.alpha = 255
                canvas.drawCircle(lx[4], ly[4], max(2f, fw * 0.026f), paint)
                paint.alpha = 166
                canvas.drawPath(buildPolyPath(lx, ly, intArrayOf(111, 121, 205, 118), true), paint)
                canvas.drawPath(buildPolyPath(lx, ly, intArrayOf(340, 350, 425, 347), true), paint)
                paint.alpha = 122
                canvas.drawCircle(lx[151], ly[151], max(4f, fw * 0.10f), paint)
                paint.alpha = 115
                canvas.drawCircle(0.5f * (lx[18] + lx[152]), 0.5f * (ly[18] + ly[152]), max(3f, fw * 0.062f), paint)
            }
            fastBlurInPlace(hiMap, rw, rh, oddK(fw * 0.125f, 9))

            val burnMap = rasterizeMask(rw, rh) { canvas, paint ->
                paint.style = Paint.Style.STROKE
                paint.strokeCap = Paint.Cap.ROUND
                paint.strokeJoin = Paint.Join.ROUND
                paint.strokeWidth = max(2f, fw * 0.025f)
                paint.alpha = 112
                canvas.drawPath(buildPolyPath(lx, ly, intArrayOf(193, 122, 196, 3), false), paint)
                canvas.drawPath(buildPolyPath(lx, ly, intArrayOf(417, 351, 419, 248), false), paint)
                paint.strokeWidth = max(3f, fw * 0.055f)
                paint.alpha = 199
                val jawSlice = MP_FACE_OVAL.sliceArray(8..28)
                canvas.drawPath(buildPolyPath(lx, ly, jawSlice, false), paint)
            }
            fastBlurInPlace(burnMap, rw, rh, oddK(fw * 0.135f, 9))

            val blushMap = if (skinTone == "warm") {
                rasterizeMask(rw, rh) { canvas, paint ->
                    paint.style = Paint.Style.FILL
                    paint.alpha = 255
                    val br = max(5f, fw * 0.13f)
                    canvas.drawCircle(lx[118], ly[118], br, paint)
                    canvas.drawCircle(lx[347], ly[347], br, paint)
                }.also { fastBlurInPlace(it, rw, rh, oddK(fw * 0.18f, 9)) }
            } else {
                null
            }

            val baseLift = when (skinTone) {
                "clear" -> 0.055f + 0.145f * bStr
                "warm" -> 0.045f + 0.125f * bStr
                else -> 0.038f + 0.110f * bStr
            }

            for (i in 0 until n) {
                val ms = mSkin[i]
                if (ms <= 0.004f) continue
                when (skinTone) {
                    "clear" -> {
                        val excessY = max(0f, BCh[i] - 136.5f)
                        BCh[i] -= excessY * (0.30f * bStr) * ms
                        ACh[i] += (1.2f * bStr) * ms
                    }
                    "warm" -> {
                        val bl = (blushMap?.get(i) ?: 0f) * ms
                        ACh[i] += (3.2f * bStr) * bl + (1.0f * bStr) * ms
                    }
                }
                val hi = hiMap[i] * ms
                val bm = burnMap[i] * ms
                val totLift = baseLift * ms + (0.095f * bStr) * hi - (0.054f * bStr) * bm
                val lnVal = (LCh[i] / 255f).coerceIn(0f, 1f)
                val lifted = (lnVal + totLift * lnVal * (1f - lnVal) * 1.85f).coerceIn(0f, 1f)
                LCh[i] = lifted * 255f
            }
        }

        // Step A5: 478-Point Sparkling Eyes, Brow/Lash Clarity & Hydrated Rosy Lips
        if (eStr > 0f) {
            val LBlur3 = LCh.copyOf()
            fastBlurInPlace(LBlur3, rw, rh, 3)
            val highDetail = FloatArray(n) { i -> LCh[i] - LBlur3[i] }

            val hasIris = lx.size >= 478
            val eyeSpecs = arrayOf(
                Pair(MP_LEFT_EYE, if (hasIris) intArrayOf(468, 469, 470, 471, 472) else null),
                Pair(MP_RIGHT_EYE, if (hasIris) intArrayOf(473, 474, 475, 476, 477) else null)
            )

            for ((eyePolyIdx, irisIdx) in eyeSpecs) {
                val eyeMask = rasterizeMask(rw, rh) { canvas, paint ->
                    paint.style = Paint.Style.FILL
                    paint.alpha = 255
                    canvas.drawPath(buildPolyPath(lx, ly, eyePolyIdx, true), paint)
                }
                fastBlurInPlace(eyeMask, rw, rh, 3)

                var eMinX = rw
                var eMinY = rh
                var eMaxX = 0
                var eMaxY = 0
                var sumEx = 0f
                var sumEy = 0f
                for (idx in eyePolyIdx) {
                    val px = lx[idx]
                    val py = ly[idx]
                    sumEx += px
                    sumEy += py
                    if (px.toInt() < eMinX) eMinX = px.toInt()
                    if (py.toInt() < eMinY) eMinY = py.toInt()
                    if (px.toInt() > eMaxX) eMaxX = px.toInt()
                    if (py.toInt() > eMaxY) eMaxY = py.toInt()
                }
                eMinX = (eMinX - 4).coerceIn(0, rw - 1)
                eMinY = (eMinY - 4).coerceIn(0, rh - 1)
                eMaxX = (eMaxX + 4).coerceIn(0, rw - 1)
                eMaxY = (eMaxY + 4).coerceIn(0, rh - 1)
                if (eMaxX <= eMinX || eMaxY <= eMinY) continue

                val icx: Float
                val icy: Float
                val ir: Float
                if (irisIdx != null) {
                    icx = lx[irisIdx[0]]
                    icy = ly[irisIdx[0]]
                    var rSum = 0f
                    for (k in 1..4) {
                        rSum += hypot((lx[irisIdx[k]] - icx).toDouble(), (ly[irisIdx[k]] - icy).toDouble()).toFloat()
                    }
                    ir = max(2.5f, rSum * 0.25f)
                } else {
                    icx = sumEx / eyePolyIdx.size
                    icy = sumEy / eyePolyIdx.size
                    ir = max(2.5f, (eMaxX - eMinX) * 0.28f)
                }
                val invIr = 1f / ir

                for (py in eMinY..eMaxY) {
                    val off = py * rw
                    val dy = py - icy
                    for (px in eMinX..eMaxX) {
                        val i = off + px
                        val em = eyeMask[i]
                        if (em <= 0.01f) continue
                        val dist = hypot((px - icx).toDouble(), dy.toDouble()).toFloat() * invIr

                        val irisRing = em * ((dist - 0.22f) / 0.18f).coerceIn(0f, 1f) *
                                ((0.94f - dist) / 0.16f).coerceIn(0f, 1f)
                        LCh[i] += irisRing * ((9.0f * eStr) + highDetail[i] * (0.70f * eStr))

                        val dLimb = (dist - 0.96f) / 0.08f
                        val limbal = em * exp(-0.5f * dLimb * dLimb)
                        LCh[i] -= limbal * (5.5f * eStr)

                        if (dist < 0.85f && LCh[i] > 150f) {
                            val catchW = em * ((LCh[i] - 150f) / 45f).coerceIn(0f, 1f)
                            LCh[i] += catchW * (19.0f * eStr)
                        }

                        if (dist > 1.06f && LCh[i] > 75f) {
                            val sclera = em * ((dist - 1.06f) / 0.18f).coerceIn(0f, 1f) *
                                    ((LCh[i] - 75f) / 35f).coerceIn(0f, 1f)
                            LCh[i] += sclera * (7.5f * eStr)
                            ACh[i] -= max(0f, ACh[i] - 130f) * sclera * (0.38f * eStr)
                        }
                    }
                }
            }

            // Brow & lash micro-clarity
            for (i in 0 until n) {
                val ebp = eyeBrowProtect[i]
                if (ebp > 0.01f) {
                    LCh[i] += highDetail[i] * (0.28f * eStr) * ebp
                }
            }

            // Open-mouth-aware hydrated rosy lips & gloss
            val lipOuter = rasterizeMask(rw, rh) { canvas, paint ->
                paint.style = Paint.Style.FILL
                paint.alpha = 255
                canvas.drawPath(buildPolyPath(lx, ly, MP_LIPS, true), paint)
            }
            val lipInner = rasterizeMask(rw, rh) { canvas, paint ->
                paint.style = Paint.Style.FILL
                paint.alpha = 255
                canvas.drawPath(buildPolyPath(lx, ly, MP_LIPS_INNER, true), paint)
            }
            val lipMask = FloatArray(n) { i ->
                val gap = lipInner[i] * (((90f - LCh[i]) / 25f) + ((134f - ACh[i]) / 6f).coerceIn(0f, 1f)).coerceIn(0f, 1f)
                (lipOuter[i] - gap).coerceIn(0f, 1f)
            }
            fastBlurInPlace(lipMask, rw, rh, oddK(min(21f, fw * 0.02f), 3))

            val LLipS = normBlur(LCh, lipMask, rw, rh, oddK(fw * 0.025f, 3))
            val gloss = rasterizeMask(rw, rh) { canvas, paint ->
                paint.style = Paint.Style.FILL
                paint.alpha = 255
                canvas.drawCircle(
                    0.5f * (lx[14] + lx[17]),
                    0.5f * (ly[14] + ly[17]),
                    max(2f, fw * 0.045f),
                    paint
                )
            }
            fastBlurInPlace(gloss, rw, rh, oddK(fw * 0.06f, 5))

            for (i in 0 until n) {
                val lm = lipMask[i]
                if (lm <= 0.005f) continue
                val sw = 0.34f * eStr * lm
                LCh[i] = LCh[i] * (1f - sw) + LLipS[i] * sw
                val paleFactor = ((148f - ACh[i]) / 16f).coerceIn(0.25f, 1f)
                ACh[i] += lm * paleFactor * (4.5f * eStr)
                LCh[i] += (gloss[i] * lm) * (6.8f * eStr)
            }
        }
    }

    /** Stage B: 5-tap C2-smoothed Heart/Oval Aesthetic Envelope + Golden 3-Thirds TPS + Upper-Arch Awakened Eyes. */
    private fun sculptRoiStageB(
        srcRoi: IntArray,
        rw: Int,
        rh: Int,
        lx: FloatArray,
        ly: FloatArray,
        fw: Float,
        fh: Float,
        topX: Float,
        topY: Float,
        axisLen: Float,
        ux: Float,
        uy: Float,
        vx: Float,
        vy: Float,
        slim: Float,
        chin: Float,
        noseAmt: Float,
        eyesAmt: Float
    ): IntArray {
        val srcCtrl = ArrayList<PointF>(96)
        val dstCtrl = ArrayList<PointF>(96)

        fun addPair(sx: Float, sy: Float, dx: Float, dy: Float) {
            srcCtrl.add(PointF(sx, sy))
            dstCtrl.add(PointF(dx, dy))
        }

        // 1. Fixed ROI border ring (protects background, outer hair & hands)
        for (k in 0..5) {
            val bx = (rw - 1) * (k / 5f)
            addPair(bx, 0f, bx, 0f)
            addPair(bx, (rh - 1).toFloat(), bx, (rh - 1).toFloat())
        }
        for (k in 1..4) {
            val by = (rh - 1) * (0.2f + 0.6f * (k - 1) / 3f)
            addPair(0f, by, 0f, by)
            addPair((rw - 1).toFloat(), by, (rw - 1).toFloat(), by)
        }

        // 2. Upper-face & eye corner anchors (prevents facial feature drift)
        val upperPinned = intArrayOf(151, 9, 168, 6, 197, 195, 33, 133, 159, 145, 362, 263, 386, 374)
        for (idx in upperPinned) {
            addPair(lx[idx], ly[idx], lx[idx], ly[idx])
        }

        // 3. Subtle nose-tip micro-lift & golden 3-thirds mouth/philtrum proportion
        val noseLiftX = vx * (fh * 0.013f * noseAmt)
        val noseLiftY = vy * (fh * 0.013f * noseAmt)
        for (ntIdx in intArrayOf(5, 4, 1, 2)) {
            val mult = if (ntIdx == 5) 0.5f else 1.0f
            addPair(lx[ntIdx], ly[ntIdx], lx[ntIdx] - noseLiftX * mult, ly[ntIdx] - noseLiftY * mult)
        }

        val mouthLiftX = vx * (fh * 0.008f * chin)
        val mouthLiftY = vy * (fh * 0.008f * chin)
        for (mcIdx in intArrayOf(0, 13, 14, 17)) {
            addPair(lx[mcIdx], ly[mcIdx], lx[mcIdx] - mouthLiftX, ly[mcIdx] - mouthLiftY)
        }

        val smileLiftX = vx * (fh * 0.015f * chin)
        val smileLiftY = vy * (fh * 0.015f * chin)
        for (mIdx in intArrayOf(61, 291)) {
            addPair(lx[mIdx], ly[mIdx], lx[mIdx] - smileLiftX, ly[mIdx] - smileLiftY)
        }

        // 4. Aesthetic Heart/Oval Envelope + 3D Small-Face + Smooth 5-Tap Circular Jawline Filter
        val originX = lx[197]
        val originY = ly[197]
        val nOval = MP_FACE_OVAL.size
        val rawDx = FloatArray(nOval)
        val rawDy = FloatArray(nOval)

        for (i in 0 until nOval) {
            val idx = MP_FACE_OVAL[i]
            val px = lx[idx]
            val py = ly[idx]
            val rx = px - topX
            val ry = py - topY
            val vn = ((rx * vx + ry * vy) / axisLen).coerceIn(0f, 1.05f)
            val un = rx * ux + ry * uy
            val absU = abs(un)
            val signU = if (un >= 0f) 1f else -1f
            val inUx = -signU * ux
            val inUy = -signU * uy

            var dx = 0f
            var dy = 0f
            if (vn > 0.26f) {
                val cosArg = min(1f, max(0f, (vn - 0.26f) / 0.76f)) * (PI.toFloat() * 0.465f)
                val idealHalfW = 0.485f * fw * cos(cosArg).coerceAtLeast(0f).pow(0.80f)
                val bulgeExcess = max(0f, absU - idealHalfW)

                if (slim > 0f && vn < 0.98f) {
                    val tS = min(1f, (vn - 0.26f) / 0.72f)
                    val bellS = sin(PI * tS).toFloat().coerceAtLeast(0f).pow(1.12f)
                    val inwardShift = (fw * 0.062f * bellS + 0.45f * bulgeExcess * bellS) * slim
                    dx += inUx * inwardShift - vx * (fh * 0.015f * bellS * slim) + (originX - px) * (0.028f * slim * bellS)
                    dy += inUy * inwardShift - vy * (fh * 0.015f * bellS * slim) + (originY - py) * (0.028f * slim * bellS)
                }

                if (chin > 0f && vn > 0.54f) {
                    val tC = min(1f, (vn - 0.54f) / 0.46f)
                    val sideTaper = sin(PI * min(1f, tC * 1.06f)).toFloat().coerceAtLeast(0f).pow(1.08f)
                    val tipGuard = min(1f, absU / (0.075f * fw + 1e-4f))
                    val taperAmt = fw * 0.056f * chin * sideTaper * tipGuard
                    val liftCurve = tC.pow(1.75f)
                    val liftAmt = fh * 0.038f * chin * liftCurve
                    dx += inUx * taperAmt - vx * liftAmt
                    dy += inUy * taperAmt - vy * liftAmt
                }
            }
            rawDx[i] = dx
            rawDy[i] = dy
        }

        val kernel = floatArrayOf(0.12f, 0.23f, 0.30f, 0.23f, 0.12f)
        for (i in 0 until nOval) {
            var sdx = 0f
            var sdy = 0f
            for (k in -2..2) {
                val j = (i + k + nOval) % nOval
                val kw = kernel[k + 2]
                sdx += kw * rawDx[j]
                sdy += kw * rawDy[j]
            }
            val idx = MP_FACE_OVAL[i]
            addPair(lx[idx], ly[idx], lx[idx] + sdx, ly[idx] + sdy)
        }

        // 5. 3D Nose Alar Wing + Nasal Bridge Slimming
        if (noseAmt > 0f) {
            val ncx = lx[4]
            val ncy = ly[4]
            for (wIdx in intArrayOf(129, 358, 48, 278, 64, 294)) {
                val px = lx[wIdx]
                val py = ly[wIdx]
                val lat = (px - ncx) * ux + (py - ncy) * uy
                val qx = px - ux * (lat * 0.20f * noseAmt) - noseLiftX * 0.65f
                val qy = py - uy * (lat * 0.20f * noseAmt) - noseLiftY * 0.65f
                addPair(px, py, qx, qy)
            }
            val bcx = lx[195]
            val bcy = ly[195]
            for (bIdx in intArrayOf(196, 419, 3, 248)) {
                val px = lx[bIdx]
                val py = ly[bIdx]
                val lat = (px - bcx) * ux + (py - bcy) * uy
                val qx = px - ux * (lat * 0.15f * noseAmt)
                val qy = py - uy * (lat * 0.15f * noseAmt)
                addPair(px, py, qx, qy)
            }
        }

        val grid = 40
        val hasTps = slim > 0f || chin > 0f || noseAmt > 0f
        val tpsGrid = if (hasTps) solveTpsGrid(srcCtrl, dstCtrl, rw, rh, grid) else null

        // 6. Iris-Centered Anisotropic Upper-Arch Biased Awakened Eyes
        val eyeOps = ArrayList<EyeWarpOp>(2)
        if (eyesAmt > 0f) {
            val hasIris = lx.size >= 478
            val eyeConfigs = arrayOf(
                Pair(MP_LEFT_EYE, if (hasIris) 468 else -1),
                Pair(MP_RIGHT_EYE, if (hasIris) 473 else -1)
            )
            for ((eIdx, irisCenterIdx) in eyeConfigs) {
                val ecx: Float
                val ecy: Float
                if (irisCenterIdx >= 0) {
                    ecx = lx[irisCenterIdx]
                    ecy = ly[irisCenterIdx]
                } else {
                    var sxSum = 0f
                    var sySum = 0f
                    for (id in eIdx) {
                        sxSum += lx[id]
                        sySum += ly[id]
                    }
                    ecx = sxSum / eIdx.size
                    ecy = sySum / eIdx.size
                }
                val ew = hypot((lx[eIdx[0]] - lx[eIdx[8]]).toDouble(), (ly[eIdx[0]] - ly[eIdx[8]]).toDouble()).toFloat()
                val er = max(ew * 0.92f, fw * 0.108f)
                eyeOps.add(EyeWarpOp(ecx, ecy, ux, uy, vx, vy, er * er, eyesAmt))
            }
        }

        if (tpsGrid == null && eyeOps.isEmpty()) return srcRoi

        val dstRoi = IntArray(rw * rh)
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

                for (op in eyeOps) {
                    val dx = sx - op.cx
                    val dy = sy - op.cy
                    val du = dx * op.ux + dy * op.uy
                    val dv = dx * op.vx + dy * op.vy
                    val dSq = du * du + dv * dv
                    if (dSq < op.rSq) {
                        val norm = 1f - dSq / op.rSq
                        val falloff = norm * norm
                        val vBias = if (dv < 0f) 1.28f else 0.68f
                        val newDu = du * (1f - 0.18f * op.eyesAmt * falloff)
                        val newDv = dv * (1f - 0.22f * op.eyesAmt * falloff * vBias)
                        sx = op.cx + newDu * op.ux + newDv * op.vx
                        sy = op.cy + newDu * op.uy + newDv * op.vy
                    }
                }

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
        return dstRoi
    }

    /** Stage C: Row-streamed multi-scale neck & exposed body skin harmonization (uses <3MB RAM even on 45MP). */
    private fun harmonizeNeckBodyStageC(
        mutable: Bitmap,
        faces: List<FloatArray>,
        neckZones: List<NeckZone>,
        bStr: Float,
        skinTone: String
    ) {
        val w = mutable.width
        val h = mutable.height
        val bodyScale = min(1f, 960f / max(w, h).toFloat())
        val bw = max(16, (w * bodyScale).roundToInt())
        val bh = max(16, (h * bodyScale).roundToInt())
        val smallBmp = if (bodyScale < 0.99f) Bitmap.createScaledBitmap(mutable, bw, bh, true) else mutable
        val bn = bw * bh
        val sPixels = IntArray(bn)
        smallBmp.getPixels(sPixels, 0, bw, 0, 0, bw, bh)
        if (smallBmp !== mutable) smallBmp.recycle()

        val faceInside = rasterizeMask(bw, bh) { canvas, paint ->
            paint.style = Paint.Style.FILL
            paint.alpha = 255
            for (pts in faces) {
                val nPts = pts.size / 2
                val sx = FloatArray(nPts) { i -> pts[i * 2] * bodyScale }
                val sy = FloatArray(nPts) { i -> pts[i * 2 + 1] * bodyScale }
                canvas.drawPath(buildPolyPath(sx, sy, MP_FACE_OVAL, true), paint)
            }
        }
        val outsideFace = FloatArray(bn) { i -> 1f - faceInside[i] }
        fastBlurInPlace(outsideFace, bw, bh, 31)

        val natSkinS = FloatArray(bn)
        val labTmp = FloatArray(3)
        for (i in 0 until bn) {
            val of = outsideFace[i]
            if (of <= 0.01f) continue
            val p = sPixels[i]
            val r = ((p shr 16) and 0xFF).toFloat()
            val g = ((p shr 8) and 0xFF).toFloat()
            val b = (p and 0xFF).toFloat()
            val cb = 128f - 0.168736f * r - 0.331264f * g + 0.5f * b
            val cr = 128f + 0.5f * r - 0.418688f * g - 0.081312f * b
            val maxC = max(r, max(g, b))
            val minC = min(r, min(g, b))
            val sat = (maxC - minC) / (maxC + 1e-4f)
            rgbIntToLabSingle(p, labTmp)

            natSkinS[i] = of *
                    ((cb - 90f) / 9f).coerceIn(0f, 1f) *
                    ((127f - cb) / 10f).coerceIn(0f, 1f) *
                    ((cr - 133f) / 8f).coerceIn(0f, 1f) *
                    ((170f - cr) / 10f).coerceIn(0f, 1f) *
                    ((0.46f - sat) / 0.14f).coerceIn(0f, 1f) *
                    ((sat - 0.06f) / 0.06f).coerceIn(0f, 1f) *
                    ((labTmp[0] - 45f) / 25f).coerceIn(0f, 1f)
        }
        fastBlurInPlace(natSkinS, bw, bh, 9)

        val neckFocusS = rasterizeMask(bw, bh) { canvas, paint ->
            paint.style = Paint.Style.FILL
            paint.alpha = 255
            for (nz in neckZones) {
                val ncx = nz.cx * bodyScale
                val ncy = nz.cy * bodyScale
                val nrx = max(6f, nz.rx * bodyScale)
                val nry = max(6f, nz.ry * bodyScale)
                canvas.drawOval(ncx - nrx, ncy - nry, ncx + nrx, ncy + nry, paint)
            }
        }
        fastBlurInPlace(neckFocusS, bw, bh, 35)

        var maxLift = 0f
        val bodyLiftS = FloatArray(bn) { i ->
            val v = ((0.035f + 0.075f * bStr) + (0.065f * bStr) * neckFocusS[i]) * natSkinS[i]
            if (v > maxLift) maxLift = v
            v
        }
        if (maxLift <= 0.005f) return

        val rowPixels = IntArray(w)
        val sxScale = (bw - 1).toFloat() / max(1, w - 1)
        val syScale = (bh - 1).toFloat() / max(1, h - 1)
        val isClear = skinTone == "clear"

        for (y in 0 until h) {
            mutable.getPixels(rowPixels, 0, w, 0, y, w, 1)
            val gy = y * syScale
            val y0i = floor(gy).toInt().coerceIn(0, bh - 2)
            val fy = gy - y0i
            var rowModified = false

            for (x in 0 until w) {
                val gx = x * sxScale
                val x0i = floor(gx).toInt().coerceIn(0, bw - 2)
                val fx = gx - x0i

                val lift = bilerp(bodyLiftS, bw, x0i, y0i, fx, fy)
                if (lift <= 0.003f) continue

                rgbIntToLabSingle(rowPixels[x], labTmp)
                val lnVal = (labTmp[0] / 255f).coerceIn(0f, 1f)
                val newL = ((lnVal + lift * lnVal * (1f - lnVal) * 1.85f) * 255f).coerceIn(0f, 255f)
                var newB = labTmp[2]
                if (isClear && newB > 137f) {
                    val ns = bilerp(natSkinS, bw, x0i, y0i, fx, fy)
                    newB = (newB - (newB - 137f) * (0.22f * bStr) * ns).coerceIn(0f, 255f)
                }
                rowPixels[x] = labSingleToRgbInt(newL, labTmp[1], newB)
                rowModified = true
            }
            if (rowModified) {
                mutable.setPixels(rowPixels, 0, w, 0, y, w, 1)
            }
        }
    }

    /** Gentle global YCbCr skin-tone brightening fallback when no face landmarks are detected. */
    private fun applyGlobalSkinFallback(mutable: Bitmap, bStr: Float, skinTone: String) {
        val w = mutable.width
        val h = mutable.height
        val rowPixels = IntArray(w)
        val labTmp = FloatArray(3)
        val liftBase = 0.04f + 0.11f * bStr
        for (y in 0 until h) {
            mutable.getPixels(rowPixels, 0, w, 0, y, w, 1)
            var changed = false
            for (x in 0 until w) {
                val p = rowPixels[x]
                val r = ((p shr 16) and 0xFF).toFloat()
                val g = ((p shr 8) and 0xFF).toFloat()
                val b = (p and 0xFF).toFloat()
                val cb = 128f - 0.168736f * r - 0.331264f * g + 0.5f * b
                val cr = 128f + 0.5f * r - 0.418688f * g - 0.081312f * b
                if (cb !in 88f..128f || cr !in 130f..172f) continue
                val maxC = max(r, max(g, b))
                val minC = min(r, min(g, b))
                val sat = (maxC - minC) / (maxC + 1e-4f)
                val mask = ((cb - 88f) / 10f).coerceIn(0f, 1f) *
                        ((128f - cb) / 10f).coerceIn(0f, 1f) *
                        ((cr - 130f) / 10f).coerceIn(0f, 1f) *
                        ((172f - cr) / 10f).coerceIn(0f, 1f) *
                        ((0.50f - sat) / 0.16f).coerceIn(0f, 1f)
                if (mask <= 0.02f) continue
                rgbIntToLabSingle(p, labTmp)
                val lnVal = (labTmp[0] / 255f).coerceIn(0f, 1f)
                val nl = ((lnVal + liftBase * mask * lnVal * (1f - lnVal) * 1.75f) * 255f).coerceIn(0f, 255f)
                var nb = labTmp[2]
                if (skinTone == "clear" && nb > 137f) {
                    nb -= (nb - 137f) * (0.20f * bStr * mask)
                }
                rowPixels[x] = labSingleToRgbInt(nl, labTmp[1], nb)
                changed = true
            }
            if (changed) mutable.setPixels(rowPixels, 0, w, 0, y, w, 1)
        }
    }

    // --- Normalized Convolution, Fast O(1) Separable Blur & Mask Rasterizers ---

    private fun oddK(value: Float, minimum: Int = 3): Int {
        val k = max(minimum, value.roundToInt())
        return if (k % 2 == 1) k else k + 1
    }

    /** Normalized convolution with pyramid acceleration: averages ONLY valid skin pixels (zero hair/lip halo). */
    private fun normBlur(field: FloatArray, weight: FloatArray, w: Int, h: Int, ksizeIn: Int): FloatArray {
        val ksize = oddK(ksizeIn.toFloat(), 3)
        val n = w * h
        val weighted = FloatArray(n) { i -> field[i] * weight[i] }

        if (ksize <= 25 || min(w, h) <= 64) {
            val den = weight.copyOf()
            fastBlurInPlace(weighted, w, h, ksize)
            fastBlurInPlace(den, w, h, ksize)
            for (i in 0 until n) {
                weighted[i] = weighted[i] / (den[i] + 1e-4f)
            }
            return weighted
        }

        val scale = 19f / ksize.toFloat()
        val sw = max(16, (w * scale).roundToInt())
        val sh = max(16, (h * scale).roundToInt())
        val wSmall = resizeFloatField(weighted, w, h, sw, sh)
        val mSmall = resizeFloatField(weight, w, h, sw, sh)
        fastBlurInPlace(wSmall, sw, sh, 19)
        fastBlurInPlace(mSmall, sw, sh, 19)
        for (i in wSmall.indices) {
            wSmall[i] = wSmall[i] / (mSmall[i] + 1e-4f)
        }
        return resizeFloatField(wSmall, sw, sh, w, h)
    }

    /** 2-pass separable sliding-window box blur approximating Gaussian smoothing in strictly O(W*H) time. */
    private fun fastBlurInPlace(data: FloatArray, w: Int, h: Int, ksize: Int) {
        val radius = max(1, (ksize - 1) / 3)
        val tmp = FloatArray(w * h)
        boxBlur1DPass(data, tmp, w, h, radius)
        boxBlur1DPass(data, tmp, w, h, radius)
    }

    private fun boxBlur1DPass(data: FloatArray, tmp: FloatArray, w: Int, h: Int, r: Int) {
        val invWin = 1f / (2 * r + 1)
        // Horizontal pass: data -> tmp
        for (y in 0 until h) {
            val off = y * w
            var sum = data[off] * (r + 1)
            for (ix in 1..r) {
                sum += data[off + min(w - 1, ix)]
            }
            for (x in 0 until w) {
                tmp[off + x] = sum * invWin
                val outIdx = max(0, x - r)
                val inIdx = min(w - 1, x + r + 1)
                sum += data[off + inIdx] - data[off + outIdx]
            }
        }
        // Vertical pass: tmp -> data
        for (x in 0 until w) {
            var sum = tmp[x] * (r + 1)
            for (iy in 1..r) {
                sum += tmp[min(h - 1, iy) * w + x]
            }
            for (y in 0 until h) {
                data[y * w + x] = sum * invWin
                val outIdx = max(0, y - r)
                val inIdx = min(h - 1, y + r + 1)
                sum += tmp[inIdx * w + x] - tmp[outIdx * w + x]
            }
        }
    }

    private fun resizeFloatField(src: FloatArray, sw: Int, sh: Int, dw: Int, dh: Int): FloatArray {
        if (sw == dw && sh == dh) return src.copyOf()
        val dst = FloatArray(dw * dh)
        val xScale = (sw - 1).toFloat() / max(1, dw - 1)
        val yScale = (sh - 1).toFloat() / max(1, dh - 1)
        for (y in 0 until dh) {
            val gy = y * yScale
            val y0i = floor(gy).toInt().coerceIn(0, sh - 2)
            val fy = gy - y0i
            val rowOff = y * dw
            for (x in 0 until dw) {
                val gx = x * xScale
                val x0i = floor(gx).toInt().coerceIn(0, sw - 2)
                val fx = gx - x0i
                dst[rowOff + x] = bilerp(src, sw, x0i, y0i, fx, fy)
            }
        }
        return dst
    }

    private fun bilerp(field: FloatArray, stride: Int, x0: Int, y0: Int, fx: Float, fy: Float): Float {
        val i00 = y0 * stride + x0
        val i10 = i00 + 1
        val i01 = i00 + stride
        val i11 = i01 + 1
        val top = field[i00] + (field[i10] - field[i00]) * fx
        val bot = field[i01] + (field[i11] - field[i01]) * fx
        return top + (bot - top) * fy
    }

    private fun rasterizeMask(w: Int, h: Int, drawBlock: (Canvas, Paint) -> Unit): FloatArray {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ALPHA_8)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
        }
        drawBlock(canvas, paint)
        val buf = ByteBuffer.allocate(w * h)
        bmp.copyPixelsToBuffer(buf)
        bmp.recycle()
        val bytes = buf.array()
        return FloatArray(w * h) { i -> (bytes[i].toInt() and 0xFF) / 255f }
    }

    private fun buildPolyPath(lx: FloatArray, ly: FloatArray, indices: IntArray, close: Boolean): Path {
        val path = Path()
        if (indices.isEmpty()) return path
        val first = indices[0]
        path.moveTo(lx[first], ly[first])
        for (k in 1 until indices.size) {
            val idx = indices[k]
            path.lineTo(lx[idx], ly[idx])
        }
        if (close) path.close()
        return path
    }

    private fun medianOf(values: List<Float>): Float {
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else 0.5f * (sorted[mid - 1] + sorted[mid])
    }

    // --- OpenCV-Scale CIE LAB [0..255] <-> sRGB Conversions ---

    private fun rgbPixelsToLab(pixels: IntArray, outL: FloatArray, outA: FloatArray, outB: FloatArray) {
        for (i in pixels.indices) {
            val p = pixels[i]
            val rl = SRGB_TO_LIN[(p shr 16) and 0xFF]
            val gl = SRGB_TO_LIN[(p shr 8) and 0xFF]
            val bl = SRGB_TO_LIN[p and 0xFF]

            val x = (0.412453f * rl + 0.357580f * gl + 0.180423f * bl) / 0.950456f
            val y = 0.212671f * rl + 0.715160f * gl + 0.072169f * bl
            val z = (0.019334f * rl + 0.119193f * gl + 0.950227f * bl) / 1.088754f

            val fx = if (x > 0.008856f) cbrt(x) else 7.787f * x + 0.13793103f
            val fy = if (y > 0.008856f) cbrt(y) else 7.787f * y + 0.13793103f
            val fz = if (z > 0.008856f) cbrt(z) else 7.787f * z + 0.13793103f

            outL[i] = ((116f * fy - 16f) * 2.55f).coerceIn(0f, 255f)
            outA[i] = (500f * (fx - fy) + 128f).coerceIn(0f, 255f)
            outB[i] = (200f * (fy - fz) + 128f).coerceIn(0f, 255f)
        }
    }

    private fun rgbIntToLabSingle(p: Int, outLab: FloatArray) {
        val rl = SRGB_TO_LIN[(p shr 16) and 0xFF]
        val gl = SRGB_TO_LIN[(p shr 8) and 0xFF]
        val bl = SRGB_TO_LIN[p and 0xFF]

        val x = (0.412453f * rl + 0.357580f * gl + 0.180423f * bl) / 0.950456f
        val y = 0.212671f * rl + 0.715160f * gl + 0.072169f * bl
        val z = (0.019334f * rl + 0.119193f * gl + 0.950227f * bl) / 1.088754f

        val fx = if (x > 0.008856f) cbrt(x) else 7.787f * x + 0.13793103f
        val fy = if (y > 0.008856f) cbrt(y) else 7.787f * y + 0.13793103f
        val fz = if (z > 0.008856f) cbrt(z) else 7.787f * z + 0.13793103f

        outLab[0] = ((116f * fy - 16f) * 2.55f).coerceIn(0f, 255f)
        outLab[1] = (500f * (fx - fy) + 128f).coerceIn(0f, 255f)
        outLab[2] = (200f * (fy - fz) + 128f).coerceIn(0f, 255f)
    }

    private fun labToRgbPixels(inL: FloatArray, inA: FloatArray, inB: FloatArray, outPixels: IntArray) {
        for (i in outPixels.indices) {
            outPixels[i] = labSingleToRgbInt(inL[i], inA[i], inB[i])
        }
    }

    private fun labSingleToRgbInt(lCv: Float, aCv: Float, bCv: Float): Int {
        val lCie = lCv.coerceIn(0f, 255f) / 2.55f
        val fy = (lCie + 16f) / 116f
        val fx = fy + (aCv.coerceIn(0f, 255f) - 128f) / 500f
        val fz = fy - (bCv.coerceIn(0f, 255f) - 128f) / 200f

        val x = (if (fx > 0.206893f) fx * fx * fx else (fx - 0.13793103f) / 7.787f) * 0.950456f
        val y = if (fy > 0.206893f) fy * fy * fy else (fy - 0.13793103f) / 7.787f
        val z = (if (fz > 0.206893f) fz * fz * fz else (fz - 0.13793103f) / 7.787f) * 1.088754f

        val rl = (3.240479f * x - 1.537150f * y - 0.498535f * z).coerceIn(0f, 1f)
        val gl = (-0.969256f * x + 1.875992f * y + 0.041556f * z).coerceIn(0f, 1f)
        val bl = (0.055648f * x - 0.204043f * y + 1.057311f * z).coerceIn(0f, 1f)

        val r = linToSrgb255(rl)
        val g = linToSrgb255(gl)
        val b = linToSrgb255(bl)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun linToSrgb255(u: Float): Int {
        val s = if (u <= 0.0031308f) {
            12.92f * u
        } else {
            // x^(1/2.4) = x^0.41666666; use fast pow
            1.055f * u.pow(0.41666666f) - 0.055f
        }
        return (s * 255f + 0.5f).toInt().coerceIn(0, 255)
    }

    // --- Regularized Thin-Plate Spline Solver ---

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

        val reg = max(18.0, rw.toDouble() * rh.toDouble() * 0.00045)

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

    // --- Nikon RAW Decoding, EXIF & MediaStore Gallery Export ---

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

    // --- Fast Folder Image Listing & Thumbnail / Preview Loader ---

    val RAW_EXTENSIONS = setOf(
        "nef", "nrw",          // Nikon 尼康
        "cr2", "cr3", "crw",   // Canon 佳能
        "arw", "sr2", "srf",   // Sony 索尼
        "raf",                 // Fujifilm 富士
        "orf",                 // Olympus / OM System 奥林巴斯
        "rw2",                 // Panasonic / Lumix 松下
        "dng",                 // Leica / 通用 DNG / 手机 ProRAW
        "pef",                 // Pentax 宾得
        "rwl",                 // Leica 徕卡
        "srw",                 // Samsung 三星
        "3fr", "iiq"           // Hasselblad 哈苏 / Phase One
    )
    private val STD_IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp")

    fun isSupportedRawFilename(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in RAW_EXTENSIONS
    }

    /** Lists all RAW (.NEF/.NRW) and standard image files inside a SAF document tree folder. */
    fun listFolderImages(context: Context, treeUri: Uri): Pair<String, List<FolderImageItem>> {
        val resolver = context.contentResolver
        val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val folderName = treeDocId.substringAfterLast(':').substringAfterLast('/').ifBlank { "已选文件夹" }

        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )

        val items = ArrayList<FolderImageItem>()
        resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)

            while (cursor.moveToNext()) {
                val docId = if (idIdx >= 0) cursor.getString(idIdx) else null
                val name = if (nameIdx >= 0) cursor.getString(nameIdx) else null
                if (docId.isNullOrBlank() || name.isNullOrBlank()) continue
                val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx) else null
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) continue

                val ext = name.substringAfterLast('.', "").lowercase()
                val isRaw = ext in RAW_EXTENSIONS
                if (!isRaw && ext !in STD_IMAGE_EXTENSIONS) continue

                val size = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else 0L
                val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                items.add(
                    FolderImageItem(
                        uri = docUri,
                        name = name,
                        size = size,
                        isRaw = isRaw,
                        ext = ext.uppercase()
                    )
                )
            }
        }
        items.sortBy { it.name.lowercase() }
        return Pair(folderName, items)
    }

    /**
     * Loads a fast, memory-safe preview bitmap for folder grid thumbnails (maxEdge ~ 360)
     * or full-screen viewer (maxEdge ~ 1440) without running heavy RAW demosaicing.
     */
    fun loadFastPreviewBitmap(
        context: Context,
        uri: Uri,
        isRaw: Boolean,
        maxEdge: Int
    ): Bitmap? {
        return if (!isRaw) {
            decodeStandardImagePreview(context, uri, maxEdge)
        } else {
            decodeRawFastPreview(context, uri, maxEdge)
        }
    }

    private fun computeSampleSize(w: Int, h: Int, maxEdge: Int): Int {
        var sample = 1
        var curMax = max(w, h)
        while (curMax / 2 >= maxEdge) {
            curMax /= 2
            sample *= 2
        }
        return sample
    }

    private fun decodeStandardImagePreview(context: Context, uri: Uri, maxEdge: Int): Bitmap? {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val orientation = runCatching {
            resolver.openInputStream(uri)?.use {
                ExifInterface(it).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            } ?: ExifInterface.ORIENTATION_NORMAL
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        val opts = BitmapFactory.Options().apply {
            inSampleSize = computeSampleSize(bounds.outWidth, bounds.outHeight, maxEdge)
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val bmp = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
        val rotated = applyOrientation(bmp, orientation)
        if (rotated !== bmp) bmp.recycle()
        return rotated
    }

    private fun decodeRawFastPreview(context: Context, uri: Uri, maxEdge: Int): Bitmap? {
        val resolver = context.contentResolver

        // Ultra-fast path for grid thumbnails: read embedded EXIF thumbnail (~5ms, reads header only!)
        if (maxEdge <= 480) {
            val exifThumb = runCatching {
                resolver.openInputStream(uri)?.use { stream ->
                    val exif = ExifInterface(stream)
                    val orient = exif.getAttributeInt(
                        ExifInterface.TAG_ORIENTATION,
                        ExifInterface.ORIENTATION_NORMAL
                    )
                    exif.thumbnailBitmap?.let { tb ->
                        val rot = applyOrientation(tb, orient)
                        if (rot !== tb) tb.recycle()
                        rot
                    }
                }
            }.getOrNull()
            if (exifThumb != null && max(exifThumb.width, exifThumb.height) >= 120) {
                return exifThumb
            }
            exifThumb?.recycle()
        }

        // High-res embedded JPEG preview path (or fallback if EXIF thumbnail absent)
        val tmpRaw = File(context.cacheDir, "prev_${System.nanoTime()}.nef")
        try {
            resolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tmpRaw).use { output -> input.copyTo(output) }
            } ?: return null

            val orientation = runCatching {
                ExifInterface(tmpRaw.absolutePath).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

            val embedded = runCatching { extractLargestEmbeddedJpeg(tmpRaw) }.getOrNull()
            val rawBmp = if (embedded != null) {
                val bOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(embedded, 0, embedded.size, bOpts)
                val dOpts = BitmapFactory.Options().apply {
                    inSampleSize = if (bOpts.outWidth > 0 && bOpts.outHeight > 0) {
                        computeSampleSize(bOpts.outWidth, bOpts.outHeight, maxEdge)
                    } else {
                        2
                    }
                    inPreferredConfig = Bitmap.Config.RGB_565
                }
                BitmapFactory.decodeByteArray(embedded, 0, embedded.size, dOpts)
            } else {
                val bOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(tmpRaw.absolutePath, bOpts)
                val dOpts = BitmapFactory.Options().apply {
                    inSampleSize = if (bOpts.outWidth > 0 && bOpts.outHeight > 0) {
                        computeSampleSize(bOpts.outWidth, bOpts.outHeight, maxEdge)
                    } else {
                        4
                    }
                    inPreferredConfig = Bitmap.Config.RGB_565
                }
                BitmapFactory.decodeFile(tmpRaw.absolutePath, dOpts)
            } ?: return null

            val rotated = applyOrientation(rawBmp, orientation)
            if (rotated !== rawBmp) rawBmp.recycle()
            return rotated
        } finally {
            tmpRaw.delete()
        }
    }
}

