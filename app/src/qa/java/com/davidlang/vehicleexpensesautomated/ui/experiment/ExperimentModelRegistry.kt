package com.davidlang.vehicleexpensesautomated.ui.experiment

import android.content.Context
import android.util.Log
import com.baidu.paddle.lite.MobileConfig
import com.baidu.paddle.lite.PaddlePredictor
import com.baidu.paddle.lite.PowerMode
import com.davidlang.vehicleexpensesautomated.ui.util.NativeImageUtils
import com.davidlang.vehicleexpensesautomated.ui.util.NativePaddleEngine
import com.davidlang.vehicleexpensesautomated.ui.util.OcrResult
import com.davidlang.vehicleexpensesautomated.ui.util.PaddleRecDecode
import com.davidlang.vehicleexpensesautomated.ui.util.TextBlock
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Rect
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import java.io.File
import java.util.concurrent.CancellationException

/**
 * Registry and predictor lifecycle manager for experiment detector and recognizer models.
 * Bundled qa recognizers come from `libpaddle_models` (`paddle/exp_models/`). A file still
 * on `<externalFilesDir>/exp_models/` is added only when its id is not already bundled.
 * A bundled det id on that folder uses the library file. An empty folder does not add dets.
 */
object ExperimentModelRegistry {
    private const val TAG = "ExpModelRegistry"

    /** Mono experiment dets embedded for arm64 and x86_64. Not the multi-scale geometry list. */
    private val BUNDLED_DET_IDS = listOf(
        "PP-OCRv5_mobile_det",
        "PP-OCRv6_tiny_det",
        "PP-OCRv6_small_det",
        "PP-OCRv6_medium_det",
    )

    /** Still named in [BUNDLED_REC_IDS]. The rec-by-det matrix does not open this file. */
    const val TINY_REC_ID = "PP-OCRv6_tiny_rec"

    /**
     * Mono experiment recognizers, in the order [discoverRecModels] returns them.
     * The alignment and pump matrix does not open the server, tiny, or medium ids.
     * No `*_rgb` id. `PP-OCRv5_server_det` is not a recognizer and is not listed.
     */
    private val BUNDLED_REC_IDS = listOf(
        "en_PP-OCRv5_mobile_rec",
        "en_PP-OCRv5_server_rec",
        TINY_REC_ID,
        "PP-OCRv6_small_rec",
        "PP-OCRv6_medium_rec",
    )

    /** Alignment columns open these, in this order. Pump rot-G-- opens only the v5 mobile id. */
    private val MATRIX_REC_IDS = listOf(
        "en_PP-OCRv5_mobile_rec",
        "PP-OCRv6_small_rec",
    )

    private fun materializeBundled(context: Context, kind: String, id: String, arch: String): File? {
        val key = "paddle/exp_models/$kind/${id}_$arch.nb"
        return try {
            File(NativePaddleEngine.materializeModel(context, key, "Missing experiment model $key"))
        } catch (t: Throwable) {
            Log.w(TAG, "Skipping bundled $kind $id arch=$arch: ${t.message}")
            null
        }
    }

    data class DetModelSpec(
        val id: String,
        val label: String,
        val nbFile: File,
        val isBuiltin: Boolean = false,
    )

    data class RecModelSpec(
        val id: String,
        val label: String,
        val nbFile: File,
        val dictFile: File?,
        val isRgb: Boolean,
        val dictionary: List<String>,
        val allowedDigits: Set<Int>,
        val allowedDigitsDecimal: Set<Int>,
        val isBuiltin: Boolean = false,
    )

    /**
     * The four bundled v5/v6 dets, in [BUNDLED_DET_IDS] order.
     * A missing library file is logged and omitted. Does not read `exp_models/det/`.
     * Alignment uses this list. [discoverDetModels] does not add these ids when that folder is empty.
     */
    fun bundledDetModels(
        context: Context,
        arch: String = NativePaddleEngine.modelArchForPrimaryAbi(),
    ): List<DetModelSpec> {
        val list = ArrayList<DetModelSpec>()
        for (id in BUNDLED_DET_IDS) {
            val nb = materializeBundled(context, "det", id, arch) ?: continue
            list.add(
                DetModelSpec(
                    id = id,
                    label = id,
                    nbFile = nb,
                    isBuiltin = false,
                ),
            )
        }
        return list
    }

    /**
     * [MATRIX_REC_IDS] from the bundle, in that order.
     * Does not open `en_PP-OCRv5_server_rec`, [TINY_REC_ID], or `PP-OCRv6_medium_rec`.
     * A missing `.nb` or dictionary is logged and that recognizer is omitted.
     */
    fun bundledMatrixRecs(
        context: Context,
        arch: String = NativePaddleEngine.modelArchForPrimaryAbi(),
    ): List<RecModelSpec> {
        val list = ArrayList<RecModelSpec>()
        for (id in MATRIX_REC_IDS) {
            val spec = loadBundledRec(context, id, arch) ?: continue
            list.add(spec)
        }
        return list
    }

    /** One bundled mono recognizer. Null when the `.nb` or dictionary is missing (logged). */
    private fun loadBundledRec(context: Context, id: String, arch: String): RecModelSpec? {
        val nb = materializeBundled(context, "rec", id, arch) ?: return null
        val asset = "paddle/exp_models/rec/${id}_dict.txt"
        val dictLines = ArrayList<String>()
        try {
            context.assets.open(asset).bufferedReader().useLines { lines ->
                lines.forEach { dictLines.add(it) }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Skipping bundled rec $id: missing dictionary $asset (${t.message})")
            return null
        }
        return recSpecFrom(id, nb, dictFile = null, dictLines, isRgb = false)
    }

    /**
     * Auto-discovers det models for [arch]. Always puts baseline `product_det` first,
     * then sorted sideloaded models from `exp_models/det/`. A bundled id uses the qa
     * library file, not the sdcard copy. Ids ending in `_rgb` are skipped. Bundled
     * dets are not added when the folder is empty, so the multi-scale list stays put.
     */
    fun discoverDetModels(
        context: Context,
        arch: String = NativePaddleEngine.modelArchForPrimaryAbi(),
    ): List<DetModelSpec> {
        val list = ArrayList<DetModelSpec>()
        val prodDetFile = try {
            NativePaddleEngine.productionDetFile(context)
        } catch (t: Throwable) {
            Log.w(TAG, "Cannot load production det file: ${t.message}")
            null
        }
        if (prodDetFile != null && prodDetFile.isFile) {
            list.add(
                DetModelSpec(
                    id = "product_det",
                    label = "v3 (product_det)",
                    nbFile = prodDetFile,
                    isBuiltin = true,
                ),
            )
        }

        val bundledDet = HashMap<String, File>()
        for (id in BUNDLED_DET_IDS) {
            val nb = materializeBundled(context, "det", id, arch) ?: continue
            bundledDet[id] = nb
        }

        val detDir = File(context.getExternalFilesDir(null), "exp_models/det")
        if (detDir.isDirectory) {
            val suffix = "_${arch}.nb"
            val files = detDir.listFiles { f -> f.isFile && f.name.endsWith(suffix) }
                ?.sortedBy { it.name } ?: emptyList()
            for (f in files) {
                val id = f.name.removeSuffix(suffix)
                if (id == "product_det" || id.endsWith("_rgb")) continue
                val nb = bundledDet[id] ?: f
                list.add(
                    DetModelSpec(
                        id = id,
                        label = id,
                        nbFile = nb,
                        isBuiltin = false,
                    ),
                )
            }
        }
        Log.i(TAG, "Discovered ${list.size} det models for arch=$arch: ${list.map { it.id }}")
        return list
    }

    /**
     * Bundled mono rec models for [arch], then sideloaded files from `exp_models/rec/`
     * whose id is not already bundled and does not end in `_rgb`.
     * Every bundled rec is the uint8 mono feed (`1,1,48,W`); [RecModelSpec.isRgb] stays false.
     */
    fun discoverRecModels(
        context: Context,
        arch: String = NativePaddleEngine.modelArchForPrimaryAbi(),
    ): List<RecModelSpec> {
        val list = ArrayList<RecModelSpec>()
        val bundledIds = LinkedHashSet<String>()
        for (id in BUNDLED_REC_IDS) {
            if (id.endsWith("_rgb")) continue
            val nb = materializeBundled(context, "rec", id, arch) ?: continue
            val asset = "paddle/exp_models/rec/${id}_dict.txt"
            val dictLines = ArrayList<String>()
            try {
                context.assets.open(asset).bufferedReader().useLines { lines ->
                    lines.forEach { dictLines.add(it) }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Skipping bundled rec $id: missing dictionary $asset (${t.message})")
                continue
            }
            val spec = recSpecFrom(id, nb, dictFile = null, dictLines, isRgb = false) ?: continue
            bundledIds.add(id)
            list.add(spec)
        }

        val recDir = File(context.getExternalFilesDir(null), "exp_models/rec")
        if (recDir.isDirectory) {
            val suffix = "_${arch}.nb"
            val files = recDir.listFiles { f -> f.isFile && f.name.endsWith(suffix) }
                ?.sortedBy { it.name } ?: emptyList()

            for (f in files) {
                val id = f.name.removeSuffix(suffix)
                if (id in bundledIds || id.endsWith("_rgb")) continue
                val baseId = id
                val directDict = File(recDir, "${id}_dict.txt")
                val baseDict = File(recDir, "${baseId}_dict.txt")
                val dictLines = ArrayList<String>()
                var dictFile: File? = null

                when {
                    directDict.isFile -> {
                        dictFile = directDict
                        directDict.bufferedReader().useLines { lines -> lines.forEach { dictLines.add(it) } }
                    }
                    baseDict.isFile -> {
                        dictFile = baseDict
                        baseDict.bufferedReader().useLines { lines -> lines.forEach { dictLines.add(it) } }
                    }
                    id.startsWith("v3_") -> {
                        try {
                            context.assets.open("paddle/en_dict.txt").bufferedReader().useLines { lines ->
                                lines.forEach { dictLines.add(it) }
                            }
                        } catch (t: Throwable) {
                            Log.w(TAG, "Failed to load assets paddle/en_dict.txt for $id: ${t.message}")
                        }
                    }
                    else -> {
                        Log.w(TAG, "Skipping rec model $id: missing dictionary in exp_models/rec/ (checked ${directDict.name}, ${baseDict.name})")
                        continue
                    }
                }

                val spec = recSpecFrom(id, f, dictFile, dictLines, isRgb = false) ?: continue
                list.add(spec)
            }
        }
        Log.i(TAG, "Discovered ${list.size} rec models for arch=$arch: ${list.map { it.id }}")
        return list
    }

    /** Mono feed only. Appends the training space class (`use_space_char=True`). */
    private fun recSpecFrom(
        id: String,
        nbFile: File,
        dictFile: File?,
        dictLinesIn: List<String>,
        isRgb: Boolean,
    ): RecModelSpec? {
        if (dictLinesIn.isEmpty()) {
            Log.w(TAG, "Skipping rec model $id: empty dictionary")
            return null
        }
        val dictLines = ArrayList<String>(dictLinesIn.size + 1)
        dictLines.addAll(dictLinesIn)
        dictLines.add(" ")

        val allowedDigits = dictLines.indices
            .filter { dictLines[it].length == 1 && dictLines[it][0] in '0'..'9' }
            .map { it + 1 }
            .toSet()
        val dotIdx = dictLines.indexOfFirst { it == "." }
        val allowedDigitsDecimal = if (dotIdx >= 0) allowedDigits + setOf(dotIdx + 1) else allowedDigits

        if (allowedDigits.size != 10) {
            Log.w(TAG, "RecModel $id: allowedDigits size is ${allowedDigits.size} != 10: $allowedDigits")
        } else {
            Log.i(TAG, "RecModel $id: loaded dict size=${dictLines.size} allowedDigits=$allowedDigits allowedDigitsDecimal=$allowedDigitsDecimal isRgb=$isRgb")
        }

        return RecModelSpec(
            id = id,
            label = id,
            nbFile = nbFile,
            dictFile = dictFile,
            isRgb = isRgb,
            dictionary = dictLines,
            allowedDigits = allowedDigits,
            allowedDigitsDecimal = allowedDigitsDecimal,
            isBuiltin = false,
        )
    }

    /**
     * Sideloaded recognizer session wrapping a single PaddlePredictor instance.
     * Manages input resizing, mono (uint8) vs RGB (float32 CHW) feeding, and CTC greedy decoding.
     */
    class SideloadedRecSession(val spec: RecModelSpec) : AutoCloseable {
        private var predictor: PaddlePredictor? = null
        private var pendingNanTrace: String = ""

        /** One LITE_NAN_TRACE line from this session, then cleared. */
        fun takeNanTrace(): String {
            val line = pendingNanTrace
            pendingNanTrace = ""
            return line
        }

        private fun keepTrace(line: String) {
            if (pendingNanTrace.isEmpty() && line.isNotEmpty()) pendingNanTrace = line
        }

        init {
            val config = MobileConfig()
            config.setThreads(4)
            config.setPowerMode(PowerMode.LITE_POWER_NO_BIND)
            config.setModelFromFile(spec.nbFile.absolutePath)
            predictor = PaddlePredictor.createPaddlePredictor(config)
                ?: throw IllegalStateException("createPaddlePredictor null for ${spec.nbFile.name}")
        }

        override fun close() {
            val p = predictor ?: return
            predictor = null
            NativePaddleEngine.releasePredictor(p, "sideloaded_rec_${spec.id}")
            System.gc()
        }

        private fun prepareFeed(mat: Mat): Pair<Int, String> {
            val p = predictor ?: throw IllegalStateException("SideloadedRecSession is closed")
            val targetH = 48
            val w: Int
            val resizedMat: Mat?
            val workMat: Mat
            if (mat.rows() != targetH) {
                w = kotlin.math.max(1, kotlin.math.round(mat.cols() * (targetH.toFloat() / mat.rows().toFloat())).toInt())
                resizedMat = Mat()
                Imgproc.resize(mat, resizedMat, Size(w.toDouble(), targetH.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
                workMat = resizedMat
            } else {
                w = mat.cols()
                resizedMat = null
                workMat = mat
            }

            try {
                if (!spec.isRgb) {
                    // Mono uint8 feed (1, 1, 48, W)
                    val grayMat: Mat?
                    val finalMat: Mat
                    if (workMat.type() == CvType.CV_8UC3) {
                        grayMat = Mat()
                        Imgproc.cvtColor(workMat, grayMat, Imgproc.COLOR_BGR2GRAY)
                        finalMat = grayMat
                    } else {
                        grayMat = null
                        finalMat = workMat
                    }
                    val bytes = ByteArray(w * targetH)
                    NativeImageUtils.populateMonoUInt8(finalMat, bytes, w, targetH)
                    grayMat?.release()

                    val input = p.getInput(0)
                    input.resize(longArrayOf(1, 1, targetH.toLong(), w.toLong()))
                    if (!input.setData(bytes)) {
                        throw IllegalStateException("input.setData failed for mono ${w}x$targetH")
                    }
                    return Pair(w, "mono")
                } else {
                    // RGB float32 feed (1, 3, 48, W), normalized (val / 255 - 0.5) / 0.5, BGR order
                    val floatBuf = FloatArray(3 * targetH * w)
                    val planeSize = targetH * w
                    val rgbSource: String

                    if (workMat.type() == CvType.CV_8UC3) {
                        rgbSource = "color"
                        val bgrBytes = ByteArray(w * targetH * 3)
                        workMat.get(0, 0, bgrBytes)
                        var srcIdx = 0
                        for (y in 0 until targetH) {
                            for (x in 0 until w) {
                                val b = bgrBytes[srcIdx++].toInt() and 0xFF
                                val g = bgrBytes[srcIdx++].toInt() and 0xFF
                                val r = bgrBytes[srcIdx++].toInt() and 0xFF
                                val off = y * w + x
                                floatBuf[0 * planeSize + off] = (b / 255f - 0.5f) / 0.5f
                                floatBuf[1 * planeSize + off] = (g / 255f - 0.5f) / 0.5f
                                floatBuf[2 * planeSize + off] = (r / 255f - 0.5f) / 0.5f
                            }
                        }
                    } else {
                        rgbSource = "gray_rep"
                        val grayBytes = ByteArray(w * targetH)
                        workMat.get(0, 0, grayBytes)
                        for (y in 0 until targetH) {
                            for (x in 0 until w) {
                                val v = grayBytes[y * w + x].toInt() and 0xFF
                                val f = (v / 255f - 0.5f) / 0.5f
                                val off = y * w + x
                                floatBuf[0 * planeSize + off] = f
                                floatBuf[1 * planeSize + off] = f
                                floatBuf[2 * planeSize + off] = f
                            }
                        }
                    }

                    val input = p.getInput(0)
                    input.resize(longArrayOf(1, 3, targetH.toLong(), w.toLong()))
                    if (!input.setData(floatBuf)) {
                        throw IllegalStateException("input.setData failed for RGB ${w}x$targetH")
                    }
                    return Pair(w, rgbSource)
                }
            } finally {
                resizedMat?.release()
            }
        }

        fun recognizeFull(mat: Mat): OcrResult {
            val t0 = System.currentTimeMillis()
            val p = predictor ?: throw IllegalStateException("SideloadedRecSession is closed")
            val (w, feedType) = prepareFeed(mat)

            runFed(p, w, feedType)
            val decoded = PaddleRecDecode.decodeText(p.getOutput(0), spec.dictionary.toTypedArray(), null, false)
            keepTrace(decoded.nanTrace)
            val meta = mapOf(
                "rec_model" to spec.id,
                "rec_rgb_source" to feedType,
                "rec_time_ms" to (System.currentTimeMillis() - t0).toString(),
            )
            return OcrResult(
                engineName = spec.label,
                executionTimeMs = System.currentTimeMillis() - t0,
                debugText = decoded.text,
                textBlocks = listOf(TextBlock(decoded.text, android.graphics.Rect(0, 0, w, 48), confidence = decoded.confidence)),
                imageWidth = w,
                imageHeight = 48,
                metadata = meta,
                perCharProbs = decoded.perCharProbs,
            )
        }

        fun recognizeNumeric(mat: Mat, allowDecimal: Boolean): OcrResult {
            val t0 = System.currentTimeMillis()
            val p = predictor ?: throw IllegalStateException("SideloadedRecSession is closed")
            val (w, feedType) = prepareFeed(mat)

            runFed(p, w, feedType)
            val allowed = if (allowDecimal) spec.allowedDigitsDecimal else spec.allowedDigits
            val decoded = PaddleRecDecode.decodeText(
                p.getOutput(0),
                spec.dictionary.toTypedArray(),
                allowed.toIntArray(),
                true,
            )
            keepTrace(decoded.nanTrace)
            val meta = mapOf(
                "rec_model" to spec.id,
                "rec_rgb_source" to feedType,
                "ocr_probs" to decoded.ocrProbs,
                "rec_time_ms" to (System.currentTimeMillis() - t0).toString(),
            )
            return OcrResult(
                engineName = "${spec.label} Numeric",
                executionTimeMs = System.currentTimeMillis() - t0,
                debugText = decoded.text,
                textBlocks = listOf(TextBlock(decoded.text, android.graphics.Rect(0, 0, w, 48), confidence = decoded.confidence)),
                imageWidth = w,
                imageHeight = 48,
                metadata = meta,
                perCharProbs = decoded.perCharProbs,
            )
        }

        /** Feed shape from [prepareFeed], on the same line as the recognizer failure. */
        private fun runFed(p: PaddlePredictor, w: Int, feedType: String) {
            PaddleRecDecode.enableNanTrace()
            try {
                p.run()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val shape = if (feedType == "mono") "mono 1x1x48x$w" else "rgb 1x3x48x$w"
                val detail = e.toString().replace('\r', ' ').replace('\n', ' ')
                throw IllegalStateException("$shape $detail", e)
            } finally {
                PaddleRecDecode.disableNanTrace()
            }
        }
    }
}
