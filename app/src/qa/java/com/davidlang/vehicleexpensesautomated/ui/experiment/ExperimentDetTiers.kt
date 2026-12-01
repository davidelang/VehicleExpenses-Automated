package com.davidlang.vehicleexpensesautomated.ui.experiment

import android.content.Context
import android.util.Log
import com.baidu.paddle.lite.MobileConfig
import com.baidu.paddle.lite.PaddlePredictor
import com.baidu.paddle.lite.PowerMode
import com.davidlang.vehicleexpensesautomated.ui.util.NativePaddleEngine

/**
 * Replace **det tiers only** with an experiment nb. Rec models stay production.
 * `product_det` is `paddle/exp_det_ab/`. Any other id is a bundled det under
 * `paddle/exp_models/det/`. Call [restoreProductionDetTiers] after the column.
 *
 * @param assetBase name without arch/`.nb`, e.g. `product_det` or `PP-OCRv5_mobile_det`
 */
fun NativePaddleEngine.Companion.loadExperimentDetTiers(context: Context, assetBase: String) {
    val arch = modelArchForPrimaryAbi()
    val asset = if (assetBase == "product_det") {
        "paddle/exp_det_ab/${assetBase}_$arch.nb"
    } else {
        "paddle/exp_models/det/${assetBase}_$arch.nb"
    }
    val detPath = materializeModel(context, asset, "Missing experiment model $asset")
    Log.i("PaddleLite", "loadExperimentDetTiers base=$assetBase arch=$arch → $detPath")
    for ((scale, p) in sharedTiers.toList()) {
        releasePredictor(p, "swap_det_tier_$scale")
        sharedTiers.remove(scale)
    }
    val config = MobileConfig()
    config.setThreads(4)
    config.setPowerMode(PowerMode.LITE_POWER_NO_BIND)
    TIER_SCALES.forEach { scale ->
        config.setModelFromFile(detPath)
        val p = PaddlePredictor.createPaddlePredictor(config)
            ?: throw IllegalStateException("createPaddlePredictor exp det null scale=$scale")
        p.getInput(0).resize(longArrayOf(1, 1, scale.toLong(), scale.toLong()))
        sharedTiers[scale] = p
        sharedTiersInt8.getOrPut(scale) { ByteArray(1 * scale * scale) }
    }
    activeProductPathId = "exp_det_$assetBase"
    // activeProductDir left as production rec pack
}

/** Reload production det tiers (keeps current [activeProductDir] rec pack). */
fun NativePaddleEngine.Companion.restoreProductionDetTiers(context: Context) {
    val arch = modelArchForPrimaryAbi()
    val prodDir = activeProductDir
    val prodAsset = "paddle/$prodDir/det_$arch.nb"
    val detPath = materializeModel(context, prodAsset, "Missing production model $prodAsset")
    Log.i("PaddleLite", "restoreProductionDetTiers dir=$prodDir → $detPath")
    for ((scale, p) in sharedTiers.toList()) {
        releasePredictor(p, "restore_det_tier_$scale")
        sharedTiers.remove(scale)
    }
    val config = MobileConfig()
    config.setThreads(4)
    config.setPowerMode(PowerMode.LITE_POWER_NO_BIND)
    TIER_SCALES.forEach { scale ->
        config.setModelFromFile(detPath)
        val p = PaddlePredictor.createPaddlePredictor(config)
            ?: throw IllegalStateException("createPaddlePredictor prod det null scale=$scale")
        p.getInput(0).resize(longArrayOf(1, 1, scale.toLong(), scale.toLong()))
        sharedTiers[scale] = p
        sharedTiersInt8.getOrPut(scale) { ByteArray(1 * scale * scale) }
    }
    activeProductPathId = productPathIdForDir(prodDir)
}

/**
 * Det predictors kept for one pump run.
 * [pointActiveDetTiers] installs them without [PaddlePredictor.createPaddlePredictor]
 * and without releasing the set that was active.
 */
internal data class HeldDetTiers(
    val predictors: Map<Int, PaddlePredictor>,
    val pathId: String,
)

private fun experimentDetAsset(assetBase: String): String {
    val arch = NativePaddleEngine.modelArchForPrimaryAbi()
    return if (assetBase == "product_det") {
        "paddle/exp_det_ab/${assetBase}_$arch.nb"
    } else {
        "paddle/exp_models/det/${assetBase}_$arch.nb"
    }
}

/** Snapshot of the predictors [NativePaddleEngine.Companion.loadProductionModels] installed. */
internal fun NativePaddleEngine.Companion.captureActiveDetTiers(): HeldDetTiers =
    HeldDetTiers(sharedTiers.toMap(), activeProductPathId)

/**
 * Make [held] the active det tiers. Does not create or release predictors.
 * The previous set stays alive in whatever [HeldDetTiers] still points at it.
 */
internal fun NativePaddleEngine.Companion.pointActiveDetTiers(held: HeldDetTiers) {
    sharedTiers.clear()
    sharedTiers.putAll(held.predictors)
    for (scale in held.predictors.keys) {
        sharedTiersInt8.getOrPut(scale) { ByteArray(1 * scale * scale) }
    }
    activeProductPathId = held.pathId
    Log.i("PaddleLite", "pointActiveDetTiers path=${held.pathId} tiers=${held.predictors.keys} (no create)")
}

/**
 * Build experiment det tiers once. Does not install them and does not release
 * the predictors already in [NativePaddleEngine.Companion.sharedTiers].
 */
internal fun NativePaddleEngine.Companion.createHeldExperimentDetTiers(
    context: Context,
    assetBase: String,
): HeldDetTiers {
    val asset = experimentDetAsset(assetBase)
    val detPath = materializeModel(context, asset, "Missing experiment model $asset")
    Log.i("PaddleLite", "createHeldExperimentDetTiers base=$assetBase → $detPath")
    val config = MobileConfig()
    config.setThreads(4)
    config.setPowerMode(PowerMode.LITE_POWER_NO_BIND)
    val built = LinkedHashMap<Int, PaddlePredictor>()
    try {
        TIER_SCALES.forEach { scale ->
            config.setModelFromFile(detPath)
            val p = PaddlePredictor.createPaddlePredictor(config)
                ?: throw IllegalStateException("createPaddlePredictor exp det null scale=$scale")
            p.getInput(0).resize(longArrayOf(1, 1, scale.toLong(), scale.toLong()))
            built[scale] = p
        }
    } catch (t: Throwable) {
        for ((scale, pred) in built) {
            try {
                releasePredictor(pred, "held_det_tier_$scale")
            } catch (_: Throwable) {
            }
        }
        throw t
    }
    return HeldDetTiers(built, "exp_det_$assetBase")
}

/** Free a held set that is not the active map. Point production back first. */
internal fun NativePaddleEngine.Companion.releaseHeldDetTiers(held: HeldDetTiers) {
    val live = sharedTiers.values.toSet()
    for ((scale, pred) in held.predictors) {
        if (pred in live) {
            throw IllegalStateException("releaseHeldDetTiers still active scale=$scale path=${held.pathId}")
        }
        releasePredictor(pred, "held_det_tier_$scale")
    }
}
