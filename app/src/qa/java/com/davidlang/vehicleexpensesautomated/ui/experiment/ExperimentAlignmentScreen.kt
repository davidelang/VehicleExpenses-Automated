package com.davidlang.vehicleexpensesautomated.ui.experiment

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint

import android.graphics.RectF
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.util.Base64
import android.util.Log
import com.davidlang.vehicleexpensesautomated.VehicleExpensesApplication
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import com.davidlang.vehicleexpensesautomated.BuildConfig
import com.davidlang.vehicleexpensesautomated.data.model.Vehicle
import com.davidlang.vehicleexpensesautomated.ui.experiment.ExperimentReportMeta
import com.davidlang.vehicleexpensesautomated.ui.reports.ExperimentReportHtml
import com.davidlang.vehicleexpensesautomated.ui.reports.ReportCellRef
import com.davidlang.vehicleexpensesautomated.ui.reports.ReportCollapser
import com.davidlang.vehicleexpensesautomated.ui.ocr.ocrPumpFeedOriented40
import com.davidlang.vehicleexpensesautomated.ui.util.*
import com.davidlang.vehicleexpensesautomated.ui.vehicle.VehicleViewModel
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import java.util.zip.ZipInputStream
import kotlin.math.max
import kotlin.math.min
import com.davidlang.vehicleexpensesautomated.ui.util.S

private const val TAG = "ExperimentAlignment"

/** Kept while any of the four seed/deskew columns is not an exact digit match; trailing-digit relax still applies. */
private val ALIGNMENT_RUN_FAILURE_PHOTOS: List<String> = listOf(
    "PXL_20221121_195143240.dng",
    "PXL_20240722_200247194.jpg",
    "PXL_20250511_013420011.jpg",
    "PXL_20250516_042433134.jpg",
    "PXL_20260626_042425192.jpg",
    "fuel_1787094393548.jpg",
)

private val ALIGNMENT_RUN_FAILURE_COLUMN_KEYS: Set<String> = setOf(
    "paddle_raw_seed",
    "paddle_deskew",
)

private fun logHeapState(context: Context, label: String) {
    val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
    val mi = ActivityManager.MemoryInfo()
    am.getMemoryInfo(mi)
    val runtime = Runtime.getRuntime()
    Log.i(
        TAG,
        "heap[$label] memoryClass=${am.memoryClass}MB largeMemoryClass=${am.largeMemoryClass}MB " +
            "runtime max=${runtime.maxMemory()} total=${runtime.totalMemory()} free=${runtime.freeMemory()} " +
            "availMem=${mi.availMem} threshold=${mi.threshold} lowMemory=${mi.lowMemory}"
    )
}

/** Bounds-only probe — never loads full reference dash photos into RAM. */
internal fun probeReferenceDimensions(context: Context, path: String): Pair<Int, Int> {
    return try {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        if (path.startsWith("content://")) {
            context.contentResolver.openInputStream(android.net.Uri.parse(path))?.use {
                BitmapFactory.decodeStream(it, null, options)
            }
        } else {
            BitmapFactory.decodeFile(path, options)
        }
        if (options.outWidth > 0 && options.outHeight > 0) {
            Pair(options.outWidth, options.outHeight)
        } else {
            Pair(4000, 3072)
        }
    } catch (e: Exception) {
        Log.w(TAG, "Failed to probe reference bounds: $path", e)
        Pair(4000, 3072)
    }
}

@Immutable
data class PhotoResultSummary(
    val photoName: String,
    val matchedVehicle: String,
    val finalConfidence: Float
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExperimentAlignmentScreen(
    navController: NavHostController,
    autoFirst10: Boolean = false,
    /** Deep link: vehicleexpenses://experiment/align?auto=selected — coverage selected sample (dash only). */
    autoSelectedSample: Boolean = false,
) {
    val context = LocalContext.current
    val vehicleViewModel: VehicleViewModel = hiltViewModel()
    val vehicles by vehicleViewModel.vehicles.collectAsState()
    val scope = rememberCoroutineScope()
    val jobState by ExperimentJobRunner.state.collectAsState()

    var status by remember { mutableStateOf(S("Ready to run experiment")) }
    var detailLog by remember { mutableStateOf("") }
    var progress by remember { mutableStateOf(0f) }
    var currentPhotoName by remember { mutableStateOf("") }
    var totalPhotos by remember { mutableIntStateOf(0) }
    val resultsList = remember { mutableStateListOf<PhotoResultSummary>() }
    var autoStarted by remember { mutableStateOf(false) }
    val isRunning = jobState.active && (jobState.kind == "align" || jobState.kind == "landmark-diff")

    val experimentDir = File(context.filesDir, "experiment_photos")
    experimentDir.mkdirs()
    val reportDir = File(context.filesDir, "experiment_reports")

    if (!reportDir.exists()) reportDir.mkdirs()

    fun startAlignJob(
        subsetMap: Map<String, Int>?,
        n: Int,
        label: String,
        columnKeys: Set<String>? = null,
    ) {
        if (vehicles.isEmpty()) {
            status = S("Error: No vehicles in DB.")
            return
        }
        val vehicleSnap = vehicles.toList()
        totalPhotos = n
        resultsList.clear()
        val ok = ExperimentJobRunner.start(context.applicationContext, kind = "align") { progressCb, log, statusLine ->
            statusLine(label)
            val out = runAlignmentExperiment(
                experimentDir,
                reportDir,
                vehicleSnap,
                context.applicationContext,
                log,
                subsetMap,
                columnKeys,
            ) { res, p ->
                val done = (p * n.toFloat()).toInt().coerceIn(1, n.coerceAtLeast(1))
                progressCb(done, n.coerceAtLeast(1), res.photoName)
            }
            out?.absolutePath
        }
        if (!ok) {
            status = S("Another experiment is already running (%1\$s)", ExperimentJobRunner.state.value.kind)
        } else {
            status = label
        }
    }

    val runFirst10: () -> Unit = {
        val allFiles = experimentDir.listFiles { f ->
            f.extension.lowercase() in listOf("jpg", "jpeg", "png", "dng")
        } ?: emptyArray()
        val first10 = allFiles.sortedBy { it.name }.take(10)
        val subsetMap = first10.mapIndexed { i, f -> f.name to (i + 1) }.toMap()
        Log.d(TAG, "First 10 listFiles: dir=${experimentDir.absolutePath} count=${first10.size}")
        startAlignJob(subsetMap, first10.size, "First 10 (${first10.size})…")
    }

    /** Coverage selected sample — dash/odo domain only (see [SelectedSamplePhotos.DASH]). */
    val runSelectedSample: () -> Unit = {
        val subsetMap = SelectedSamplePhotos.subsetMapPresent(
            experimentDir,
            SelectedSamplePhotos.DASH,
        )
        val missing = SelectedSamplePhotos.DASH.size - subsetMap.size
        Log.d(
            TAG,
            "Selected sample (dash): dir=${experimentDir.absolutePath} " +
                "matched=${subsetMap.size}/${SelectedSamplePhotos.DASH.size} missing=$missing",
        )
        if (subsetMap.isEmpty()) {
            status =
                S("Selected sample: 0 dash photos present ") +
                    S("(need up to %1\$s in experiment_photos)", SelectedSamplePhotos.DASH.size)
        } else {
            startAlignJob(
                subsetMap,
                subsetMap.size,
                S("Selected sample (%1\$s dash)…", subsetMap.size) +
                    if (missing > 0) S(" (%1\$s not on device)", missing) else "",
            )
        }
    }

    val runFailures: () -> Unit = {
        val subsetMap = SelectedSamplePhotos.subsetMapPresent(
            experimentDir,
            ALIGNMENT_RUN_FAILURE_PHOTOS,
        )
        Log.d(
            TAG,
            "Run failures: dir=${experimentDir.absolutePath} " +
                "matched=${subsetMap.size}/${ALIGNMENT_RUN_FAILURE_PHOTOS.size}",
        )
        if (subsetMap.isEmpty()) {
            status = S("Run failures: 0 photos present in experiment_photos")
        } else {
            startAlignJob(
                subsetMap,
                subsetMap.size,
                S("Run failures (%1\$s)…", subsetMap.size),
                ALIGNMENT_RUN_FAILURE_COLUMN_KEYS,
            )
        }
    }

    LaunchedEffect(jobState) {
        if (jobState.kind != "align" && jobState.kind != "landmark-diff") return@LaunchedEffect
        when (jobState.status) {
            "running", "starting" -> {
                status = jobState.status
                currentPhotoName = jobState.current
                progress = jobState.progress
                if (jobState.detail.isNotEmpty()) detailLog = jobState.detail.takeLast(800)
            }
            "done" -> {
                progress = 1f
                val path = jobState.resultPath
                status = if (
                    jobState.kind == "landmark-diff" &&
                    path.isNotEmpty() &&
                    !path.contains("landmark_diff_")
                ) {
                    path
                } else {
                    S("Complete! %1\$s", path.ifEmpty { S("Reports saved.") })
                }
            }
            "failed" -> status = S("FAILED: %1\$s", jobState.error)
        }
    }

    // Deep link: vehicleexpenses://experiment/align?auto=first10 | auto=selected
    LaunchedEffect(autoFirst10, autoSelectedSample, vehicles.size) {
        if (autoStarted || ExperimentJobRunner.isRunning()) return@LaunchedEffect
        if (!autoFirst10 && !autoSelectedSample) return@LaunchedEffect
        if (vehicles.isEmpty()) {
            Log.w(TAG, "auto subset waiting for vehicles…")
            return@LaunchedEffect
        }
        autoStarted = true
        when {
            autoSelectedSample -> {
                Log.i(TAG, "autoSelectedSample starting dash coverage subset")
                runSelectedSample()
            }
            else -> {
                Log.i(TAG, "autoFirst10 starting with ${vehicles.size} vehicles")
                runFirst10()
            }
        }
    }

    val zipLauncher = rememberLauncherForActivityResult(contract = ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        uri?.let { u ->
            try {
                context.contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to take persistable URI permission", e)
            }
            scope.launch { status = S("Extracting ZIP..."); val success = extractZipToPhotos(u, experimentDir, context); status = if (success) S("ZIP extracted!") else S("Failed to extract ZIP.") }
        }
    }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Text(status, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
        Text(
            S("Jobs use ExperimentJobRunner + FGS — screen lock / leaving this page does not cancel."),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.secondary,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        if (detailLog.isNotEmpty()) { Text(detailLog, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center) }
        if (isRunning) {
            Column(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = jobState.current.ifEmpty {
                        S("%1\$s of %2\$s", minOf(resultsList.size + 1, totalPhotos), totalPhotos)
                    },
                    style = MaterialTheme.typography.headlineLarge,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(bottom = 8.dp)
                )
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(currentPhotoName, style = MaterialTheme.typography.labelSmall)
                    Text("${(progress * 100).toInt()}%", style = MaterialTheme.typography.labelSmall)
                }
            }
        }
        Spacer(modifier = Modifier.height(16.dp))
        Button(onClick = { zipLauncher.launch(arrayOf("application/zip")) }, modifier = Modifier.fillMaxWidth()) { Text(S("Extract Downloaded ZIP")) }
        Button(onClick = {
            if (vehicles.isEmpty()) { status = S("Error: No vehicles in DB."); return@Button }
            val allFiles = experimentDir.listFiles { f -> f.extension.lowercase() in listOf("jpg", "jpeg", "png", "dng") } ?: emptyArray()
            Log.d(TAG, "Run Test listFiles: dir=${experimentDir.absolutePath} count=${allFiles.size}")
            startAlignJob(null, allFiles.size, "Run Test (${allFiles.size})…")
        }, enabled = !isRunning && experimentDir.exists(), modifier = Modifier.fillMaxWidth()) { Text(S("Run Test")) }
        Button(
            onClick = runFirst10,
            enabled = !isRunning && experimentDir.exists(),
            modifier = Modifier.fillMaxWidth(),
        ) { Text(S("First 10")) }
        Button(
            onClick = runSelectedSample,
            enabled = !isRunning && experimentDir.exists() && vehicles.isNotEmpty(),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                S("Selected sample (%1\$s dash)", SelectedSamplePhotos.DASH.size),
                fontWeight = FontWeight.Bold,
            )
        }
        Button(
            onClick = runFailures,
            enabled = !isRunning && experimentDir.exists(),
            modifier = Modifier.fillMaxWidth(),
        ) { Text(S("Run failures")) }
        Button(
            onClick = {
                val vehicleSnap = vehicles.toList()
                val dashN = experimentDir.listFiles { f ->
                    f.extension.lowercase() in listOf("jpg", "jpeg", "png", "dng")
                }?.size ?: 0
                totalPhotos = vehicleSnap.size + dashN
                val ok = ExperimentJobRunner.start(
                    context.applicationContext,
                    kind = "landmark-diff",
                ) { progressCb, log, statusLine ->
                    statusLine(S("Landmark diff"))
                    runLandmarkDiff(
                        experimentDir,
                        reportDir,
                        vehicleSnap,
                        context.applicationContext,
                        log,
                        statusLine,
                    ) { done, total, name ->
                        progressCb(done, total, name)
                    }
                }
                if (!ok) {
                    status = S(
                        "Another experiment is already running (%1\$s)",
                        ExperimentJobRunner.state.value.kind,
                    )
                } else {
                    status = S("Landmark diff")
                }
            },
            enabled = !jobState.active,
            modifier = Modifier.fillMaxWidth(),
        ) { Text(S("Landmark diff")) }
        Text(
            S("Selected sample = coverage subset (low→high alignment zoom). ") +
                S("Dash photos only — no pump. Deep link: vehicleexpenses://experiment/align?auto=selected"),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.secondary,
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
        )
        Spacer(modifier = Modifier.height(16.dp))
        LazyColumn(modifier = Modifier.weight(1f)) {
            itemsIndexed(resultsList) { index, res ->
                Card(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Row(modifier = Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("${index + 1}.", style = MaterialTheme.typography.titleSmall); Spacer(modifier = Modifier.width(8.dp))
                        Column { Text(res.photoName, style = MaterialTheme.typography.labelSmall); Text(S("Match: %1\$s", res.matchedVehicle), color = MaterialTheme.colorScheme.primary) }
                    }
                }
            }
        }
    }
}

private data class LandmarkDiffSkip(val side: String, val name: String, val reason: String)

private data class LandmarkDiffRead(
    val current: List<TextBlock>,
    val fresh: List<TextBlock>,
    val readMs: Long,
)

private data class LandmarkDiffWinner(val id: Int?, val name: String, val others: List<String>)

private data class LandmarkDiffStored(
    val manual: List<String>,
    val strings: List<String>,
    val keys: List<String>,
    val error: String?,
)

private data class LandmarkDiffImage(
    val side: String,
    val name: String,
    val index: Int?,
    val vehicleId: Int?,
    val path: String,
    val currentBlockCount: Int,
    val newBlockCount: Int,
    val currentStrings: List<String>,
    val newStrings: List<String>,
    val currentKeys: List<String>,
    val newKeys: List<String>,
    val onlyCurrent: List<String>,
    val onlyNew: List<String>,
    val both: List<String>,
    val readMs: Long,
    val manualStored: List<String>? = null,
    val storedStrings: List<String>? = null,
    val storedKeys: List<String>? = null,
    val onlyStored: List<String>? = null,
    val onlyFreshCurrent: List<String>? = null,
    val storedAndFresh: List<String>? = null,
    val storedError: String? = null,
    val currentWinner: String? = null,
    val newWinner: String? = null,
    val currentWinnerId: Int? = null,
    val newWinnerId: Int? = null,
    val currentOtherNonVetoed: List<String>? = null,
    val newOtherNonVetoed: List<String>? = null,
)

private sealed class LandmarkDiffPrepared {
    class Ready(val gray: org.opencv.core.Mat, val release: () -> Unit) : LandmarkDiffPrepared()
    class Skip(val reason: String) : LandmarkDiffPrepared()
}

/** Long edge over 2048 becomes 2048. Proportions stay. Manage Vehicles keeps this rule private. */
private fun landmarkDiffDetBitmap(src: Bitmap): Bitmap {
    val longEdge = maxOf(src.width, src.height)
    if (longEdge <= 2048) return src
    val dw = (src.width.toLong() * 2048L / longEdge).toInt().coerceAtLeast(1)
    val dh = (src.height.toLong() * 2048L / longEdge).toInt().coerceAtLeast(1)
    return Bitmap.createScaledBitmap(src, dw, dh, true)
}

private fun landmarkDiffGray(bitmap: Bitmap): org.opencv.core.Mat {
    val tmp = org.opencv.core.Mat()
    val gray = org.opencv.core.Mat()
    try {
        org.opencv.android.Utils.bitmapToMat(bitmap, tmp)
        if (tmp.channels() > 1) {
            org.opencv.imgproc.Imgproc.cvtColor(
                tmp,
                gray,
                org.opencv.imgproc.Imgproc.COLOR_RGBA2GRAY,
            )
        } else {
            tmp.copyTo(gray)
        }
    } catch (t: Throwable) {
        gray.release()
        throw t
    } finally {
        tmp.release()
    }
    return gray
}

private fun prepareReferenceGray(context: Context, path: String): LandmarkDiffPrepared {
    val recycle = ArrayList<Bitmap>(3)
    var gray: org.opencv.core.Mat? = null
    var handoff = false
    try {
        val filePath = if (path.startsWith("file://")) path.removePrefix("file://") else path
        if (!path.startsWith("content://") && !File(filePath).isFile) {
            return LandmarkDiffPrepared.Skip("missing file")
        }
        val decoded = if (path.startsWith("content://")) {
            val stream = context.contentResolver.openInputStream(Uri.parse(path))
                ?: return LandmarkDiffPrepared.Skip("missing file")
            stream.use { BitmapFactory.decodeStream(it) }
        } else {
            BitmapFactory.decodeFile(filePath)
        } ?: return LandmarkDiffPrepared.Skip("failed decode")
        recycle.add(decoded)
        val rotatePath = if (path.startsWith("content://")) path else filePath
        val upright = OdometerOcrUtils.rotateImageIfRequired(context, decoded, rotatePath)
        if (upright !== decoded) recycle.add(upright)
        val scaled = landmarkDiffDetBitmap(upright)
        if (scaled !== upright) recycle.add(scaled)
        val mat = landmarkDiffGray(scaled)
        gray = mat
        if (mat.empty()) return LandmarkDiffPrepared.Skip("failed decode")
        handoff = true
        return LandmarkDiffPrepared.Ready(mat) {
            mat.release()
            for (b in recycle) {
                if (!b.isRecycled) b.recycle()
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        return LandmarkDiffPrepared.Skip("failed decode: ${e.message ?: e.javaClass.simpleName}")
    } finally {
        if (!handoff) {
            gray?.release()
            for (b in recycle) {
                if (!b.isRecycled) b.recycle()
            }
        }
    }
}

private fun landmarkDiffRead(
    context: Context,
    gray: org.opencv.core.Mat,
    tiny: ExperimentModelRegistry.DetModelSpec,
): LandmarkDiffRead {
    val w = gray.cols()
    val h = gray.rows()
    val t0 = System.currentTimeMillis()
    val currentRaw = MultiScaleDetRunner.productDetLandmarks2048(context, gray, 0.40f)
    val newRaw = MultiScaleDetRunner.modelDetLandmarks2048(gray, tiny.nbFile, tiny.id, 0.40f)
    val readMs = System.currentTimeMillis() - t0
    val current = OdometerOcrUtils.processRawLandmarks(currentRaw, null, w, h)
    val fresh = OdometerOcrUtils.processRawLandmarks(newRaw, null, w, h)
    return LandmarkDiffRead(current, fresh, readMs)
}

private fun landmarkDiffKeys(strings: List<String>): List<String> =
    strings.map { ImageAlignmentUtils.landmarkMatchKey(it) }
        .filter { it.isNotEmpty() }
        .distinct()
        .sorted()

private fun landmarkDiffMinus(left: List<String>, right: List<String>): List<String> {
    val drop = right.toHashSet()
    return left.filter { it !in drop }
}

private fun landmarkDiffBoth(left: List<String>, right: List<String>): List<String> {
    val keep = right.toHashSet()
    return left.filter { it in keep }
}

private fun landmarkDiffVehicleName(vehicle: Vehicle): String {
    val name = vehicle.name.ifBlank { "id=${vehicle.id}" }
    return "id=${vehicle.id} $name"
}

private fun landmarkDiffStored(json: String?): LandmarkDiffStored {
    val parsed = try {
        OdometerOcrUtils.getIcrsLandmarksFromJson(json, S("ML Kit"))
    } catch (e: Exception) {
        return LandmarkDiffStored(
            emptyList(),
            emptyList(),
            emptyList(),
            e.message ?: e.javaClass.simpleName,
        )
    }
    val manual = ArrayList<String>()
    val live = ArrayList<String>()
    for (row in parsed) {
        if (row.instanceId == -2 || row.w == 0f) {
            manual.add(row.text)
        } else if (row.text.isNotEmpty()) {
            live.add(row.text)
        }
    }
    return LandmarkDiffStored(manual, live, landmarkDiffKeys(live), null)
}

private fun landmarkDiffWinner(blocks: List<TextBlock>, vehicles: List<Vehicle>): LandmarkDiffWinner {
    val veto = ImageAlignmentUtils.performTier1Veto(blocks, vehicles, S("ML Kit"))
    val ids = veto.entries.filter { !it.value.isVetoed }.map { it.key }
    if (ids.isEmpty()) return LandmarkDiffWinner(null, "no match", emptyList())
    val byId = vehicles.associateBy { it.id }
    fun label(id: Int): String {
        val name = byId[id]?.name
        return if (name.isNullOrBlank()) "id=$id" else name
    }
    val winnerId = ids.first()
    return LandmarkDiffWinner(winnerId, label(winnerId), ids.drop(1).map { label(it) })
}

private fun landmarkDiffReferenceImage(
    vehicle: Vehicle,
    path: String,
    read: LandmarkDiffRead,
    stored: LandmarkDiffStored,
): LandmarkDiffImage {
    val currentStrings = read.current.map { it.text }
    val newStrings = read.fresh.map { it.text }
    val currentKeys = landmarkDiffKeys(currentStrings)
    val newKeys = landmarkDiffKeys(newStrings)
    return LandmarkDiffImage(
        side = "reference",
        name = landmarkDiffVehicleName(vehicle),
        index = null,
        vehicleId = vehicle.id,
        path = path,
        currentBlockCount = read.current.size,
        newBlockCount = read.fresh.size,
        currentStrings = currentStrings,
        newStrings = newStrings,
        currentKeys = currentKeys,
        newKeys = newKeys,
        onlyCurrent = landmarkDiffMinus(currentKeys, newKeys),
        onlyNew = landmarkDiffMinus(newKeys, currentKeys),
        both = landmarkDiffBoth(currentKeys, newKeys),
        readMs = read.readMs,
        manualStored = stored.manual,
        storedStrings = stored.strings,
        storedKeys = stored.keys,
        onlyStored = landmarkDiffMinus(stored.keys, currentKeys),
        onlyFreshCurrent = landmarkDiffMinus(currentKeys, stored.keys),
        storedAndFresh = landmarkDiffBoth(currentKeys, stored.keys),
        storedError = stored.error,
    )
}

private fun landmarkDiffDashImage(
    index1: Int,
    file: File,
    read: LandmarkDiffRead,
    currentWinner: LandmarkDiffWinner,
    newWinner: LandmarkDiffWinner,
): LandmarkDiffImage {
    val currentStrings = read.current.map { it.text }
    val newStrings = read.fresh.map { it.text }
    val currentKeys = landmarkDiffKeys(currentStrings)
    val newKeys = landmarkDiffKeys(newStrings)
    return LandmarkDiffImage(
        side = "dash",
        name = file.name,
        index = index1,
        vehicleId = null,
        path = file.absolutePath,
        currentBlockCount = read.current.size,
        newBlockCount = read.fresh.size,
        currentStrings = currentStrings,
        newStrings = newStrings,
        currentKeys = currentKeys,
        newKeys = newKeys,
        onlyCurrent = landmarkDiffMinus(currentKeys, newKeys),
        onlyNew = landmarkDiffMinus(newKeys, currentKeys),
        both = landmarkDiffBoth(currentKeys, newKeys),
        readMs = read.readMs,
        currentWinner = currentWinner.name,
        newWinner = newWinner.name,
        currentWinnerId = currentWinner.id,
        newWinnerId = newWinner.id,
        currentOtherNonVetoed = currentWinner.others,
        newOtherNonVetoed = newWinner.others,
    )
}

private fun landmarkDiffJsonStrings(items: List<String>): JSONArray {
    val array = JSONArray()
    items.forEach { array.put(it) }
    return array
}

private fun landmarkDiffDocuments(
    timestamp: String,
    images: List<LandmarkDiffImage>,
    skips: List<LandmarkDiffSkip>,
): Pair<String, String> {
    val refs = images.filter { it.side == "reference" }
    val dashes = images.filter { it.side == "dash" }
    val identical = images.count { it.currentKeys == it.newKeys }
    val moreNew = images.count { it.newKeys.size > it.currentKeys.size }
    val fewerNew = images.count { it.newKeys.size < it.currentKeys.size }
    val sameCount = images.count { it.newKeys.size == it.currentKeys.size }
    val refOnlyCurrent = refs.sumOf { it.onlyCurrent.size }
    val refOnlyNew = refs.sumOf { it.onlyNew.size }
    val dashOnlyCurrent = dashes.sumOf { it.onlyCurrent.size }
    val dashOnlyNew = dashes.sumOf { it.onlyNew.size }
    val winnerDiffers = dashes
        .filter { it.currentWinnerId != it.newWinnerId }
        .map { "#${it.index} ${it.name}" }
    val mean = if (images.isEmpty()) {
        0.0
    } else {
        images.sumOf { it.readMs }.toDouble() / images.size.toDouble()
    }
    val meanText = String.format(Locale.US, "%.1f", mean)
    val text = buildString {
        append("reference count: ").append(refs.size).append('\n')
        append("skip count: ").append(skips.size).append('\n')
        append("dash count: ").append(dashes.size).append('\n')
        append("identical key sets: ").append(identical).append('\n')
        append("more new keys: ").append(moreNew).append('\n')
        append("fewer new keys: ").append(fewerNew).append('\n')
        append("same key count: ").append(sameCount).append('\n')
        append("reference only-current sum: ").append(refOnlyCurrent).append('\n')
        append("reference only-new sum: ").append(refOnlyNew).append('\n')
        append("dash only-current sum: ").append(dashOnlyCurrent).append('\n')
        append("dash only-new sum: ").append(dashOnlyNew).append('\n')
        append("dash winner differs: ").append(landmarkDiffJsonStrings(winnerDiffers)).append('\n')
        append("mean milliseconds per completed image: ").append(meanText).append('\n')
        append("timestamp: ").append(timestamp).append('\n')
        append("skips:\n")
        if (skips.isEmpty()) {
            append("(none)\n")
        } else {
            for (skip in skips) {
                append(skip.side).append(": ").append(skip.name).append(": ").append(skip.reason).append('\n')
            }
        }
        append('\n')
        for (image in images) {
            append("---\n")
            append("side: ").append(image.side).append('\n')
            if (image.side == "dash") {
                append("index: ").append(image.index).append('\n')
                append("file: ").append(image.name).append('\n')
            } else {
                append("vehicle: ").append(image.name).append('\n')
                append("vehicle id: ").append(image.vehicleId).append('\n')
            }
            append("path: ").append(image.path).append('\n')
            append("current block count: ").append(image.currentBlockCount).append('\n')
            append("new block count: ").append(image.newBlockCount).append('\n')
            append("current strings: ").append(landmarkDiffJsonStrings(image.currentStrings)).append('\n')
            append("new strings: ").append(landmarkDiffJsonStrings(image.newStrings)).append('\n')
            append("current keys: ").append(landmarkDiffJsonStrings(image.currentKeys)).append('\n')
            append("new keys: ").append(landmarkDiffJsonStrings(image.newKeys)).append('\n')
            append("only current: ").append(landmarkDiffJsonStrings(image.onlyCurrent)).append('\n')
            append("only new: ").append(landmarkDiffJsonStrings(image.onlyNew)).append('\n')
            append("both: ").append(landmarkDiffJsonStrings(image.both)).append('\n')
            if (image.side == "reference") {
                append("stored manual: ").append(landmarkDiffJsonStrings(image.manualStored.orEmpty())).append('\n')
                append("stored strings: ").append(landmarkDiffJsonStrings(image.storedStrings.orEmpty())).append('\n')
                append("stored keys: ").append(landmarkDiffJsonStrings(image.storedKeys.orEmpty())).append('\n')
                append("only stored: ").append(landmarkDiffJsonStrings(image.onlyStored.orEmpty())).append('\n')
                append("only fresh current: ")
                append(landmarkDiffJsonStrings(image.onlyFreshCurrent.orEmpty())).append('\n')
                append("stored and fresh current: ")
                append(landmarkDiffJsonStrings(image.storedAndFresh.orEmpty())).append('\n')
                if (image.storedError != null) {
                    append("stored error: ").append(image.storedError.replace('\n', ' ')).append('\n')
                }
            } else {
                append("current winner: ").append(image.currentWinner).append('\n')
                append("current winner id: ").append(image.currentWinnerId?.toString() ?: "none").append('\n')
                append("new winner: ").append(image.newWinner).append('\n')
                append("new winner id: ").append(image.newWinnerId?.toString() ?: "none").append('\n')
                append("current other non-vetoed: ")
                append(landmarkDiffJsonStrings(image.currentOtherNonVetoed.orEmpty())).append('\n')
                append("new other non-vetoed: ")
                append(landmarkDiffJsonStrings(image.newOtherNonVetoed.orEmpty())).append('\n')
            }
            append("read ms: ").append(image.readMs).append('\n')
        }
    }
    val root = JSONObject()
    root.put("timestamp", timestamp)
    root.put("referenceCount", refs.size)
    root.put("skipCount", skips.size)
    root.put("dashCount", dashes.size)
    root.put("identicalKeySets", identical)
    root.put("moreNewKeys", moreNew)
    root.put("fewerNewKeys", fewerNew)
    root.put("sameKeyCount", sameCount)
    root.put("referenceOnlyCurrentSum", refOnlyCurrent)
    root.put("referenceOnlyNewSum", refOnlyNew)
    root.put("dashOnlyCurrentSum", dashOnlyCurrent)
    root.put("dashOnlyNewSum", dashOnlyNew)
    root.put("dashWinnerDiffers", landmarkDiffJsonStrings(winnerDiffers))
    root.put("meanMillisecondsPerCompletedImage", meanText)
    val skipArray = JSONArray()
    for (skip in skips) {
        skipArray.put(
            JSONObject()
                .put("side", skip.side)
                .put("name", skip.name)
                .put("reason", skip.reason),
        )
    }
    root.put("skips", skipArray)
    val imageArray = JSONArray()
    for (image in images) {
        val obj = JSONObject()
        obj.put("side", image.side)
        obj.put("name", image.name)
        if (image.index != null) obj.put("index", image.index)
        if (image.vehicleId != null) obj.put("vehicleId", image.vehicleId)
        obj.put("path", image.path)
        obj.put("currentBlockCount", image.currentBlockCount)
        obj.put("newBlockCount", image.newBlockCount)
        obj.put("currentStrings", landmarkDiffJsonStrings(image.currentStrings))
        obj.put("newStrings", landmarkDiffJsonStrings(image.newStrings))
        obj.put("currentKeys", landmarkDiffJsonStrings(image.currentKeys))
        obj.put("newKeys", landmarkDiffJsonStrings(image.newKeys))
        obj.put("onlyCurrent", landmarkDiffJsonStrings(image.onlyCurrent))
        obj.put("onlyNew", landmarkDiffJsonStrings(image.onlyNew))
        obj.put("both", landmarkDiffJsonStrings(image.both))
        obj.put("readMs", image.readMs)
        if (image.side == "reference") {
            obj.put("manualStored", landmarkDiffJsonStrings(image.manualStored.orEmpty()))
            obj.put("storedStrings", landmarkDiffJsonStrings(image.storedStrings.orEmpty()))
            obj.put("storedKeys", landmarkDiffJsonStrings(image.storedKeys.orEmpty()))
            obj.put("onlyStored", landmarkDiffJsonStrings(image.onlyStored.orEmpty()))
            obj.put("onlyFreshCurrent", landmarkDiffJsonStrings(image.onlyFreshCurrent.orEmpty()))
            obj.put("storedAndFresh", landmarkDiffJsonStrings(image.storedAndFresh.orEmpty()))
            if (image.storedError != null) obj.put("storedError", image.storedError)
        } else {
            obj.put("currentWinner", image.currentWinner)
            obj.put("newWinner", image.newWinner)
            if (image.currentWinnerId != null) obj.put("currentWinnerId", image.currentWinnerId)
            if (image.newWinnerId != null) obj.put("newWinnerId", image.newWinnerId)
            obj.put("currentOtherNonVetoed", landmarkDiffJsonStrings(image.currentOtherNonVetoed.orEmpty()))
            obj.put("newOtherNonVetoed", landmarkDiffJsonStrings(image.newOtherNonVetoed.orEmpty()))
        }
        imageArray.put(obj)
    }
    root.put("images", imageArray)
    root.put("text", text)
    return text to root.toString(2)
}

/**
 * Current landmark read versus PP-OCRv6_tiny_det on the same gray image.
 * Returns the JSON report path, or a status string when the tiny bundle is missing.
 * The missing-bundle return writes no landmark_diff_ file.
 */
private suspend fun runLandmarkDiff(
    experimentDir: File,
    reportDir: File,
    vehicles: List<Vehicle>,
    context: Context,
    onLog: (String) -> Unit,
    onStatus: (String) -> Unit,
    onProgress: (done: Int, total: Int, name: String) -> Unit,
): String = withContext(Dispatchers.IO) {
    val tiny = ExperimentModelRegistry.bundledDetModels(context)
        .firstOrNull { it.id == "PP-OCRv6_tiny_det" }
    if (tiny == null) {
        val msg = S("PP-OCRv6_tiny_det bundle is missing")
        Log.w(TAG, msg)
        onLog(msg)
        onStatus(msg)
        return@withContext msg
    }
    NativePaddleEngine.initializeGlobalBuffers(context)
    // Once per job, after global init so a default pack cannot replace this directory.
    val experimentProdDir = experimentPumpProductDir()
    onLog("loadProductionModels forceProdDir=$experimentProdDir (fp16 phone / fp32 emu)")
    Log.i(TAG, "landmark diff product pack: $experimentProdDir")
    NativePaddleEngine.loadProductionModels(context, forceProdDir = experimentProdDir)
    try {

    val images = ArrayList<LandmarkDiffImage>()
    val skips = ArrayList<LandmarkDiffSkip>()
    val matchVehicles = vehicles.filter { it.referenceDashPhotoUrl != null }
    val dashFiles = experimentDir.listFiles { f ->
        f.extension.lowercase() in listOf("jpg", "jpeg", "png", "dng")
    }?.sortedBy { it.name } ?: emptyList()
    val total = (vehicles.size + dashFiles.size).coerceAtLeast(1)
    var step = 0
    fun tick(name: String) {
        step += 1
        onProgress(step.coerceAtMost(total), total, name)
    }

    for (vehicle in vehicles) {
        ensureActive()
        val label = landmarkDiffVehicleName(vehicle)
        val url = vehicle.referenceDashPhotoUrl
        if (url.isNullOrBlank()) {
            skips.add(LandmarkDiffSkip("reference", label, "blank url"))
            onLog("skip reference $label: blank url")
        } else {
            when (val prepared = prepareReferenceGray(context, url)) {
                is LandmarkDiffPrepared.Skip -> {
                    skips.add(LandmarkDiffSkip("reference", "$label $url", prepared.reason))
                    onLog("skip reference $label: ${prepared.reason}")
                }
                is LandmarkDiffPrepared.Ready -> {
                    try {
                        val read = landmarkDiffRead(context, prepared.gray, tiny)
                        val stored = landmarkDiffStored(vehicle.landmarkTextBlocksJson)
                        images.add(landmarkDiffReferenceImage(vehicle, url, read, stored))
                        onLog(
                            "reference $label blocks ${read.current.size}/${read.fresh.size} ${read.readMs}ms",
                        )
                    } finally {
                        prepared.release()
                    }
                }
            }
        }
        tick(label)
    }

    for ((index, file) in dashFiles.withIndex()) {
        ensureActive()
        val index1 = index + 1
        val label = "#$index1 ${file.name}"
        val gray = try {
            val (imgW, imgH) = ImageIngestionProvider.probeDimensions(context, file.absolutePath)
            if (imgW <= 0 || imgH <= 0) {
                throw IllegalStateException("non-positive probe ${imgW}x$imgH")
            }
            NativePaddleEngine.bufferSetA.resize(imgW, imgH)
            ImageIngestionProvider.ingestFromFile(
                context,
                file.absolutePath,
                NativePaddleEngine.bufferSetA.p,
            )
            val mat = NativePaddleEngine.bufferSetA.p.mat
            if (mat.empty()) throw IllegalStateException("empty gray")
            mat
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val reason = "failed ingest: ${e.message ?: e.javaClass.simpleName}"
            skips.add(LandmarkDiffSkip("dash", label, reason))
            onLog("skip dash $label: $reason")
            null
        }
        if (gray == null) {
            tick(file.name)
            continue
        }
        val read = landmarkDiffRead(context, gray, tiny)
        val currentWinner = landmarkDiffWinner(read.current, matchVehicles)
        val newWinner = landmarkDiffWinner(read.fresh, matchVehicles)
        images.add(landmarkDiffDashImage(index1, file, read, currentWinner, newWinner))
        onLog("dash $label blocks ${read.current.size}/${read.fresh.size} ${read.readMs}ms")
        tick(file.name)
    }

    val timestamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())
    val (text, json) = landmarkDiffDocuments(timestamp, images, skips)
    if (!reportDir.isDirectory) reportDir.mkdirs()
    val txtFile = File(reportDir, "landmark_diff_$timestamp.txt")
    val jsonFile = File(reportDir, "landmark_diff_$timestamp.json")
    try {
        txtFile.writeText(text)
        jsonFile.writeText(json)
    } catch (t: Throwable) {
        txtFile.delete()
        jsonFile.delete()
        throw t
    }
    onLog(text.lineSequence().take(14).joinToString("\n"))
    jsonFile.absolutePath
    } finally {
        NativePaddleEngine.loadProductionModels(context)
    }
}

data class ReferenceCache(
    val vehicle: Vehicle,
    val curatedLandmarks: List<TextBlock>,
    val width: Int,
    val height: Int
)

data class PipelineConfig(
    val key: String,
    val displayName: String,
    val rawCrop: Boolean,
    val paddleDet: Boolean,
    val getDeskewTime: (DeskewResult) -> Long,
    val getAngle: (DeskewResult) -> Float,
    val seedRec: Boolean = false,
    /** Null = unpadded union of bare seeds (ML Kit raw seed). Non-null = rot-G-- pad then clip to red quad. */
    val seedVert: Float? = null,
    val recModelSpec: ExperimentModelRegistry.RecModelSpec? = null,
    /** Null = production `product_det` via [discoverAlignLandmarks]. Non-null = that det at 2048. */
    val detModelSpec: ExperimentModelRegistry.DetModelSpec? = null,
)

private data class AlignColumnRun(
    val pathway: PhotoPathwayResult,
    val winnerId: Int?,
    val veto: Map<Int, VetoResult>,
    val vehiclePathway: SingleVehiclePathwayResult?,
    val snapMs: Long,
)

/**
 * Alignment matrix (det × expand), all columns share PreferLen / prefer-Bin / source-border rec.
 *
 * | key    | det     | expand                          |
 * |--------|---------|---------------------------------|
 * | set_j  | product | char-aware                      |
 * | set_l  | product | P = INTERIOR_ENERGY + jump      |
 * | set_v  | product | valley                          |
 *
 * O/N/W (v4) dropped with tag `obsolete-p4-p5-det`.
 * Dropped as duplicates once shared fixes applied: set_k (old P+legacy sel), set_m (old v4+P without src-border).
 */
private fun usesCharAwareExpand(pipelineKey: String): Boolean =
    pipelineKey == "set_j"

/** Pump Set-P style: ContentExpand INTERIOR_ENERGY + height jump. */
private fun usesPExpand(pipelineKey: String): Boolean =
    pipelineKey == "set_l"

private fun usesValleyExpand(pipelineKey: String): Boolean =
    pipelineKey == "set_v"

/** @deprecated use [usesPExpand] */
private fun isPExpandKey(pipelineKey: String): Boolean = usesPExpand(pipelineKey)

/** All columns: PreferLen from vehicle digit count + mean (+tail strip). */
private fun usesLenMeanBinSelection(pipelineKey: String): Boolean = true

/** All columns: source-border rec (no black 4px insert). */
private fun usesSourceBorderRec(pipelineKey: String): Boolean = true

/**
 * Odo ROI → rec buffer. Always source-border via [RecBufferFeed] (shared with pump).
 * @return pair of (content scale, source pad px) for meta
 */
private fun feedOdoRoiToRecBuffer(
    srcMat: org.opencv.core.Mat,
    srcLeft: Int,
    srcTop: Int,
    srcRight: Int,
    srcBottom: Int,
    recBuffer: BufferSet,
    @Suppress("UNUSED_PARAMETER") useSourceBorder: Boolean,
): RecBufferFeed.Result {
    return RecBufferFeed.feedSourceBorderLetterbox(
        srcMat, srcLeft, srcTop, srcRight, srcBottom, recBuffer,
    )
}

/**
 * Parse recorded OCR digit probs: "1(0.906) 6(0.998) 1(0.121!)".
 * Includes pruned (!) digits so selection can keep them.
 */
private fun parseOcrDigitProbs(probsStr: String): List<Pair<Char, Float>> {
    val re = Regex("""([0-9])\(([0-9]*\.?[0-9]+)(!?)\)""")
    return re.findAll(probsStr).map { m ->
        m.groupValues[1][0] to (m.groupValues[2].toFloatOrNull() ?: 0f)
    }.toList()
}

private fun meanProb(probs: List<Float>): Float =
    if (probs.isEmpty()) 0f else probs.sum() / probs.size

/**
 * Full alignment experiment. Returns the main JSON results file, or null if no photos.
 */
suspend fun runAlignmentExperiment(
    experimentDir: File,
    reportDir: File,
    vehicles: List<Vehicle>,
    context: Context,
    onLog: (String) -> Unit,
    subsetMap: Map<String, Int>?,
    columnKeys: Set<String>? = null,
    onProgress: (PhotoResultSummary, Float) -> Unit
): File? = withContext(Dispatchers.IO) {
    val allPhotos = experimentDir.listFiles { f ->
        f.extension.lowercase() in listOf("jpg", "jpeg", "png", "dng")
    }?.sortedBy { it.name } ?: return@withContext null
    Log.d(TAG, "runExperiment listFiles: dir=${experimentDir.absolutePath} count=${allPhotos.size}")

    val photos = if (subsetMap != null) {
        allPhotos.filter { it.name in subsetMap.keys }
    } else allPhotos

    val total = photos.size
    val timestamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())
    val paddleEngine = NativePaddleEngine(context)
    logHeapState(context, "runExperiment:start")

    val cachedRefs = vehicles.mapNotNull { vehicle ->
        val refUrl = vehicle.referenceDashPhotoUrl ?: return@mapNotNull null
        val (refW, refH) = probeReferenceDimensions(context, refUrl)
        val curated = getFullLandmarksFromJson(vehicle.landmarkTextBlocksJson, S("ML Kit"), refW, refH)
        ReferenceCache(vehicle, curated, refW, refH)
    }
    logHeapState(context, "after-cachedRefs-landmarks-only")

    // Fail-fast: empty cachedRefs → empty JSON vehicles[] / no refinement → deep_analysis blank table.
    // Prefer abort before photo loop and before writing alignment_results_*.json.
    if (cachedRefs.isEmpty()) {
        val missingRefUrl = vehicles.count { it.referenceDashPhotoUrl.isNullOrBlank() }
        val msg = S("Error: No usable vehicle dash references ") +
            S("(%1\$s vehicles in DB, 0 usable refs; %2\$s missing referenceDashPhotoUrl). ", vehicles.size, missingRefUrl) +
            S("Restore vehicle refs (e.g. deploy --restore-data / --install-data) before running alignment experiment.")
        Log.e(TAG, msg)
        onLog(msg)
        return@withContext null
    }

    val vehicleBufferSets = mutableMapOf<Int, BufferSet>()
    withContext(Dispatchers.Main) {
        cachedRefs.forEach { ref ->
            val icrsRect = if (ref.vehicle.odometerCropLeft != null && ref.vehicle.odometerCropTop != null &&
                     ref.vehicle.odometerCropRight != null && ref.vehicle.odometerCropBottom != null) {
                RectF(ref.vehicle.odometerCropLeft!!, ref.vehicle.odometerCropTop!!,
                      ref.vehicle.odometerCropRight!!, ref.vehicle.odometerCropBottom!!)
            } else {
                IcrsMath.fullImageIcrsRect(ref.width, ref.height)
            }
            val p1 = IcrsMath.icrsToPixel(icrsRect.left, icrsRect.top, ref.width, ref.height)
            val p2 = IcrsMath.icrsToPixel(icrsRect.right, icrsRect.bottom, ref.width, ref.height)
            val srcW = (p2.x - p1.x).toInt()
            val srcH = (p2.y - p1.y).toInt()

            // Align to 32-pixel boundaries for efficient native processing
            val targetW = if (srcW % 32 == 0) srcW else (srcW / 32 + 1) * 32
            val targetH = if (srcH % 2 == 0) srcH else (srcH / 2 + 1) * 2

            if (targetW > 0 && targetH > 0) {
                vehicleBufferSets[ref.vehicle.id] = BufferSet(targetW, targetH)
                // TEMP DIAGNOSTIC (2026-06-23) - remove after root cause fixed
                Log.i("HIST_DIAG", "vehicleBufferSets created: id=${ref.vehicle.id} target=${targetW}x${targetH} src=${srcW}x${srcH} refDims=${ref.width}x${ref.height}")

                listOf(NativePaddleEngine.bufferSetA, NativePaddleEngine.bufferSetB).forEach { set ->
                    // DELIBERATE: We use the Vehicle ID as the explicit BufferSet crop ID here.
                    // This allows an arbitrary number of vehicles to maintain long-lived,
                    // uniquely identifiable references within the shared global buffers.
                    set.p.createCrop(icrsRect.left, icrsRect.top, icrsRect.width(), icrsRect.height(), id = ref.vehicle.id)
                }
            }
        }
    }

    // JSON header only after usable-ref guard (Phases 1–2)
    val jsonFile = File(reportDir, "alignment_results_$timestamp.json")
    val deviceModel = Build.MODEL
    jsonFile.writeText(
        "{\n  \"timestamp\": \"$timestamp\",\n${ExperimentReportMeta.jsonFields()},\n  \"device\": \"$deviceModel\",\n" +
            "  \"usable_vehicle_refs\": ${cachedRefs.size},\n  \"vehicles_in_db\": ${vehicles.size},\n" +
            S("  \"total_photos\": %1\$s,\n  \"results\": [\n", total)
    )

    // Pre-allocated JSON serialization buffer (16MB starting capacity)
    var jsonCharBuffer = StringBuilder(16 * 1024 * 1024)

    NativePaddleEngine.initializeGlobalBuffers(context)
    // After global init so a default pack load cannot replace this dir. Before the photo loop and deskew.
    val experimentProdDir = experimentPumpProductDir()
    onLog("loadProductionModels forceProdDir=$experimentProdDir (fp16 phone / fp32 emu)")
    Log.i(TAG, "experiment product pack: $experimentProdDir")
    NativePaddleEngine.loadProductionModels(context, forceProdDir = experimentProdDir)
    try {
    val experimentRecSet320x48 = NativePaddleEngine.recBufferSet
    val experimentDetSet512x128 = NativePaddleEngine.square608

    // Run Test: production raw seed, production deskew, then one raw-seed column
    // (PP-OCRv6_tiny_det + en_PP-OCRv5_mobile_rec). product_det leaves detModelSpec null
    // (productDetLandmarks2048). The tiny column sets it (modelDetLandmarks2048).
    // Each column detects itself. Landmark text stays on the landmark-alphabet reader.
    // Odometer raw and bin trials use that column's recognizer. Both seed columns read
    // only vertical 0.40. Deskew is one unswept read. A missing bundle file skips the tiny column.
    val arch = NativePaddleEngine.modelArchForPrimaryAbi()
    val v5Rec = ExperimentModelRegistry.bundledMatrixRecs(context, arch)
        .firstOrNull { it.id == "en_PP-OCRv5_mobile_rec" }
    val tinyDet = ExperimentModelRegistry.bundledDetModels(context, arch)
        .firstOrNull { it.id == "PP-OCRv6_tiny_det" }
    val baseColumns = listOf(
        PipelineConfig(
            "paddle_raw_seed", S("Paddle raw seed"), true, true, { 0L }, { 0f },
            seedRec = true, seedVert = 0.40f,
        ),
        PipelineConfig("paddle_deskew", S("Paddle deskew"), false, true, { it.paddleOptimizedTimeMs }, { it.paddleOptimizedAngle }, seedRec = false),
    )
    val extraColumns = buildList {
        if (v5Rec != null && tinyDet != null) {
            add(
                PipelineConfig(
                    key = "paddle_raw_seed_${tinyDet.id}_${v5Rec.id}",
                    displayName = "Paddle raw seed [${tinyDet.id} + ${v5Rec.id}]",
                    rawCrop = true,
                    paddleDet = true,
                    getDeskewTime = { 0L },
                    getAngle = { 0f },
                    seedRec = true,
                    seedVert = 0.40f,
                    recModelSpec = v5Rec,
                    detModelSpec = tinyDet,
                ),
            )
        } else {
            Log.w(TAG, "tiny confirm column skipped rec=${v5Rec?.id} det=${tinyDet?.id}")
        }
    }
    val allColumns = baseColumns + extraColumns
    val columns = if (columnKeys == null) {
        allColumns
    } else {
        allColumns.filter { it.key in columnKeys }
    }
    val columnNames = columns.map { it.displayName }

    val alignColLabels = alignmentColumnLabels(columnNames, emptyList(), emptyList())
    val alignMetaHtml =
        "<b>Run:</b> $timestamp | <b>Version:</b> ${BuildConfig.VERSION_NAME} | <b>Total:</b> $total"
    val footerHtml = ExperimentReportHtml.footer(
        ExperimentReportHtml.Kind.ALIGNMENT, alignColLabels, alignMetaHtml,
    )
    val cellsDir = File(reportDir, "align_cells_$timestamp").also { it.mkdirs() }
    val cursorFile = File(reportDir, "align_cursor_$timestamp.txt")
    cursorFile.writeText("0")
    val nCells = total
    val cellOrder = (1..nCells).map { ReportCellRef(it, sortA = it) }
    val rowsPerFile = ExperimentReportHtml.htmlRowsPerFile(context)
    val nParts = ExperimentReportHtml.nParts(total, rowsPerFile)
    val chunks = ExperimentReportHtml.photoChunks(total, rowsPerFile)
    val reportStem = "alignment_report_$timestamp"
    chunks.forEachIndexed { part0, photoRange ->
        val partIndex1 = part0 + 1
        val partFile = ExperimentReportHtml.partFile(reportDir, reportStem, partIndex1, nParts)
        partFile.writeText(
            buildHtmlHeader(
                timestamp, total, BuildConfig.VERSION_NAME, emptyList(),
                emptyList(), columnNames, alignColLabels, alignMetaHtml,
                partIndex1, nParts, reportStem,
            ),
        )
        val skeleton = buildString {
            for (i in photoRange) {
                val f = photos[i]
                val id = i + 1
                // Subset button keeps full-run row; do not renumber the subset from 1.
                val line = allPhotos.indexOfFirst { it.name == f.name } + 1
                append(ReportCollapser.htmlBegin(id))
                append(
                    "<tr data-photo='$line'><td colspan='${alignColLabels.size}'>" +
                        "<span class='stat pending'>… ${ReportCollapser.idTag(id)}</span></td></tr>\n",
                )
                append(ReportCollapser.htmlEnd(id))
            }
        }
        partFile.appendText(skeleton)
        partFile.appendText(footerHtml)
    }
    val collapser = ReportCollapser(
        htmlFileForId = { id ->
            val photoIndex0 = id - 1
            val partIndex1 = ExperimentReportHtml.partIndex1ForPhoto(photoIndex0, rowsPerFile)
            ExperimentReportHtml.partFile(reportDir, reportStem, partIndex1, nParts)
        },
        cellsDir = cellsDir,
        cursorFile = cursorFile,
        nCells = nCells,
        cellOrder = cellOrder,
        onLog = onLog,
    )
    var firstJsonResult = true
    val recSessions = mutableMapOf<String, ExperimentModelRegistry.SideloadedRecSession>()

    coroutineScope {
    val collapseJob = collapser.start(this)
    try {
    photos.forEachIndexed { index, file ->
        // Subset button keeps full-run row; do not renumber the subset from 1.
        val originalLineNumber = allPhotos.indexOfFirst { it.name == file.name } + 1
        // Phase 116 Emergency Fix: Initialize photoResult early with "No Match" state
        // to prevent serializePhotoResultToJson crashes on failed identification.
        var photoResult: ProcessedPhotoResult? = ProcessedPhotoResult(file.name, emptyMap(), emptyMap(), emptyMap())
        var finalWinnerName = S("No match")

        try {
            onLog(S("Processing %1\$s/%2\$s: %3\$s (#%4\$s)", index + 1, total, file.name, originalLineNumber))
            val (imgW, imgH) = ImageIngestionProvider.probeDimensions(context, file.absolutePath)

            // Sequential A/B Ingestion
            NativePaddleEngine.bufferSetA.resize(imgW, imgH)
            // Buffer hygiene comment (per plan phase 10): per-photo resize ensures shared bufferSetB is in full photo size (imgW/imgH) matching ICRS conversions used later for diagnostic crops. Pump pixel mutations of shared A/B must not break ICRS assumptions.
            NativePaddleEngine.bufferSetB.resize(imgW, imgH)

            logAlignSliceDiag("ingest", NativePaddleEngine.bufferSetA, S("A.p"), NativePaddleEngine.bufferSetA.p)
            val meta = ImageIngestionProvider.ingestFromFile(context, file.absolutePath, NativePaddleEngine.bufferSetA.p)

            // Manual Distribution (A to B)
            logAlignBufDiag("post_ingest", S("A.p"), NativePaddleEngine.bufferSetA.p.mat, S("B.p"), NativePaddleEngine.bufferSetB.p.mat)
            NativePaddleEngine.bufferSetA.p.mat.copyTo(NativePaddleEngine.bufferSetB.p.mat)
            logAlignBufDiag("post_ingest_uv", S("A.p.uv"), NativePaddleEngine.bufferSetA.p.uvMat, S("B.p.uv"), NativePaddleEngine.bufferSetB.p.uvMat)
            NativePaddleEngine.bufferSetA.p.uvMat.copyTo(NativePaddleEngine.bufferSetB.p.uvMat)

            logAlignSliceDiag("takeSnapshot_orig", NativePaddleEngine.bufferSetA, S("A.p"), NativePaddleEngine.bufferSetA.p)
            val (originalBase64, tSnapOrig) = OcrUtils.takeSnapshot(
                source = NativePaddleEngine.bufferSetA.p,
                sourceRect = null,
                targetW = 225,
                targetH = 0, // Aspect-aware
                annotations = emptyList(),
                scratchArgb = null,
                scratchYuv = NativePaddleEngine.bufferSetA
            )

            try {
                // Step 2 (Deskew): Calculate tilt independently for Set A/E
                logAlignSliceDiag("deskew", NativePaddleEngine.bufferSetA, S("A.p"), NativePaddleEngine.bufferSetA.p)
                // Deskew angle on a 256 long-edge letterbox (same as pump experiment).
                val deskewResA = OdometerOcrUtils.calculateAverageTextAngle(
                    NativePaddleEngine.bufferSetA.p,
                    longEdgeTarget = 256,
                )
                
                val tDeskew = deskewResA.paddleTimeMs + deskewResA.paddleOptimizedTimeMs

                // Phase 116: Independent High-Quality Rotation (Cubic)
                suspend fun rotate(set: BufferSet, angle: Float): Long = withContext(Dispatchers.IO) {
                    val tRot0 = System.currentTimeMillis()
                    val src = set.p.mat
                    val dst = set.s.mat

                    val matrixLocal = android.graphics.Matrix()
                    matrixLocal.postRotate(-angle, src.cols() / 2f, src.rows() / 2f)
                    val values = FloatArray(9)
                    matrixLocal.getValues(values)

                    val rotMat = org.opencv.core.Mat(2, 3, org.opencv.core.CvType.CV_64F)
                    rotMat.put(0, 0, values[0].toDouble(), values[1].toDouble(), values[2].toDouble())
                    rotMat.put(1, 0, values[3].toDouble(), values[4].toDouble(), values[5].toDouble())

                    // Rotate Luma (Y)
                    org.opencv.imgproc.Imgproc.warpAffine(src, dst, rotMat, src.size(), org.opencv.imgproc.Imgproc.INTER_LINEAR, org.opencv.core.Core.BORDER_CONSTANT, org.opencv.core.Scalar(0.0))

                    // Rotate Chroma (UV)
                    val srcUv = set.p.uvMat
                    val dstUv = set.s.uvMat
                    val uvScaleMat = rotMat.clone()
                    // Shift translation for half-res UV plane
                    uvScaleMat.put(0, 2, rotMat.get(0, 2)[0] / 2.0)
                    uvScaleMat.put(1, 2, rotMat.get(1, 2)[0] / 2.0)
                    org.opencv.imgproc.Imgproc.warpAffine(srcUv, dstUv, uvScaleMat, srcUv.size(), org.opencv.imgproc.Imgproc.INTER_LINEAR, org.opencv.core.Core.BORDER_CONSTANT, org.opencv.core.Scalar(128.0, 128.0))

                    set.flip()
                    rotMat.release(); uvScaleMat.release()
                    System.currentTimeMillis() - tRot0
                }


                val pathways = mutableMapOf<String, PhotoPathwayResult>()
                val vehiclePathways = mutableMapOf<Int, MutableMap<String, SingleVehiclePathwayResult>>()
                val primaryVetoResultsMap = mutableMapOf<String, Map<Int, VetoResult>>()
                val columnWinnerId = mutableMapOf<String, Int?>()
                var tSnapAlign = 0L

                // Each column keeps its own veto. Raw warps the crop only. Seed columns read the padded seed. Deskew rotates, then anchorAlign.
                for (column in columns) {
                    val session = column.recModelSpec?.let { spec ->
                        recSessions.getOrPut(spec.id) { ExperimentModelRegistry.SideloadedRecSession(spec) }
                    }
                    val ran = try {
                        runAlignColumn(
                            column, context, deskewResA, imgW, imgH, cachedRefs, vehicleBufferSets,
                            experimentDetSet512x128, experimentRecSet320x48, paddleEngine,
                            rotateBuffer = { set, angle -> rotate(set, angle) },
                            recSession = session,
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val line = e.toString().let { text ->
                            val nl = text.indexOf('\n')
                            if (nl < 0) text else text.substring(0, nl)
                        }
                        val nanTrace = session?.takeNanTrace().orEmpty()
                        val debug = if (nanTrace.isEmpty()) line else "$line\n$nanTrace"
                        Log.e(TAG, "column ${column.key} failed for ${file.name}: $line")
                        AlignColumnRun(
                            pathway = PhotoPathwayResult(
                                winnerName = "",
                                tDeskewTotal = 0L,
                                tDiscoveryTotal = 0L,
                                deskewedBase64 = "",
                                discoveryResult = OcrResult(debugText = debug),
                                discoveryLandmarks = emptyList(),
                            ),
                            winnerId = null,
                            veto = emptyMap(),
                            vehiclePathway = null,
                            snapMs = 0L,
                        )
                    }
                    pathways[column.key] = ran.pathway
                    primaryVetoResultsMap[column.key] = ran.veto
                    columnWinnerId[column.key] = ran.winnerId
                    tSnapAlign += ran.snapMs
                    val colWinner = cachedRefs.find { it.vehicle.id == ran.winnerId }
                    if (colWinner != null && ran.vehiclePathway != null) {
                        val map = vehiclePathways.getOrPut(colWinner.vehicle.id) { mutableMapOf() }
                        map[column.key] = ran.vehiclePathway
                    }
                }

                val deskewWinnerId = columnWinnerId["paddle_deskew"]
                val winnerRef = cachedRefs.find { it.vehicle.id == deskewWinnerId }
                if (winnerRef != null) {
                    finalWinnerName = winnerRef.vehicle.name
                }

                val deskewVeto = primaryVetoResultsMap["paddle_deskew"] ?: emptyMap()
                val winnerIds = columnWinnerId.values.filterNotNull().toSet()
                val vehicleResultsMap = mutableMapOf<Int, SingleVehicleResult>()
                cachedRefs.forEach { ref ->
                    val isWinner = ref.vehicle.id in winnerIds
                    val pathMap = vehiclePathways[ref.vehicle.id] ?: emptyMap()
                    val veto = deskewVeto[ref.vehicle.id]
                    vehicleResultsMap[ref.vehicle.id] = SingleVehicleResult(
                        ref.vehicle.name,
                        if (isWinner) "" else (veto?.reasonWord ?: S("Vetoed")),
                        0L, 0L,
                        pathMap,
                        veto?.queryWords ?: emptyList(),
                        veto?.myManifest?.toList() ?: emptyList(),
                        veto?.vetoPool?.toList() ?: emptyList(),
                        isWinner,
                    )
                }

                photoResult = ProcessedPhotoResult(file.name, pathways, vehicleResultsMap, deskewVeto)

                val rowHtml = buildHtmlRowDynamic(
                    originalLineNumber, file.name, imgW, imgH, meta.isDegraded, originalBase64,
                    photoResult!!, vehicleResultsMap, cachedRefs,
                    deskewResA, columns, tDeskew, meta.diagnostic,
                )

                ReportCollapser.publishCell(cellsDir, index + 1, rowHtml, "{}")

                val photoJson = serializePhotoResultToJson(
                    originalLineNumber, imgW, imgH, imgW, imgH, meta.isDegraded,
                    meta.diagnostic, photoResult!!, vehicles, deskewResA, tSnapOrig, tSnapAlign
                )
                
                val prefix = if (firstJsonResult) "" else ",\n"
                jsonCharBuffer.setLength(0)
                appendJsonObject(jsonCharBuffer, photoJson, 2, 0)
                jsonFile.appendText(prefix + jsonCharBuffer.toString())
                firstJsonResult = false

                val resultSummary = PhotoResultSummary(file.name, finalWinnerName, 1.0f)
                onProgress(resultSummary, (index + 1).toFloat() / total)

                delay(150)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.e(TAG, "Processing failed for row $index (${file.name}):\n" + Log.getStackTraceString(e))
                val errorJson = JSONObject().apply {
                    put("line_number", originalLineNumber)
                    put("file", file.name)
                    put("error", e.toString())
                    put("stacktrace", Log.getStackTraceString(e))
                }
                val prefix = if (firstJsonResult) "" else ",\n"
                jsonCharBuffer.setLength(0)
                appendJsonObject(jsonCharBuffer, errorJson, 2, 0)
                jsonFile.appendText(prefix + jsonCharBuffer.toString())
                firstJsonResult = false
            } finally {
                // BufferSets are cleaned up globally or at end of session
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.e(TAG, "FATAL: Experiment failed for row $index (${file.name}):\n" + Log.getStackTraceString(e))
        }
    }
    } finally {
        for (s in recSessions.values) {
            try { s.close() } catch (_: Throwable) {}
        }
        recSessions.clear()
        MultiScaleDetRunner.releaseModelDetLandmarks2048()
        collapser.requestFinal("alignment final collapse")
        try {
            collapseJob.join()
        } catch (_: CancellationException) {
        }
        collapser.drainAll()
    }
    }
    jsonFile.appendText("\n  ]\n}")

    logHeapState(context, "runExperiment:end")

    vehicleBufferSets.values.forEach { it.release() }
    vehicleBufferSets.clear()
    Log.i(TAG, "runAlignmentExperiment:end json=${jsonFile.absolutePath} total=$total")
    jsonFile
    } finally {
        NativePaddleEngine.loadProductionModels(context)
    }
}

private fun serializePhotoResultToJson(
    lineNumber: Int, probedW: Int, probedH: Int, decodedW: Int, decodedH: Int, isDegraded: Boolean,
    nativeProbe: String, photoResult: ProcessedPhotoResult, vehicles: List<Vehicle>,
    deskewResA: DeskewResult? = null,
    tSnapOrig: Long = 0, tSnapAlign: Long = 0
): JSONObject {
    val root = JSONObject()
    root.apply {
        put("line_number", lineNumber)
        put("file", photoResult.fileName)
        put("probedWidth", probedW)
        put("probedHeight", probedH)
        put("imageWidth", decodedW)
        put("imageHeight", decodedH)
        put("isDegraded", isDegraded)
        put("nativeProbe", nativeProbe)
        put("t_thumb_orig_ms", tSnapOrig)
        put("t_snap_align_ms", tSnapAlign)
        put("paddle_optimized_angle", deskewResA?.paddleOptimizedAngle?.toDouble() ?: 0.0)
        put("paddle_optimized_time_ms", deskewResA?.paddleOptimizedTimeMs ?: 0L)

        // Pathway Serialization (Phase 116)
        val pathwaysJson = JSONObject()
        photoResult.pathways.forEach { (pathKey, pathRes) ->
            pathwaysJson.put(pathKey, serializePathwayToJson(pathRes))
        }
        put("pathways", pathwaysJson)

        // Top-level Metrics (outer convenience; nested pathways are authoritative per set)
        put(
            "winner",
            listOf("paddle_deskew", "paddle_raw_seed").firstNotNullOfOrNull { key ->
                photoResult.pathways[key]?.winnerName?.takeIf { it != S("No match") }
            } ?: S("No match"),
        )


        // Deskew Data (Source from Path A)
        val deskewObj = JSONObject()
        deskewObj.putSafe("angle_a", (deskewResA?.angle ?: 0f).toDouble())
        deskewObj.putSafe("paddle_cpp_angle", (deskewResA?.paddleCppAngle ?: 0f).toDouble())

        val paddleKtAngle = deskewResA?.engines?.get(S("Paddle V3"))?.angle ?: 0f
        deskewObj.putSafe("paddle_kt_angle", paddleKtAngle.toDouble())

        // Add A/B Parity Checksums and timing metrics
        deskewResA?.engines?.get(S("Paddle V3"))?.metadata?.forEach { (k, v) ->
            deskewObj.put(k, v)
        }
        deskewResA?.engines?.get(S("ML Kit"))?.metadata?.forEach { (k, v) ->
            deskewObj.put(k, v)
        }
        deskewResA?.metadata?.forEach { (k, v) ->
            deskewObj.put(k, v)
        }
        // Also put ML Kit times explicitly
        val mlTimes = deskewResA?.engines?.get(S("ML Kit"))?.timesMs
        if (mlTimes != null && mlTimes.size >= 2) {
            deskewObj.put("t_ml_prep_ms", mlTimes[0])
            deskewObj.put("t_ml_detect_ms", mlTimes[1])
        }
        put("deskew", deskewObj)

        val safeW = decodedW
        val safeH = decodedH
        val safeS = minOf(safeW, safeH).toDouble()

        val mlArray = JSONArray()
        deskewResA?.mlBlocks?.forEach { block ->
            mlArray.put(JSONObject().apply {
                put("text", block.text)
                val icrs = IcrsMath.pixelToIcrs(block.boundingBox.centerX().toFloat(), block.boundingBox.centerY().toFloat(), safeW, safeH)
                putSafe("cx", icrs.x.toDouble(), "")
                putSafe("cy", icrs.y.toDouble(), "")
                putSafe("w", block.boundingBox.width().toDouble() / safeS, "")
                putSafe("h", block.boundingBox.height().toDouble() / safeS, "")
                putSafe("angle", block.angle.toDouble(), "")
                putSafe("confidence", block.confidence.toDouble(), "")
                put("is_icrs", true)
            })
        }
        put("deskew_data_mlkit", mlArray)

        val pdArray = JSONArray()
        deskewResA?.paddleBlocks?.forEach { block ->
            pdArray.put(JSONObject().apply {
                put("text", block.text)
                val icrs = IcrsMath.pixelToIcrs(block.boundingBox.centerX().toFloat(), block.boundingBox.centerY().toFloat(), safeW, safeH)
                putSafe("cx", icrs.x.toDouble(), "")
                putSafe("cy", icrs.y.toDouble(), "")
                putSafe("w", block.boundingBox.width().toDouble() / safeS, "")
                putSafe("h", block.boundingBox.height().toDouble() / safeS, "")
                putSafe("angle", block.angle.toDouble(), "")
                putSafe("confidence", block.confidence.toDouble(), "")
                put("is_icrs", true)
            })
        }
        put("deskew_data_paddle", pdArray)

        val pdCppArray = JSONArray()
        deskewResA?.paddleCppBlocks?.forEach { block ->
            pdCppArray.put(JSONObject().apply {
                put("text", block.text)
                val icrs = IcrsMath.pixelToIcrs(block.boundingBox.centerX().toFloat(), block.boundingBox.centerY().toFloat(), safeW, safeH)
                putSafe("cx", icrs.x.toDouble(), "")
                putSafe("cy", icrs.y.toDouble(), "")
                putSafe("w", block.boundingBox.width().toDouble() / safeS, "")
                putSafe("h", block.boundingBox.height().toDouble() / safeS, "")
                putSafe("angle", block.angle.toDouble(), "")
                putSafe("confidence", block.confidence.toDouble(), "")
                put("is_icrs", true)
            })
        }
        put("deskew_data_paddle_cpp", pdCppArray)


        val landmarksArray = JSONArray()
        photoResult.pathways["paddle_deskew"]?.discoveryResult?.textBlocks?.forEach { block ->
            val cleanedText = OdometerOcrUtils.cleanLandmarkString(block.text)
            if (cleanedText.isNotEmpty()) {
                landmarksArray.put(JSONObject().apply {
                    put("text", cleanedText)
                    val icrs = IcrsMath.pixelToIcrs(block.boundingBox.centerX().toFloat(), block.boundingBox.centerY().toFloat(), safeW, safeH)
                    putSafe("cx", icrs.x.toDouble(), "")
                    putSafe("cy", icrs.y.toDouble(), "")
                    putSafe("w", block.boundingBox.width().toDouble() / safeS, "")
                    putSafe("h", block.boundingBox.height().toDouble() / safeS, "")
                    putSafe("angle", block.angle.toDouble(), "")
                    put("instance", block.instanceId)
                    put("is_icrs", true)
                })
            }
        }
        put("discovery_landmarks", JSONObject().apply { put(S("ML Kit"), landmarksArray) })

        val vehicleResults = JSONArray()
        photoResult.vehicleResultsMap.values.forEach { vRes ->
            vehicleResults.put(JSONObject().apply {
                put("vehicle", vRes.vehicleName)
                put("is_winner", vRes.isWinner)
                put("veto_reason", vRes.vetoReason)

                val pathsObj = JSONObject()
                if (vRes.isWinner) {
                    vRes.pathResults.forEach { (pathKey, pathRes) ->
                        pathsObj.put(pathKey, serializeVehiclePathwayToJson(pathRes))
                    }
                }
                put("path_results", pathsObj)
            })
        }; put("vehicles", vehicleResults)
    }
    return root
}

private fun appendJsonValue(sb: StringBuilder, value: Any?, indent: Int, indentLevel: Int) {
    if (sb.length > 64 * 1024 * 1024) {
        throw IllegalStateException(S("JSON serialization exceeded the 64MB safety ceiling"))
    }
    when (value) {
        null -> sb.append("null")
        JSONObject.NULL -> sb.append("null")
        is JSONObject -> appendJsonObject(sb, value, indent, indentLevel)
        is JSONArray -> appendJsonArray(sb, value, indent, indentLevel)
        is String -> {
            sb.append('"')
            escapeJsonString(sb, value)
            sb.append('"')
        }
        is Boolean -> sb.append(value.toString())
        is Number -> sb.append(value.toString())
        else -> {
            sb.append('"')
            escapeJsonString(sb, value.toString())
            sb.append('"')
        }
    }
}

private fun appendJsonObject(sb: StringBuilder, json: JSONObject, indent: Int, indentLevel: Int) {
    sb.append("{\n")
    val keys = json.keys()
    val nextLevel = indentLevel + 1
    val indentStr = " ".repeat(nextLevel * indent)
    var first = true
    while (keys.hasNext()) {
        if (!first) {
            sb.append(",\n")
        }
        first = false
        val key = keys.next()
        val value = json.get(key)
        sb.append(indentStr).append('"').append(key).append("\": ")
        appendJsonValue(sb, value, indent, nextLevel)
    }
    sb.append("\n").append(" ".repeat(indentLevel * indent)).append("}")
}

private fun appendJsonArray(sb: StringBuilder, array: JSONArray, indent: Int, indentLevel: Int) {
    sb.append("[\n")
    val nextLevel = indentLevel + 1
    val indentStr = " ".repeat(nextLevel * indent)
    for (i in 0 until array.length()) {
        if (i > 0) {
            sb.append(",\n")
        }
        sb.append(indentStr)
        appendJsonValue(sb, array.get(i), indent, nextLevel)
    }
    sb.append("\n").append(" ".repeat(indentLevel * indent)).append("]")
}

private fun escapeJsonString(sb: StringBuilder, str: String) {
    for (i in 0 until str.length) {
        val ch = str[i]
        when (ch) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '/' -> sb.append("\\/")
            '\b' -> sb.append("\\b")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            else -> {
                if (ch.code < 32 || ch.code > 126) {
                    sb.append(String.format("\\u%04x", ch.code))
                } else {
                    sb.append(ch)
                }
            }
        }
    }
}

private fun serializePathwayToJson(res: PhotoPathwayResult): JSONObject {
    val root = JSONObject()
    root.apply {
        put("winner", res.winnerName)

        put("t_deskew_ms", res.tDeskewTotal)
        put("t_discovery_ms", res.tDiscoveryTotal)
        put("t_detect_ms", res.tDiscoveryTotal)
        put("t_rotate_or_warp_ms", res.tDeskewTotal)
        put("t_odo_read_ms", res.tOdoReadMs)
        put("t_total_ms", res.tDiscoveryTotal + res.tDeskewTotal + res.tOdoReadMs)
        if (res.similarity.isNotEmpty()) {
            val sim = JSONObject()
            res.similarity.forEach { (k, v) -> sim.put(k, v) }
            put("similarity", sim)
        }
        put("discovery_debug", res.discoveryResult.debugText)

        val harnessTimings = JSONObject()
        res.harnessResults.forEach { (engine, hRes) ->
            val hObj = JSONObject()
            hObj.put("total_ms", hRes.totalTimeMs)
            hObj.put("snapshot_ms", hRes.tSnapshotMs)
            hObj.put("odometer", hRes.odometerValue)
            hObj.put("stages", JSONObject(hRes.jsonSection.toString()))
            val extraObj = JSONObject()
            hRes.extraImages.forEach { (ek, ev) -> extraObj.put(ek, ev) }
            hObj.put("extraImages", extraObj)
            harnessTimings.put(engine, hObj)
        }
        put("harness", harnessTimings)
    }
    return root
}

private fun serializeVehiclePathwayToJson(res: SingleVehiclePathwayResult): JSONObject {
    val root = JSONObject()
    root.apply {
        res.alignmentTrace?.let { trace ->
            val tObj = JSONObject()
            tObj.put("success", trace.success)
            tObj.put("time_ms", trace.timeMs)
            val meta = JSONObject()
            trace.metadata.forEach { (k, v) -> meta.put(k, v) }
            tObj.put("metadata", meta)
            put("alignment", tObj)
        }

        val refinementJson = JSONObject()
        res.refinementTraces.forEach { (strat, trace) ->
            val sObj = JSONObject()
            sObj.put("time_ms", trace.timeMs)
            val stepsArray = JSONArray()
            trace.steps.forEach { step ->
                val stepObj = JSONObject()
                stepObj.put("stage", step.stageName)
                stepObj.put("text", step.text)
                val meta = JSONObject()
                step.metadata.forEach { (k, v) ->
                    if (k != "best_plain_pre" && k != "best_plain_pre_rolling" && k != "best_annotated_pre" && k != "best_plain_post" && k != "best_annotated_post" &&
                        k != "trials_html" && k != "before_hist" && k != "after_hist") {
                        meta.put(k, v)
                    }
                }
                stepObj.put("metadata", meta)
                stepsArray.put(stepObj)
            }
            sObj.put("steps", stepsArray)
            refinementJson.put(strat, sObj)
        }
        put("refinement", refinementJson)
        val landArray = JSONArray()
        res.disambiguatedLandmarks.forEach { l ->
            val lObj = JSONObject()
            lObj.put("name", l.text)
            lObj.put("cx", l.boundingBox.centerX())
            lObj.put("cy", l.boundingBox.centerY())
            lObj.put("instance_id", l.instanceId)
            landArray.put(lObj)
        }
        put("disambiguated_landmarks", landArray)
    }
    return root
}

private fun matToPbmP4Base64(mat: org.opencv.core.Mat): String {
    val cols = mat.cols()
    val rows = mat.rows()
    val totalPixels = cols * rows
    val data = ByteArray(totalPixels)
    mat.get(0, 0, data)

    val packedSize = (totalPixels + 7) / 8
    val packed = ByteArray(packedSize)

    var byteIdx = 0
    var bitIdx = 0
    var currentByte = 0

    for (i in 0 until totalPixels) {
        val pixelVal = data[i].toInt() and 0xFF
        val bit = if (pixelVal <= 127) 1 else 0
        currentByte = (currentByte shl 1) or bit
        bitIdx++
        if (bitIdx == 8) {
            packed[byteIdx++] = currentByte.toByte()
            currentByte = 0
            bitIdx = 0
        }
    }
    if (bitIdx > 0) {
        currentByte = currentByte shl (8 - bitIdx)
        packed[byteIdx++] = currentByte.toByte()
    }

    val header = S("P4\n%1\$s %2\$s\n", cols, rows).toByteArray(Charsets.US_ASCII)
    val fullData = ByteArray(header.size + packed.size)
    System.arraycopy(header, 0, fullData, 0, header.size)
    System.arraycopy(packed, 0, fullData, header.size, packed.size)

    return android.util.Base64.encodeToString(fullData, android.util.Base64.NO_WRAP)
}

private fun logAlignBufDiag(label: String, srcLabel: String, srcMat: org.opencv.core.Mat, dstLabel: String, dstMat: org.opencv.core.Mat) {
    Log.d("ALIGN_BUF_DIAG", "DIAG_COPYTO_PRE [$label] from=$srcLabel empty=${srcMat.empty()} cols=${srcMat.cols()} rows=${srcMat.rows()}")
    Log.d("ALIGN_BUF_DIAG", "DIAG_COPYTO_PRE [$label] to=$dstLabel empty=${dstMat.empty()} cols=${dstMat.cols()} rows=${dstMat.rows()}")
}

private fun logAlignSliceDiag(label: String, set: BufferSet, sliceLabel: String, slice: BufferSet.Slice) {
    Log.d("ALIGN_BUF_DIAG", "DIAG_SLICE_PRE [$label] set=${set.width}x${set.height} $sliceLabel.mat empty=${slice.mat.empty()} cols=${slice.mat.cols()} rows=${slice.mat.rows()}")
    Log.d("ALIGN_BUF_DIAG", "DIAG_SLICE_PRE [$label] $sliceLabel.uvMat empty=${slice.uvMat.empty()} cols=${slice.uvMat.cols()} rows=${slice.uvMat.rows()}")
}

private fun serializeAnnotations(anns: List<SnapshotAnnotation>): String {
    val arr = org.json.JSONArray()
    anns.forEach { ann ->
        val obj = org.json.JSONObject()
        obj.put("x1", ann.x1)
        obj.put("y1", ann.y1)
        obj.put("x2", ann.x2)
        obj.put("y2", ann.y2)
        obj.put("shape", ann.shape.name)
        obj.put("color", ann.color.name)
        obj.put("strokeWidth", ann.strokeWidth)
        arr.put(obj)
    }
    return arr.toString()
}

/** True when [keptGray] replaced the odometer luma. False means the caller still scale-crops. */
private fun copyPrefilledGray(keptGray: org.opencv.core.Mat?, odo: BufferSet): Boolean {
    if (keptGray == null || keptGray.empty()) return false
    val dest = odo.p.mat
    if (keptGray.cols() != dest.cols() || keptGray.rows() != dest.rows()) return false
    keptGray.copyTo(dest)
    return true
}

internal suspend fun runBinTrialsPaddle(
    odoBuffer: BufferSet,
    masterBuffer: BufferSet,
    vehicleId: Int,
    experimentDetSet512x128: BufferSet,
    experimentRecSet320x48: BufferSet,
    paddleEngine: NativePaddleEngine,
    rawBins: FloatArray,
    useCharAware: Boolean,
    steps: List<OcrStepResult>,
    pipelineKey: String = "",
    preferredDigitLen: Int = OdometerTracking.DEFAULT_DIGIT_COUNT,
    allowLenPlusOne: Boolean = true,
    prefilledGray: org.opencv.core.Mat? = null,
    recSession: ExperimentModelRegistry.SideloadedRecSession? = null,
): Pair<String, Map<String, String>> {
    val midpoints = findValleyMidpoints(rawBins)
    val trialsHtml = StringBuilder("<div style='border:1px solid #ccc; padding:4px; margin-top:4px;'><b>Bin-Trials:</b><br>")
    val trialsMeta = mutableMapOf<String, String>()
    data class TrialData(
        val thresh: Double,
        val text: String,
        val sumProb: Float,
        val minProb: Float,
        val probsStr: String,
        val annotatedPreB64: String,
        val plainPreB64: String,
        val plainPreRollingB64: String,
        val annotatedPostB64: String,
        val plainPostB64: String,
        val histB64: String,
        val avgConf: Float,
        val metadata: Map<String, String>,
        val post1bppB64: String,
        val annotationsStr: String,
        val postCleaning1bppB64: String
    )
    val trialsList = mutableListOf<TrialData>()

    midpoints.forEachIndexed { vIdx, binIdx ->
        val threshold = binIdx * 4.0

        // Step 1: Pull fresh raw grayscale into odoBuffer.p. A prefilled raw warp skips the axis-aligned crop.
        // TEMP DIAGNOSTIC (2026-06-23) - remove after root cause fixed
        if (copyPrefilledGray(prefilledGray, odoBuffer)) {
            Log.i("HIST_DIAG", "trial start vehicle=$vehicleId odoPre=${odoBuffer.p.mat.cols()}x${odoBuffer.p.mat.rows()} prefilled")
        } else {
            Log.i("HIST_DIAG", "trial start vehicle=$vehicleId odoPre=${odoBuffer.p.mat.cols()}x${odoBuffer.p.mat.rows()} srcCrop=${masterBuffer.c[vehicleId].mat.cols()}x${masterBuffer.c[vehicleId].mat.rows()}")
            odoBuffer.p.clear()
            RecBufferFeed.scaleCropToFitBuffer(masterBuffer.c[vehicleId].mat, odoBuffer.p.mat)
            Log.d("ALIGN_ODO_POP", "masterCrop=${masterBuffer.c[vehicleId].mat.cols()}x${masterBuffer.c[vehicleId].mat.rows()} -> odoTarget=${odoBuffer.p.mat.cols()}x${odoBuffer.p.mat.rows()}")
        }
        Log.i("HIST_DIAG", "after resize+clear vehicle=$vehicleId odo=${odoBuffer.p.mat.cols()}x${odoBuffer.p.mat.rows()}")

        // Step 2: Binarize into .s, then flip so .p = binary, .s = original grayscale (scratchpad).
        odoBuffer.s.clear()
        org.opencv.imgproc.Imgproc.threshold(odoBuffer.p.mat, odoBuffer.s.mat, threshold, 255.0, org.opencv.imgproc.Imgproc.THRESH_BINARY)
        odoBuffer.flip()
        Log.i("HIST_DIAG", "after threshold+flip vehicle=$vehicleId p=${odoBuffer.p.mat.cols()}x${odoBuffer.p.mat.rows()}")
        NativeImageUtils.logMatHeader(odoBuffer.p.mat, "odo_p_after_flip_v$vehicleId")

        val dest = NativePaddleEngine.square608
        val S = dest.width
        val srcW = odoBuffer.p.mat.cols()
        val srcH = odoBuffer.p.mat.rows()
        val currentLong = maxOf(srcW, srcH)
        val packScale = if (currentLong <= S) 1.0f else S.toFloat() / currentLong
        val innerW = (srcW * packScale).toInt().coerceAtLeast(1)
        val innerH = (srcH * packScale).toInt().coerceAtLeast(1)
        NativeImageUtils.scalePackedU8(
            odoBuffer.p.mat, (dest.s as BufferSet.Instance).tensorBindRaw(), S, innerW, innerH,
        )
        val detRes = paddleEngine.detect(dest, S, S, copyHeatmap = false)
        var tFullB = if (detRes != null) {
            val invScaleX = srcW.toFloat() / innerW
            val invScaleY = srcH.toFloat() / innerH
            detRes.nativeBoxes.map { box ->
                val points = box.points
                val minX = Math.floor((minOf(minOf(points[0], points[2]), minOf(points[4], points[6])) - 8.0) * invScaleX.toDouble()).toInt()
                val minY = Math.floor((minOf(minOf(points[1], points[3]), minOf(points[5], points[7])) - 8.0) * invScaleY.toDouble()).toInt()
                val maxX = Math.ceil((maxOf(maxOf(points[0], points[2]), maxOf(points[4], points[6])) + 8.0) * invScaleX.toDouble()).toInt()
                val maxY = Math.ceil((maxOf(maxOf(points[1], points[3]), maxOf(points[5], points[7])) + 8.0) * invScaleY.toDouble()).toInt()
                val bounds = android.graphics.Rect(minX, minY, maxX, maxY)
                val scaledPoints = FloatArray(8)
                for (i in 0 until 8) {
                    scaledPoints[i] = points[i] * if (i % 2 == 0) invScaleX else invScaleY
                }
                val angle = 0f
                TextBlock("", bounds, angle, confidence = box.confidence)
            }
        } else emptyList<TextBlock>()

        var tRawB = tFullB.filter { b1 ->
            tFullB.none { b2 -> b1 !== b2 && b2.boundingBox.contains(b1.boundingBox.left + 5, b1.boundingBox.top + 5, b1.boundingBox.right - 5, b1.boundingBox.bottom - 5) }
        }

        val thresholdFactor = 128.0f

        val annsPre = mutableListOf<SnapshotAnnotation>()
        tRawB.forEach { b -> annsPre.add(SnapshotAnnotation(b.boundingBox.left, b.boundingBox.top, b.boundingBox.right, b.boundingBox.bottom, Shape.RECTANGLE, AnnYuv.RED, 2)) }
        trialsMeta["trial_${vIdx}_red_boxes"] = tRawB.joinToString(";") { b -> "${b.boundingBox.left},${b.boundingBox.top}-${b.boundingBox.right},${b.boundingBox.bottom}" }
        trialsMeta["trial_${vIdx}_initial_red_rects"] = tRawB.joinToString(";") { b -> "${b.boundingBox.left},${b.boundingBox.top},${b.boundingBox.right},${b.boundingBox.bottom}" }

        val (tPlainPreB64, _) = OcrUtils.takeSnapshot(odoBuffer.p.mat, null, 320, 48, emptyList(), null, NativePaddleEngine.bufferSetA)

        if (tRawB.isEmpty()) {
            val annStr = serializeAnnotations(annsPre)
            trialsList.add(TrialData(
                threshold, S("ERR: Peak detection failed (No bounding box detected)"), 0f, 0f, "",
                "", tPlainPreB64, "", "", "",
                S("Peak detection failed (No bounding box detected)."), 0f, emptyMap(),
                "", annStr, ""
            ))
            trialsMeta["trial_${vIdx}_annotations"] = annStr
            return@forEachIndexed
        }

        // Cache pre-cleaning histograms/plots (primitive types only)
        val cachedRawRedBoxHists = tRawB.map { b ->
            Log.i("HIST_DIAG", "rawHist vehicle=$vehicleId odo=${odoBuffer.p.mat.cols()}x${odoBuffer.p.mat.rows()} bb=${b.boundingBox} factor=$thresholdFactor fullMat=true")
            NativeImageUtils.logMatHeader(odoBuffer.p.mat, "pre_rawHist_full_v$vehicleId")
            val hRes = NativeImageUtils.calculateHistogramWithThresholdH(odoBuffer.p.mat, listOf(b.boundingBox), thresholdFactor)
            if (hRes != null) Log.i("HIST_DIAG", "hRes rawHist vSW=${hRes.second[0]} hSW=${hRes.second[1]}")
            val b64 = if (pipelineKey != "set_j" && hRes != null) generateDualHistogramB64(hRes.first.first, hRes.first.second) else null
            // Snapshot meta per red (long-lived hist arrays are reused across calls).
            val snap = if (hRes != null) Pair(hRes.first, hRes.second.copyOf()) else null
            Pair(snap, b64)
        }

        var rb = tRawB.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() } ?: tRawB.first()
        val rbIndex = tRawB.indexOf(rb)
        val rbCached = cachedRawRedBoxHists.getOrNull(rbIndex)
        val vSW_red = rbCached?.first?.second?.get(0)?.toFloat() ?: -1f
        val hSW_red = rbCached?.first?.second?.get(1)?.toFloat() ?: -1f

        // Stroke-width peaks feed char-aware clean + valley filter paths.
        // P-expand uses ContentExpand (no SW needed) — do not abort those trials on peak fail.
        if (!usesPExpand(pipelineKey) && (vSW_red <= 0f || hSW_red <= 0f)) {
            Log.i("HIST_DIAG", "ERR rawPeakFail vehicle=$vehicleId odo=${odoBuffer.p.mat.cols()}x${odoBuffer.p.mat.rows()} vSW_red=$vSW_red hSW_red=$hSW_red factor=$thresholdFactor bb=${rb.boundingBox}")
            val histsHtml = StringBuilder()
            tRawB.forEachIndexed { rIdx, b ->
                val cached = cachedRawRedBoxHists.getOrNull(rIdx)
                if (cached != null) {
                    val hResCached = cached.first
                    val b64Cached = cached.second
                    if (hResCached != null && b64Cached != null) {
                        val meta = hResCached.second
                        histsHtml.append("<br><small>Red Box #$rIdx [${b.boundingBox.left},${b.boundingBox.top} - ${b.boundingBox.right},${b.boundingBox.bottom}] (${b.boundingBox.width()}x${b.boundingBox.height()}) vSW=${meta[0]} hSW=${meta[1]} Pitch=0 (Peak detection failed):</small><br><img src='data:image/jpeg;base64,$b64Cached'>")
                    }
                }
            }
            histsHtml.append("<br>Raw peak detection failed (vSW_red=$vSW_red, hSW_red=$hSW_red).")

            val annStr = serializeAnnotations(annsPre)
            trialsList.add(TrialData(
                threshold, "ERR: Peak detection failed (vSW_red=$vSW_red, hSW_red=$hSW_red)", 0f, 0f, "",
                "", tPlainPreB64, "", "", "",
                histsHtml.toString(), 0f, emptyMap(),
                "", annStr, ""
            ))
            trialsMeta["trial_${vIdx}_annotations"] = annStr
            return@forEachIndexed
        }

        var vSW = vSW_red
        var hSW = hSW_red
        // Valley expand only: stroke-width component filter + re-detect.
        if (usesValleyExpand(pipelineKey)) {
            NativeImageUtils.filterComponents(odoBuffer.p.mat, vSW_red, hSW_red, 1)
            NativeImageUtils.filterComponents(odoBuffer.p.mat, vSW_red, hSW_red, 2)

            NativeImageUtils.scalePackedU8(
                odoBuffer.p.mat, (dest.s as BufferSet.Instance).tensorBindRaw(), S, innerW, innerH,
            )
            val detRes2 = paddleEngine.detect(dest, S, S, copyHeatmap = false)
            tFullB = if (detRes2 != null) {
                val invScaleX = srcW.toFloat() / innerW
                val invScaleY = srcH.toFloat() / innerH
                detRes2.nativeBoxes.map { box ->
                    val points = box.points
                    val minX = Math.floor((minOf(minOf(points[0], points[2]), minOf(points[4], points[6])) - 8.0) * invScaleX.toDouble()).toInt()
                    val minY = Math.floor((minOf(minOf(points[1], points[3]), minOf(points[5], points[7])) - 8.0) * invScaleY.toDouble()).toInt()
                    val maxX = Math.ceil((maxOf(maxOf(points[0], points[2]), maxOf(points[4], points[6])) + 8.0) * invScaleX.toDouble()).toInt()
                    val maxY = Math.ceil((maxOf(maxOf(points[1], points[3]), maxOf(points[5], points[7])) + 8.0) * invScaleY.toDouble()).toInt()
                    val bounds = android.graphics.Rect(minX, minY, maxX, maxY)
                    val scaledPoints = FloatArray(8)
                    for (i in 0 until 8) {
                        scaledPoints[i] = points[i] * if (i % 2 == 0) invScaleX else invScaleY
                    }
                    val angle = 0f
                    TextBlock("", bounds, angle, confidence = box.confidence)
                }
            } else emptyList<TextBlock>()

            rb = tFullB.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() } ?: rb
            Log.i("HIST_DIAG", "postFilter vehicle=$vehicleId odo=${odoBuffer.p.mat.cols()}x${odoBuffer.p.mat.rows()} bb=${rb.boundingBox} factor=$thresholdFactor fullMat=true")
            NativeImageUtils.logMatHeader(odoBuffer.p.mat, "pre_postFilter_full_v$vehicleId")
            var hRes = NativeImageUtils.calculateHistogramWithThresholdH(odoBuffer.p.mat, listOf(rb.boundingBox), thresholdFactor)
            if (hRes != null) Log.i("HIST_DIAG", "hRes postFilter vSW=${hRes.second[0]} hSW=${hRes.second[1]}")
            vSW = hRes?.second?.get(0)?.toFloat() ?: -1f
            hSW = hRes?.second?.get(1)?.toFloat() ?: -1f
        }

        if (usesValleyExpand(pipelineKey) && (vSW <= 0f || hSW <= 0f)) {
            Log.i("HIST_DIAG", "ERR cleanedPeakFail vehicle=$vehicleId odo=${odoBuffer.p.mat.cols()}x${odoBuffer.p.mat.rows()} vSW=$vSW hSW=$hSW factor=$thresholdFactor bb=${rb.boundingBox}")
            val histsHtml = StringBuilder()

            // 1. Raw Red Box Histograms
            tRawB.forEachIndexed { rIdx, b ->
                val cached = cachedRawRedBoxHists.getOrNull(rIdx)
                if (cached != null) {
                    val hResCached = cached.first
                    val b64Cached = cached.second
                    if (hResCached != null && b64Cached != null) {
                        val meta = hResCached.second
                        histsHtml.append("<br><small>Red Box #$rIdx [${b.boundingBox.left},${b.boundingBox.top} - ${b.boundingBox.right},${b.boundingBox.bottom}] (${b.boundingBox.width()}x${b.boundingBox.height()}) vSW=${meta[0]} hSW=${meta[1]} Pitch=0:</small><br><img src='data:image/jpeg;base64,$b64Cached'>")
                    }
                }
            }

            // 2. Cleaned Red Box Histogram
            Log.i("HIST_DIAG", "failHist vehicle=$vehicleId odo=${odoBuffer.p.mat.cols()}x${odoBuffer.p.mat.rows()} bb=${rb.boundingBox} factor=$thresholdFactor fullMat=true")
            NativeImageUtils.logMatHeader(odoBuffer.p.mat, "pre_failHist_full_v$vehicleId")
            val failRes = NativeImageUtils.calculateHistogramWithThresholdH(odoBuffer.p.mat, listOf(rb.boundingBox), thresholdFactor)
            if (failRes != null) Log.i("HIST_DIAG", "hRes failHist vSW=${failRes.second[0]} hSW=${failRes.second[1]}")
            if (failRes != null) {
                val b64 = generateDualHistogramB64(failRes.first.first, failRes.first.second); val meta = failRes.second
                histsHtml.append("<br><small>Cleaned Red Box [${rb.boundingBox.left},${rb.boundingBox.top} - ${rb.boundingBox.right},${rb.boundingBox.bottom}] (${rb.boundingBox.width()}x${rb.boundingBox.height()}) vSW=${meta[0]} hSW=${meta[1]} Pitch=0 (Peak detection failed):</small><br><img src='data:image/jpeg;base64,$b64'>")
            }

            histsHtml.append("<br>Cleaned peak detection failed (vSW_clean=$vSW, hSW_clean=$hSW).")

            val (tPlainPostB64, _) = OcrUtils.takeSnapshot(odoBuffer.p.mat, null, 320, 48, emptyList(), null, NativePaddleEngine.bufferSetA)
            val (tAnnotatedPostB64, _) = OcrUtils.takeSnapshot(odoBuffer.p.mat, null, 320, 48, annsPre, null, NativePaddleEngine.bufferSetA)
            val post1bpp = matToPbmP4Base64(odoBuffer.p.mat)
            val annStr = serializeAnnotations(annsPre)

            trialsList.add(TrialData(
                threshold, "ERR: Cleaned peak detection failed (vSW_clean=$vSW, hSW_clean=$hSW)", 0f, 0f, "",
                "", tPlainPreB64, "", tAnnotatedPostB64, tPlainPostB64,
                histsHtml.toString(), 0f, emptyMap(),
                post1bpp, annStr, ""
            ))
            // trialsMeta["trial_${vIdx}_post_1bpp"] = post1bpp
            trialsMeta["trial_${vIdx}_annotations"] = annStr
            return@forEachIndexed
        }

        val trialMetaMap = mutableMapOf(
            "charaware_pitch"         to "0",
            "charaware_v_stroke"      to vSW.toInt().toString(),
            "charaware_h_stroke"      to hSW.toInt().toString(),
            "charaware_v_stroke_raw"  to vSW_red.toInt().toString(),
            "charaware_h_stroke_raw"  to hSW_red.toInt().toString(),
            "charaware_matched_slots" to "",
            "charaware_failed_slots"  to "",
            "charaware_vlimit"        to String.format("%.1f", vSW * 0.75f),
            "charaware_hlimit"        to String.format("%.1f", hSW * 0.75f)
        )

        var tPlainPreRollingB64 = ""
        var postCleaningP4 = ""
        // After threshold+flip: .p is the live working plane (binary). Everything after that —
        // detect, expand, OCR — reads .p only. .s is scratch (do not treat as a second source).
        val valleyResults = when {
            usesCharAwareExpand(pipelineKey) -> {
                val preCleanedP4 = matToPbmP4Base64(odoBuffer.p.mat)
                // trialsMeta["trial_${vIdx}_pre_cleaned_1bpp"] = preCleanedP4

                NativeImageUtils.blackOutLargeAndSmallComponentsH(odoBuffer.p.mat, vSW, hSW, 0.20f * odoBuffer.p.mat.cols())
                postCleaningP4 = matToPbmP4Base64(odoBuffer.p.mat)
                // trialsMeta["trial_${vIdx}_post_cleaning_1bpp"] = postCleaningP4

                val connectCount = NativeImageUtils.connectSegmentsH(odoBuffer.p.mat, vSW, hSW)
                trialsMeta["trial_${vIdx}_connect_count"] = connectCount.toString()
                android.util.Log.i("NativeImage", "TRIAL $vIdx CONNECT COUNT: $connectCount")

                val preRollP4 = matToPbmP4Base64(odoBuffer.p.mat)
                // trialsMeta["trial_${vIdx}_pre_roll_1bpp"] = preRollP4

                val (snapB64, _) = OcrUtils.takeSnapshot(odoBuffer.p.mat, null, 320, 48, emptyList(), null, NativePaddleEngine.bufferSetA)
                tPlainPreRollingB64 = snapB64
                NativeImageUtils.blackOutRollingDigitsH(odoBuffer.p.mat, vSW, hSW)
                val compRects = NativeImageUtils.findAllComponentsH(odoBuffer.p.mat, vSW, hSW)
                compRects.map { Pair(it, trialMetaMap) }
            }
            usesPExpand(pipelineKey) -> {
                // Live data is odoBuffer.p after threshold+flip.
                // Expand = P INTERIOR_ENERGY + jump (pump Set-P).
                val expandOpts = ExpandOptions(
                    maxFrac = 1.0f,
                    enableJump = true,
                    jumpFrac = 0.40f,
                )
                trialsMeta["trial_${vIdx}_content_expand_mode"] = S("INTERIOR_ENERGY")
                trialsMeta["trial_${vIdx}_content_expand_jump"] = "true"
                trialsMeta["trial_${vIdx}_content_expand_jump_frac"] = "0.40"
                tRawB.map { seed ->
                    val exp = ContentExpandUtils.expand(
                        odoBuffer.p.mat,
                        seed.boundingBox,
                        ContentExpandUtils.Mode.INTERIOR_ENERGY,
                        expandOpts,
                    )
                    Pair(
                        exp,
                        trialMetaMap + mapOf(
                            "content_expand_mode" to S("INTERIOR_ENERGY"),
                            "content_expand_jump" to "true",
                            "content_expand_jump_frac" to "0.40",
                            "seed_rect" to "${seed.boundingBox.left},${seed.boundingBox.top},${seed.boundingBox.right},${seed.boundingBox.bottom}",
                            "orange_rect" to "${exp.left},${exp.top},${exp.right},${exp.bottom}",
                        ),
                    )
                }
            }
            else -> {
                // Valley expand (sets V / W and any non-char / non-P path).
                tRawB.map { seed ->
                    NativeImageUtils.expandByValleyDiagnostic(odoBuffer.p.mat, seed.boundingBox, 0.40f)
                }
            }
        }

        val tFrags = valleyResults.map { it.first }
        // Char-aware: component frags → one union orange.
        // P / valley: expanded reds → cluster (same post-expand step as Raw).
        val tCons = if (usesCharAwareExpand(pipelineKey)) {
            if (tFrags.isNotEmpty()) {
                var minL = Int.MAX_VALUE
                var minT = Int.MAX_VALUE
                var maxR = Int.MIN_VALUE
                var maxB = Int.MIN_VALUE
                for (rect in tFrags) {
                    if (rect.left < minL) minL = rect.left
                    if (rect.top < minT) minT = rect.top
                    if (rect.right > maxR) maxR = rect.right
                    if (rect.bottom > maxB) maxB = rect.bottom
                }
                val orangeL = minL.coerceIn(0, odoBuffer.p.mat.cols() - 1)
                val orangeT = minT.coerceIn(0, odoBuffer.p.mat.rows() - 1)
                val orangeR = maxR.coerceIn(orangeL + 1, odoBuffer.p.mat.cols())
                val orangeB = maxB.coerceIn(orangeT + 1, odoBuffer.p.mat.rows())
                listOf(android.graphics.Rect(orangeL, orangeT, orangeR, orangeB))
            } else {
                emptyList()
            }
        } else {
            OdometerOcrUtils.clusterRects(tFrags).sortedBy { it.left }
        }
        val tOdoB = StringBuilder(); val tProbsB = StringBuilder(); var tCf = 0f; var tCnt = 0

        valleyResults.forEachIndexed { vI, res ->
            res.second.forEach { (k, v) -> trialsMeta["trial_${vIdx}_frag_${vI}_$k"] = v }
        }

        // OCR from live .p (same plane as detect/expand).
        tCons.forEachIndexed { bIdx, tBox ->
            val sL = tBox.left.coerceIn(0, odoBuffer.p.mat.cols() - 1)
            val sT = tBox.top.coerceIn(0, odoBuffer.p.mat.rows() - 1)
            val sR = tBox.right.coerceIn(sL + 1, odoBuffer.p.mat.cols())
            val sB = tBox.bottom.coerceIn(sT + 1, odoBuffer.p.mat.rows())
            if (sR > sL && sB > sT) {
                val fed = feedOdoRoiToRecBuffer(
                    odoBuffer.p.mat,
                    sL, sT, sR, sB,
                    experimentRecSet320x48,
                    useSourceBorder = usesSourceBorderRec(pipelineKey),
                )
                trialsMeta["trial_${vIdx}_rec_scale_$bIdx"] = "%.4f".format(fed.contentScale)
                trialsMeta["trial_${vIdx}_rec_src_pad_px_$bIdx"] = fed.sourcePadPx.toString()
                trialsMeta["trial_${vIdx}_rec_feed"] =
                    if (usesSourceBorderRec(pipelineKey)) "source_border" else "black_pad_4px"
                // Exact rec slice fed to recognizeNumeric (not the unused 4096 canvas).
                val (recB64, _) = OcrUtils.takeSnapshot(
                    experimentRecSet320x48.c[fed.recCropId], null,
                    fed.targetW, fed.targetH,
                    emptyList(), null, experimentRecSet320x48,
                )
                if (recB64.isNotEmpty()) trialsMeta["trial_${vIdx}_ocr_rec_thumb_$bIdx"] = recB64
                val ocrR = if (recSession != null) {
                    recSession.recognizeNumeric(experimentRecSet320x48.c[fed.recCropId].mat, allowDecimal = false)
                } else {
                    paddleEngine.recognizeNumeric(experimentRecSet320x48.c[fed.recCropId])
                }
                experimentRecSet320x48.c[fed.recCropId].release()
                if (ocrR.debugText.isNotBlank()) {
                    tOdoB.append(ocrR.debugText).append(" ")
                    ocrR.metadata["ocr_probs"]?.let { tProbsB.append(it).append(" ") }
                }
                tCf += (ocrR.textBlocks.firstOrNull()?.confidence ?: 0f) * ocrR.debugText.length
                tCnt += ocrR.debugText.length
            }
        }
        val tText = tOdoB.toString().trim(); val tProbsStr = tProbsB.toString().trim(); val tAvg = if (tCnt > 0) tCf / tCnt else 0f
        val tProbs = mutableListOf<Float>(); val regex = Regex("\\((0\\.\\d+|1\\.0+)\\)"); regex.findAll(tProbsStr).forEach { tProbs.add(it.groupValues[1].toFloatOrNull() ?: 0f) }
        val minP = if (tProbs.isNotEmpty()) tProbs.minOrNull() ?: 0f else 0f

        val annsPost = mutableListOf<SnapshotAnnotation>()
        tRawB.forEach { b -> annsPost.add(SnapshotAnnotation(b.boundingBox.left, b.boundingBox.top, b.boundingBox.right, b.boundingBox.bottom, Shape.RECTANGLE, AnnYuv.RED, 2)) }
        // Blue = expand frags, orange = OCR cluster/union.
        tFrags.forEach { b -> annsPost.add(SnapshotAnnotation(b.left, b.top, b.right, b.bottom, Shape.RECTANGLE, AnnYuv.BLUE, 2)) }
        tCons.forEach { b -> annsPost.add(SnapshotAnnotation(b.left, b.top, b.right, b.bottom, Shape.RECTANGLE, AnnYuv.ORANGE, 2)) }

        val histsHtml = StringBuilder()
        if (useCharAware && valleyResults.isNotEmpty()) {
            valleyResults.forEach { res ->
                val mSlots = res.second["charaware_matched_slots"]
                if (!mSlots.isNullOrEmpty()) {
                    val pts = mSlots.split(",").mapNotNull { it.toIntOrNull() }
                    for (i in 0 until pts.size step 4) {
                        if (i + 3 < pts.size) annsPost.add(SnapshotAnnotation(pts[i], pts[i+1], pts[i+2], pts[i+3], Shape.RECTANGLE, AnnYuv.WHITE, 1))
                    }
                }
                val fSlots = res.second["charaware_failed_slots"]
                if (!fSlots.isNullOrEmpty()) {
                    val pts = fSlots.split(",").mapNotNull { it.toIntOrNull() }
                    for (i in 0 until pts.size step 4) {
                        if (i + 3 < pts.size) annsPost.add(SnapshotAnnotation(pts[i], pts[i+1], pts[i+2], pts[i+3], Shape.RECTANGLE, AnnYuv.BLUE, 1))
                    }
                }
            }

            valleyResults.firstOrNull()?.second?.let { meta ->
                val p = meta["charaware_pitch"] ?: "0"
                histsHtml.append("<br><b>Overall Pitch (from 1st Red Box, post-clean):</b> $p px")

                val vLimit = meta["charaware_vlimit"] ?: "?"
                val hLimit = meta["charaware_hlimit"] ?: "?"
                val vRaw = meta["charaware_v_stroke_raw"] ?: "?"
                val hRaw = meta["charaware_h_stroke_raw"] ?: "?"
                val vClean = meta["charaware_v_stroke"] ?: "?"
                val hClean = meta["charaware_h_stroke"] ?: "?"
                histsHtml.append("<br><small>Cleaned: narrow w&lt;${vLimit}, short h&lt;=${hLimit} | vSW raw=$vRaw → clean=$vClean | hSW raw=$hRaw → clean=$hClean</small>")
            }

            tRawB.forEachIndexed { rIdx, b ->
                val cached = cachedRawRedBoxHists.getOrNull(rIdx)
                if (cached != null) {
                    val hResCached = cached.first
                    val b64Cached = cached.second
                    if (hResCached != null && b64Cached != null) {
                        val meta = hResCached.second
                        val pitch = valleyResults.getOrNull(rIdx)?.second?.get("charaware_pitch") ?: "0"
                        histsHtml.append("<br><small>Red Box #$rIdx [${b.boundingBox.left},${b.boundingBox.top} - ${b.boundingBox.right},${b.boundingBox.bottom}] (${b.boundingBox.width()}x${b.boundingBox.height()}) vSW=${meta[0]} hSW=${meta[1]} Pitch=$pitch:</small><br><img src='data:image/jpeg;base64,$b64Cached'>")
                    }
                }
            }
        }

        val (tPlainPostB64, _) = OcrUtils.takeSnapshot(odoBuffer.p.mat, null, 320, 48, emptyList(), null, NativePaddleEngine.bufferSetA)
        val (tAnnotatedPostB64, _) = OcrUtils.takeSnapshot(odoBuffer.p.mat, null, 320, 48, annsPost, null, NativePaddleEngine.bufferSetA)
        val post1bpp = matToPbmP4Base64(odoBuffer.p.mat)
        val annStr = serializeAnnotations(annsPost)

        trialsList.add(TrialData(
            threshold, tText, tProbs.sum(), minP, tProbsStr,
            "", tPlainPreB64, tPlainPreRollingB64, tAnnotatedPostB64, tPlainPostB64,
            histsHtml.toString(), tAvg, trialMetaMap,
            post1bpp, annStr, postCleaningP4
        ))
        // trialsMeta["trial_${vIdx}_post_1bpp"] = post1bpp
        trialsMeta["trial_${vIdx}_annotations"] = annStr
    }

    // --- Bin-trial selection ---
    // J/K (legacy): minProb>=0.40 then max sumProb (length-biased; kept for A/B).
    // L/M: no min gate; build tail-strip hyps; prefer Vehicle.odometerDigitCount then +1
    //    (extension when rollover-pending); max mean digit prob. M also uses v4 mobile det.
    data class BinHyp(
        val trial: TrialData,
        val text: String,
        val probs: List<Float>,
        val label: String,
    )
    fun formatProbs(text: String, probs: List<Float>): String =
        text.mapIndexed { i, ch ->
            val p = probs.getOrNull(i) ?: 0f
            "%s(%.3f)".format(ch, p)
        }.joinToString(" ")

    val winnerTrial: TrialData?
    val winnerText: String
    val winnerProbsStr: String
    val selectionLogic: String

    if (usesLenMeanBinSelection(pipelineKey)) {
        val hyps = mutableListOf<BinHyp>()
        for (t in trialsList) {
            if (t.text.startsWith(S("ERR"))) continue
            val tokens = parseOcrDigitProbs(t.probsStr)
            if (tokens.isEmpty()) {
                val d = t.text.filter { it.isDigit() }
                if (d.isNotEmpty()) {
                    hyps.add(BinHyp(t, d, List(d.length) { 0.5f }, "noprob"))
                }
                continue
            }
            // Keep pruned (!) digits so weak trailing digits remain scoreable.
            val fullText = tokens.joinToString("") { it.first.toString() }
            val fullProbs = tokens.map { it.second }
            hyps.add(BinHyp(t, fullText, fullProbs, "full"))
            val maxStrip = minOf(3, fullText.length - 1)
            for (k in 1..maxStrip) {
                hyps.add(
                    BinHyp(
                        t,
                        fullText.dropLast(k),
                        fullProbs.dropLast(k),
                        "strip$k",
                    ),
                )
            }
        }
        val digitHyps = hyps.filter { h -> h.text.isNotEmpty() && h.text.all { it.isDigit() } }
        val pref = OdometerTracking.preferredLength(preferredDigitLen)
        val atPref = digitHyps.filter { it.text.length == pref }
        val atPrefPlus = if (allowLenPlusOne) {
            digitHyps.filter { it.text.length == pref + 1 }
        } else {
            emptyList()
        }
        val bandRange = OdometerTracking.allowedLengths(pref, allowLenPlusOne)
        val band = digitHyps.filter { it.text.length in bandRange }
        val pool = when {
            atPref.isNotEmpty() -> atPref
            atPrefPlus.isNotEmpty() -> atPrefPlus
            band.isNotEmpty() -> band
            else -> digitHyps
        }
        val best = pool.maxByOrNull { meanProb(it.probs) }
        if (best != null) {
            winnerTrial = best.trial
            winnerText = best.text
            winnerProbsStr = formatProbs(best.text, best.probs)
            selectionLogic = when {
                atPref.isNotEmpty() -> "PreferLen$pref->Mean(+tailStrip)"
                atPrefPlus.isNotEmpty() -> "PreferLen${pref + 1}->Mean(+tailStrip)"
                band.isNotEmpty() -> "Band${bandRange.first}-${bandRange.last}->Mean(+tailStrip)"
                else -> "AnyLen->Mean(+tailStrip)"
            }
            trialsMeta["selection_hyp_label"] = best.label
            trialsMeta["selection_hyp_len"] = best.text.length.toString()
            trialsMeta["selection_mean"] = "%.4f".format(meanProb(best.probs))
        } else {
            winnerTrial = trialsList.maxByOrNull { it.avgConf }
            winnerText = winnerTrial?.text ?: ""
            winnerProbsStr = winnerTrial?.probsStr ?: ""
            selectionLogic = S("Fallback(AvgConf)")
        }
    } else {
        val highQual = trialsList.filter { it.minProb >= 0.40f }
        winnerTrial = if (highQual.isNotEmpty()) highQual.maxByOrNull { it.sumProb } else trialsList.maxByOrNull { it.sumProb }
        winnerText = winnerTrial?.text ?: ""
        winnerProbsStr = winnerTrial?.probsStr ?: ""
        selectionLogic = if (winnerTrial != null && winnerTrial.minProb >= 0.40f) {
            "Filter(Min>=0.40)->Sum"
        } else {
            S("Fallback(Sum)")
        }
    }

    // Set winning binarization state (threshold from selected trial)
    if (winnerTrial != null) {
        if (!copyPrefilledGray(prefilledGray, odoBuffer)) {
            odoBuffer.p.clear()
            RecBufferFeed.scaleCropToFitBuffer(masterBuffer.c[vehicleId].mat, odoBuffer.p.mat)
        }

        odoBuffer.s.clear()
        org.opencv.imgproc.Imgproc.threshold(odoBuffer.p.mat, odoBuffer.s.mat, winnerTrial.thresh, 255.0, org.opencv.imgproc.Imgproc.THRESH_BINARY)
        odoBuffer.flip()
    }

    trialsList.forEachIndexed { idx, t ->
        val isWinner = (t === winnerTrial)
        val border = if (isWinner) S("2px solid #00ff00") else S("1px dashed #eee")
        val status = when {
            isWinner -> "<b>[SELECTED]</b> "
            usesLenMeanBinSelection(pipelineKey) -> S("[not selected] ")
            t.minProb < 0.40f -> "<span style=\"color:red\">[REJECTED: Min Prob < 0.40]</span> "
            else -> S("[REJECTED: Sum defeated]")
        }
        val shownText = if (isWinner && winnerText.isNotEmpty()) winnerText else t.text

        trialsHtml.append("<div style=\"margin-bottom:8px; border-bottom:$border; padding:2px;\">$status T=${t.thresh.toInt()}: <b>$shownText</b> (Conf: ${"%.2f".format(t.avgConf)})<br><small>${t.probsStr}</small><br>${t.histB64}</div>")

        trialsMeta["trial_$idx"] = "${t.thresh}|${t.text}|${t.avgConf}"
        if (t.probsStr.isNotEmpty()) trialsMeta["trial_${idx}_probs"] = t.probsStr
    }

    val winnerMeta = if (winnerTrial != null) {
        mutableMapOf(
            "best_threshold" to winnerTrial.thresh.toString(),
            "best_text" to winnerText,
            // "best_thumb" to winnerTrial.annotatedPostB64,
            "best_probs" to winnerProbsStr,
            "selection_logic" to selectionLogic,
        ).apply {
            putAll(winnerTrial.metadata)
            // put("best_plain_pre", winnerTrial.plainPreB64)
            // put("best_plain_pre_rolling", winnerTrial.plainPreRollingB64)
            // put("best_annotated_pre", winnerTrial.annotatedPreB64)
            // put("best_plain_post", winnerTrial.plainPostB64)
            // put("best_annotated_post", winnerTrial.annotatedPostB64)
            put("best_post_1bpp", winnerTrial.post1bppB64)
            put("best_post_cleaning_1bpp", winnerTrial.postCleaning1bppB64)
            put("best_annotations", winnerTrial.annotationsStr)
        }
    } else emptyMap()
    trialsMeta.putAll(winnerMeta)
    return Pair(trialsHtml.toString(), trialsMeta)
}
private fun findValleyMidpoints(bins: FloatArray): List<Int> {
    if (bins.isEmpty()) return emptyList()
    val binCount = bins.size
    val smoothed = FloatArray(binCount)
    for (i in 0 until binCount) {
        val start = (i - 1).coerceAtLeast(0)
        val end = (i + 1).coerceAtMost(binCount - 1)
        smoothed[i] = (start..end).map { bins[it] }.average().toFloat()
    }

    val midpoints = mutableListOf<Int>()
    var i = 1
    while (i < binCount - 1) {
        if (smoothed[i] <= smoothed[i - 1] && smoothed[i] <= smoothed[i + 1]) {
            val startIdx = i
            while (i < binCount - 1 && smoothed[i + 1] == smoothed[startIdx]) { i++ }
            val endIdx = i

            val risesLeft = smoothed[startIdx - 1] > smoothed[startIdx]
            val risesRight = if (endIdx < binCount - 1) smoothed[endIdx + 1] > smoothed[endIdx] else false

            if (risesLeft && risesRight) {
                midpoints.add((startIdx + endIdx) / 2)
            }
        }
        i++
    }
    return midpoints.distinct()
}

private fun alignmentColumnLabels(
    pipelineNames: List<String>,
    harnessEngines: List<String>,
    strategies: List<String>,
): List<String> {
    val labels = mutableListOf(S("# &amp; Original"))
    pipelineNames.forEach { labels.add(it) }
    harnessEngines.forEach { labels.add(it) }
    strategies.forEach { labels.add(it) }
    return labels
}

private fun buildHtmlHeader(
    time: String,
    total: Int,
    version: String,
    strategies: List<String>,
    harnessEngines: List<String>,
    pipelineNames: List<String>,
    colLabels: List<String>,
    metaHtml: String,
    partIndex1: Int,
    nParts: Int,
    reportStem: String,
): String = buildString {
    append(ExperimentReportHtml.documentHead(S("Deep Trace - %1\$s", time), ExperimentReportHtml.Kind.ALIGNMENT))
    appendLine("<h1>OCR Refinement Experiment</h1><p>$metaHtml</p>")
    append(
        ExperimentReportHtml.toolbar(
            ExperimentReportHtml.Kind.ALIGNMENT, colLabels, metaHtml,
            partIndex1 = partIndex1, nParts = nParts, reportStem = reportStem,
        ),
    )
    append(ExperimentReportHtml.tableOpen(colLabels))
    appendLine("<!-- total=$total version=$version pipelines=${pipelineNames.size} harness=${harnessEngines.size} strategies=${strategies.size} -->")
}

private fun buildHtmlRowDynamic(
    rowIndex: Int,
    fileName: String,
    imgW: Int,
    imgH: Int,
    isDegraded: Boolean,
    originalBase64: String,
    photoResult: ProcessedPhotoResult,
    vehicleResults: Map<Int, SingleVehicleResult>,
    cachedRefs: List<ReferenceCache>,
    deskewRes: DeskewResult,
    columns: List<PipelineConfig>,
    angleMs: Long,
    diagnostic: String = "",
): String = buildString {
    val resHtml = if (isDegraded) "<span style='color:red;'>Res: ${imgW}x${imgH} (DEGRADED)</span>" else S("Res: %1\$sx%2\$s", imgW, imgH)
    val diagHtml = if (diagnostic.isNotEmpty()) "<br><small>Native: $diagnostic</small>" else ""
    val angMl = deskewRes.mlAngle
    val angV3 = deskewRes.engines[S("Paddle V3")]?.angle ?: 0f
    val angCpp = deskewRes.paddleCppAngle
    appendLine("<tr id=\"ve-row-$rowIndex\" data-photo=\"$rowIndex\"><td data-col=\"0\"><b>#$rowIndex</b>")
    appendLine("<br><small>$fileName</small>")
    appendLine("<div class=\"orig-details\">")
    appendLine("<br><small>$resHtml</small>$diagHtml")
    appendLine("<br><b>Angle call:</b> ${angleMs}ms")
    appendLine("<br>ML: ${"%.1f".format(angMl)}&deg; | V3: ${"%.1f".format(angV3)}&deg; | CPP: ${"%.1f".format(angCpp)}&deg;")
    appendLine("<br><img src='data:image/jpeg;base64,$originalBase64'>")
    appendLine("</div></td>")

    var colIdx = 1
    columns.forEach { column ->
        appendLine("<td data-col=\"$colIdx\">")
        val pathRes = photoResult.pathways[column.key]
        val alignedB64 = pathRes?.deskewedBase64 ?: ""
        val winner = pathRes?.winnerName ?: S("No match")
        val winnerRef = cachedRefs.find { it.vehicle.name == winner }
        val trace = winnerRef?.let { vehicleResults[it.vehicle.id]?.pathResults?.get(column.key)?.alignmentTrace }
        val hRes = pathRes?.harnessResults?.get(column.displayName)
            ?: pathRes?.harnessResults?.values?.firstOrNull()
        val odo = hRes?.odometerValue?.takeIf { it.isNotBlank() } ?: "—"
        val detectMs = pathRes?.tDiscoveryTotal ?: 0L
        val geomMs = pathRes?.tDeskewTotal ?: 0L
        val odoMs = pathRes?.tOdoReadMs ?: 0L
        val total = detectMs + geomMs + odoMs
        if (alignedB64.isNotEmpty()) {
            appendLine("<img src='data:image/jpeg;base64,$alignedB64'><br>")
        } else if (column.rawCrop) {
            appendLine("<i>Raw crop not warped</i><br>")
        } else {
            appendLine("<i>Not Aligned</i><br>")
        }
        if (trace != null) {
            val rot = trace.metadata["rotation_deg"]
            if (rot != null) {
                appendLine("<small>Rotation: $rot&deg;</small><br>")
            }
            val scale = trace.metadata["raw_scale"]?.toDoubleOrNull()
            if (scale != null) {
                val tx = trace.metadata["raw_tx"]?.toDoubleOrNull() ?: 0.0
                val ty = trace.metadata["raw_ty"]?.toDoubleOrNull() ?: 0.0
                appendLine("<div class='dump-details'><small>Scale: %.3f TX: %.1f TY: %.1f</small></div>".format(scale, tx, ty))
            }
        }
        appendLine("<b>$winner</b><br>")
        appendLine("<b>$odo</b> ${total}ms<br>")
        if (hRes != null) appendLine(hRes.htmlCell)
        appendLine("</td>")
        colIdx++
    }
    appendLine("</tr>")
}

private fun generateRunLengthHistogramB64(histStr: String?): String {
    if (histStr.isNullOrEmpty()) return ""
    val counts = histStr.split(",").map { it.toIntOrNull() ?: 0 }
    // Viz uses first 256 bins; run-length native may use up to 8192.
    if (counts.size < 256) return ""

    val maxVal = counts.maxOrNull()?.coerceAtLeast(1) ?: 1
    val bmp = Bitmap.createBitmap(256, 120, Bitmap.Config.ARGB_8888)
    val canvas = android.graphics.Canvas(bmp)
    canvas.drawColor(android.graphics.Color.WHITE)
    val paint = android.graphics.Paint()

    paint.color = android.graphics.Color.BLUE
    for (i in 0..255) {
        val h = (counts[i].toFloat() / maxVal) * 100
        canvas.drawRect(i.toFloat(), 110f - h, (i + 1).toFloat(), 110f, paint)
    }

    // Draw base line
    paint.color = android.graphics.Color.BLACK
    paint.strokeWidth = 1f
    canvas.drawLine(0f, 110f, 255f, 110f, paint)

    val b64 = OcrUtils.bitmapToBase64(bmp, 80)
    bmp.recycle()
    return b64
}

private fun generateDualHistogramB64(hHist: IntArray?, vHist: IntArray?): String {
    if (hHist == null || vHist == null || hHist.isEmpty() || vHist.isEmpty()) return ""
    // Plot uses low bins 0..255 only; native H may supply 8192-bin long-lived arrays.
    val plotLimit = minOf(256, hHist.size, vHist.size)
    if (plotLimit < 256) return ""

    val binSize = 2
    val numBins = (256 + binSize - 1) / binSize // 128 bins

    val bH = IntArray(numBins)
    val bV = IntArray(numBins)
    for (i in 0 until plotLimit) {
        bH[i / binSize] += hHist[i]
        bV[i / binSize] += vHist[i]
    }

    val maxH = bH.maxOrNull()?.coerceAtLeast(1) ?: 1
    val maxV = bV.maxOrNull()?.coerceAtLeast(1) ?: 1

    val bmp = Bitmap.createBitmap(522, 130, Bitmap.Config.ARGB_8888)
    val canvas = android.graphics.Canvas(bmp)
    canvas.drawColor(android.graphics.Color.WHITE)
    val paint = android.graphics.Paint()

    val halfW = 256
    val barW = (256.0f / numBins).coerceAtLeast(1.0f)

    // Draw H Hist (Blue)
    paint.color = android.graphics.Color.BLUE
    for (i in 0 until numBins) {
        val h = (bH[i].toFloat() / maxH) * 100
        canvas.drawRect(i * barW, 110f - h, (i + 1) * barW, 110f, paint)
    }

    // Draw V Hist (Red)
    paint.color = android.graphics.Color.RED
    for (i in 0 until numBins) {
        val h = (bV[i].toFloat() / maxV) * 100
        canvas.drawRect(halfW + 5 + i * barW, 110f - h, halfW + 5 + (i + 1) * barW, 110f, paint)
    }

    // Draw base line and scale tics
    paint.color = android.graphics.Color.BLACK
    paint.strokeWidth = 1f
    canvas.drawLine(0f, 110f, 255f, 110f, paint)
    canvas.drawLine((halfW + 5).toFloat(), 110f, 521f, 110f, paint)

    for (i in 0..255 step 25) {
        val isLong = (i % 100 == 0)
        val ticH = if (isLong) 10f else 5f
        canvas.drawLine(i.toFloat(), 110f, i.toFloat(), 110f + ticH, paint)
        canvas.drawLine((halfW + 5 + i).toFloat(), 110f, (halfW + 5 + i).toFloat(), 110f + ticH, paint)
    }

    val b64 = OcrUtils.bitmapToBase64(bmp, 80)
    bmp.recycle()
    return b64
}

internal fun getFullLandmarksFromJson(json: String?, engineName: String, imgW: Int, imgH: Int): List<TextBlock> {
    if (json.isNullOrEmpty()) return emptyList(); val list = mutableListOf<TextBlock>()
    try {
        val root = JSONObject(json); val array = if (root.has(engineName)) root.getJSONArray(engineName) else if (json.startsWith("[")) JSONArray(json) else return emptyList()
        for (i in 0 until array.length()) {
            val obj = array.getJSONObject(i); val text = obj.getString("text"); val cx = obj.optDouble("cx", 0.0); val cy = obj.optDouble("cy", 0.0); val w = obj.optDouble("w", 0.0); val h = obj.optDouble("h", 0.0)
            val centerPix = IcrsMath.icrsToPixel(cx.toFloat(), cy.toFloat(), imgW, imgH)
            val sE = minOf(imgW, imgH).toDouble(); val pW = (w * sE); val pH = (h * sE)
            val inst = if (obj.has("instance")) obj.getInt("instance") else -1; val cT = OdometerOcrUtils.cleanLandmarkString(text)
            list.add(TextBlock(cT, android.graphics.Rect((centerPix.x - pW/2.0).toInt(), (centerPix.y - pH/2.0).toInt(), (centerPix.x + pW/2.0).toInt(), (centerPix.y + pH/2.0).toInt()), instanceId = inst))
        }
    } catch (e: Exception) { Log.e("ExperimentAlignment", "Failed to parse landmarks", e) }
    return list
}

private suspend fun extractZipToPhotos(uri: Uri, targetDir: File, context: Context): Boolean = withContext(Dispatchers.IO) {
    try {
        targetDir.mkdirs() // additive extract: do not wipe prior contents
        val mtimesBefore = targetDir.walkTopDown().filter { it.isFile }
            .associate { it.absolutePath to it.lastModified() }
        val input = context.contentResolver.openInputStream(uri) ?: return@withContext false
        val ok = input.use {
            ZipInputStream(it).use { zis ->
                ZipExtractUtils.extractZipStreamToDir(zis, targetDir, flattenToBasename = false)
            }
        }
        if (ok) PhotoExifWriter.stampChangedImagesMissingCaptureTime(targetDir, mtimesBefore)
        ok
    } catch (e: Exception) { Log.e(TAG, "Failed to extract zip", e); false }
}

private fun getHistStats(mat: org.opencv.core.Mat): OdometerOcrUtils.HistStats {
    // Brightness path: OpenCV calcHist (64-bin FloatArray). Run-length stroke-width hist uses
    // NativeImageUtils.longLivedRunHistH/V (8192 bins). longLivedBrightness reserved for future native uint8 brightness.
    val hist = org.opencv.core.Mat()
    org.opencv.imgproc.Imgproc.calcHist(java.util.Collections.singletonList(mat), org.opencv.core.MatOfInt(0), org.opencv.core.Mat(), hist, org.opencv.core.MatOfInt(64), org.opencv.core.MatOfFloat(0f, 256f))
    val bins = FloatArray(64); hist.get(0, 0, bins)
    val totalPixels = mat.rows() * mat.cols()

    val smoothed = FloatArray(64)
    for (i in 0..63) {
        val start = (i - 2).coerceAtLeast(0)
        val end = (i + 2).coerceAtMost(63)
        smoothed[i] = (start..end).map { bins[it] }.average().toFloat()
    }

    // Low Limit: Climb to first peak, then drop to valley
    var lowPeakIdx = 0
    while (lowPeakIdx < 62 && smoothed[lowPeakIdx + 1] >= smoothed[lowPeakIdx]) lowPeakIdx++
    var lowIdx = lowPeakIdx
    while (lowIdx < 63 && smoothed[lowIdx + 1] <= smoothed[lowIdx]) lowIdx++

    // High Limit: Climb to first peak from right, then drop to valley
    var highPeakIdx = 63
    while (highPeakIdx > 1 && smoothed[highPeakIdx - 1] >= smoothed[highPeakIdx]) highPeakIdx--
    var highIdx = highPeakIdx
    while (highIdx > 0 && smoothed[highIdx - 1] <= smoothed[highIdx]) highIdx--

    val intensityLow = lowIdx * 4.0
    val intensityHigh = highIdx * 4.0
    Log.i("HIST_REFINEMENT", "Limits: Low=%d (Peak=%d), High=%d (Peak=%d)".format(lowIdx, lowPeakIdx, highIdx, highPeakIdx))

    var p80 = 0.0
    var sum = 0.0
    for (i in 0..63) {
        sum += bins[i]
        if (sum >= totalPixels * 0.80) { p80 = i * 4.0; break }
    }

    hist.release()
    return OdometerOcrUtils.HistStats(intensityLow, intensityHigh, p80, bins)
}

private fun generateGatedHistogramB64(mat: org.opencv.core.Mat, markers: List<HistMarker> = emptyList(), skipEnds: Boolean = false): String {
    val hist = org.opencv.core.Mat()
    org.opencv.imgproc.Imgproc.calcHist(java.util.Collections.singletonList(mat), org.opencv.core.MatOfInt(0), org.opencv.core.Mat(), hist, org.opencv.core.MatOfInt(64), org.opencv.core.MatOfFloat(0f, 256f))
    val bins = FloatArray(64); hist.get(0, 0, bins)

    val maxVal = bins.maxOrNull() ?: 1.0f
    val bmp = Bitmap.createBitmap(256, 120, Bitmap.Config.ARGB_8888)
    val canvas = android.graphics.Canvas(bmp)
    canvas.drawColor(android.graphics.Color.WHITE)
    val paint = android.graphics.Paint()

    paint.color = android.graphics.Color.BLACK
    val startBin = if (skipEnds) 1 else 0
    val endBin = if (skipEnds) 62 else 63
    val localMax = if (skipEnds) (startBin..endBin).map { bins[it] }.maxOrNull() ?: 1.0f else maxVal
    for (i in startBin..endBin) {
        val h = (bins[i] / localMax) * 100
        canvas.drawRect(i * 4f, 110f - h, (i + 1) * 4f, 110f, paint)
    }

    markers.forEach { marker ->
        paint.color = marker.color
        paint.strokeWidth = 2f
        canvas.drawLine(marker.value.toFloat(), 0f, marker.value.toFloat(), 120f, paint)
    }

    val b64 = OcrUtils.bitmapToBase64(bmp, 80); bmp.recycle(); hist.release(); return b64
}

internal suspend fun performLandmarkDiscovery(input: Any, context: Context): Pair<OcrResult, List<TextBlock>> {
    val slice = input as BufferSet.Slice
    val blocks = com.davidlang.vehicleexpensesautomated.ui.experiment.MultiScaleDetRunner.productDetLandmarks2048(context, slice.mat, 0.40f)
    val landmarks = OdometerOcrUtils.processRawLandmarks(
        blocks, null, slice.width, slice.height,
    )
    val ocr = OcrResult(
        engineName = "product_det",
        debugText = landmarks.joinToString(" ") { it.text },
        textBlocks = landmarks,
        imageWidth = slice.width,
        imageHeight = slice.height,
    )
    return Pair(ocr, landmarks)
}

private fun JSONObject.putSafe(key: String, value: Double, context: String = ""): JSONObject { return if (value.isFinite()) this.put(key, value) else { Log.e("ExperimentAlignment", "NON-FINITE value [$value] for key [$key] in $context"); this.put(key, "ERR: $value") } }
private fun JSONObject.putSafe(key: String, value: Float, context: String = ""): JSONObject { return if (value.isFinite()) this.put(key, value) else { Log.e("ExperimentAlignment", "NON-FINITE value [$value] for key [$key] in $context"); this.put(key, "ERR: $value") } }

private data class AlignLandmarkDiscovery(
    val ocr: OcrResult,
    val landmarks: List<TextBlock>,
    val seeds: List<TextBlock>,
)

private suspend fun discoverAlignLandmarks(
    work: BufferSet.Slice,
    context: Context,
    imgW: Int,
    imgH: Int,
    rotGVert: Float,
): AlignLandmarkDiscovery {
    val blocks = com.davidlang.vehicleexpensesautomated.ui.experiment.MultiScaleDetRunner.productDetLandmarks2048(context, work.mat, rotGVert)
    val landmarks = OdometerOcrUtils.processRawLandmarks(blocks, null, imgW, imgH)
    val ocr = OcrResult(
        engineName = "product_det",
        debugText = landmarks.joinToString(" ") { it.text },
        textBlocks = landmarks,
        imageWidth = imgW,
        imageHeight = imgH,
    )
    return AlignLandmarkDiscovery(ocr, landmarks, blocks)
}

/** Extra alignment columns: that det's boxes, landmark-alphabet strings, same seed list shape. */
private fun discoverAlignLandmarksOnDet(
    work: BufferSet.Slice,
    imgW: Int,
    imgH: Int,
    rotGVert: Float,
    det: ExperimentModelRegistry.DetModelSpec,
): AlignLandmarkDiscovery {
    val blocks = MultiScaleDetRunner.modelDetLandmarks2048(work.mat, det.nbFile, det.id, rotGVert)
    val landmarks = OdometerOcrUtils.processRawLandmarks(blocks, null, imgW, imgH)
    val ocr = OcrResult(
        engineName = det.id,
        debugText = landmarks.joinToString(" ") { it.text },
        textBlocks = landmarks,
        imageWidth = imgW,
        imageHeight = imgH,
    )
    return AlignLandmarkDiscovery(ocr, landmarks, blocks)
}

/** Published seed pad. Landmark expand uses the column's seedVert, which is this same value. */
private const val SEED_VERT_CENTER = 0.40f

/** Both seed columns read this one vertical. The published harness is that read. */
private fun seedVertSweep(column: PipelineConfig): List<Float> =
    listOf(column.seedVert ?: SEED_VERT_CENTER)

/** Two places when the 0.025 step lands on a hundredth (0.40, 0.34). Three places otherwise (0.425, 0.165). */
internal fun vertName(vert: Float): String {
    val milli = Math.round(vert * 1000.0).toInt()
    val scaled = milli / 1000.0
    val places = if (milli % 10 == 0) "%.2f" else "%.3f"
    return String.format(Locale.US, places, scaled)
}

/** Digit string for one sweep step. The published harness entry stays under the column name. */
private fun vertDigitHarness(name: String, digits: String, timeMs: Long): OcrHarnessResult =
    OcrHarnessResult(
        htmlHeader = name,
        htmlCell = "",
        jsonSection = com.google.gson.JsonObject().apply {
            addProperty("odometer", digits)
            addProperty("vert", name)
        },
        odometerValue = digits,
        totalTimeMs = timeMs,
    )

/** Rot-G-- recognition pads for paddle columns (four-point seeds only; not clipped to the odo quad). */
private fun alignPaddleRotGPadAnnotations(seeds: List<TextBlock>): List<SnapshotAnnotation> {
    val out = ArrayList<SnapshotAnnotation>()
    for (block in seeds) {
        if (block.points.size < 4) continue
        val seed = PaddleSeedOdo.bareSeedQuad(block)
        val padded = ContentExpandUtils.calculatedOrientedUv(
            seed,
            0.40f,
            SET_G_UV_LEFT_FRAC,
            SET_G_UV_RIGHT_FRAC,
        )
        val p = padded.pts
        for (i in 0 until 4) {
            val j = (i + 1) % 4
            out.add(
                SnapshotAnnotation(
                    p[i * 2].toInt(),
                    p[i * 2 + 1].toInt(),
                    p[j * 2].toInt(),
                    p[j * 2 + 1].toInt(),
                    Shape.LINE,
                    AnnYuv.YELLOW,
                    2,
                ),
            )
        }
    }
    return out
}

/**
 * Executes a seed-rec pass with a sideloaded recognition model session.
 * Reuses the exact same seed quads, oriented bounding geometry, and rec buffer slicing.
 */
private suspend fun readSeedRecWithSession(
    seeds: List<TextBlock>,
    crop: ContentExpandUtils.OrientedQuad,
    graySet: BufferSet,
    recBuffer: BufferSet,
    session: ExperimentModelRegistry.SideloadedRecSession,
    displayName: String,
    seedVert: Float?,
    preferredDigitLen: Int,
    allowLenPlusOne: Boolean,
    collectHarness: Boolean,
): PaddleSeedOdo.SeedRecRun? {
    val bare = seeds.map { PaddleSeedOdo.bareSeedQuad(it) }
    val clipped = if (seedVert == null) {
        ContentExpandUtils.unionOrientedSeedsClippedToCrop(bare, crop)
    } else {
        val overlapping = bare.filter { ContentExpandUtils.clipOrientedSeedToConvexQuad(it, crop) != null }
        if (overlapping.isEmpty()) {
            null
        } else {
            val padded = overlapping.map { seed ->
                ContentExpandUtils.calculatedOrientedUv(
                    seed,
                    seedVert,
                    SET_G_UV_LEFT_FRAC,
                    SET_G_UV_RIGHT_FRAC,
                )
            }
            ContentExpandUtils.unionOrientedSeedsClippedToCrop(padded, crop)
        }
    } ?: return null
    val fed = ocrPumpFeedOriented40(
        graySet.p.mat, clipped, NativePaddleEngine.bufferSetA, recBuffer,
    ) ?: return null
    val recId = fed.recCropId
    val tH0 = System.currentTimeMillis()
    var trialCropId = -1
    try {
        val rawSnap = if (collectHarness) {
            PumpCostVolUtils.snapRecCrop(recBuffer, recId, fed.targetW, fed.targetH)
        } else {
            ""
        }

        val tRaw0 = System.currentTimeMillis()
        val rawDigits = session.recognizeNumeric(recBuffer.c[recId].mat, allowDecimal = false)
        val rawMs = System.currentTimeMillis() - tRaw0
        val rawText = rawDigits.debugText.trim().filter { it.isDigit() }

        val tBin0 = System.currentTimeMillis()
        val stats = OdometerOcrUtils.getHistStats(recBuffer.c[recId].mat)
        val midpoints = OdometerOcrUtils.findValleyMidpoints(stats.rawBins)
        data class BinTrial(val text: String, val sumProb: Float, val minProb: Float, val snap: String)
        val trials = mutableListOf<BinTrial>()
        val srcSlice = recBuffer.c[recId]
        trialCropId = recBuffer.s.createCrop(0, 0, srcSlice.width, srcSlice.height)
        val trialMat = recBuffer.c[trialCropId].mat
        midpoints.forEach { binIdx ->
            val threshold = binIdx * 4.0
            org.opencv.imgproc.Imgproc.threshold(
                recBuffer.c[recId].mat, trialMat, threshold, 255.0, org.opencv.imgproc.Imgproc.THRESH_BINARY,
            )
            val dig = session.recognizeNumeric(trialMat, allowDecimal = false)
            val text = dig.debugText.trim().filter { it.isDigit() }
            if (text.isEmpty()) return@forEach
            val vals = dig.perCharProbs.split(",").mapNotNull { part ->
                val colon = part.indexOf(':')
                if (colon < 0) null else part.substring(colon + 1).trim().toFloatOrNull()
            }
            val sumP = if (vals.isEmpty()) 0f else vals.sum()
            val minP = if (vals.isEmpty()) 0f else (vals.minOrNull() ?: 0f)
            val snap = if (collectHarness) {
                val buf = org.opencv.core.MatOfByte()
                try {
                    if (org.opencv.imgcodecs.Imgcodecs.imencode(".jpg", trialMat, buf)) {
                        android.util.Base64.encodeToString(buf.toArray(), android.util.Base64.NO_WRAP)
                    } else ""
                } finally {
                    buf.release()
                }
            } else ""
            trials.add(BinTrial(text, sumP, minP, snap))
        }
        val binMs = System.currentTimeMillis() - tBin0

        val highQual = trials.filter { it.minProb >= 0.40f }
        val binWinner =
            if (highQual.isNotEmpty()) highQual.maxByOrNull { it.sumProb }
            else trials.maxByOrNull { it.sumProb }
        val binText = binWinner?.text ?: ""
        val binSnap = binWinner?.snap ?: rawSnap

        val steps = listOf(
            OcrStepResult("Raw", rawSnap, null, rawText),
            OcrStepResult("Bin-Trials", binSnap, null, binText),
        )
        val bestOdo = OdometerOcrUtils.pickBestOdometer(
            steps,
            preferredLen = preferredDigitLen,
            allowLenPlusOne = allowLenPlusOne,
            preferBin = true,
        )
        val totalMs = System.currentTimeMillis() - tH0

        val harness = if (collectHarness) {
            val recImgRaw = if (rawSnap.isNotEmpty()) "<img src='data:image/jpeg;base64,$rawSnap'><br>" else ""
            val recImgBin = if (binSnap.isNotEmpty()) "<img src='data:image/jpeg;base64,$binSnap'><br>" else ""
            val htmlCell = buildString {
                append("<div class='ocr-step'><b>Raw:</b> ($rawMs ms)<br>${rawText.ifEmpty { "---" }}<br>$recImgRaw</div>")
                append("<div class='ocr-step'><b>Bin-Trials:</b> ($binMs ms)<br>${binText.ifEmpty { "---" }}<br>$recImgBin</div>")
            }
            val jsonStages = com.google.gson.JsonObject()
            jsonStages.add(
                "Raw",
                com.google.gson.JsonObject().apply {
                    addProperty("text", rawText)
                    addProperty("time", rawMs)
                },
            )
            jsonStages.add(
                "Bin-Trials",
                com.google.gson.JsonObject().apply {
                    addProperty("text", binText)
                    addProperty("time", binMs)
                },
            )
            OcrHarnessResult(
                htmlHeader = displayName,
                htmlCell = htmlCell,
                jsonSection = com.google.gson.JsonObject().apply {
                    addProperty("odometer", bestOdo ?: "")
                    add("stages", jsonStages)
                },
                odometerValue = bestOdo,
                thumbB64 = rawSnap.ifEmpty { null },
                totalTimeMs = totalMs,
            )
        } else {
            null
        }
        return PaddleSeedOdo.SeedRecRun(harness, RefinementTrace(displayName, totalMs, steps), bestOdo)
    } finally {
        recBuffer.c[recId].release()
        if (trialCropId >= 0) recBuffer.c[trialCropId].release()
    }
}

/**
 * One report column. Deskew rotates the full work buffer, then anchorAlign and the Set V valley read.
 * Raw discovers on the unrotated copy, solves a similarity, and warps only the odometer crop.
 * Seed columns use that same photo and red quad, then pad, clip, and read. They do not warp.
 */
private suspend fun runAlignColumn(
    column: PipelineConfig,
    context: Context,
    deskewRes: DeskewResult,
    imgW: Int,
    imgH: Int,
    cachedRefs: List<ReferenceCache>,
    vehicleBufferSets: Map<Int, BufferSet>,
    experimentDetSet512x128: BufferSet,
    experimentRecSet320x48: BufferSet,
    paddleEngine: NativePaddleEngine,
    rotateBuffer: suspend (BufferSet, Float) -> Long,
    recSession: ExperimentModelRegistry.SideloadedRecSession? = null,
): AlignColumnRun {
    val work = NativePaddleEngine.bufferSetB
    val src = NativePaddleEngine.bufferSetA
    logAlignBufDiag("column_reset", S("A.p"), src.p.mat, S("B.p"), work.p.mat)
    src.p.mat.copyTo(work.p.mat)
    logAlignBufDiag("column_reset_uv", S("A.p.uv"), src.p.uvMat, S("B.p.uv"), work.p.uvMat)
    src.p.uvMat.copyTo(work.p.uvMat)

    var tRotate = 0L
    if (!column.rawCrop) {
        tRotate = rotateBuffer(work, column.getAngle(deskewRes))
    }

    val tDisc0 = System.currentTimeMillis()
    val rotGVert = column.seedVert ?: SET_G_ROT_VERT_FACTORS.first()
    val detSpec = column.detModelSpec
    val discovery = if (detSpec == null) {
        discoverAlignLandmarks(work.p, context, imgW, imgH, rotGVert)
    } else {
        discoverAlignLandmarksOnDet(work.p, imgW, imgH, rotGVert, detSpec)
    }
    val ocr = discovery.ocr
    val queryLandmarks = discovery.landmarks
    val tDiscovery = System.currentTimeMillis() - tDisc0

    val veto = ImageAlignmentUtils.performTier1Veto(
        queryLandmarks, cachedRefs.map { it.vehicle }, S("ML Kit"),
    )
    val winnerId = veto.entries.find { !it.value.isVetoed }?.key
    val winnerRef = cachedRefs.find { it.vehicle.id == winnerId }

    var alignedBase64 = ""
    val hMap = mutableMapOf<String, OcrHarnessResult>()
    var seedSweepMs = 0L
    var didSeedSweep = false
    var landmarksForAudit: List<TextBlock> = emptyList()
    val refinementTraces = mutableMapOf<String, RefinementTrace>()
    var alignResSuccess = false
    var alignResTimeMs = 0L
    val alignResMetadata = mutableMapOf<String, String>()
    var tSnap = 0L
    var vehiclePathway: SingleVehiclePathwayResult? = null

    if (winnerRef != null) {
        val queryLandmarksPrimary = ImageAlignmentUtils.disambiguateLandmarks(
            queryLandmarks, winnerRef.curatedLandmarks,
        )
        landmarksForAudit = queryLandmarksPrimary.filter { it.instanceId >= 0 }
        val v = winnerRef.vehicle
        if (column.rawCrop) {
            val sim = ImageAlignmentUtils.rawSimilarity(
                winnerRef.curatedLandmarks,
                queryLandmarksPrimary,
                v,
                winnerRef.width,
                winnerRef.height,
                imgW,
                imgH,
            )
            val odo = vehicleBufferSets[v.id]
            var warped = false
            if (!column.seedRec) {
                val tWarp0 = System.currentTimeMillis()
                warped = if (odo == null || !sim.success) {
                    false
                } else {
                    ImageAlignmentUtils.warpOdometerCrop(
                        work, odo, sim, v, winnerRef.width, winnerRef.height, imgW, imgH,
                    )
                }
                alignResSuccess = warped
                alignResTimeMs = System.currentTimeMillis() - tWarp0
            }
            alignResMetadata.putAll(sim.metadata)
            val quad = ImageAlignmentUtils.odometerQuadQueryPixels(sim, v, imgW, imgH)
            val quadAnns = if (!sim.success || quad == null) {
                emptyList()
            } else {
                (0 until 4).map { i ->
                    val a = quad[i]
                    val b = quad[(i + 1) % 4]
                    SnapshotAnnotation(
                        a.first.toInt(),
                        a.second.toInt(),
                        b.first.toInt(),
                        b.second.toInt(),
                        Shape.LINE,
                        AnnYuv.RED,
                        2,
                    )
                }
            }
            val padAnns = if (column.paddleDet) alignPaddleRotGPadAnnotations(discovery.seeds) else emptyList()
            val (snap, snapMs) = OcrUtils.takeSnapshot(
                source = work.p,
                sourceRect = null,
                targetW = 600,
                targetH = 450,
                annotations = quadAnns + padAnns,
                scratchArgb = null,
                scratchYuv = work,
            )
            alignedBase64 = snap
            tSnap = snapMs
            if (column.seedRec) {
                if (quad != null) {
                    val preferred = OdometerTracking.digitCount(v)
                    val red = PaddleSeedOdo.orientedRedQuad(quad)
                    val sweep = seedVertSweep(column)
                    val named = ArrayList<Pair<String, OcrHarnessResult>>(sweep.size)
                    for (vert in sweep) {
                        val center = vert == SEED_VERT_CENTER
                        val read = if (recSession != null) {
                            readSeedRecWithSession(
                                discovery.seeds,
                                red,
                                work,
                                experimentRecSet320x48,
                                recSession,
                                column.displayName,
                                vert,
                                preferred,
                                allowLenPlusOne = true,
                                collectHarness = center,
                            )
                        } else {
                            PaddleSeedOdo.readSeedRec(
                                discovery.seeds,
                                red,
                                work,
                                experimentRecSet320x48,
                                paddleEngine,
                                column.displayName,
                                vert,
                                preferred,
                                allowLenPlusOne = true,
                                collectHarness = center,
                            )
                        }
                        val digits = read?.odometerValue.orEmpty()
                        val ms = read?.trace?.timeMs ?: 0L
                        seedSweepMs += ms
                        if (center) {
                            if (read?.harness != null) {
                                hMap[column.displayName] = read.harness
                                refinementTraces[column.displayName] = read.trace
                            } else {
                                hMap[column.displayName] = vertDigitHarness(column.displayName, digits, ms)
                            }
                        }
                        val name = vertName(vert)
                        named.add(name to vertDigitHarness(name, digits, ms))
                    }
                    // Column name is the published 0.40 harness. The one vert key stores that same read.
                    for ((name, harness) in named) {
                        hMap[name] = harness
                    }
                    didSeedSweep = true
                }
            } else if (odo != null && warped) {
                val keptGray = odo.p.mat.clone()
                try {
                    runPaddleValleyIterative(
                        column.displayName,
                        work,
                        imgW,
                        imgH,
                        winnerRef,
                        vehicleBufferSets,
                        experimentDetSet512x128,
                        experimentRecSet320x48,
                        paddleEngine,
                        hMap,
                        refinementTraces,
                        isNumeric = true,
                        stages = listOf(S("Raw"), S("Bin-Trials")),
                        extraImages = emptyMap(),
                        useCharAware = false,
                        pipelineKey = "set_v",
                        prefilledOdo = true,
                        prefilledGray = keptGray,
                        recSession = recSession,
                    )
                } finally {
                    keptGray.release()
                }
            }
        } else {
            val alignRes = ImageAlignmentUtils.anchorAlign(
                work,
                winnerRef.curatedLandmarks,
                queryLandmarksPrimary,
                v,
                winnerRef.width,
                winnerRef.height,
                imgW,
                imgH,
                null,
            )
            alignResSuccess = alignRes.success
            alignResTimeMs = alignRes.timeMs
            alignResMetadata.putAll(alignRes.metadata)

            val icrsL = v.odometerCropLeft
            val icrsT = v.odometerCropTop
            val icrsR = v.odometerCropRight
            val icrsB = v.odometerCropBottom
            val odoIcrsRect = if (icrsL != null && icrsT != null && icrsR != null && icrsB != null) {
                alignResMetadata["odo_crop_icrs"] = "$icrsL,$icrsT,$icrsR,$icrsB"
                RectF(icrsL, icrsT, icrsR, icrsB)
            } else {
                null
            }
            val padAnns = if (column.paddleDet) alignPaddleRotGPadAnnotations(discovery.seeds) else emptyList()
            val odoAnns = if (odoIcrsRect != null) listOf(odoIcrsRect) else emptyList()
            val (snap, snapMs) = OcrUtils.takeSnapshot(
                source = work.p,
                sourceRect = null,
                targetW = 600,
                targetH = 450,
                annotations = odoAnns + padAnns,
                scratchArgb = null,
                scratchYuv = work,
            )
            alignedBase64 = snap
            tSnap = snapMs

            if (v.id >= 0) {
                if (work.p.mat.cols() != imgW || work.p.mat.rows() != imgH) {
                    work.resize(imgW, imgH)
                }
                runPaddleValleyIterative(
                    column.displayName,
                    work,
                    imgW,
                    imgH,
                    winnerRef,
                    vehicleBufferSets,
                    experimentDetSet512x128,
                    experimentRecSet320x48,
                    paddleEngine,
                    hMap,
                    refinementTraces,
                    isNumeric = true,
                    stages = listOf(S("Raw"), S("Bin-Trials")),
                    extraImages = emptyMap(),
                    useCharAware = false,
                    pipelineKey = "set_v",
                    recSession = recSession,
                )
            }
        }
        vehiclePathway = SingleVehiclePathwayResult(
            AlignmentTraceResult(alignResSuccess, alignResTimeMs, alignedBase64, alignResMetadata),
            refinementTraces,
            landmarksForAudit,
            hMap,
        )
    }

    val similarity = if (column.rawCrop && alignResMetadata.containsKey("scale")) {
        mapOf(
            "scale" to alignResMetadata.getValue("scale"),
            "rotation_deg" to alignResMetadata.getValue("rotation_deg"),
            "tx" to alignResMetadata.getValue("tx"),
            "ty" to alignResMetadata.getValue("ty"),
        )
    } else {
        emptyMap()
    }
    val odoReadMs = if (didSeedSweep) {
        seedSweepMs
    } else {
        hMap[column.displayName]?.totalTimeMs ?: 0L
    }
    val nanTrace = recSession?.takeNanTrace().orEmpty()
    val discoveryOcr = if (nanTrace.isEmpty()) {
        ocr
    } else {
        ocr.copy(debugText = if (ocr.debugText.isEmpty()) nanTrace else ocr.debugText + "\n" + nanTrace)
    }
    val pathway = PhotoPathwayResult(
        winnerName = winnerRef?.vehicle?.name ?: S("No match"),
        tDeskewTotal = if (column.rawCrop) alignResTimeMs else tRotate,
        tDiscoveryTotal = tDiscovery,
        deskewedBase64 = alignedBase64,
        discoveryResult = discoveryOcr,
        discoveryLandmarks = queryLandmarks,
        harnessResults = hMap,
        tOdoReadMs = odoReadMs,
        similarity = similarity,
    )
    return AlignColumnRun(pathway, winnerId, veto, vehiclePathway, tSnap)
}

internal suspend fun runPaddleValleyIterative(
    displayName: String,
    masterBuffer: Any,
    mWidth: Int,
    mHeight: Int,
    winnerRef: ReferenceCache,
    vehicleBufferSets: Map<Int, BufferSet>,
    experimentDetSet512x128: BufferSet,
    experimentRecSet320x48: BufferSet,
    paddleEngine: NativePaddleEngine,
    report: MutableMap<String, OcrHarnessResult>,
    targetRefMap: MutableMap<String, RefinementTrace>,
    isNumeric: Boolean = false,
    stages: List<String> = listOf(S("Raw"), "80%"),
    extraImages: Map<String, String> = emptyMap(),
    useCharAware: Boolean = false,
    pipelineKey: String = "",
    prefilledOdo: Boolean = false,
    prefilledGray: org.opencv.core.Mat? = null,
    recSession: ExperimentModelRegistry.SideloadedRecSession? = null,
) {
    val preferredDigitLen = OdometerTracking.digitCount(winnerRef.vehicle)
    // Alignment has no per-photo last-fill: allow face+1 so rollover-edge photos stay selectable.
    val allowLenPlusOne = true
    val tH0 = System.currentTimeMillis()
    val odoBuffer = vehicleBufferSets[winnerRef.vehicle.id] ?: return
    val htmlOutput = StringBuilder("<b>$displayName:</b><br>")

    val jsonStages = com.google.gson.JsonObject()
    val allOdo = mutableListOf<String>()

    val icrsRect = if (winnerRef.vehicle.odometerCropLeft != null && winnerRef.vehicle.odometerCropTop != null && winnerRef.vehicle.odometerCropRight != null && winnerRef.vehicle.odometerCropBottom != null) {
        RectF(winnerRef.vehicle.odometerCropLeft, winnerRef.vehicle.odometerCropTop, winnerRef.vehicle.odometerCropRight, winnerRef.vehicle.odometerCropBottom)
    } else {
        IcrsMath.fullImageIcrsRect(mWidth, mHeight)
    }
    val p1 = IcrsMath.icrsToPixel(icrsRect.left, icrsRect.top, mWidth, mHeight)
    val p2 = IcrsMath.icrsToPixel(icrsRect.right, icrsRect.bottom, mWidth, mHeight)

    val roiW = (p2.x - p1.x).toInt().coerceAtMost(mWidth)
    val roiH = (p2.y - p1.y).toInt().coerceAtMost(mHeight)
    val startX = p1.x.toInt().coerceIn(0, mWidth - 1)
    val startY = p1.y.toInt().coerceIn(0, mHeight - 1)

    val stagesList = stages
    var lastThumb = ""
    var tSnTotal = 0L
    val steps = mutableListOf<OcrStepResult>()

    stagesList.forEach { stage ->
        val tS0 = System.currentTimeMillis()
        val stageMeta = mutableMapOf<String, String>(); var trialsHtmlStr = ""
        var currentOdoStr = ""
        var currentThumb = ""

        when (masterBuffer) {
            is BufferSet -> {
                if (!(prefilledOdo && copyPrefilledGray(prefilledGray, odoBuffer))) {
                    odoBuffer.p.clear()
                    RecBufferFeed.scaleCropToFitBuffer(
                        masterBuffer.c[winnerRef.vehicle.id].mat, odoBuffer.p.mat,
                    )
                }
            }
        }

        if (stage.contains("80%")) {
            OdometerOcrUtils.applyContrastStretch(odoBuffer.p.mat, 0.40f)
        } else if (stage == S("Hist")) {
            val stats = getHistStats(odoBuffer.p.mat)
            val h1 = generateGatedHistogramB64(odoBuffer.p.mat, listOf(HistMarker(stats.intensityLow, Color.YELLOW), HistMarker(stats.intensityHigh, Color.YELLOW), HistMarker(stats.p80, Color.MAGENTA)))
            OdometerOcrUtils.applyContrastStretch(odoBuffer.p.mat, stats.intensityLow, stats.intensityHigh)
            val alpha = if (stats.intensityHigh > stats.intensityLow) 255.0 / (stats.intensityHigh - stats.intensityLow) else 1.0
            val beta = -stats.intensityLow * alpha
            val h2 = generateGatedHistogramB64(odoBuffer.p.mat, listOf(HistMarker(stats.p80 * alpha + beta, Color.CYAN)), skipEnds = true)
            stageMeta["before_hist"] = h1
            stageMeta["after_hist"] = h2
        } else if (stage == S("Bin-Trials")) {
            val stats = getHistStats(odoBuffer.p.mat)
            val (tHtml, tMeta) = runBinTrialsPaddle(
                odoBuffer,
                masterBuffer as BufferSet,
                winnerRef.vehicle.id,
                experimentDetSet512x128,
                experimentRecSet320x48,
                paddleEngine,
                stats.rawBins,
                useCharAware,
                steps,
                pipelineKey = pipelineKey,
                preferredDigitLen = preferredDigitLen,
                allowLenPlusOne = allowLenPlusOne,
                prefilledGray = if (prefilledOdo) prefilledGray else null,
                recSession = recSession,
            )
            trialsHtmlStr = tHtml
            stageMeta["trials_html"] = trialsHtmlStr
            stageMeta.putAll(tMeta)
            currentOdoStr = tMeta["best_text"] ?: "---"
            currentThumb = tMeta["best_thumb"] ?: lastThumb
        } else if (stage == S("Bin")) {
            val binTrialsMeta = steps.find { it.stageName == S("Bin-Trials") }?.metadata
            if (binTrialsMeta != null) {
                currentOdoStr = binTrialsMeta["best_text"] ?: "---"
                currentThumb = binTrialsMeta["best_thumb"] ?: lastThumb
                stageMeta.putAll(binTrialsMeta)
            }
        }

        if (stage != S("Bin") && stage != S("Bin-Trials")) {
            val dest = NativePaddleEngine.square608
            val S = dest.width
            val srcW = odoBuffer.p.mat.cols()
            val srcH = odoBuffer.p.mat.rows()
            val currentLong = maxOf(srcW, srcH)
            val packScale = if (currentLong <= S) 1.0f else S.toFloat() / currentLong
            val innerW = (srcW * packScale).toInt().coerceAtLeast(1)
            val innerH = (srcH * packScale).toInt().coerceAtLeast(1)
            NativeImageUtils.scalePackedU8(
                odoBuffer.p.mat, (dest.s as BufferSet.Instance).tensorBindRaw(), S, innerW, innerH,
            )
        val detRes = paddleEngine.detect(dest, S, S, copyHeatmap = false)
        val rawB = if (detRes != null) {
            val invScaleX = srcW.toFloat() / innerW
            val invScaleY = srcH.toFloat() / innerH
            detRes.nativeBoxes.map { box ->
                val points = box.points
                val minX = Math.floor((minOf(minOf(points[0], points[2]), minOf(points[4], points[6])) - 8.0) * invScaleX.toDouble()).toInt()
                val minY = Math.floor((minOf(minOf(points[1], points[3]), minOf(points[5], points[7])) - 8.0) * invScaleY.toDouble()).toInt()
                val maxX = Math.ceil((maxOf(maxOf(points[0], points[2]), maxOf(points[4], points[6])) + 8.0) * invScaleX.toDouble()).toInt()
                val maxY = Math.ceil((maxOf(maxOf(points[1], points[3]), maxOf(points[5], points[7])) + 8.0) * invScaleY.toDouble()).toInt()
                val bounds = android.graphics.Rect(minX, minY, maxX, maxY)
                val scaledPoints = FloatArray(8)
                for (i in 0 until 8) {
                    scaledPoints[i] = points[i] * if (i % 2 == 0) invScaleX else invScaleY
                }
                val angle = 0f
                TextBlock("", bounds, angle, confidence = box.confidence)
            }
        } else emptyList<TextBlock>()

        // Red → orange expand by column axis:
        //   char-aware (J/O) | P INTERIOR_ENERGY+jump (L/N) | valley (V/W)
        val expandOptsP = ExpandOptions(
            maxFrac = 1.0f,
            enableJump = true,
            jumpFrac = 0.40f,
        )
        val valleyResults = when {
            usesPExpand(pipelineKey) -> rawB.map { tb ->
                val exp = ContentExpandUtils.expand(
                    odoBuffer.p.mat,
                    tb.boundingBox,
                    ContentExpandUtils.Mode.INTERIOR_ENERGY,
                    expandOptsP,
                )
                Pair(
                    exp,
                    mapOf(
                        "content_expand_mode" to S("INTERIOR_ENERGY"),
                        "content_expand_jump" to "true",
                        "content_expand_jump_frac" to "0.40",
                    ),
                )
            }
            usesCharAwareExpand(pipelineKey) || useCharAware -> rawB.map {
                NativeImageUtils.expandByCharacterAwareDiagnostic(odoBuffer.p.mat, it.boundingBox)
            }
            else -> rawB.map {
                NativeImageUtils.expandByValleyDiagnostic(odoBuffer.p.mat, it.boundingBox)
            }
        }
        val frags = valleyResults.map { it.first }

        val cons = OdometerOcrUtils.clusterRects(frags).sortedBy { it.left }
        val odoB = StringBuilder()
        val fBoxes = mutableListOf<android.graphics.Rect>()
        val jMeta = com.google.gson.JsonObject()
        when {
            usesPExpand(pipelineKey) -> {
                jMeta.addProperty("content_expand_mode", S("INTERIOR_ENERGY"))
                jMeta.addProperty("content_expand_jump", "true")
                jMeta.addProperty("content_expand_jump_frac", "0.40")
            }
            usesCharAwareExpand(pipelineKey) -> jMeta.addProperty("content_expand_mode", "char_aware")
            usesValleyExpand(pipelineKey) -> jMeta.addProperty("content_expand_mode", "valley")
        }
        jMeta.addProperty(
            "bin_selection",
            "PreferLen${OdometerTracking.digitCount(winnerRef.vehicle)}->Mean(+tailStrip)",
        )
        jMeta.addProperty("rec_feed", "source_border")
        jMeta.addProperty("final_pick", "preferBin+PreferLen")

        valleyResults.forEachIndexed { vIdx, res ->
            res.second.forEach { (k, v) -> jMeta.addProperty("${k}_${vIdx}", v) }
        }

        cons.forEachIndexed { bIdx, box ->
            val sL = box.left.coerceIn(0, odoBuffer.p.mat.cols() - 1)
            val sT = box.top.coerceIn(0, odoBuffer.p.mat.rows() - 1)
            val sR = box.right.coerceIn(sL + 1, odoBuffer.p.mat.cols())
            val sB = box.bottom.coerceIn(sT + 1, odoBuffer.p.mat.rows())
            val fed = feedOdoRoiToRecBuffer(
                odoBuffer.p.mat,
                sL, sT, sR, sB,
                experimentRecSet320x48,
                useSourceBorder = usesSourceBorderRec(pipelineKey),
            )
            jMeta.addProperty("rec_scale_$bIdx", "%.4f".format(fed.contentScale))
            jMeta.addProperty("rec_src_pad_px_$bIdx", fed.sourcePadPx)
            jMeta.addProperty(
                "rec_feed",
                if (usesSourceBorderRec(pipelineKey)) "source_border" else "black_pad_4px",
            )

            // Exact rec slice fed to recognizeNumeric (not the unused 4096 canvas).
            val (recB64, _) = OcrUtils.takeSnapshot(
                experimentRecSet320x48.c[fed.recCropId], null,
                fed.targetW, fed.targetH,
                emptyList(), null, experimentRecSet320x48,
            )
            if (recB64.isNotEmpty()) jMeta.addProperty("ocr_rec_thumb_$bIdx", recB64)

            val ocrR = if (recSession != null) {
                recSession.recognizeNumeric(experimentRecSet320x48.c[fed.recCropId].mat, allowDecimal = false)
            } else {
                paddleEngine.recognizeNumeric(experimentRecSet320x48.c[fed.recCropId])
            }
            experimentRecSet320x48.c[fed.recCropId].release()
            if (ocrR.debugText.isNotBlank()) { odoB.append(ocrR.debugText).append(" "); fBoxes.add(box) }
            ocrR.metadata.forEach { (k, v) -> jMeta.addProperty("${k}_${bIdx}", v) }
            }

            currentOdoStr = odoB.toString().trim()
            val anns = mutableListOf<SnapshotAnnotation>()
            rawB.forEach { b -> anns.add(SnapshotAnnotation(b.boundingBox.left, b.boundingBox.top, b.boundingBox.right, b.boundingBox.bottom, Shape.RECTANGLE, AnnYuv.RED, 2)) }
            fBoxes.forEach { b -> anns.add(SnapshotAnnotation(b.left, b.top, b.right, b.bottom, Shape.RECTANGLE, AnnYuv.ORANGE, 2)) }

            val (sB64, ts) = OcrUtils.takeSnapshot(odoBuffer.p, null, 320, 48, anns, null, NativePaddleEngine.bufferSetA)
            currentThumb = sB64
            if (stage == S("Raw") || stage.contains("80%")) {
                val (plainB64, _) = OcrUtils.takeSnapshot(odoBuffer.p, null, 320, 48, emptyList(), null, NativePaddleEngine.bufferSetA)
                stageMeta["plain_thumb"] = plainB64
                if (useCharAware && valleyResults.isNotEmpty()) {
                    stageMeta["run_hist"] = generateRunLengthHistogramB64(valleyResults[0].second["charaware_run_hist"])
                }
            }
            tSnTotal += ts
            jMeta.entrySet().forEach { e -> stageMeta[e.key] = e.value.asString }
            }
        val tL = System.currentTimeMillis() - tS0
        allOdo.add(currentOdoStr)
        lastThumb = currentThumb

        val plainImg = if (stageMeta.containsKey("plain_thumb")) "<img src='data:image/jpeg;base64,${stageMeta["plain_thumb"]}'><br>" else ""
        val histImg = if (stageMeta.containsKey("run_hist")) "<br><small>Run-Length Histogram:</small><br><img src='data:image/jpeg;base64,${stageMeta["run_hist"]}'>" else ""
        val hT = if (stageMeta.containsKey("before_hist")) {
        "<table style='width:100%; border:none;'><tr style='border:none;'><td style='border:none; padding:1px;'><img src='data:image/jpeg;base64,${stageMeta["before_hist"]}'><br><small>Before</small></td><td style='border:none; padding:1px;'><img src='data:image/jpeg;base64,${stageMeta["after_hist"]}'><br><small>After</small></td></tr></table>"
        } else ""

        if (stage == S("Bin") && stageMeta.containsKey("best_plain_pre")) {
            val preCleanPlain = stageMeta["best_plain_pre"] ?: ""
            val preCleanAnnot = stageMeta["best_annotated_pre"] ?: ""
            val preRollingPlain = stageMeta["best_plain_pre_rolling"] ?: ""
            val postCleanPlain = stageMeta["best_plain_post"] ?: ""
            val postCleanAnnot = stageMeta["best_annotated_post"] ?: ""

            htmlOutput.append("<div class='ocr-step'><b>$stage:</b> ($tL ms)<br>")
            htmlOutput.append("<b>Pre-Cleaned (Binarized Only):</b><br>")
            if (preCleanPlain.isNotEmpty()) htmlOutput.append("<img src='data:image/jpeg;base64,$preCleanPlain'><br>")
            if (preCleanAnnot.isNotEmpty()) htmlOutput.append("<img src='data:image/jpeg;base64,$preCleanAnnot'><br>")
            if (preRollingPlain.isNotEmpty()) {
                htmlOutput.append("<b>Pre-Rolling (After Size Filter, Before Rolling Filter):</b><br>")
                htmlOutput.append("<img src='data:image/jpeg;base64,$preRollingPlain'><br>")
            }
            htmlOutput.append("<b>Post-Cleaned (OCR Input):</b><br>")
            if (postCleanPlain.isNotEmpty()) htmlOutput.append("<img src='data:image/jpeg;base64,$postCleanPlain'><br>")
            if (postCleanAnnot.isNotEmpty()) htmlOutput.append("<img src='data:image/jpeg;base64,$postCleanAnnot'><br>")
            htmlOutput.append("$histImg$hT${trialsHtmlStr}<br>$currentOdoStr</div>")
        } else {
            val thumbImg = if (lastThumb.isNotEmpty()) "<img src='data:image/jpeg;base64,$lastThumb'>" else ""
            // Rec slices sent to recognizeNumeric (Raw: ocr_rec_thumb_*; Bin: trial_*_ocr_rec_thumb_*).
            val recBufHtml = buildString {
                val recKeys = stageMeta.keys.filter {
                    it.startsWith("ocr_rec_thumb_") || it.contains("ocr_rec_thumb_")
                }.sorted()
                if (recKeys.isNotEmpty()) {
                    append("<br><small>OCR rec buffers (exact input to recognizeNumeric):</small><br>")
                    recKeys.forEach { k ->
                        val b64 = stageMeta[k] ?: return@forEach
                        if (b64.length < 32) return@forEach
                        append("<img src='data:image/jpeg;base64,$b64' style='margin:2px;border:1px solid #888;' title='$k'>")
                    }
                }
            }
            htmlOutput.append("<div class='ocr-step'><b>$stage:</b> ($tL ms)<br>$plainImg$thumbImg$histImg$hT${trialsHtmlStr}$recBufHtml<br>$currentOdoStr</div>")
        }

        val sObj = com.google.gson.JsonObject()
        sObj.addProperty("text", currentOdoStr)
        sObj.addProperty("time", tL)
        stageMeta.forEach { (k, v) ->
            // Keep ocr_rec_thumb_* in JSON for debug; skip only huge trial HTML/hist dumps.
            if (k != "best_plain_pre" && k != "best_plain_pre_rolling" && k != "best_annotated_pre" && k != "best_plain_post" && k != "best_annotated_post" &&
                k != "trials_html" && k != "before_hist" && k != "after_hist") {
                sObj.addProperty(k, v)
            }
        }
        jsonStages.add(stage, sObj)
        steps.add(OcrStepResult(stage, lastThumb, null, currentOdoStr, emptyList(), emptyList(), null, null, stageMeta.toMap()))

    }

    val bestOdo = OdometerOcrUtils.pickBestOdometer(
        steps,
        preferredLen = preferredDigitLen,
        allowLenPlusOne = allowLenPlusOne,
        preferBin = true,
    )
    val result = OcrHarnessResult(
        displayName,
        htmlOutput.toString(),
        com.google.gson.JsonObject().apply { add("stages", jsonStages) },
        bestOdo,
        lastThumb,
        System.currentTimeMillis() - tH0,
        tSnTotal,
        extraImages,
    )
    report[displayName] = result
    targetRefMap[displayName] = RefinementTrace(displayName, System.currentTimeMillis() - tH0, steps)
}
