package com.davidlang.vehicleexpensesautomated.ui.experiment

import android.util.Log
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import com.davidlang.vehicleexpensesautomated.ui.util.S

private const val TAG = "MultiScaleDetUI"

/**
 * Multi-domain multi-scale det (full square + horizontal stripes, multi-model columns).
 * Jobs run on [ExperimentJobRunner] + FGS so leaving the screen does not cancel.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExperimentMultiScaleDetScreen(
    navController: NavHostController,
    autoStart: Boolean = false,
    /** Deep link auto=selected — multi-domain coverage sample. */
    autoSelectedSample: Boolean = false,
) {
    val context = LocalContext.current
    val jobState by ExperimentJobRunner.state.collectAsState()

    var includeLargeGeoms by remember { mutableStateOf(true) }

    val photos = remember { MultiScaleDetRunner.collectPhotos(context) }
    val counts = remember(photos) { MultiScaleDetRunner.countByDomain(photos) }
    val arch = remember { MultiScaleDetRunner.modelArchForDevice() }
    val models = remember(arch) {
        MultiScaleDetRunner.effectiveModels(context, arch)
    }
    val geometries = if (includeLargeGeoms) MultiScaleDetRunner.FULL_GEOMETRIES else MultiScaleDetRunner.VALIDATION_GEOMETRIES

    val selectedMultiOnDevice = remember(photos) {
        val want = SelectedSamplePhotos.MULTI_SCALE_ALL.toSet()
        photos.count { it.displayName in want || it.file.name in want }
    }
    val selectedPumpOnDevice = remember(photos) {
        val want = SelectedSamplePhotos.PUMP.toSet()
        photos.count { it.displayName in want || it.file.name in want }
    }
    val selectedDashOnDevice = remember(photos) {
        val want = SelectedSamplePhotos.DASH.toSet()
        photos.count { it.displayName in want || it.file.name in want }
    }

    val running = jobState.active && jobState.kind == "multi_scale_det"
    val status = when {
        running -> jobState.status
        jobState.kind == "multi_scale_det" && jobState.status == "done" ->
            S("Done → %1\$s", jobState.resultPath)
        jobState.kind == "multi_scale_det" && jobState.status == "failed" ->
            S("FAILED: %1\$s", jobState.error)
        else -> S("Ready — Multi-scale det (squares + horizontal stripes, multi-model)")
    }

    fun startJob(
        maxPhotos: Int? = null,
        allowNames: Collection<String>? = null,
        allowDomains: Set<String>? = null,
    ) {
        val ok = ExperimentJobRunner.start(context, kind = "multi_scale_det") { progress, log, statusLine ->
            statusLine("running multi_scale_det")
            val res = MultiScaleDetRunner.run(
                context = context,
                maxPhotos = maxPhotos,
                allowNames = allowNames,
                allowDomains = allowDomains,
                includeLargeGeoms = includeLargeGeoms,
                onLog = log,
                onProgress = progress,
            )
            statusLine("done")
            res.jsonFile.absolutePath
        }
        if (!ok) {
            Log.w(TAG, "could not start — another experiment job is running")
        }
    }

    fun startSelectedMulti() {
        startJob(
            maxPhotos = null,
            allowNames = SelectedSamplePhotos.MULTI_SCALE_ALL,
        )
    }

    fun startSmoke1PerDomain() {
        val smokeNames = photos.groupBy { it.domain }
            .values
            .mapNotNull { it.firstOrNull()?.displayName }
        startJob(
            maxPhotos = 3,
            allowNames = smokeNames,
        )
    }

    fun startExpenseOnly() {
        startJob(
            maxPhotos = null,
            allowNames = SelectedSamplePhotos.EXPENSE,
            allowDomains = setOf("expense"),
        )
    }

    // auto=1 is 1 photo per domain smoke. auto=selected is multi-domain sample.
    androidx.compose.runtime.LaunchedEffect(autoStart, autoSelectedSample) {
        if (ExperimentJobRunner.isRunning()) return@LaunchedEffect
        when {
            autoSelectedSample -> startSelectedMulti()
            autoStart -> startSmoke1PerDomain()
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
    ) {
        Text(
            S("Multi-Scale Det (Full + Horizontal Stripes) Multi-Model"),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
        )
        Text(status, style = MaterialTheme.typography.bodyMedium)
        Text(
            "arch=$arch · models=${models.map { it.id }.joinToString().ifEmpty { "missing" }}\n" +
                "Geometries: ${geometries.map { it.label }.joinToString()}\n" +
                "Photos: pump=${counts["pump"] ?: 0}, dash=${counts["dash"] ?: 0}, expense=${counts["expense"] ?: 0} (total ${photos.size}) · " +
                "PP-OCRv6_medium_det skips 4096×4096 (uses 4096×1024 5-strip overlap) · " +
                "Continuous ProcessMemProbe sampling · FGS background-safe",
            style = MaterialTheme.typography.labelSmall,
        )

        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Switch(
                checked = includeLargeGeoms,
                onCheckedChange = { includeLargeGeoms = it },
                enabled = !running,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                "Include >1024 geometries (2048, 4096, stripes up to 4096×1024)",
                style = MaterialTheme.typography.bodySmall,
            )
        }

        if (running) {
            Spacer(Modifier.height(8.dp))
            Text(jobState.current, style = MaterialTheme.typography.labelMedium)
            LinearProgressIndicator(
                progress = { jobState.progress },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (jobState.detail.isNotEmpty() && jobState.kind == "multi_scale_det") {
            Text(
                jobState.detail,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.secondary,
            )
        }

        Spacer(Modifier.height(12.dp))
        Button(
            onClick = { startSelectedMulti() },
            enabled = !ExperimentJobRunner.isRunning() && selectedMultiOnDevice > 0 && models.isNotEmpty(),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                S("Selected Multi-Domain Sample (%1\$s; on device %2\$s)", SelectedSamplePhotos.MULTI_SCALE_ALL.size, selectedMultiOnDevice),
                fontWeight = FontWeight.Bold,
            )
        }
        Button(
            onClick = { startExpenseOnly() },
            enabled = !ExperimentJobRunner.isRunning() && (counts["expense"] ?: 0) > 0 && models.isNotEmpty(),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(S("Expense Only (Magazine: PXL_20260809_094107925.jpg)"))
        }
        Button(
            onClick = { startSmoke1PerDomain() },
            enabled = !ExperimentJobRunner.isRunning() && photos.isNotEmpty() && models.isNotEmpty(),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(S("Smoke (1 photo per domain = %1\$s photos)", minOf(3, photos.size)))
        }
        Button(
            onClick = {
                startJob(
                    maxPhotos = null,
                    allowNames = SelectedSamplePhotos.PUMP,
                    allowDomains = setOf("pump"),
                )
            },
            enabled = !ExperimentJobRunner.isRunning() && selectedPumpOnDevice > 0 && models.isNotEmpty(),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(S("Selected Pump sample (%1\$s; on device %2\$s)", SelectedSamplePhotos.PUMP.size, selectedPumpOnDevice))
        }
        Button(
            onClick = {
                startJob(
                    maxPhotos = null,
                    allowNames = SelectedSamplePhotos.DASH,
                    allowDomains = setOf("dash"),
                )
            },
            enabled = !ExperimentJobRunner.isRunning() && selectedDashOnDevice > 0 && models.isNotEmpty(),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(S("Selected Dash sample (%1\$s; on device %2\$s)", SelectedSamplePhotos.DASH.size, selectedDashOnDevice))
        }
        Button(
            onClick = { startJob(null) },
            enabled = !ExperimentJobRunner.isRunning() && photos.isNotEmpty() && models.isNotEmpty(),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(S("Run all collected photos (%1\$s)", photos.size))
        }

        Spacer(Modifier.height(8.dp))
        Text(
            S("Deep link: vehicleexpenses://experiment/multiscale_det ") +
                "(auto=1 smoke, auto=selected multi-domain sample). Reports: …/multi_scale_det_reports/.",
            style = MaterialTheme.typography.labelSmall,
        )
    }
}
