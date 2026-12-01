package com.davidlang.vehicleexpensesautomated.ui.util
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.util.Log
import com.baidu.paddle.lite.MobileConfig
import com.baidu.paddle.lite.PaddlePredictor
import com.baidu.paddle.lite.PowerMode
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.opencv.android.Utils
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

class NativePaddleEngine(private val context: Context) : OcrEngine {
    override val name = "Paddle V3 Greedy"

    data class DetectionBox(val points: FloatArray, val confidence: Float)
    data class DetectionResult(
        val heatmap: FloatArray? = null,
        val width: Int,
        val height: Int,
        val metadata: Map<String, String> = emptyMap(),
        val nativeBoxes: List<DetectionBox> = emptyList(),
        val outputTensor: Any? = null,
        val heatmapHist: IntArray? = null,
        /** Host u8 heat plane (tiled max-merge). Deskew angle uses this when [outputTensor] is null. */
        val heatU8: ByteArray? = null,
    ) {
    }
    var isAvailable = false
        private set

    // Predictors anchored to instance lifecycle

    companion object {
        var isAvailableGlobally = false; private set
        internal var sharedRecognizerV3: PaddlePredictor? = null

        private var isNativeLibLoaded = false
        private var paddleModelsLoaded = false
        internal val dictionaryV3 = mutableListOf<String>()

        @JvmStatic
        private external fun modelBlob(key: String): ByteArray?

        /** Bytes from libpaddle_models, written to a temp file then renamed into place. */
        internal fun materializeModel(context: Context, assetPath: String, missing: String): String {
            if (!paddleModelsLoaded) {
                System.loadLibrary("paddle_models")
                paddleModelsLoaded = true
            }
            val bytes = modelBlob(assetPath) ?: throw IllegalStateException(missing)
            val f = File(context.filesDir, assetPath.replace("/", "_"))
            val tmp = File(context.filesDir, f.name + ".tmp")
            FileOutputStream(tmp).use { out -> out.write(bytes) }
            if (f.exists() && !f.delete()) {
                throw IllegalStateException("could not replace ${f.name}")
            }
            if (!tmp.renameTo(f)) {
                throw IllegalStateException("could not rename ${tmp.name} to ${f.name}")
            }
            return f.absolutePath
        }

        /**
         * Pin det (`paddle/<prod>/det_<arch>.nb`). Qa landmarks and `product_det`.
         * Debug and release do not embed this file.
         */
        fun productionDetFile(context: Context): File {
            val (arch, dir) = productArchAndDir()
            val key = "paddle/$dir/det_$arch.nb"
            return File(materializeModel(context, key, "Missing production model $key arch=$arch"))
        }

        /** Default reader det. A missing blob fails the load. Does not open the pin det. */
        fun defaultDetFile(context: Context): File {
            val arch = modelArchForPrimaryAbi()
            val key = tinyDetAsset(arch)
            return File(materializeModel(context, key, "Missing production model $key arch=$arch"))
        }

        private fun tinyDetAsset(arch: String) =
            "paddle/exp_models/det/PP-OCRv6_tiny_det_$arch.nb"

        private fun v5RecAsset(arch: String) =
            "paddle/exp_models/rec/en_PP-OCRv5_mobile_rec_$arch.nb"

        private const val V5_DICT_ASSET = "paddle/en_PP-OCRv5_mobile_rec_dict.txt"
        private const val PIN_DICT_ASSET = "paddle/en_dict.txt"

        /** Heatmap threshold of the detector [loadProductionModels] last installed. */
        const val TINY_DET_HEAT: Float = 0.20f

        @JvmField
        var activeDetHeat: Float = TINY_DET_HEAT

        // Constrained argmax index sets for numeric recognition (1-based; 0 = CTC blank).
        // Digit classes stay 1-10. The decimal class is the loaded dictionary's "." line.
        val ALLOWED_DIGITS: Set<Int> = (1..10).toSet()
        var ALLOWED_DIGITS_DECIMAL: Set<Int> = (1..10).toSet() + setOf(76)
            private set

        // Det predictors: one Lite instance per standing square (256 + 608). Same det.nb,
        // resized input. 224 letterbox packs into the 256 set. 2048/4096 are canvases only.
        // Multi-scale experiment uses its own MonoDetPredictor, not this map.
        // Must stay inside det opt dynamic range (currently mono 64…4096).
        val TIER_SCALES = listOf(256, 608)
        /** Outer letterbox side when content long-edge exceeds max single-tier / tiled outer. */
        const val DET_LARGE_OUTER = 2048
        const val DET_TILE = 1024
        /** 3 positions: 0, 512, 1024 → 9 tiles with 512 px overlap. */
        const val DET_TILE_STRIDE = 512
        /**
         * When true, maxEdge > max single-tier uses tiled 1024 det.
         * **false for heatmap full-2048 A/B build** (load real 2048 predictor in [TIER_SCALES]).
         */
        @Volatile
        var useTiledLargeDet: Boolean = false
        val sharedTiers = mutableMapOf<Int, PaddlePredictor>()
        val sharedTiersInt8 = mutableMapOf<Int, ByteArray>()
        /** Host letterbox + max-merged heat for tiled large det (not Lite tensors). */
        private var largeDetCanvasU8: ByteArray? = null
        private var largeDetHeatU8: ByteArray? = null

        /** Production path id for HW fp16 (uint8 feed → fp16 compute + uint8 heatmap). */
        const val PROD_PATH_ID = "uint8_fp16_u8"

        /** Production path for fp32 mid-graph (uint8 feed → fp32 compute + uint8 heatmap). */
        const val PROD_PATH_ID_FP32 = "uint8_fp32_u8"

        /**
         * Last loaded product path id (set by [loadProductionModels]).
         * Defaults from [productArchAndDir] before first load.
         */
        @Volatile
        var activeProductPathId: String = PROD_PATH_ID
            internal set

        @Volatile
        var activeProductDir: String = productArchAndDir().second
            private set

        /** Model file arch suffix for the device primary ABI (armv8 / armv7 / x86_64). */
        fun modelArchForPrimaryAbi(): String {
            val primary = Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
            return when {
                primary == "armeabi-v7a" || primary.startsWith("armeabi") -> "armv7"
                primary.contains("64") && primary.contains("arm") -> "armv8"
                primary.contains("x86") -> "x86_64"
                primary.contains("arm") ->
                    if (Build.SUPPORTED_ABIS.any { it.contains("arm64") }) "armv8" else "armv7"
                else -> "x86_64"
            }
        }

        /**
         * Primary ABI → default model arch suffix + assets directory.
         * armv7 / x86_64 use [PROD_PATH_ID_FP32]. arm64 uses [PROD_PATH_ID].
         * ABI-split APKs ship only that pack. qa experiments may override via [loadProductionModels] forceProdDir.
         */
        fun productArchAndDir(): Pair<String, String> {
            val arch = modelArchForPrimaryAbi()
            val dir = when (arch) {
                "armv7", "x86_64" -> "prod_u8fp32_u8"
                else -> "prod_u8fp16"
            }
            return arch to dir
        }

        fun productPathIdForDir(prodDir: String): String =
            if (prodDir == "prod_u8fp32_u8") PROD_PATH_ID_FP32 else PROD_PATH_ID

        /**
         * Last pipeline stage name for hang diagnosis (ingest / deskew / det / rec / …).
         * Updated by [heartbeat].
         */
        @Volatile
        var lastStage: String = "idle"
            private set

        @Volatile
        var lastStageMs: Long = 0L
            private set

        /** Log + record pipeline stage so stalls pin the hung step. */
        fun heartbeat(stage: String) {
            lastStage = stage
            lastStageMs = System.currentTimeMillis()
            Log.i("PaddleLite", "STAGE $stage")
        }

        /**
         * Explicit native free for [PaddlePredictor].
         * Public API only exposes protected clear()/finalize(); use reflection so path
         * switches do not wait on GC (native RAM leak → soft hang after hundreds of images).
         */
        fun releasePredictor(p: PaddlePredictor?, label: String) {
            if (p == null) return
            NativeImageUtils.nativePredictorGuardEnter()
            try {
                val m = PaddlePredictor::class.java.getDeclaredMethod("clear")
                m.isAccessible = true
                val ok = m.invoke(p) as? Boolean ?: false
                Log.i("PaddleLite", "releasePredictor $label ok=$ok")
            // kept: failure stays on this call so the screen or caller can continue
            } catch (t: Throwable) {
                // Reflection clear can fail after the native predictor is already freed.
                throw IllegalStateException("releasePredictor $label: ${t.message}", t)
            } finally {
                NativeImageUtils.nativePredictorGuardExit()
            }
        }

        /**
         * Release shared det tiers. Does not free [sharedRecognizerV3].
         * [loadProductionModels] frees that itself before it replaces it.
         */
        fun releaseAllPredictors(reason: String) {
            Log.i("PaddleLite", "releaseAllPredictors reason=$reason count_tiers=${sharedTiers.size}")
            val tiers = sharedTiers.toMap()
            sharedTiers.clear()
            for ((scale, pred) in tiers) {
                releasePredictor(pred, "det_tier_$scale")
            }
            sharedTiersInt8.clear()
            largeDetCanvasU8 = null
            largeDetHeatU8 = null
            System.gc()
        }

        // Phase 116: Unified Rigid Backing Fields
        private var _bufferSetA: BufferSet? = null
        private var _bufferSetB: BufferSet? = null
        private val bufferSetBLock = Any()
        private var _deskewBufferSetLarge: BufferSet? = null
        private var _square256: BufferSet? = null
        private var _square608: BufferSet? = null
        private var _recBufferSet: BufferSet? = null
        private val vehicleOdoBuffers = mutableMapOf<Int, BufferSet>()

        // Public Non-Null Accessors
        val bufferSetA: BufferSet get() = _bufferSetA!!
        val bufferSetB: BufferSet
            get() = synchronized(bufferSetBLock) {
                _bufferSetB ?: BufferSet(2, 2).also { _bufferSetB = it }
            }
        val deskewBufferSetLarge: BufferSet get() = _deskewBufferSetLarge!!
        val square256: BufferSet get() = _square256!!
        val square608: BufferSet get() = _square608!!
        /** Odo/product 608² square. Replaces 512×128. */
        val detBufferSet: BufferSet get() = square608

        /**
         * Standing square for packed deskew/det letterbox.
         * 224 and 256 → 256²; anything larger → 608². 2048 canvas is not a det square.
         */
        fun deskewSetFor(longEdge: Int): BufferSet {
            return if (longEdge <= 256) square256 else square608
        }
        val recBufferSet: BufferSet get() = _recBufferSet!!

        /** Rec row height. Width is the crop, not a fixed canvas. */
        const val REC_CANVAS_H = 48

        fun releaseAllOdoBuffers() {
            val iterator = vehicleOdoBuffers.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                Log.i("PaddleLite", "Releasing persistent Odo Buffer for vehicle ${entry.key}")
                entry.value.release()
                iterator.remove()
            }
        }

        fun initializeGlobalBuffers(context: Context) {
            if (isAvailableGlobally) return
            val tStart = System.currentTimeMillis()
            Log.i("PaddleLite", "Initializing Global Rigid Buffers")

            // Grown to the frame on first use. 32-aligned pad stays in BufferSet.resize.
            _bufferSetA = BufferSet(2, 2)
            _deskewBufferSetLarge = BufferSet(2, 2)
            _deskewBufferSetLarge!!.p.clearChroma()
            _deskewBufferSetLarge!!.s.clearChroma()

            _square256 = BufferSet(256, 256)
            _square608 = BufferSet(608, 608)
            _recBufferSet = BufferSet(2, REC_CANVAS_H)

            val tBuffers = System.currentTimeMillis() - tStart
            Log.i("PaddleLite", "Buffer Allocation took ${tBuffers}ms")

            System.loadLibrary("paddle_lite_jni")
            isNativeLibLoaded = true
            loadProductionModels(context)
            Log.i("PaddleLite", "Total Global Init: ${System.currentTimeMillis() - tStart}ms")
            isAvailableGlobally = true
        }

        private fun loadDictionary(context: Context, assetPath: String, target: MutableList<String>) {
            target.clear()
            context.assets.open(assetPath).bufferedReader().use { reader ->
                reader.forEachLine { target.add(it) }
            }
            // Rec models were trained with use_space_char=True: PaddleOCR appends ' ' after the
            // dict lines, so classes = blank + dict lines + ' ' (dict lines + 2; 97 for en_dict).
            // en_dict.txt's own trailing ' ' line is never emitted; the model's space is the last
            // class. Without this the decode's `<= dictionary.size` check drops every space.
            target.add(" ")
        }

        /** Publishes [dictionaryV3] plus the training space, and the decimal allow-list. */
        private fun publishDictionary(context: Context, assetPath: String) {
            loadDictionary(context, assetPath, dictionaryV3)
            val dot = dictionaryV3.indexOf(".")
            if (dot < 0) throw IllegalStateException("dictionary $assetPath has no '.'")
            ALLOWED_DIGITS_DECIMAL = (1..10).toSet() + setOf(dot + 1)
        }

        /** Java Tensor.setData returns false on size mismatch (no exception) — fail loud. */
        private fun requireSetData(ok: Boolean, where: String) {
            if (!ok) {
                throw IllegalStateException(
                    "Tensor.setData failed ($where): array length must equal product(shape); " +
                        "do not pad for setData (pad is only for ShareExternal on unpatched SO)"
                )
            }
        }

        /**
         * Load the shared det tiers and recognizer.
         * No [forceProdDir]: `PP-OCRv6_tiny_det` and `en_PP-OCRv5_mobile_rec`, the v5
         * dictionary, decimal class 76, heat [TINY_DET_HEAT]. A missing file fails.
         * [forceProdDir] `prod_u8fp16` or `prod_u8fp32_u8` (qa only): the pin det and
         * `rec_v3`, `en_dict.txt`, decimal class 93, heat [HEAT_THR_U8_GE1].
         * Builds the 256 and 608 tiers once. Does not rebuild the 2048 landmark predictor.
         */
        fun loadProductionModels(
            context: Context,
            forceArch: String? = null,
            forceProdDir: String? = null,
        ) {
            val (defaultArch, _) = productArchAndDir()
            val arch = forceArch ?: defaultArch
            val pin = forceProdDir == "prod_u8fp16" || forceProdDir == "prod_u8fp32_u8"
            if (forceProdDir != null && !pin) {
                throw IllegalStateException("loadProductionModels: unsupported dir $forceProdDir")
            }
            val prodDir: String
            val pathId: String
            val detAsset: String
            val recAsset: String
            val dictAsset: String
            if (pin) {
                prodDir = forceProdDir!!
                pathId = productPathIdForDir(prodDir)
                detAsset = "paddle/$prodDir/det_$arch.nb"
                recAsset = "paddle/$prodDir/rec_v3_$arch.nb"
                dictAsset = PIN_DICT_ASSET
                activeDetHeat = HEAT_THR_U8_GE1
            } else {
                prodDir = "exp_models"
                pathId = "PP-OCRv6_tiny_det"
                detAsset = tinyDetAsset(arch)
                recAsset = v5RecAsset(arch)
                dictAsset = V5_DICT_ASSET
                activeDetHeat = TINY_DET_HEAT
            }
            activeProductPathId = pathId
            activeProductDir = prodDir
            Log.i(
                "PaddleLite",
                "loadProductionModels arch=$arch path=$pathId dir=$prodDir abis=${Build.SUPPORTED_ABIS.joinToString()}"
            )
            heartbeat("load_models_begin path=$pathId")
            releaseAllPredictors("loadProductionModels")

            fun resolveModel(asset: String): String {
                Log.i("PaddleLite", "Using production model $asset")
                return materializeModel(context, asset, "Missing production model $asset arch=$arch")
            }

            val detPath = resolveModel(detAsset)
            val recPath = resolveModel(recAsset)
            Log.i(
                "PaddleLite",
                "models path=$pathId detU8=true recU8=true det=$detPath rec=$recPath"
            )

            val config = MobileConfig()
            // Match pin-era First 10 goldens (b8449343): threads=4.
            // MEM A/B 2026-08-09 on 5554: threads=1 vs 4 — first tier=2048 still ~+1.9GB
            // and warm PSS ~3GB; no material RAM win (keep 4 for latency/accuracy).
            config.setThreads(4)
            config.setPowerMode(PowerMode.LITE_POWER_NO_BIND)
            Log.i("PaddleLite", "predictor config threads=4 power=NO_BIND path=$pathId")

            TIER_SCALES.forEach { scale ->
                val t0 = System.currentTimeMillis()
                config.setModelFromFile(detPath)
                val p = PaddlePredictor.createPaddlePredictor(config)
                    ?: throw IllegalStateException("createPaddlePredictor det null scale=$scale file=$detPath")
                p.getInput(0).resize(longArrayOf(1, 1, scale.toLong(), scale.toLong()))
                sharedTiers[scale] = p
                sharedTiersInt8[scale] = ByteArray(1 * scale * scale) // exact numel for setData
                Log.i("PaddleLite", "Tier $scale Init: ${System.currentTimeMillis() - t0}ms")
            }
            if (useTiledLargeDet) {
                val n = DET_LARGE_OUTER * DET_LARGE_OUTER
                largeDetCanvasU8 = ByteArray(n)
                largeDetHeatU8 = ByteArray(n)
                Log.i(
                    "PaddleLite",
                    "tiled large det: outer=$DET_LARGE_OUTER tile=$DET_TILE stride=$DET_TILE_STRIDE " +
                        "(no ${DET_LARGE_OUTER} predictor)",
                )
            } else {
                Log.i(
                    "PaddleLite",
                    "full-square large det: useTiledLargeDet=false tiers=$TIER_SCALES " +
                        "(heatmap A/B vs tiled gallery)",
                )
            }

            // Pack reload replaces the recognizers. Free the previous predictors first.
            releasePredictor(sharedRecognizerV3, "rec_v3")
            sharedRecognizerV3 = null
            config.setModelFromFile(recPath)
            sharedRecognizerV3 = PaddlePredictor.createPaddlePredictor(config)
                ?: throw IllegalStateException("createPaddlePredictor rec null file=$recPath")
            sharedRecognizerV3!!.getInput(0).resize(longArrayOf(1, 1, 48, 320))
            publishDictionary(context, dictAsset)
            heartbeat("load_models_done path=$pathId tiers=${sharedTiers.size}")
        }
    }

    init {
        if (isAvailableGlobally) {
            isAvailable = true
        }
    }

    /**
     * @param boxMode [NativeImageUtils.HEATMAP_BOX_MIN_AREA_RECT] or [NativeImageUtils.HEATMAP_BOX_AABB]
     * @param heatDumpU8z if non-null, write raw product u8 heat (zlib) to this path after post
     */
    fun detect(
        input: Any,
        targetW: Int? = null,
        targetH: Int? = null,
        copyHeatmap: Boolean = true,
        boxMode: Int = NativeImageUtils.HEATMAP_BOX_MIN_AREA_RECT,
        heatDumpU8z: java.io.File? = null,
        /** Float thr on heat in [0,1]; product u8 path: thr*255 is OpenCV thresh (on if u > thr*255). */
        hmThresh: Float = activeDetHeat,
        /** 3x3 mask dilate passes before CC (experiment L/M). 0 = off. */
        maskDilatePasses: Int = 0,
        /** Null = product [sharedTiers]. */
        detTiers: Map<Int, PaddlePredictor>? = null,
        detTiersInt8: Map<Int, ByteArray>? = null,
        /** 0 = no 4×4 cell grow (energy-tight); 1 = production default. */
        growCells: Int = 1,
        /** Non-packed: A.s Y. Packed detect ignores this and uses packedSet.s after run(). */
        scratchY: Mat? = null,
        heatToPhoto: Float = 0f,
        photoW: Int = 0,
        photoH: Int = 0,
    ): DetectionResult? {
        val heatScratch = scratchY ?: bufferSetA.s.mat
        val tPop0 = System.nanoTime()
        val packedSet = input as? BufferSet
        val w: Int
        val h: Int
        val srcMat: Mat?
        when {
            packedSet != null -> {
                val S = max(targetW ?: 0, targetH ?: 0)
                if (S < 1) throw IllegalArgumentException("detect(BufferSet) needs scale")
                w = S
                h = S
                srcMat = null
            }
            input is BufferSet.Slice -> { w = input.width; h = input.height; srcMat = input.mat }
            input is Mat -> { w = targetW ?: input.cols(); h = targetH ?: input.rows(); srcMat = input }
            else -> throw IllegalArgumentException("Unsupported input type for detect")
        }
        val tiers = detTiers ?: sharedTiers
        val tiersInt8 = detTiersInt8 ?: sharedTiersInt8

        // Automatic Tier Selection - respect explicit targets
        val maxEdge = max(targetW ?: w, targetH ?: h)
        // Smallest single-tier that fits; if content exceeds max tier and tiling is on → 3×3×1024.
        val singleTier = TIER_SCALES.filter { it >= maxEdge }.minOrNull()
        if (packedSet == null && singleTier == null && useTiledLargeDet) {
            return detectTiledLarge(
                srcMat = srcMat!!,
                contentW = w,
                contentH = h,
                tPop0 = tPop0,
                copyHeatmap = copyHeatmap,
                boxMode = boxMode,
                heatDumpU8z = heatDumpU8z,
                hmThresh = hmThresh,
                maskDilatePasses = maskDilatePasses,
                detTiers = tiers,
                detTiersInt8 = tiersInt8,
                growCells = growCells,
                scratchY = heatScratch,
                heatToPhoto = heatToPhoto,
                photoW = photoW,
                photoH = photoH,
            )
        }
        val tierScale = if (packedSet != null) w else (singleTier ?: TIER_SCALES.maxOrNull()!!)
        heartbeat("det_begin tier=$tierScale ${w}x$h path=$activeProductPathId")
        val predictor = tiers[tierScale]
            ?: throw IllegalStateException("detect: no predictor tier=$tierScale")
        val int8Data = tiersInt8[tierScale]
            ?: throw IllegalStateException("detect: no feed tier=$tierScale")
        var shareHeld = false
        if (packedSet == null) {
            java.util.Arrays.fill(int8Data, 0.toByte())
            NativeImageUtils.populateMonoUInt8(srcMat!!, int8Data, tierScale, tierScale)
        }

        val tPop = (System.nanoTime() - tPop0) / 1_000_000.0

        // Sample RAM/swap around Lite run (pump + multi-scale share this path via product det).
        return ProcessMemProbe.withSampling(
            tag = "paddle_det tier=$tierScale ${w}x$h path=$activeProductPathId",
            intervalMs = 250L,
        ) {
            try {
                val tJniIn0 = System.nanoTime()
                val inputTensor = predictor.getInput(0)
                if (packedSet != null) {
                    val nbytes = tierScale * tierScale
                    val raw = (packedSet.s as BufferSet.Instance).tensorBindRaw()
                    val shareRc = NativeImageUtils.shareTensorInputU8(inputTensor, raw, 0, nbytes)
                    if (shareRc <= 0) {
                        throw IllegalStateException("detect: shareTensorInputU8 returned 0 tier=$tierScale")
                    }
                    shareHeld = true
                } else {
                    requireSetData(inputTensor.setData(int8Data), "det uint8 tier=$tierScale")
                }
                val tJniIn = (System.nanoTime() - tJniIn0) / 1_000_000.0

                val tInfer0 = System.nanoTime()
                heartbeat("det_run tier=$tierScale")
                predictor.run()
                val tInfer = (System.nanoTime() - tInfer0) / 1_000_000.0

                val tJniOut0 = System.nanoTime()
                val outputTensor = predictor.getOutput(0)
                val dims = outputTensor.shape()
                val heatW = dims[3].toInt()
                val heatH = dims[2].toInt()

                // Zero-Copy Native Post-Processing (Phase 2) — MUST run before floatData
                // to avoid tensor pointer invalidation from Java-side copy
                val tNativePost0 = System.nanoTime()
                heartbeat("det_post tier=$tierScale")
                // Product u8: thr 0 → on if u8≥1; thr 1/255 → on if u8≥2 (Set K A/B).
                // Packed: labels live on spent det square .s (S×S = heat h×w), not A.p.
                val nativeRes = NativeImageUtils.processHeatmap(
                    outputTensor, hmThresh, 10f, boxMode, maskDilatePasses,
                    growCells = growCells,
                    scratchY = if (packedSet != null) packedSet.s.mat else heatScratch,
                    heatToPhoto = heatToPhoto,
                    photoW = photoW,
                    photoH = photoH,
                )
                val tNativePost = (System.nanoTime() - tNativePost0) / 1_000_000.0
                val heatmapPostPath = NativeImageUtils.lastHeatmapPostPath()

                val nativeBoxes = mutableListOf<DetectionBox>()
                val boxFloats = nativeRes.size - 100
                val nboxes = boxFloats / 9
                for (i in 0 until nboxes) {
                    val offset = i * 9
                    val matPixels = FloatArray(8)
                    for (p in 0 until 4) {
                        matPixels[p * 2] = nativeRes[offset + p * 2]
                        matPixels[p * 2 + 1] = nativeRes[offset + p * 2 + 1]
                    }
                    val conf = nativeRes[offset + 8]
                    nativeBoxes.add(DetectionBox(matPixels, conf))
                }
                val hist = IntArray(100)
                for (i in 0 until 100) hist[i] = nativeRes[boxFloats + i].toInt()

                // Optional raw u8 dump (before optional float copy). Prefer product u8 plane.
                if (heatDumpU8z != null) {
                    val u8 = NativeImageUtils.heatmapToUInt8Array(outputTensor)
                    writeHeatDumpU8z(
                        heatDumpU8z,
                        u8,
                        heatW,
                        heatH,
                        mapOf(
                            "path" to activeProductPathId,
                            "product_dir" to activeProductDir,
                            "tier" to tierScale,
                            "content_w" to w,
                            "content_h" to h,
                            "box_mode" to boxMode,
                            "hm_thresh" to hmThresh,
                            "mask_dilate_passes" to maskDilatePasses,
                            "heatmap_post_path" to heatmapPostPath,
                            "n_boxes" to nativeBoxes.size,
                        ),
                    )
                }

                // Never Tensor.floatData on uint8 heatmaps (getFloatData SEGV).
                // Safe path: native heatmapToFloatArray (uint8/fp16/float). Campaign uses copyHeatmap=false.
                val tCopy0 = System.nanoTime()
                val heatmap: FloatArray? =
                    if (copyHeatmap) NativeImageUtils.heatmapToFloatArray(outputTensor) else null
                val tCopy = (System.nanoTime() - tCopy0) / 1_000_000.0

                val tJniOut = (System.nanoTime() - tJniOut0) / 1_000_000.0

                val meta = mapOf(
                    "t_pop_tensor_ms" to "%.3f".format(tPop),
                    "t_jni_in_ms" to "%.3f".format(tJniIn),
                    "t_inference_ms" to "%.3f".format(tInfer),
                    "t_jni_out_ms" to "%.3f".format(tJniOut),
                    "t_native_post_ms" to "%.3f".format(tNativePost),
                    "t_copy_tensor_ms" to "%.3f".format(tCopy),
                    "dynamic_shape" to "%dx%d".format(w, h),
                    "path" to activeProductPathId,
                    "tier" to tierScale.toString(),
                    "det_mode" to "single",
                    "box_mode" to boxMode.toString(),
                    "hm_thresh" to hmThresh.toString(),
                    "mask_dilate_passes" to maskDilatePasses.toString(),
                    "heatmap_post_path" to heatmapPostPath,
                )
                DetectionResult(heatmap, heatW, heatH, meta, nativeBoxes, outputTensor, hist)
            // kept: failure stays on this call so the screen or caller can continue
            } catch (t: Throwable) {
                Log.e("PaddleDetect", "Detection failed", t)
                null
            } finally {
                if (shareHeld) NativeImageUtils.releaseSharedTensorInputU8()
            }
        }
    }

    /**
     * Large det without a 2048 Lite arena: letterbox to [DET_LARGE_OUTER], run 9 overlapping
     * [DET_TILE] predicts on the 1024 predictor, max-merge heatmaps, then normal post.
     */
    private fun detectTiledLarge(
        srcMat: Mat,
        contentW: Int,
        contentH: Int,
        tPop0: Long,
        copyHeatmap: Boolean,
        boxMode: Int,
        heatDumpU8z: java.io.File?,
        hmThresh: Float,
        maskDilatePasses: Int,
        detTiers: Map<Int, PaddlePredictor> = sharedTiers,
        detTiersInt8: Map<Int, ByteArray> = sharedTiersInt8,
        growCells: Int = 1,
        scratchY: Mat? = null,
        heatToPhoto: Float = 0f,
        photoW: Int = 0,
        photoH: Int = 0,
    ): DetectionResult? {
        val heatScratch = scratchY ?: bufferSetA.s.mat
        val outer = DET_LARGE_OUTER
        val tile = DET_TILE
        val stride = DET_TILE_STRIDE
        val predictor = detTiers[tile]
            ?: throw IllegalStateException("detectTiledLarge: no predictor tile=$tile")
        val tileFeed = detTiersInt8[tile]
            ?: throw IllegalStateException("detectTiledLarge: no feed tile=$tile")
        val canvas = largeDetCanvasU8 ?: ByteArray(outer * outer).also { largeDetCanvasU8 = it }
        val combined = largeDetHeatU8 ?: ByteArray(outer * outer).also { largeDetHeatU8 = it }

        heartbeat("det_begin tiled outer=$outer tile=$tile ${contentW}x$contentH path=$activeProductPathId")
        java.util.Arrays.fill(canvas, 0.toByte())
        java.util.Arrays.fill(combined, 0.toByte())
        NativeImageUtils.populateMonoUInt8(srcMat, canvas, outer, outer)
        val tPop = (System.nanoTime() - tPop0) / 1_000_000.0

        val origins = ArrayList<Int>(3)
        var o = 0
        while (o + tile <= outer) {
            origins.add(o)
            o += stride
        }
        // Ensure last tile flush-right/bottom if stride does not land on outer-tile.
        if (origins.isEmpty() || origins.last() != outer - tile) {
            if (outer >= tile) origins.add(outer - tile)
        }
        val nTiles = origins.size * origins.size

        return ProcessMemProbe.withSampling(
            tag = "paddle_det tiled ${nTiles}x${tile} outer=$outer ${contentW}x$contentH path=$activeProductPathId",
            intervalMs = 250L,
        ) {
            try {
                var tJniIn = 0.0
                var tInfer = 0.0
                var tHeatCopy = 0.0
                var tilesOk = 0
                heartbeat("det_run tiled n=$nTiles tile=$tile")
                for (oy in origins) {
                    for (ox in origins) {
                        // Copy tile from letterbox canvas into 1024 feed (exact numel for setData).
                        for (ty in 0 until tile) {
                            System.arraycopy(
                                canvas,
                                (oy + ty) * outer + ox,
                                tileFeed,
                                ty * tile,
                                tile,
                            )
                        }
                        val tIn0 = System.nanoTime()
                        val inputTensor = predictor.getInput(0)
                        // Keep 1024 shape (predictor was resized at load).
                        requireSetData(inputTensor.setData(tileFeed), "det uint8 tiled tile=$tile")
                        tJniIn += (System.nanoTime() - tIn0) / 1_000_000.0

                        val tInf0 = System.nanoTime()
                        predictor.run()
                        tInfer += (System.nanoTime() - tInf0) / 1_000_000.0

                        val tH0 = System.nanoTime()
                        val outputTensor = predictor.getOutput(0)
                        val dims = outputTensor.shape()
                        val heatH = dims[2].toInt()
                        val heatW = dims[3].toInt()
                        if (heatW != tile || heatH != tile) {
                            throw IllegalStateException(
                                "tiled heat size ${heatW}x$heatH != tile $tile",
                            )
                        }
                        val tileHeat = NativeImageUtils.heatmapToUInt8Array(outputTensor)
                        // Max-merge into outer heat at (ox, oy).
                        for (ty in 0 until tile) {
                            val dstRow = (oy + ty) * outer + ox
                            val srcRow = ty * tile
                            for (tx in 0 until tile) {
                                val v = tileHeat[srcRow + tx].toInt() and 0xff
                                val u = combined[dstRow + tx].toInt() and 0xff
                                if (v > u) combined[dstRow + tx] = tileHeat[srcRow + tx]
                            }
                        }
                        tHeatCopy += (System.nanoTime() - tH0) / 1_000_000.0
                        tilesOk++
                    }
                }
                heartbeat("det_post tiled tiles_ok=$tilesOk/$nTiles")

                val tNativePost0 = System.nanoTime()
                val nativeRes = NativeImageUtils.processHeatmapU8(
                    combined, outer, outer, hmThresh, 10f, boxMode, maskDilatePasses,
                    growCells = growCells,
                    scratchY = heatScratch,
                    heatToPhoto = heatToPhoto,
                    photoW = photoW,
                    photoH = photoH,
                )
                val tNativePost = (System.nanoTime() - tNativePost0) / 1_000_000.0
                val heatmapPostPath = NativeImageUtils.lastHeatmapPostPath()

                val nativeBoxes = mutableListOf<DetectionBox>()
                val boxFloats = nativeRes.size - 100
                val nboxes = boxFloats / 9
                for (i in 0 until nboxes) {
                    val offset = i * 9
                    val matPixels = FloatArray(8)
                    for (p in 0 until 4) {
                        matPixels[p * 2] = nativeRes[offset + p * 2]
                        matPixels[p * 2 + 1] = nativeRes[offset + p * 2 + 1]
                    }
                    nativeBoxes.add(DetectionBox(matPixels, nativeRes[offset + 8]))
                }
                val hist = IntArray(100)
                for (i in 0 until 100) hist[i] = nativeRes[boxFloats + i].toInt()

                if (heatDumpU8z != null) {
                    writeHeatDumpU8z(
                        heatDumpU8z,
                        combined,
                        outer,
                        outer,
                        mapOf(
                            "path" to activeProductPathId,
                            "product_dir" to activeProductDir,
                            "tier" to outer,
                            "det_mode" to "tiled_3x3_$tile",
                            "tiles_ok" to tilesOk,
                            "content_w" to contentW,
                            "content_h" to contentH,
                            "box_mode" to boxMode,
                            "hm_thresh" to hmThresh,
                            "mask_dilate_passes" to maskDilatePasses,
                            "heatmap_post_path" to heatmapPostPath,
                            "n_boxes" to nativeBoxes.size,
                        ),
                    )
                }

                val tCopy0 = System.nanoTime()
                val heatmap: FloatArray? = if (copyHeatmap) {
                    FloatArray(outer * outer) { i ->
                        (combined[i].toInt() and 0xff) / 255f
                    }
                } else {
                    null
                }
                val tCopy = (System.nanoTime() - tCopy0) / 1_000_000.0

                // Snapshot heat for deskew angle (combined is reused next call).
                val heatSnap = combined.copyOf()

                val meta = mapOf(
                    "t_pop_tensor_ms" to "%.3f".format(tPop),
                    "t_jni_in_ms" to "%.3f".format(tJniIn),
                    "t_inference_ms" to "%.3f".format(tInfer),
                    "t_tile_heat_merge_ms" to "%.3f".format(tHeatCopy),
                    "t_native_post_ms" to "%.3f".format(tNativePost),
                    "t_copy_tensor_ms" to "%.3f".format(tCopy),
                    "dynamic_shape" to "%dx%d".format(contentW, contentH),
                    "path" to activeProductPathId,
                    "tier" to outer.toString(),
                    "det_mode" to "tiled_3x3_$tile",
                    "tiles_ok" to tilesOk.toString(),
                    "n_tiles" to nTiles.toString(),
                    "box_mode" to boxMode.toString(),
                    "hm_thresh" to hmThresh.toString(),
                    "mask_dilate_passes" to maskDilatePasses.toString(),
                    "heatmap_post_path" to heatmapPostPath,
                )
                Log.i(
                    "PaddleLite",
                    "det_tiled done tiles=$tilesOk/$nTiles infer_ms=${"%.1f".format(tInfer)} " +
                        "post_ms=${"%.1f".format(tNativePost)} boxes=${nativeBoxes.size}",
                )
                DetectionResult(
                    heatmap = heatmap,
                    width = outer,
                    height = outer,
                    metadata = meta,
                    nativeBoxes = nativeBoxes,
                    outputTensor = null,
                    heatmapHist = hist,
                    heatU8 = heatSnap,
                )
            // kept: failure stays on this call so the screen or caller can continue
            } catch (t: Throwable) {
                throw IllegalStateException("Tiled detection failed: ${t.message}", t)
            }
        }
    }


    /** Packed Lite feed. Rec tensor H is 48 only. Width is the crop. Does not mutate [srcMat]. */
    private fun packRecForLite(srcMat: Mat, w: Int, h: Int): Triple<ByteArray, Int, Int> {
        if (w < 1 || h != 48) {
            throw IllegalStateException("rec tensor ${w}x$h is not H=$REC_CANVAS_H")
        }
        val bytes = ByteArray(w * h)
        NativeImageUtils.populateMonoUInt8(srcMat, bytes, w, h)
        return Triple(bytes, w, 48)
    }

    internal suspend fun processOcr(input: Any, predictor: PaddlePredictor?, dictionary: List<String>): RecStageResult = withContext(Dispatchers.IO) {
        val tStart = System.currentTimeMillis()
        if (predictor == null) throw IllegalStateException("processOcr: predictor is null")

        val w: Int; val h: Int; val srcMat: Mat
        when (input) {
            is BufferSet.Slice -> { w = input.width; h = input.height; srcMat = input.mat }
            is Mat -> { w = input.cols(); h = input.rows(); srcMat = input }
            else -> throw IllegalArgumentException("Unsupported input type for processOcr")
        }
        heartbeat("rec_v3_begin ${w}x$h path=$activeProductPathId")

        val tPop0 = System.nanoTime()
        val packed = packRecForLite(srcMat, w, h)
        val recFeed = packed.first
        val tw = packed.second
        val th = packed.third
        heartbeat("rec_v3_tensor ${tw}x$th (from ${w}x$h)")
        val tPop = (System.nanoTime() - tPop0) / 1_000_000.0

        try {
            val tJniIn0 = System.nanoTime()
            val inputTensor = predictor.getInput(0)
            inputTensor.resize(longArrayOf(1, 1, th.toLong(), tw.toLong()))
            requireSetData(inputTensor.setData(recFeed), "rec_v3 uint8 ${tw}x$th")
            val tJniIn = (System.nanoTime() - tJniIn0) / 1_000_000.0

            val tInfer0 = System.nanoTime()
            heartbeat("rec_v3_run")
            predictor.run()
            val tInfer = (System.nanoTime() - tInfer0) / 1_000_000.0

            val tJniOut0 = System.nanoTime()
            val decoded = PaddleRecDecode.decodeText(predictor.getOutput(0), dictionary.toTypedArray(), null, false)
            val tJniOut = (System.nanoTime() - tJniOut0) / 1_000_000.0

            val meta = mapOf(
                "t_pop_tensor_ms" to "%.3f".format(tPop),
                "t_jni_in_ms" to "%.3f".format(tJniIn),
                "t_inference_ms" to "%.3f".format(tInfer),
                "t_jni_out_ms" to "%.3f".format(tJniOut)
            )

            return@withContext RecStageResult(decoded.text, System.currentTimeMillis() - tStart, decoded.confidence, null, mapOf("ocr_probs" to decoded.ocrProbs), perCharProbs = decoded.perCharProbs)
        // kept: failure stays on this call so the screen or caller can continue
        } catch (t: Throwable) {
            throw IllegalStateException("processOcr: ${t.message}", t)
        }
    }

    internal suspend fun processOcrNumeric(input: Any, predictor: PaddlePredictor?, dictionary: List<String>, allowedIndices: Set<Int>): RecStageResult = withContext(Dispatchers.IO) {
        val tStart = System.currentTimeMillis()
        if (predictor == null) throw IllegalStateException("processOcrNumeric: predictor is null")

        val w: Int; val h: Int; val srcMat: Mat
        when (input) {
            is BufferSet.Slice -> { w = input.width; h = input.height; srcMat = input.mat }
            is Mat -> { w = input.cols(); h = input.rows(); srcMat = input }
            else -> throw IllegalArgumentException("Unsupported input type for processOcr")
        }
        heartbeat("rec_num_begin ${w}x$h path=$activeProductPathId")

        val tPop0 = System.nanoTime()
        val packed = packRecForLite(srcMat, w, h)
        val recFeed = packed.first
        val tw = packed.second
        val th = packed.third
        heartbeat("rec_num_tensor ${tw}x$th (from ${w}x$h)")
        val tPop = (System.nanoTime() - tPop0) / 1_000_000.0

        try {
            val tJniIn0 = System.nanoTime()
            val inputTensor = predictor.getInput(0)
            inputTensor.resize(longArrayOf(1, 1, th.toLong(), tw.toLong()))
            requireSetData(inputTensor.setData(recFeed), "rec_v3 uint8 ${tw}x$th")
            val tJniIn = (System.nanoTime() - tJniIn0) / 1_000_000.0

            val tInfer0 = System.nanoTime()
            heartbeat("rec_num_run")
            predictor.run()
            val tInfer = (System.nanoTime() - tInfer0) / 1_000_000.0

            val tJniOut0 = System.nanoTime()
            val decoded = PaddleRecDecode.decodeText(
                predictor.getOutput(0),
                dictionary.toTypedArray(),
                allowedIndices.toIntArray(),
                true,
            )
            val tJniOut = (System.nanoTime() - tJniOut0) / 1_000_000.0

            val meta = mapOf(
                "t_pop_tensor_ms" to "%.3f".format(tPop),
                "t_jni_in_ms" to "%.3f".format(tJniIn),
                "t_inference_ms" to "%.3f".format(tInfer),
                "t_jni_out_ms" to "%.3f".format(tJniOut)
            )

            return@withContext RecStageResult(decoded.text, System.currentTimeMillis() - tStart, decoded.confidence, null, mapOf("ocr_probs" to decoded.ocrProbs), perCharProbs = decoded.perCharProbs)
        // kept: failure stays on this call so the screen or caller can continue
        } catch (t: Throwable) {
            throw IllegalStateException("processOcrNumeric: ${t.message}", t)
        }
    }

    data class RecStageResult(val text: String, val timeMs: Long, val confidence: Float, val ocrInputB64: String? = null, val metadata: Map<String, String> = emptyMap(), val perCharProbs: String = "")

    override suspend fun recognize(input: Any): OcrResult = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        val w: Int; val h: Int
        when (input) {
            is Bitmap -> { w = input.width; h = input.height }
            is BufferSet.Slice -> { w = input.width; h = input.height }
            is Mat -> { w = input.cols(); h = input.rows() }
            else -> throw IllegalArgumentException("Unsupported input type for recognize")
        }

        if (!isAvailable) return@withContext OcrResult(engineName = name, debugText = "Not Available", imageWidth = w, imageHeight = h)

        val res = processOcr(input, sharedRecognizerV3, dictionaryV3)
        OcrResult(
            engineName = "Paddle V3 Greedy",
            executionTimeMs = System.currentTimeMillis() - t0,
            debugText = res.text,
            textBlocks = listOf(TextBlock(res.text, Rect(0, 0, w, h), confidence = res.confidence)),
            imageWidth = w,
            imageHeight = h,
            metadata = res.metadata,
            perCharProbs = res.perCharProbs
        )
    }

    /**
     * Decimal-aware numeric recognition for pump cost/volume (includes '.').
     * Uses the same numeric model but the ALLOWED_DIGITS_DECIMAL constrained set.
     */
    suspend fun recognizeNumericDecimal(input: Any): OcrResult = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        val w: Int; val h: Int
        when (input) {
            is Bitmap -> { w = input.width; h = input.height }
            is BufferSet.Slice -> { w = input.width; h = input.height }
            is Mat -> { w = input.cols(); h = input.rows() }
            else -> throw IllegalArgumentException("Unsupported input type for recognizeNumericDecimal")
        }

        if (!isAvailable) return@withContext OcrResult(engineName = "Paddle Numeric Decimal Greedy", debugText = "Not Available", imageWidth = w, imageHeight = h)

        val res = processOcrNumeric(input, sharedRecognizerV3, dictionaryV3, ALLOWED_DIGITS_DECIMAL)
        OcrResult(
            engineName = "Paddle Numeric Decimal Greedy",
            executionTimeMs = System.currentTimeMillis() - t0,
            debugText = res.text,
            textBlocks = listOf(TextBlock(res.text, Rect(0, 0, w, h), confidence = res.confidence)),
            imageWidth = w,
            imageHeight = h,
            metadata = res.metadata,
            perCharProbs = res.perCharProbs
        )
    }
}
