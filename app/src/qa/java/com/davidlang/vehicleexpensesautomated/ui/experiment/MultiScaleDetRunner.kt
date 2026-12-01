package com.davidlang.vehicleexpensesautomated.ui.experiment

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.util.Log
import com.baidu.paddle.lite.MobileConfig
import com.baidu.paddle.lite.PaddlePredictor
import com.baidu.paddle.lite.PowerMode
import com.davidlang.vehicleexpensesautomated.BuildConfig
import com.davidlang.vehicleexpensesautomated.VehicleExpensesApplication
import com.davidlang.vehicleexpensesautomated.ui.ocr.*
import com.davidlang.vehicleexpensesautomated.ui.reports.*
import com.davidlang.vehicleexpensesautomated.ui.util.BufferSet
import com.davidlang.vehicleexpensesautomated.ui.util.ContentExpandUtils
import com.davidlang.vehicleexpensesautomated.ui.util.HEAT_THR_U8_GE1
import com.davidlang.vehicleexpensesautomated.ui.util.ImageIngestionProvider
import com.davidlang.vehicleexpensesautomated.ui.util.NativeImageUtils
import com.davidlang.vehicleexpensesautomated.ui.util.NativePaddleEngine
import com.davidlang.vehicleexpensesautomated.ui.util.OcrUtils
import com.davidlang.vehicleexpensesautomated.ui.util.bitmapToBase64
import com.davidlang.vehicleexpensesautomated.ui.util.OdometerOcrUtils
import com.davidlang.vehicleexpensesautomated.ui.util.ProcessMemProbe
import com.davidlang.vehicleexpensesautomated.ui.util.RecBufferFeed
import com.davidlang.vehicleexpensesautomated.ui.util.SET_G_ROT_VERT_FACTORS
import com.davidlang.vehicleexpensesautomated.ui.util.SET_G_UV_LEFT_FRAC
import com.davidlang.vehicleexpensesautomated.ui.util.SET_G_UV_RIGHT_FRAC
import com.davidlang.vehicleexpensesautomated.ui.util.TextBlock
import java.io.File
import java.text.SimpleDateFormat
import java.util.Arrays
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.opencv.android.Utils
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

/**
 * Multi-domain (Pump, Dash, Expense) multi-scale detection runner:
 * - Square letterbox (224, 608, 1024, 2048, 4096) and horizontal stripes through 4096×1024.
 * - Multi-model side-by-side columns (v3 product_det baseline + sideloaded v5/v6 models).
 * - Raw un-deskewed gray only (no ML Kit and no deskew pass).
 * - Peak RAM measurement via [ExperimentMemSampler].
 * - Preserves [productDetLandmarks2048] untouched for alignment.
 * - [modelDetLandmarks2048] is the per-det sibling for the extra alignment columns.
 */
object MultiScaleDetRunner {
    private const val HEATMAP_MAX_BOXES_DEFAULT = 200
    private const val TAG = "MultiScaleDet"

    private const val MAX_SIDE = 4096
    private const val HEAT_MIN_AREA = 10f
    private const val PREVIEW_MAX_W = 360
    private const val COLLAPSE_PERIOD_MS = 60_000L

    const val EXPENSE_BASENAME = "PXL_20260809_094107925.jpg"
    const val EXPENSE_ASSET = "experiment/receipt/PXL_20260809_094107925.jpg"

    private val ROT_G_VERT: Float = SET_G_ROT_VERT_FACTORS.first()

    sealed class DetGeometry(val key: String, val label: String, val feedW: Int, val feedH: Int) {
        class Square(val side: Int) : DetGeometry("sq_$side", "${side}×${side}", side, side)
        class HorizontalStripe(val stripeW: Int, val stripeH: Int, val overlapPx: Int = 128) :
            DetGeometry("stripe_${stripeW}x${stripeH}", "${stripeW}×${stripeH} (stride ${stripeH - overlapPx})", stripeW, stripeH)
    }

    val VALIDATION_GEOMETRIES: List<DetGeometry> = listOf(
        DetGeometry.Square(224),
        DetGeometry.Square(608),
        DetGeometry.Square(1024),
    )
    val FULL_GEOMETRIES: List<DetGeometry> = listOf(
        DetGeometry.Square(224),
        DetGeometry.Square(608),
        DetGeometry.Square(1024),
        DetGeometry.Square(2048),
        DetGeometry.Square(4096),
        DetGeometry.HorizontalStripe(2048, 384, overlapPx = 128),
        DetGeometry.HorizontalStripe(2048, 512, overlapPx = 128),
        DetGeometry.HorizontalStripe(3072, 512, overlapPx = 128),
        DetGeometry.HorizontalStripe(4096, 512, overlapPx = 128),
        DetGeometry.HorizontalStripe(4096, 1024, overlapPx = 256),
    )

    val DEFAULT_GEOMETRIES: List<DetGeometry> = FULL_GEOMETRIES

    /** Legacy long-edge list for compatibility. */
    val OUTER_SCALES: List<Int> = listOf(224, 608, 1024, 2048, 4096)
    val SCALES: List<Int> get() = OUTER_SCALES

    fun effectiveRowCount(): Int = DEFAULT_GEOMETRIES.size

    // -----------------------------------------------------------------------------------------
    // Preserved Alignment Landmark Det (DO NOT MODIFY — used by ExperimentAlignmentScreen)
    // -----------------------------------------------------------------------------------------
    private const val ALIGN_DET_LONG_EDGE = 2048
    private var alignDetPred: MonoDetPredictor? = null
    private var alignDetHeat: Mat? = null
    private var alignDetRec: BufferSet? = null
    private var alignDetNbPath: String? = null

    fun productDetLandmarks2048(
        context: Context,
        gray: Mat,
        rotGVert: Float = SET_G_ROT_VERT_FACTORS.first(),
        debug: ((detJson: String, recJson: String) -> Unit)? = null,
    ): List<TextBlock> {
        if (gray.empty()) return emptyList()
        return try {
            productDetLandmarks2048Once(context, gray, rotGVert, debug)
        } catch (t: CancellationException) {
            throw t
        }
    }

    private fun alignDetSession(context: Context): Pair<MonoDetPredictor, BufferSet> {
        val nb = NativePaddleEngine.productionDetFile(context)
        val pred = alignDetPred
        val rec = alignDetRec
        if (pred != null && rec != null && alignDetNbPath == nb.absolutePath) return pred to rec
        releaseAlignDet()
        val side = ALIGN_DET_LONG_EDGE
        val heat = Mat(side, side, CvType.CV_8UC1)
        alignDetHeat = heat
        val created = MonoDetPredictor(nb, "product_det", side, side, heat)
        alignDetPred = created
        val recH = HEATMAP_MAX_BOXES_DEFAULT * RecBufferFeed.DEFAULT_REC_H
        val recBuf = BufferSet(4096, recH)
        alignDetRec = recBuf
        alignDetNbPath = nb.absolutePath
        Log.i(TAG, "product_det 2048 loaded ${nb.name}")
        return created to recBuf
    }

    private fun releaseAlignDet() {
        try {
            alignDetPred?.close()
        } catch (_: Throwable) {
        }
        alignDetPred = null
        try {
            alignDetHeat?.release()
        } catch (_: Throwable) {
        }
        alignDetHeat = null
        try {
            alignDetRec?.release()
        } catch (_: Throwable) {
        }
        alignDetRec = null
        alignDetNbPath = null
    }

    private fun productDetLandmarks2048Once(
        context: Context,
        gray: Mat,
        rotGVert: Float,
        debug: ((detJson: String, recJson: String) -> Unit)?,
    ): List<TextBlock> {
        val side = ALIGN_DET_LONG_EDGE
        val (pred, rec) = alignDetSession(context)
        NativePaddleEngine.heartbeat("odo_det")
        val srcW = gray.cols()
        val srcH = gray.rows()
        val det = pred.detectQuads(gray, side)
        if (det == null || det.corners.isEmpty()) {
            emitLandmarkDebug(
                debug, det, side, srcW, srcH, emptyList(), emptyList(), null, emptyList(),
            )
            return emptyList()
        }
        val n = det.corners.size
        val bluePts = FloatArray(n * 8)
        val aabbs = ArrayList<Rect>(n)
        val seeds = ArrayList<IntArray>(n)
        val blues = if (debug != null) ArrayList<IntArray>(n) else null
        NativePaddleEngine.heartbeat("odo_expand")
        for (i in det.corners.indices) {
            val photoPts = mapHeatCorners(
                det.corners[i], det.heatW, det.heatH, det.feed,
                det.contentW, det.contentH, srcW, srcH,
            )
            val seedI = roundQuad(photoPts)
            val seedQ = ContentExpandUtils.orientedFromPoints8(intsToFloats(seedI))
            val blueQ = ContentExpandUtils.calculatedOrientedUv(
                seedQ, rotGVert, SET_G_UV_LEFT_FRAC, SET_G_UV_RIGHT_FRAC,
            )
            val blueI = roundQuad(blueQ.pts)
            for (k in 0 until 8) bluePts[i * 8 + k] = blueI[k].toFloat()
            aabbs.add(aabbOf(seedI))
            seeds.add(seedI)
            blues?.add(blueI)
        }
        try {
            rec.clearCrops()
            val raw = recognizeRotGmmQuads(
                gray.nativeObj,
                bluePts,
                rec,
                MAX_SIDE,
                MAX_SIDE,
                landmarkAlphabet = true,
            )
            val out = ArrayList<TextBlock>(n)
            val texts = if (debug != null) ArrayList<String>(n) else null
            for (i in aabbs.indices) {
                val text = OdometerOcrUtils.cleanLandmarkString(raw.asis.getOrNull(i) ?: "")
                val q = seeds[i]
                val pts = listOf(
                    Point(q[0].toDouble(), q[1].toDouble()),
                    Point(q[2].toDouble(), q[3].toDouble()),
                    Point(q[4].toDouble(), q[5].toDouble()),
                    Point(q[6].toDouble(), q[7].toDouble()),
                )
                out.add(TextBlock(text, aabbs[i], points = pts))
                texts?.add(text)
            }
            Log.i(TAG, "product_det 2048 seeds=$n kept=${out.size} ${srcW}x$srcH")
            emitLandmarkDebug(
                debug, det, side, srcW, srcH, seeds, blues ?: emptyList(), raw, texts ?: emptyList(),
            )
            return out
        } finally {
            try {
                rec.clearCrops()
            } catch (_: Throwable) {
            }
        }
    }

    /** One predictor per det id for the alignment run. Not the product_det session. */
    private val modelAlignDet = LinkedHashMap<String, MonoDetPredictor>()
    private var modelAlignHeat: Mat? = null
    private var modelAlignRec: BufferSet? = null

    /**
     * Same 2048 square, blue expand, and landmark-alphabet read as [productDetLandmarks2048].
     * The detector is [nbFile] / [modelId]. Threshold is [detThreshForModel] (v5 0.30, v6 0.20).
     * One predictor is cached per [modelId] until [releaseModelDetLandmarks2048].
     */
    fun modelDetLandmarks2048(
        gray: Mat,
        nbFile: File,
        modelId: String,
        rotGVert: Float = SET_G_ROT_VERT_FACTORS.first(),
        debug: ((detJson: String, recJson: String) -> Unit)? = null,
    ): List<TextBlock> {
        if (gray.empty()) return emptyList()
        return try {
            modelDetLandmarks2048Once(gray, nbFile, modelId, rotGVert, debug)
        } catch (t: CancellationException) {
            throw t
        }
    }

    /** Drops the per-det alignment predictors. The product_det session stays. */
    fun releaseModelDetLandmarks2048() {
        for (pred in modelAlignDet.values) {
            try {
                pred.close()
            } catch (_: Throwable) {
            }
        }
        modelAlignDet.clear()
        try {
            modelAlignHeat?.release()
        } catch (_: Throwable) {
        }
        modelAlignHeat = null
        try {
            modelAlignRec?.release()
        } catch (_: Throwable) {
        }
        modelAlignRec = null
    }

    private fun modelAlignSession(nbFile: File, modelId: String): Pair<MonoDetPredictor, BufferSet> {
        val side = ALIGN_DET_LONG_EDGE
        val heat = modelAlignHeat ?: Mat(side, side, CvType.CV_8UC1).also { modelAlignHeat = it }
        val rec = modelAlignRec ?: BufferSet(
            4096,
            HEATMAP_MAX_BOXES_DEFAULT * RecBufferFeed.DEFAULT_REC_H,
        ).also { modelAlignRec = it }
        val existing = modelAlignDet[modelId]
        if (existing != null) return existing to rec
        val created = MonoDetPredictor(nbFile, modelId, side, side, heat)
        modelAlignDet[modelId] = created
        Log.i(TAG, "$modelId 2048 loaded ${nbFile.absolutePath} thresh=${detThreshForModel(modelId)}")
        return created to rec
    }

    private fun modelDetLandmarks2048Once(
        gray: Mat,
        nbFile: File,
        modelId: String,
        rotGVert: Float,
        debug: ((detJson: String, recJson: String) -> Unit)?,
    ): List<TextBlock> {
        val side = ALIGN_DET_LONG_EDGE
        val (pred, rec) = modelAlignSession(nbFile, modelId)
        val thresh = detThreshForModel(modelId)
        NativePaddleEngine.heartbeat("odo_det")
        val srcW = gray.cols()
        val srcH = gray.rows()
        val det = pred.detectQuadsSquare(gray, side, threshold = thresh)
        if (det == null || det.corners.isEmpty()) {
            emitLandmarkDebug(
                debug, det, side, srcW, srcH, emptyList(), emptyList(), null, emptyList(),
            )
            return emptyList()
        }
        val n = det.corners.size
        val bluePts = FloatArray(n * 8)
        val aabbs = ArrayList<Rect>(n)
        val seeds = ArrayList<IntArray>(n)
        val blues = if (debug != null) ArrayList<IntArray>(n) else null
        NativePaddleEngine.heartbeat("odo_expand")
        for (i in det.corners.indices) {
            val photoPts = mapHeatCorners(
                det.corners[i], det.heatW, det.heatH, det.feed,
                det.contentW, det.contentH, srcW, srcH,
            )
            val seedI = roundQuad(photoPts)
            val seedQ = ContentExpandUtils.orientedFromPoints8(intsToFloats(seedI))
            val blueQ = ContentExpandUtils.calculatedOrientedUv(
                seedQ, rotGVert, SET_G_UV_LEFT_FRAC, SET_G_UV_RIGHT_FRAC,
            )
            val blueI = roundQuad(blueQ.pts)
            for (k in 0 until 8) bluePts[i * 8 + k] = blueI[k].toFloat()
            aabbs.add(aabbOf(seedI))
            seeds.add(seedI)
            blues?.add(blueI)
        }
        try {
            rec.clearCrops()
            val raw = recognizeRotGmmQuads(
                gray.nativeObj,
                bluePts,
                rec,
                MAX_SIDE,
                MAX_SIDE,
                landmarkAlphabet = true,
            )
            val out = ArrayList<TextBlock>(n)
            val texts = if (debug != null) ArrayList<String>(n) else null
            for (i in aabbs.indices) {
                val text = OdometerOcrUtils.cleanLandmarkString(raw.asis.getOrNull(i) ?: "")
                val q = seeds[i]
                val pts = listOf(
                    Point(q[0].toDouble(), q[1].toDouble()),
                    Point(q[2].toDouble(), q[3].toDouble()),
                    Point(q[4].toDouble(), q[5].toDouble()),
                    Point(q[6].toDouble(), q[7].toDouble()),
                )
                out.add(TextBlock(text, aabbs[i], points = pts))
                texts?.add(text)
            }
            Log.i(TAG, "$modelId 2048 seeds=$n kept=${out.size} ${srcW}x$srcH thresh=$thresh")
            emitLandmarkDebug(
                debug, det, side, srcW, srcH, seeds, blues ?: emptyList(), raw, texts ?: emptyList(),
            )
            return out
        } finally {
            try {
                rec.clearCrops()
            } catch (_: Throwable) {
            }
        }
    }

    private fun emitLandmarkDebug(
        debug: ((detJson: String, recJson: String) -> Unit)?,
        det: QuadDet?,
        feedFallback: Int,
        srcW: Int,
        srcH: Int,
        seeds: List<IntArray>,
        blues: List<IntArray>,
        raw: OcrRotGmmOut?,
        texts: List<String>,
    ) {
        if (debug == null) return
        fun ints(q: IntArray): JSONArray {
            val a = JSONArray()
            for (v in q) a.put(v)
            return a
        }
        val detJson = JSONObject()
        detJson.put("feed", det?.feed ?: feedFallback)
        detJson.put("heatW", det?.heatW ?: 0)
        detJson.put("heatH", det?.heatH ?: 0)
        detJson.put("contentW", det?.contentW ?: 0)
        detJson.put("contentH", det?.contentH ?: 0)
        detJson.put("capped", det?.capped ?: false)
        detJson.put("srcW", srcW)
        detJson.put("srcH", srcH)
        val hist = JSONArray()
        det?.hist?.forEach { hist.put(it) }
        detJson.put("hist", hist)
        val corners = det?.corners ?: emptyList()
        val scores = det?.scores ?: emptyList()
        val boxes = JSONArray()
        for (i in corners.indices) {
            val box = JSONObject()
            val c = JSONArray()
            for (v in corners[i]) c.put(v.toDouble())
            box.put("corners", c)
            box.put("score", if (i < scores.size) scores[i].toDouble() else 0.0)
            boxes.put(box)
        }
        detJson.put("boxes", boxes)
        val seedArr = JSONArray()
        for (q in seeds) seedArr.put(ints(q))
        val blueArr = JSONArray()
        for (q in blues) blueArr.put(ints(q))
        detJson.put("seeds", seedArr)
        detJson.put("blues", blueArr)
        val recArr = JSONArray()
        if (raw != null) {
            for (i in seeds.indices) {
                val row = JSONObject()
                row.put("seed", ints(seeds[i]))
                row.put("blue", ints(if (i < blues.size) blues[i] else IntArray(0)))
                row.put("recW", raw.recW.getOrElse(i) { 0 })
                row.put("recH", raw.recH.getOrElse(i) { 0 })
                row.put("asis", raw.asis.getOrElse(i) { "" })
                row.put("asisProbs", raw.asisProbs.getOrElse(i) { "" })
                row.put("digits", raw.digits.getOrElse(i) { "" })
                row.put("digitsProbs", raw.digitsProbs.getOrElse(i) { "" })
                row.put("text", texts.getOrElse(i) { "" })
                recArr.put(row)
            }
        }
        debug.invoke(detJson.toString(), recArr.toString())
    }

    // -----------------------------------------------------------------------------------------
    // Multi-Domain Photo Collection & Directories
    // -----------------------------------------------------------------------------------------

    data class PhotoRef(
        val file: File,
        val domain: String,
        val displayName: String,
        val nativeW: Int = 0,
        val nativeH: Int = 0,
    )

    data class Result(
        val reportDir: File,
        val jsonFile: File,
        val nPhotos: Int,
        val models: List<String>,
        val arch: String,
        val message: String,
    )

    data class QuadDet(
        val corners: List<FloatArray>,
        val heatW: Int,
        val heatH: Int,
        val feed: Int,
        val contentW: Int,
        val contentH: Int,
        val capped: Boolean,
        val scores: List<Float>,
        val hist: List<Int>,
        val nStripes: Int = 1,
        val postMs: Long = 0L,
        val postPath: String = "unknown",
        val inputShareRc: Int = 0,
    )

    private data class SeedRec(
        val score: Float,
        val uSpan: Float,
        val vSpan: Float,
        val aabb: Rect,
        val seed: IntArray,
        val blue: IntArray,
    )

    fun modelArchForDevice(): String = NativePaddleEngine.modelArchForPrimaryAbi()

    fun pumpPhotoDir(context: Context): File =
        File(context.getExternalFilesDir(null), "pump_photos").also { it.mkdirs() }

    fun dashPhotoDir(context: Context): File =
        File(context.getExternalFilesDir(null), "dash_photos").also { it.mkdirs() }

    fun expensePhotoDir(context: Context): File {
        val dir = File(context.getExternalFilesDir(null), "expense_photos").also { it.mkdirs() }
        val f = File(dir, EXPENSE_BASENAME)
        if (!f.isFile || f.length() == 0L) {
            try {
                context.assets.open(EXPENSE_ASSET).use { input ->
                    f.outputStream().use { output -> input.copyTo(output) }
                }
                Log.i(TAG, "Seeded expense receipt $EXPENSE_BASENAME into ${f.absolutePath}")
            } catch (t: Throwable) {
                Log.w(TAG, "Could not seed $EXPENSE_ASSET: ${t.message}")
            }
        }
        return dir
    }

    fun reportDir(context: Context): File =
        File(context.getExternalFilesDir(null), "multi_scale_det_reports").also { it.mkdirs() }

    /**
     * Collects photos from Pump, Dash, and Expense directories in deterministic order.
     */
    fun collectPhotos(context: Context): List<PhotoRef> {
        val exts = setOf("jpg", "jpeg", "png", "dng")
        val dirs = listOf(
            "pump" to pumpPhotoDir(context),
            "dash" to dashPhotoDir(context),
            "expense" to expensePhotoDir(context),
        )
        val out = ArrayList<PhotoRef>()
        for ((domain, dir) in dirs) {
            val files = dir.listFiles { f -> f.isFile && f.extension.lowercase() in exts }
                ?.sortedBy { it.name } ?: emptyList()
            for (f in files) {
                val (nw, nh) = try {
                    ImageIngestionProvider.probeDimensions(context, f.absolutePath)
                } catch (_: Throwable) {
                    0 to 0
                }
                out.add(PhotoRef(f, domain, f.name, nw, nh))
            }
        }
        return out
    }

    fun countByDomain(photos: List<PhotoRef>): Map<String, Int> =
        photos.groupingBy { it.domain }.eachCount()

    fun detThreshForModel(modelId: String): Float = when {
        modelId == "product_det" || modelId.startsWith("v3_") -> HEAT_THR_U8_GE1
        modelId.contains("PP-OCRv6", ignoreCase = true) -> 0.20f
        modelId.contains("PP-OCRv5", ignoreCase = true) -> 0.30f
        else -> 0.30f
    }

    fun availableModels(
        context: Context,
        arch: String = modelArchForDevice(),
    ): List<ExperimentModelRegistry.DetModelSpec> {
        return ExperimentModelRegistry.discoverDetModels(context, arch)
    }

    fun effectiveModels(
        context: Context,
        arch: String = modelArchForDevice(),
    ): List<ExperimentModelRegistry.DetModelSpec> {
        return availableModels(context, arch).filterNot {
            it.id.equals("PP-OCRv5_server_det", ignoreCase = true)
        }
    }

    /** Cells that must not run. Null means run the cell. */
    fun skipReasonForCell(modelId: String, geom: DetGeometry): String? {
        if (modelId.equals("PP-OCRv6_medium_det", ignoreCase = true) &&
            geom is DetGeometry.Square && geom.side >= 4096
        ) {
            return "skipped_sq4096_v6_medium (covered by 4096x1024 5-strip)"
        }
        return null
    }

    class ByteArrayHolder(var array: ByteArray = ByteArray(0))

    private fun cellId(photoIdx: Int, geomIdx: Int, modelIdx: Int, nGeoms: Int, nModels: Int): Int =
        (photoIdx * nGeoms + geomIdx) * nModels + modelIdx + 1

    private fun photoIndexForId(id: Int, nGeoms: Int, nModels: Int): Int =
        (id - 1) / (nGeoms * nModels)

    private fun idTag(id: Int): String = ReportCollapser.idTag(id)
    private fun htmlBegin(id: Int) = ReportCollapser.htmlBegin(id)
    private fun htmlEnd(id: Int) = ReportCollapser.htmlEnd(id)
    private fun jsonBegin(id: Int) = ReportCollapser.jsonBegin(id)
    private fun jsonEnd(id: Int) = ReportCollapser.jsonEnd(id)

    // -----------------------------------------------------------------------------------------
    // MonoDetPredictor (Square & Horizontal Stripe execution)
    // -----------------------------------------------------------------------------------------

    class MonoDetPredictor(
        val nbFile: File,
        val modelId: String = "product_det",
        val feedW: Int,
        val feedH: Int,
        private val heatScratch: Mat? = null,
        val useSharedInput: Boolean = false,
    ) : AutoCloseable {
        private var pred: PaddlePredictor? = null
        private val feedBuf: ByteArray? = if (useSharedInput) null else ByteArray(feedW * feedH)

        constructor(
            nbFile: File,
            feedBySide: Map<Int, ByteArray>,
            heatScratch: Mat?,
        ) : this(
            nbFile = nbFile,
            modelId = "product_det",
            feedW = feedBySide.keys.firstOrNull() ?: 2048,
            feedH = feedBySide.keys.firstOrNull() ?: 2048,
            heatScratch = heatScratch,
            useSharedInput = false,
        )

        init {
            val config = MobileConfig()
            config.setThreads(4)
            config.setPowerMode(PowerMode.LITE_POWER_NO_BIND)
            config.setModelFromFile(nbFile.absolutePath)
            val p = PaddlePredictor.createPaddlePredictor(config)
                ?: throw IllegalStateException("createPaddlePredictor null for ${nbFile.name}")
            p.getInput(0).resize(longArrayOf(1, 1, feedH.toLong(), feedW.toLong()))
            pred = p
        }

        override fun close() {
            val p = pred ?: return
            pred = null
            NativePaddleEngine.releasePredictor(p, "exp_det_$modelId")
        }

        fun detectQuads(gray: Mat, side: Int): QuadDet? = detectQuadsSquare(gray, side)

        fun detectQuadsSquare(
            gray: Mat,
            side: Int,
            threshold: Float = HEAT_THR_U8_GE1,
            sharedFeedBuf: java.nio.ByteBuffer? = null,
        ): QuadDet? {
            if (gray.empty()) return null
            val p = pred ?: throw IllegalStateException("MonoDetPredictor is closed")
            val srcW = gray.cols()
            val srcH = gray.rows()
            val (contentW, contentH) = contentSize(srcW, srcH, side)
            val input = p.getInput(0)
            var inputShareRc = 0
            var shareHeld = false

            try {
                if (sharedFeedBuf != null) {
                    val okScale = NativeImageUtils.scalePackedU8(gray, sharedFeedBuf, side, contentW, contentH)
                    if (!okScale) return null
                    val nbytes = side * side
                    inputShareRc = NativeImageUtils.shareTensorInputU8(input, sharedFeedBuf, 0, nbytes)
                    if (inputShareRc <= 0) {
                        val bytes = ByteArray(nbytes)
                        sharedFeedBuf.position(0)
                        sharedFeedBuf.get(bytes)
                        if (!input.setData(bytes)) return null
                    } else {
                        shareHeld = true
                    }
                } else {
                    val buf = feedBuf ?: return null
                    var scaled: Mat = gray
                    var ownedScale = false
                    var square: Mat? = null
                    try {
                        if (contentW != srcW || contentH != srcH) {
                            val m = Mat()
                            ownedScale = true
                            scaled = m
                            Imgproc.resize(
                                gray, m,
                                Size(contentW.toDouble(), contentH.toDouble()),
                                0.0, 0.0, Imgproc.INTER_AREA,
                            )
                        }
                        val feed = if (
                            scaled.type() == CvType.CV_8UC1 &&
                            scaled.cols() == side &&
                            scaled.rows() == side
                        ) {
                            scaled
                        } else {
                            val sq = Mat.zeros(side, side, CvType.CV_8UC1)
                            square = sq
                            val roi = sq.submat(0, contentH, 0, contentW)
                            try {
                                scaled.copyTo(roi)
                            } finally {
                                roi.release()
                            }
                            sq
                        }
                        Arrays.fill(buf, 0.toByte())
                        NativeImageUtils.populateMonoUInt8(feed, buf, side, side)
                    } finally {
                        square?.release()
                        if (ownedScale) scaled.release()
                    }
                    if (!input.setData(buf)) return null
                }

                p.run()
                val output = p.getOutput(0)
                val dims = output.shape()
                val heatH = dims[2].toInt()
                val heatW = dims[3].toInt()
                val scratch = heatScratch
                if (scratch != null && heatW.toLong() * heatH.toLong() > scratch.total()) {
                    Log.e(TAG, "heat ${heatW}x$heatH exceeds scratch ${scratch.total()}")
                    return null
                }

                val tPost0 = System.currentTimeMillis()
                val nativeRes = NativeImageUtils.processHeatmap(
                    tensor = output,
                    threshold = threshold,
                    minArea = HEAT_MIN_AREA,
                    boxMode = NativeImageUtils.HEATMAP_BOX_MIN_AREA_RECT,
                    maskDilatePasses = 0,
                    maxBoxes = HEATMAP_MAX_BOXES_DEFAULT,
                    growCells = 0,
                    scratchY = if (sharedFeedBuf != null) null else scratch,
                ) ?: return null
                val postMs = System.currentTimeMillis() - tPost0
                val postPath = NativeImageUtils.lastHeatmapPostPath()

                val boxFloats = nativeRes.size - 100
                if (boxFloats < 0 || boxFloats % 9 != 0) return null
                val n = boxFloats / 9
                val corners = ArrayList<FloatArray>(n)
                val scores = ArrayList<Float>(n)
                for (i in 0 until n) {
                    val o = i * 9
                    corners.add(
                        floatArrayOf(
                            nativeRes[o], nativeRes[o + 1], nativeRes[o + 2], nativeRes[o + 3],
                            nativeRes[o + 4], nativeRes[o + 5], nativeRes[o + 6], nativeRes[o + 7],
                        ),
                    )
                    scores.add(nativeRes[o + 8])
                }
                val hist = List(100) { i -> nativeRes[boxFloats + i].toInt() }
                return QuadDet(
                    corners = corners,
                    heatW = heatW,
                    heatH = heatH,
                    feed = side,
                    contentW = contentW,
                    contentH = contentH,
                    capped = n == HEATMAP_MAX_BOXES_DEFAULT,
                    scores = scores,
                    hist = hist,
                    nStripes = 1,
                    postMs = postMs,
                    postPath = postPath,
                    inputShareRc = inputShareRc,
                )
            } finally {
                if (shareHeld) {
                    NativeImageUtils.releaseSharedTensorInputU8()
                }
            }
        }

        fun detectQuadsHorizontalStripe(
            gray: Mat,
            stripeW: Int,
            stripeH: Int,
            overlapPx: Int = 128,
            threshold: Float = HEAT_THR_U8_GE1,
            stripeScaledMat: Mat? = null,
            stripeCombinedHeatHolder: ByteArrayHolder? = null,
            sharedFeedBuf: java.nio.ByteBuffer? = null,
            stripeFeedScratchHolder: ByteArrayHolder? = null,
        ): QuadDet? {
            if (gray.empty()) return null
            val p = pred ?: throw IllegalStateException("MonoDetPredictor is closed")
            val srcW = gray.cols()
            val srcH = gray.rows()

            // 1. Proportional scale so scaledW = stripeW
            val scaledW = stripeW
            val scaledH = max(1, (srcH.toFloat() * stripeW.toFloat() / srcW.toFloat()).roundToInt())
            val scaled = stripeScaledMat ?: Mat()
            val ownedScaled = stripeScaledMat == null
            try {
                val interp = if (scaledW < srcW) Imgproc.INTER_AREA else Imgproc.INTER_LINEAR
                Imgproc.resize(gray, scaled, Size(scaledW.toDouble(), scaledH.toDouble()), 0.0, 0.0, interp)

                // 2. Compute vertical stripe offsets
                val stride = max(1, stripeH - overlapPx)
                val yStarts = mutableListOf<Int>()
                if (scaledH <= stripeH) {
                    yStarts.add(0)
                } else {
                    var y = 0
                    while (y + stripeH < scaledH) {
                        yStarts.add(y)
                        y += stride
                    }
                    yStarts.add(scaledH - stripeH)
                }
                val distinctStarts = yStarts.distinct()

                // 3. Combined heat canvas (1 byte/pixel)
                val needed = scaledW * scaledH
                val combinedHeat = if (stripeCombinedHeatHolder != null) {
                    if (stripeCombinedHeatHolder.array.size < needed) {
                        stripeCombinedHeatHolder.array = ByteArray(needed)
                    } else {
                        Arrays.fill(stripeCombinedHeatHolder.array, 0, needed, 0.toByte())
                    }
                    stripeCombinedHeatHolder.array
                } else {
                    ByteArray(needed)
                }

                // 4. Run stripes and max-merge
                val input = p.getInput(0)
                val nStripeBytes = stripeW * stripeH
                val feedScratch = if (stripeFeedScratchHolder != null) {
                    if (stripeFeedScratchHolder.array.size < nStripeBytes) {
                        stripeFeedScratchHolder.array = ByteArray(nStripeBytes)
                    }
                    stripeFeedScratchHolder.array
                } else {
                    feedBuf ?: ByteArray(nStripeBytes)
                }

                var allSharedOk = sharedFeedBuf != null
                for (y0 in distinctStarts) {
                    val copyRows = min(stripeH, scaledH - y0)
                    if (scaledH < stripeH) Arrays.fill(feedScratch, 0, nStripeBytes, 0.toByte())
                    val roi = scaled.submat(y0, y0 + copyRows, 0, scaledW)
                    try {
                        roi.get(0, 0, feedScratch)
                    } finally {
                        roi.release()
                    }

                    var shareHeld = false
                    try {
                        if (sharedFeedBuf != null) {
                            sharedFeedBuf.clear()
                            sharedFeedBuf.put(feedScratch, 0, nStripeBytes)
                            sharedFeedBuf.position(0)
                            val shareRc = NativeImageUtils.shareTensorInputU8(input, sharedFeedBuf, 0, nStripeBytes)
                            if (shareRc <= 0) {
                                allSharedOk = false
                                if (!input.setData(feedScratch)) return null
                            } else {
                                shareHeld = true
                            }
                        } else {
                            if (!input.setData(feedScratch)) return null
                        }

                        p.run()
                    } finally {
                        if (shareHeld) {
                            NativeImageUtils.releaseSharedTensorInputU8()
                        }
                    }

                    val output = p.getOutput(0)
                    val tileHeat = NativeImageUtils.heatmapToUInt8Array(output)

                    // Max-merge rows into combinedHeat
                    for (r in 0 until copyRows) {
                        val srcOff = r * stripeW
                        val dstOff = (y0 + r) * scaledW
                        for (c in 0 until stripeW) {
                            val u = combinedHeat[dstOff + c].toInt() and 0xFF
                            val v = tileHeat[srcOff + c].toInt() and 0xFF
                            if (v > u) {
                                combinedHeat[dstOff + c] = v.toByte()
                            }
                        }
                    }
                }

                // 5. Run processHeatmapU8 ONCE on the merged canvas
                val tPost0 = System.currentTimeMillis()
                val nativeRes = NativeImageUtils.processHeatmapU8(
                    heatU8 = combinedHeat,
                    width = scaledW,
                    height = scaledH,
                    threshold = threshold,
                    minArea = HEAT_MIN_AREA,
                    boxMode = NativeImageUtils.HEATMAP_BOX_MIN_AREA_RECT,
                    maskDilatePasses = 0,
                    maxBoxes = HEATMAP_MAX_BOXES_DEFAULT,
                    growCells = 0,
                    scratchY = null,
                ) ?: return null
                val postMs = System.currentTimeMillis() - tPost0
                val postPath = NativeImageUtils.lastHeatmapPostPath()

                val boxFloats = nativeRes.size - 100
                if (boxFloats < 0 || boxFloats % 9 != 0) return null
                val n = boxFloats / 9
                val corners = ArrayList<FloatArray>(n)
                val scores = ArrayList<Float>(n)
                for (i in 0 until n) {
                    val o = i * 9
                    // Map corners from (scaledW, scaledH) back to (srcW, srcH)
                    val x1 = nativeRes[o] * srcW.toFloat() / scaledW.toFloat()
                    val y1 = nativeRes[o + 1] * srcH.toFloat() / scaledH.toFloat()
                    val x2 = nativeRes[o + 2] * srcW.toFloat() / scaledW.toFloat()
                    val y2 = nativeRes[o + 3] * srcH.toFloat() / scaledH.toFloat()
                    val x3 = nativeRes[o + 4] * srcW.toFloat() / scaledW.toFloat()
                    val y3 = nativeRes[o + 5] * srcH.toFloat() / scaledH.toFloat()
                    val x4 = nativeRes[o + 6] * srcW.toFloat() / scaledW.toFloat()
                    val y4 = nativeRes[o + 7] * srcH.toFloat() / scaledH.toFloat()
                    corners.add(floatArrayOf(x1, y1, x2, y2, x3, y3, x4, y4))
                    scores.add(nativeRes[o + 8])
                }
                val hist = List(100) { i -> nativeRes[boxFloats + i].toInt() }
                return QuadDet(
                    corners = corners,
                    heatW = scaledW,
                    heatH = scaledH,
                    feed = stripeW,
                    contentW = scaledW,
                    contentH = scaledH,
                    capped = n == HEATMAP_MAX_BOXES_DEFAULT,
                    scores = scores,
                    hist = hist,
                    nStripes = distinctStarts.size,
                    postMs = postMs,
                    postPath = postPath,
                    inputShareRc = if (allSharedOk) 1 else 0,
                )
            } finally {
                if (ownedScaled) scaled.release()
            }
        }
    }

    // -----------------------------------------------------------------------------------------
    // Execution Loop & HTML Reporting
    // -----------------------------------------------------------------------------------------

    suspend fun run(
        context: Context,
        maxPhotos: Int? = null,
        allowNames: Collection<String>? = null,
        allowDomains: Set<String>? = null,
        includeLargeGeoms: Boolean = true,
        onLog: (String) -> Unit = {},
        onProgress: (done: Int, total: Int, name: String) -> Unit = { _, _, _ -> },
    ): Result = withContext(Dispatchers.IO) {
        val arch = modelArchForDevice()
        val models = effectiveModels(context, arch)
        if (models.isEmpty()) {
            throw IllegalStateException("No det models found for arch=$arch")
        }
        val geometries = if (includeLargeGeoms) FULL_GEOMETRIES else VALIDATION_GEOMETRIES
        val allow = allowNames?.toSet()
        val photosAll = collectPhotos(context).filter { ref ->
            (allowDomains == null || ref.domain in allowDomains) &&
                (allow == null || ref.displayName in allow || ref.file.name in allow)
        }
        val photos = if (maxPhotos != null) photosAll.take(maxPhotos) else photosAll
        if (photos.isEmpty()) {
            throw IllegalStateException(
                "No photos matching filter (allowDomains=$allowDomains, allowNames=${allow?.size})"
            )
        }

        val nPhotos = photos.size
        val nGeoms = geometries.size
        val nModels = models.size
        val nCells = nPhotos * nGeoms * nModels
        val counts = countByDomain(photos)
        val ts = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())
        val outDir = reportDir(context)
        val cellsDir = File(outDir, "cells").also { it.mkdirs() }
        cellsDir.listFiles()?.forEach { it.delete() }

        val rowsPerFile = ExperimentReportHtml.htmlRowsPerFile(context)
        val nParts = ExperimentReportHtml.nParts(nPhotos, rowsPerFile)
        val chunks = ExperimentReportHtml.photoChunks(nPhotos, rowsPerFile)
        val reportStem = "multi_scale_det_report_$ts"
        val sparseFile = File(outDir, "multi_scale_det_results_$ts.sparse")
        val statusFile = File(outDir, "multi_scale_det_status_$ts.json")
        val manifestFile = File(outDir, "multi_scale_det_manifest_$ts.json")
        val cursorFile = File(outDir, "multi_scale_det_cursor_$ts.txt")

        val cellOrder = ArrayList<ReportCellRef>(nCells)
        for (pi in photos.indices) {
            for (gi in geometries.indices) {
                for (mi in models.indices) {
                    val id = cellId(pi, gi, mi, nGeoms, nModels)
                    cellOrder.add(ReportCellRef(id, pi, gi, mi))
                }
            }
        }

        onLog(
            "START arch=$arch models=${models.map { it.id }} nPhotos=$nPhotos nGeoms=$nGeoms nCells=$nCells " +
                "counts=$counts geoms=${geometries.map { it.key }} out=${outDir.name} ts=$ts",
        )
        NativePaddleEngine.releaseAllPredictors("multi_scale_det_begin")
        try {
        System.gc()

        writeManifest(manifestFile, ts, arch, photos, counts, models, geometries, nCells)
        chunks.forEachIndexed { part0, photoRange ->
            val partIndex1 = part0 + 1
            val partFile = ExperimentReportHtml.partFile(outDir, reportStem, partIndex1, nParts)
            writeSparseHtml(
                partFile, ts, arch, photos, counts, models, geometries, photoRange,
                partIndex1, nParts, reportStem,
            )
        }
        writeSparseResults(sparseFile, ts, arch, photos, counts, models, geometries, nCells)
        cursorFile.writeText("0")
        writeStatus(statusFile, ts, "stage1_done", 0, nCells, 0, "skeleton")
        onLog("STAGE1 html_parts=$nParts stem=$reportStem sparse=${sparseFile.name} cells=$nCells")

        val collapser = ReportCollapser(
            htmlFileForId = { id ->
                val pi = photoIndexForId(id, nGeoms, nModels)
                val partIndex1 = ExperimentReportHtml.partIndex1ForPhoto(pi, rowsPerFile)
                ExperimentReportHtml.partFile(outDir, reportStem, partIndex1, nParts)
            },
            cellsDir = cellsDir,
            cursorFile = cursorFile,
            nCells = nCells,
            cellOrder = cellOrder,
            onLog = onLog,
            sparseFile = sparseFile,
            onStatus = { phase, done, total, cursor, detail ->
                writeStatus(statusFile, ts, phase, done, total, cursor, detail)
            },
            periodMs = COLLAPSE_PERIOD_MS,
        )
        val collapseJob = collapser.start(this)

        var ownBuffers = false
        var master: BufferSet? = null
        var workspace: BufferSet? = null
        val overlaySmall = Mat()
        val overlayRgba = Mat()
        val stripeScaledMat = Mat()
        val stripeCombinedHeatHolder = ByteArrayHolder()
        val stripeFeedScratchHolder = ByteArrayHolder()
        var cellsDone = 0
        val published = HashSet<Int>(nCells)
        var runError: Throwable? = null

        fun publish(id: Int, htmlBody: String, jsonBody: String, label: String) {
            if (!published.add(id)) return
            ReportCollapser.publishCell(cellsDir, id, htmlBody, jsonBody)
            cellsDone++
            onProgress(cellsDone, nCells, label)
        }

        fun publishError(
            id: Int,
            photo: PhotoRef,
            model: String,
            geom: DetGeometry,
            err: String,
            mem: ExperimentMemSampler.MemPeak? = null,
        ) {
            val sb = StringBuilder()
            sb.append("<span class='stat' style='color:#f66'>").append(esc(err)).append("</span>")
            if (mem != null) {
                sb.append("<br><span class='stat'>").append(esc(mem.formatHtml())).append("</span>")
            }
            val o = JSONObject()
                .put("id", id)
                .put("id_tag", idTag(id))
                .put("photo", photo.displayName)
                .put("domain", photo.domain)
                .put("model", model)
                .put("geometry", geom.key)
                .put("status", "error")
                .put("error", err)
            if (mem != null) o.put("mem", mem.toJson())
            val label = "${photo.displayName} ${geom.label} $model: $err"
            publish(id, sb.toString(), o.toString(), label)
        }

        fun publishSkipped(
            id: Int,
            photo: PhotoRef,
            model: String,
            geom: DetGeometry,
            reason: String,
        ) {
            val html = "<span class='stat' style='color:#888'>SKIPPED: ${esc(reason)}</span>"
            val o = JSONObject()
                .put("id", id)
                .put("id_tag", idTag(id))
                .put("photo", photo.displayName)
                .put("domain", photo.domain)
                .put("model", model)
                .put("geometry", geom.key)
                .put("status", "skipped")
                .put("reason", reason)
            val label = "${photo.displayName} ${geom.label} $model: skipped"
            publish(id, html, o.toString(), label)
        }

        try {
            if (NativePaddleEngine.isAvailableGlobally) {
                master = NativePaddleEngine.bufferSetA
                workspace = NativePaddleEngine.bufferSetB
                ownBuffers = false
            } else {
                master = BufferSet(MAX_SIDE, MAX_SIDE)
                workspace = BufferSet(MAX_SIDE, MAX_SIDE)
                ownBuffers = true
            }
            master.resize(MAX_SIDE, MAX_SIDE)
            workspace.resize(MAX_SIDE, MAX_SIDE)

            // Outer loop = model, Middle loop = geometry, Inner loop = photo
            for (mi in models.indices) {
                val modelSpec = models[mi]
                for (gi in geometries.indices) {
                    val geom = geometries[gi]
                    val skipReason = skipReasonForCell(modelSpec.id, geom)
                    if (skipReason != null) {
                        onLog("SERIES_SKIP model=${modelSpec.id} geom=${geom.key} reason=$skipReason")
                        for (pi in photos.indices) {
                            val ref = photos[pi]
                            val id = cellId(pi, gi, mi, nGeoms, nModels)
                            publishSkipped(id, ref, modelSpec.id, geom, skipReason)
                        }
                        continue
                    }
                    onLog("SERIES_START model=${modelSpec.id} geom=${geom.key} (${geom.feedW}x${geom.feedH})")
                    var pred: MonoDetPredictor? = null
                    var loadMemPeak: ExperimentMemSampler.MemPeak? = null
                    var loadError: Throwable? = null

                    try {
                        val (p, loadPeak) = ExperimentMemSampler.measure("load_${modelSpec.id}_${geom.key}", onLog = onLog) {
                            MonoDetPredictor(
                                nbFile = modelSpec.nbFile,
                                modelId = modelSpec.id,
                                feedW = geom.feedW,
                                feedH = geom.feedH,
                                heatScratch = null,
                                useSharedInput = true,
                            )
                        }
                        pred = p
                        loadMemPeak = loadPeak
                    } catch (t: Throwable) {
                        loadError = t
                        Log.e(TAG, "Load failed for ${modelSpec.id} ${geom.key}", t)
                        onLog("LOAD_FAIL ${modelSpec.id} ${geom.key}: ${t.javaClass.simpleName} ${t.message}")
                    }

                    if (pred == null || loadError != null) {
                        val errStr = "load_fail: ${loadError?.message ?: "unknown"}"
                        for (pi in photos.indices) {
                            val ref = photos[pi]
                            val id = cellId(pi, gi, mi, nGeoms, nModels)
                            publishError(id, ref, modelSpec.id, geom, errStr, loadMemPeak)
                        }
                        System.gc()
                        continue
                    }

                    val activePred = pred ?: continue
                    for (pi in photos.indices) {
                        val ref = photos[pi]
                        val id = cellId(pi, gi, mi, nGeoms, nModels)
                        val cellLabel = "${ref.displayName} [${geom.label}] ${modelSpec.id}"

                        val ingested = try {
                            ingestPhotoToMaster(context, ref, master, workspace, MAX_SIDE, onLog)
                        } catch (t: Throwable) {
                            false
                        }
                        if (!ingested) {
                            publishError(id, ref, modelSpec.id, geom, "ingest_fail")
                            continue
                        }

                        try {
                            val detThresh = detThreshForModel(modelSpec.id)
                            val (detResult, detMem) = ExperimentMemSampler.measure("det_${modelSpec.id}_${geom.key}_$pi") {
                                val t0 = System.currentTimeMillis()
                                val sharedFeedBuf = (workspace.s as BufferSet.Instance).tensorBindRaw()
                                val det = when (geom) {
                                    is DetGeometry.Square -> activePred.detectQuadsSquare(
                                        gray = master.p.mat,
                                        side = geom.side,
                                        threshold = detThresh,
                                        sharedFeedBuf = sharedFeedBuf,
                                    )
                                    is DetGeometry.HorizontalStripe -> activePred.detectQuadsHorizontalStripe(
                                        gray = master.p.mat,
                                        stripeW = geom.stripeW,
                                        stripeH = geom.stripeH,
                                        overlapPx = geom.overlapPx,
                                        threshold = detThresh,
                                        stripeScaledMat = stripeScaledMat,
                                        stripeCombinedHeatHolder = stripeCombinedHeatHolder,
                                        sharedFeedBuf = sharedFeedBuf,
                                        stripeFeedScratchHolder = stripeFeedScratchHolder,
                                    )
                                }
                                val detMs = System.currentTimeMillis() - t0
                                Pair(det, detMs)
                            }
                            val (det, detMs) = detResult
                            if (det == null) {
                                publishError(id, ref, modelSpec.id, geom, "det_null", mem = detMem)
                                continue
                            }

                            val seeds = ArrayList<SeedRec>(det.corners.size)
                            val srcW = master.p.width
                            val srcH = master.p.height

                            for (i in det.corners.indices) {
                                val photoPts = when (geom) {
                                    is DetGeometry.Square -> mapHeatCorners(
                                        det.corners[i], det.heatW, det.heatH, det.feed,
                                        det.contentW, det.contentH, srcW, srcH,
                                    )
                                    is DetGeometry.HorizontalStripe -> det.corners[i]
                                }
                                val seedI = roundQuad(photoPts)
                                val seedQ = ContentExpandUtils.orientedFromPoints8(intsToFloats(seedI))
                                val blueQ = ContentExpandUtils.calculatedOrientedUv(
                                    seedQ, ROT_G_VERT, SET_G_UV_LEFT_FRAC, SET_G_UV_RIGHT_FRAC,
                                )
                                val blueI = roundQuad(blueQ.pts)
                                seeds.add(
                                    SeedRec(
                                        score = det.scores.getOrElse(i) { 0f },
                                        uSpan = seedQ.longAxisBw(),
                                        vSpan = seedQ.shortAxisBh(),
                                        aabb = aabbOf(seedI),
                                        seed = seedI,
                                        blue = blueI,
                                    ),
                                )
                            }

                            val overlayB64 = renderQuadOverlay(master.p.mat, seeds, overlaySmall, overlayRgba)
                            val html = cellHtml(
                                seeds = seeds,
                                overlayB64 = overlayB64,
                                stripes = det.nStripes,
                                detThresh = detThresh,
                                detMs = detMs,
                                postMs = det.postMs,
                                mem = detMem,
                                postPath = det.postPath,
                                inputShareRc = det.inputShareRc,
                            )
                            val json = cellJson(
                                id = id,
                                photo = ref,
                                model = modelSpec.id,
                                geom = geom,
                                detThresh = detThresh,
                                seeds = seeds,
                                stripes = det.nStripes,
                                detMs = detMs,
                                postMs = det.postMs,
                                hist = det.hist,
                                mem = detMem,
                                loadMem = loadMemPeak,
                                postPath = det.postPath,
                                inputShareRc = det.inputShareRc,
                            )
                            publish(id, html, json, cellLabel)
                        } catch (t: Throwable) {
                            Log.e(TAG, "Det error for $cellLabel", t)
                            publishError(id, ref, modelSpec.id, geom, t.message ?: t.javaClass.simpleName)
                            if (t is OutOfMemoryError) {
                                onLog("OOM on $cellLabel — skipping remaining photos for this geometry")
                                for (remPi in (pi + 1) until photos.size) {
                                    val remId = cellId(remPi, gi, mi, nGeoms, nModels)
                                    publishError(remId, photos[remPi], modelSpec.id, geom, "oom_skip")
                                }
                                break
                            }
                        }
                    }

                    try {
                        pred?.close()
                    } catch (_: Throwable) {
                    }
                    pred = null
                    System.gc()
                }
            }
        } catch (t: Throwable) {
            runError = t
            onLog("RUN_ERROR ${t.javaClass.simpleName}: ${t.message}")
            Log.e(TAG, "run failed", t)
        } finally {
            NativePaddleEngine.releaseAllPredictors("multi_scale_det_end")
            try { overlaySmall.release() } catch (_: Throwable) {}
            try { overlayRgba.release() } catch (_: Throwable) {}
            try { stripeScaledMat.release() } catch (_: Throwable) {}
            collapser.requestFinal("multi_scale_det final collapse")
            try {
                collapseJob.join()
            } catch (_: CancellationException) {
            }
            collapser.drainAll()
            if (ownBuffers) {
                try {
                    master?.release()
                } catch (_: Throwable) {
                }
                try {
                    workspace?.release()
                } catch (_: Throwable) {
                }
            } else {
                try {
                    master?.clearCrops()
                } catch (_: Throwable) {
                }
                try {
                    workspace?.clearCrops()
                } catch (_: Throwable) {
                }
            }
            val phase = if (runError == null) "done" else "failed"
            writeStatus(
                statusFile, ts, phase, collapser.cursor, nCells, collapser.cursor,
                runError?.message ?: "complete",
            )
        }
        if (runError != null) throw runError

        val msg = "DONE arch=$arch nPhotos=$nPhotos nGeoms=$nGeoms nModels=$nModels nCells=$nCells ts=$ts"
        onLog(msg)
        Result(outDir, sparseFile, nPhotos, models.map { it.id }, arch, msg)
        } finally {
            // The sweep releases the shared tiers, including on throw. Put tiny det,
            // v5 rec, and the v5 dictionary back on every return.
            onLog("loadProductionModels default tiny det + v5 rec")
            NativePaddleEngine.loadProductionModels(context)
        }
    }

    // -----------------------------------------------------------------------------------------
    // Helpers (Letterbox, Mapping, Overlay, JSON, HTML)
    // -----------------------------------------------------------------------------------------

    private fun contentSize(srcW: Int, srcH: Int, side: Int): Pair<Int, Int> {
        val long = max(srcW, srcH).coerceAtLeast(1)
        if (long <= side) return srcW.coerceAtLeast(1) to srcH.coerceAtLeast(1)
        val scale = side.toFloat() / long.toFloat()
        var cw = (srcW * scale).roundToInt().coerceIn(1, side)
        var ch = (srcH * scale).roundToInt().coerceIn(1, side)
        if (srcW >= srcH) cw = side else ch = side
        return cw to ch
    }

    private fun mapHeatCorners(
        heat: FloatArray,
        heatW: Int,
        heatH: Int,
        feed: Int,
        contentW: Int,
        contentH: Int,
        srcW: Int,
        srcH: Int,
    ): FloatArray {
        val out = FloatArray(8)
        val hw = heatW.coerceAtLeast(1).toFloat()
        val hh = heatH.coerceAtLeast(1).toFloat()
        val cw = contentW.coerceAtLeast(1).toFloat()
        val ch = contentH.coerceAtLeast(1).toFloat()
        for (i in 0 until 4) {
            val fx = heat[i * 2] * feed.toFloat() / hw
            val fy = heat[i * 2 + 1] * feed.toFloat() / hh
            out[i * 2] = fx * srcW.toFloat() / cw
            out[i * 2 + 1] = fy * srcH.toFloat() / ch
        }
        return out
    }

    private fun roundQuad(pts: FloatArray): IntArray {
        val out = IntArray(8)
        for (i in 0 until 8) out[i] = pts[i].roundToInt()
        return out
    }

    private fun intsToFloats(q: IntArray): FloatArray = FloatArray(q.size) { q[it].toFloat() }

    private fun aabbOf(q: IntArray): Rect {
        val l = minOf(q[0], q[2], q[4], q[6])
        val t = minOf(q[1], q[3], q[5], q[7])
        val r = maxOf(q[0], q[2], q[4], q[6])
        val b = maxOf(q[1], q[3], q[5], q[7])
        return Rect(l, t, if (r > l) r else l + 1, if (b > t) b else t + 1)
    }

    private suspend fun ingestPhotoToMaster(
        context: Context,
        ref: PhotoRef,
        master: BufferSet,
        workspace: BufferSet,
        ingestCap: Int,
        onLog: (String) -> Unit,
    ): Boolean {
        val (imgW, imgH) = try {
            ImageIngestionProvider.probeDimensions(context, ref.file.absolutePath)
        } catch (t: Throwable) {
            onLog("probe fail ${ref.displayName}: ${t.message}")
            return false
        }
        if (imgW <= 0 || imgH <= 0) return false
        val cap = ingestCap.coerceAtMost(MAX_SIDE)
        val maxDim = max(imgW, imgH)
        return try {
            if (maxDim <= cap) {
                master.resize(imgW, imgH)
                master.clearCrops()
                ImageIngestionProvider.ingestFromFile(context, ref.file.absolutePath, master.p)
                true
            } else {
                workspace.resize(imgW, imgH)
                workspace.clearCrops()
                ImageIngestionProvider.ingestFromFile(context, ref.file.absolutePath, workspace.p)
                val scaleFactor = cap.toFloat() / maxDim
                var nw = (imgW * scaleFactor).roundToInt().coerceAtLeast(2)
                var nh = (imgH * scaleFactor).roundToInt().coerceAtLeast(2)
                if (nw % 2 != 0) nw -= 1
                if (nh % 2 != 0) nh -= 1
                master.resize(nw, nh)
                master.clearCrops()
                Imgproc.resize(
                    workspace.p.mat,
                    master.p.mat,
                    Size(nw.toDouble(), nh.toDouble()),
                    0.0, 0.0, Imgproc.INTER_AREA,
                )
                val su = workspace.p.uvMat
                val du = master.p.uvMat
                if (!su.empty() && !du.empty() && du.cols() > 0 && du.rows() > 0) {
                    Imgproc.resize(
                        su, du,
                        Size(du.cols().toDouble(), du.rows().toDouble()),
                        0.0, 0.0, Imgproc.INTER_LINEAR,
                    )
                } else {
                    master.p.clearChroma()
                }
                true
            }
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            onLog("ingest fail ${ref.displayName}: ${t.message}")
            false
        }
    }

    private fun renderQuadOverlay(
        gray: Mat,
        seeds: List<SeedRec>,
        standingSmall: Mat? = null,
        standingRgba: Mat? = null,
    ): String {
        if (gray.empty()) return ""
        val fullW = gray.cols()
        val fullH = gray.rows()
        if (fullW < 1 || fullH < 1) return ""
        val scale = if (fullW > PREVIEW_MAX_W) PREVIEW_MAX_W.toFloat() / fullW else 1f
        val pw = max(1, (fullW * scale).roundToInt())
        val ph = max(1, (fullH * scale).roundToInt())
        val small = standingSmall ?: Mat()
        val rgba = standingRgba ?: Mat()
        val ownedMats = standingSmall == null
        try {
            Imgproc.resize(gray, small, Size(pw.toDouble(), ph.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
            Imgproc.cvtColor(small, rgba, Imgproc.COLOR_GRAY2RGBA)
            fun draw(pts: IntArray, r: Double, g: Double, b: Double) {
                if (pts.size < 8) return
                for (i in 0 until 4) {
                    val j = (i + 1) % 4
                    val x1 = pts[i * 2] * scale
                    val y1 = pts[i * 2 + 1] * scale
                    val x2 = pts[j * 2] * scale
                    val y2 = pts[j * 2 + 1] * scale
                    Imgproc.line(
                        rgba,
                        Point(x1.toDouble(), y1.toDouble()),
                        Point(x2.toDouble(), y2.toDouble()),
                        Scalar(r, g, b, 255.0),
                        1,
                    )
                }
            }
            for (s in seeds) {
                draw(s.seed, 255.0, 0.0, 0.0) // red seed
                draw(s.blue, 0.0, 0.0, 255.0) // blue rec quad
            }
            val bmp = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888)
            Utils.matToBitmap(rgba, bmp)
            val b64 = OcrUtils.bitmapToBase64(bmp, 72)
            bmp.recycle()
            return b64
        } catch (t: Throwable) {
            Log.w(TAG, "overlay: ${t.message}")
            return ""
        } finally {
            if (ownedMats) {
                small.release()
                rgba.release()
            }
        }
    }

    private fun summarizeHeatHist(hist: List<Int>): JSONObject {
        val o = JSONObject()
        o.put("b0", hist.getOrElse(0) { 0 })
        o.put("b1_9", (1..9).sumOf { hist.getOrElse(it) { 0 } })
        o.put("b10_19", (10..19).sumOf { hist.getOrElse(it) { 0 } })
        o.put("b20_29", (20..29).sumOf { hist.getOrElse(it) { 0 } })
        o.put("b30_59", (30..59).sumOf { hist.getOrElse(it) { 0 } })
        o.put("b60_99", (60..99).sumOf { hist.getOrElse(it) { 0 } })
        return o
    }

    private fun cellHtml(
        seeds: List<SeedRec>,
        overlayB64: String,
        stripes: Int,
        detThresh: Float,
        detMs: Long,
        postMs: Long,
        mem: ExperimentMemSampler.MemPeak,
        postPath: String = "unknown",
        inputShareRc: Int = 0,
    ): String {
        val sb = StringBuilder()
        if (overlayB64.isNotEmpty()) {
            sb.append("<img src='data:image/jpeg;base64,").append(overlayB64).append("' loading='lazy'/><br>")
        }
        sb.append("<span class='stat'>")
        sb.append("seeds=").append(seeds.size)
        sb.append(" · thr=").append(String.format(Locale.US, "%.2f", detThresh))
        sb.append(" · stripes=").append(stripes)
        sb.append(" · det=").append(detMs).append("ms")
        sb.append(" · post=").append(postMs).append("ms (").append(postPath).append(", share=").append(inputShareRc).append(")<br>")
        sb.append(esc(mem.formatHtml()))
        sb.append("</span>")
        return sb.toString()
    }

    private fun cellJson(
        id: Int,
        photo: PhotoRef,
        model: String,
        geom: DetGeometry,
        detThresh: Float,
        seeds: List<SeedRec>,
        stripes: Int,
        detMs: Long,
        postMs: Long,
        hist: List<Int>,
        mem: ExperimentMemSampler.MemPeak,
        loadMem: ExperimentMemSampler.MemPeak?,
        postPath: String = "unknown",
        inputShareRc: Int = 0,
    ): String {
        val seedsJa = JSONArray()
        for (s in seeds) {
            seedsJa.put(
                JSONObject()
                    .put("score", s.score.toDouble())
                    .put("u_span", s.uSpan.toDouble())
                    .put("v_span", s.vSpan.toDouble())
                    .put("seed_corners", JSONArray(s.seed.toList()))
                    .put("blue_corners", JSONArray(s.blue.toList())),
            )
        }
        val o = JSONObject()
            .put("id", id)
            .put("id_tag", idTag(id))
            .put("photo", photo.displayName)
            .put("domain", photo.domain)
            .put("model", model)
            .put("geometry", geom.key)
            .put("status", "ok")
            .put("post_path", postPath)
            .put("input_share_rc", inputShareRc)
            .put("det_thresh", detThresh.toDouble())
            .put("seed_count", seeds.size)
            .put("stripes", stripes)
            .put("det_ms", detMs)
            .put("post_ms", postMs)
            .put("heat_hist", summarizeHeatHist(hist))
            .put("mem", mem.toJson())
            .put("seeds", seedsJa)
        if (loadMem != null) o.put("load_mem", loadMem.toJson())
        return o.toString()
    }

    private fun esc(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private fun countsToJson(counts: Map<String, Int>): JSONObject {
        val o = JSONObject()
        for ((k, v) in counts) o.put(k, v)
        return o
    }

    private fun writeManifest(
        f: File,
        ts: String,
        arch: String,
        photos: List<PhotoRef>,
        counts: Map<String, Int>,
        models: List<ExperimentModelRegistry.DetModelSpec>,
        geometries: List<DetGeometry>,
        nCells: Int,
    ) {
        val photosJa = JSONArray()
        photos.forEachIndexed { i, p ->
            photosJa.put(
                JSONObject()
                    .put("idx", i)
                    .put("domain", p.domain)
                    .put("file", p.displayName)
                    .put("native_w", p.nativeW)
                    .put("native_h", p.nativeH),
            )
        }
        val detThresholds = JSONObject()
        for (m in models) {
            detThresholds.put(m.id, detThreshForModel(m.id).toDouble())
        }
        f.writeText(
            JSONObject()
                .put("timestamp", ts)
                .put("arch", arch)
                .put("models", JSONArray(models.map { it.id }))
                .put("det_thresholds", detThresholds)
                .put("geometries", JSONArray(geometries.map { it.key }))
                .put("n_photos", photos.size)
                .put("n_cells", nCells)
                .put("counts", countsToJson(counts))
                .put("photos", photosJa)
                .put("collapse_period_ms", COLLAPSE_PERIOD_MS)
                .toString(2),
        )
    }

    private fun writeSparseHtml(
        f: File,
        ts: String,
        arch: String,
        photos: List<PhotoRef>,
        counts: Map<String, Int>,
        models: List<ExperimentModelRegistry.DetModelSpec>,
        geometries: List<DetGeometry>,
        photoRange: IntRange,
        partIndex1: Int,
        nParts: Int,
        reportStem: String,
    ) {
        val nGeoms = geometries.size
        val nModels = models.size
        val colLabels = listOf("photo", "geometry") + models.map { it.label }
        val metaHtml =
            "<b>Run</b> $ts · <b>Device</b> ${Build.MODEL} · " +
                "<b>Version</b> ${BuildConfig.VERSION_NAME} · <b>arch</b> $arch · " +
                "<b>photos</b> ${photos.size} (pump=${counts["pump"] ?: 0}, dash=${counts["dash"] ?: 0}, expense=${counts["expense"] ?: 0})"

        f.bufferedWriter().use { w ->
            w.append(
                ExperimentReportHtml.documentHead(
                    "Multi-Scale Det (Full+Stripes) Multi-Model $ts",
                    ExperimentReportHtml.Kind.MULTISCALE,
                ),
            )
            w.appendLine("<h1>Multi-Scale Det (Full+Stripes) Multi-Model</h1>")
            w.appendLine("<p class='meta'>$metaHtml</p>")
            w.appendLine(
                "<p class='meta dump-details'>Raw un-deskewed gray only across full squares and horizontal stripes. " +
                    "Seeds-only mode (no recognition) with per-model DBNet thresholds: " +
                    models.joinToString { "${it.id}=${String.format(Locale.US, "%.2f", detThreshForModel(it.id))}" } + ". " +
                    "Columns: photo, geometry, ${models.joinToString { it.label }}. " +
                    "Red: minAreaRect seed box. Blue: rot-G-- expanded quad (left $SET_G_UV_LEFT_FRAC, right $SET_G_UV_RIGHT_FRAC). " +
                    "Peak RAM measured continuously via ProcessMemProbe.</p>",
            )
            w.append(
                ExperimentReportHtml.toolbar(
                    ExperimentReportHtml.Kind.MULTISCALE, colLabels, metaHtml,
                    partIndex1 = partIndex1, nParts = nParts, reportStem = reportStem,
                ),
            )
            w.append(ExperimentReportHtml.tableOpen(colLabels))
            try {
                for (pi in photoRange) {
                    val ref = photos[pi]
                    val photoNum = pi + 1
                    for (gi in geometries.indices) {
                        val geom = geometries[gi]
                        w.append("<tr data-photo='$photoNum'>")
                        if (gi == 0) {
                            w.append(
                                "<td rowspan='$nGeoms' data-col='0'><b>#$photoNum</b> [${esc(ref.domain)}]<br>" +
                                    "<small>${esc(ref.displayName)}</small></td>",
                            )
                        }
                        w.append("<th class='scale' data-col='1'>${esc(geom.label)}</th>")
                        for (mi in models.indices) {
                            val id = cellId(pi, gi, mi, nGeoms, nModels)
                            val colIdx = 2 + mi
                            w.append("<td data-col='$colIdx' id='c${idTag(id)}'>")
                            w.append(htmlBegin(id))
                            w.append("<span class='stat pending'>… ${idTag(id)}</span>")
                            w.append(htmlEnd(id))
                            w.append("</td>")
                        }
                        w.appendLine("</tr>")
                    }
                }
            } finally {
                w.append(
                    ExperimentReportHtml.footer(
                        ExperimentReportHtml.Kind.MULTISCALE, colLabels, metaHtml,
                    ),
                )
            }
        }
    }

    private fun writeSparseResults(
        f: File,
        ts: String,
        arch: String,
        photos: List<PhotoRef>,
        counts: Map<String, Int>,
        models: List<ExperimentModelRegistry.DetModelSpec>,
        geometries: List<DetGeometry>,
        nCells: Int,
    ) {
        val nGeoms = geometries.size
        val nModels = models.size
        f.bufferedWriter().use { w ->
            w.appendLine("# multi-scale multi-model sparse results")
            val detThresholds = JSONObject()
            for (m in models) {
                detThresholds.put(m.id, detThreshForModel(m.id).toDouble())
            }
            w.appendLine(
                JSONObject()
                    .put("_meta", true)
                    .put("timestamp", ts)
                    .put("arch", arch)
                    .put("models", JSONArray(models.map { it.id }))
                    .put("det_thresholds", detThresholds)
                    .put("geometries", JSONArray(geometries.map { it.key }))
                    .put("n_cells", nCells)
                    .put("n_photos", photos.size)
                    .put("counts", countsToJson(counts))
                    .toString(),
            )
            for (pi in photos.indices) {
                val ref = photos[pi]
                for (gi in geometries.indices) {
                    val geom = geometries[gi]
                    for (mi in models.indices) {
                        val model = models[mi]
                        val id = cellId(pi, gi, mi, nGeoms, nModels)
                        w.append(jsonBegin(id))
                        w.append(
                            JSONObject()
                                .put("id", id)
                                .put("status", "pending")
                                .put("photo", ref.displayName)
                                .put("domain", ref.domain)
                                .put("geometry", geom.key)
                                .put("model", model.id)
                                .toString(),
                        )
                        w.append(jsonEnd(id))
                        w.append('\n')
                    }
                }
            }
        }
    }

    private fun writeStatus(
        f: File,
        ts: String,
        phase: String,
        done: Int,
        total: Int,
        cursor: Int,
        detail: String,
    ) {
        f.writeText(
            JSONObject()
                .put("timestamp", ts)
                .put("phase", phase)
                .put("cells_done", done)
                .put("cells_total", total)
                .put("collapse_cursor", cursor)
                .put("detail", detail)
                .put("updated_ms", System.currentTimeMillis())
                .toString(2),
        )
    }
}
