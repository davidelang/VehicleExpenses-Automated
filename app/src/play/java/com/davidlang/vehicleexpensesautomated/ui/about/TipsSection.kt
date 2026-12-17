package com.davidlang.vehicleexpensesautomated.ui.about

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.ConsumeParams
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import com.davidlang.vehicleexpensesautomated.ui.util.S

private val TIP_IDS = listOf("tip_small", "tip_medium", "tip_large")

private enum class TipStatus { NONE, LOADING, THANKS, PENDING, CANCELLED, UNAVAILABLE }

/** A tip product as shown: Play's product name and Play's localized price. */
private data class TipChoice(val details: ProductDetails, val label: String)

/**
 * Play flavor only: optional tips through Google Play Billing (tip_small, tip_medium, tip_large;
 * one-time consumables, consumed after purchase so a tip can be given again).
 * Billing connects only when the user taps Tip, or when About opens with a tip purchase that an
 * earlier run did not finish (for example one that was pending).
 */
@Composable
fun TipsSection() {
    val context = LocalContext.current
    val activity = remember(context) { findActivity(context) }
    var choices by remember { mutableStateOf(emptyList<TipChoice>()) }
    var status by remember { mutableStateOf(TipStatus.NONE) }
    val tips = remember(activity) { activity?.let { PlayTips(it) { c, s -> choices = c; status = s } } }

    DisposableEffect(tips) {
        tips?.finishUnfinishedTip()
        onDispose { tips?.close() }
    }

    Spacer(modifier = Modifier.height(24.dp))
    Text(S("Tips"), style = MaterialTheme.typography.titleMedium)
    Text(S("Every feature works without a tip."))
    Spacer(modifier = Modifier.height(8.dp))
    if (choices.isEmpty()) {
        Button(onClick = { tips?.showTips() }, enabled = tips != null && status != TipStatus.LOADING) {
            Text(S("Tip"))
        }
    }
    for (choice in choices) {
        OutlinedButton(onClick = { tips?.buy(choice.details) }, modifier = Modifier.fillMaxWidth()) {
            Text(choice.label)
        }
    }
    val message = when (status) {
        TipStatus.NONE, TipStatus.LOADING -> null
        TipStatus.THANKS -> S("Thank you for your tip!")
        TipStatus.PENDING -> S("Your tip is pending until the payment completes.")
        TipStatus.CANCELLED -> S("Tip cancelled.")
        TipStatus.UNAVAILABLE -> S("Tips are not available right now.")
    }
    if (message != null) {
        Spacer(modifier = Modifier.height(8.dp))
        Text(message)
    }
    Spacer(modifier = Modifier.height(16.dp))
    Text(S("Google Play Billing"), style = MaterialTheme.typography.bodySmall)
}

private fun findActivity(context: Context): Activity? {
    var current: Context? = context
    while (current is ContextWrapper) {
        if (current is Activity) return current
        val next = current.baseContext
        if (next === current) return null
        current = next
    }
    return null
}

private class PlayTips(
    private val activity: Activity,
    private val onChange: (List<TipChoice>, TipStatus) -> Unit,
) {
    private var billing: BillingClient? = null
    private var closed = false
    private var choices = emptyList<TipChoice>()
    private var status = TipStatus.NONE

    /** Connects only to finish a tip purchase left over from an earlier run; shows nothing otherwise. */
    fun finishUnfinishedTip() {
        val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_UNFINISHED, false)) return
        connect { client ->
            queryOwned(client) { unfinished ->
                if (!unfinished) {
                    prefs.edit().remove(KEY_UNFINISHED).apply()
                    close()
                }
            }
        }
    }

    fun showTips() {
        set(choices, TipStatus.LOADING)
        val client = billing
        when {
            client == null -> connect { ready ->
                queryTips(ready)
                queryOwned(ready) {}
            }
            client.isReady -> {
                queryTips(client)
                queryOwned(client) {}
            }
            else -> set(emptyList(), TipStatus.UNAVAILABLE)
        }
    }

    fun buy(details: ProductDetails) {
        val client = billing ?: return
        val offer = details.oneTimePurchaseOfferDetailsList?.firstOrNull()?.offerToken
            ?: details.oneTimePurchaseOfferDetails?.offerToken
        val product = BillingFlowParams.ProductDetailsParams.newBuilder()
            .setProductDetails(details)
            .apply { if (!offer.isNullOrBlank()) setOfferToken(offer) }
            .build()
        val flow = BillingFlowParams.newBuilder().setProductDetailsParamsList(listOf(product)).build()
        markUnfinished()
        val result = client.launchBillingFlow(activity, flow)
        when (result.responseCode) {
            BillingClient.BillingResponseCode.OK -> Unit
            BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED -> queryOwned(client) {}
            else -> {
                clearUnfinished()
                set(choices, TipStatus.UNAVAILABLE)
            }
        }
    }

    fun close() {
        closed = true
        billing?.endConnection()
        billing = null
    }

    private fun connect(onReady: (BillingClient) -> Unit) {
        val client = BillingClient.newBuilder(activity)
            .setListener { result, purchases -> onPurchasesUpdated(result, purchases) }
            .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
            .build()
        billing = client
        try {
            client.startConnection(object : BillingClientStateListener {
                override fun onBillingSetupFinished(result: BillingResult) {
                    onMain {
                        if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                            onReady(client)
                        } else {
                            set(emptyList(), TipStatus.UNAVAILABLE)
                        }
                    }
                }

                override fun onBillingServiceDisconnected() {}
            })
        } catch (_: Throwable) {
            set(emptyList(), TipStatus.UNAVAILABLE)
        }
    }

    private fun onPurchasesUpdated(result: BillingResult, purchases: List<Purchase>?) {
        onMain {
            when (result.responseCode) {
                BillingClient.BillingResponseCode.OK -> purchases.orEmpty().forEach { handle(it) }
                BillingClient.BillingResponseCode.USER_CANCELED -> {
                    clearUnfinished()
                    set(choices, TipStatus.CANCELLED)
                }
                BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED -> billing?.let { c -> queryOwned(c) {} }
                else -> {
                    clearUnfinished()
                    set(choices, TipStatus.UNAVAILABLE)
                }
            }
        }
    }

    private fun queryTips(client: BillingClient) {
        val products = TIP_IDS.map { id ->
            QueryProductDetailsParams.Product.newBuilder()
                .setProductId(id)
                .setProductType(BillingClient.ProductType.INAPP)
                .build()
        }
        val params = QueryProductDetailsParams.newBuilder().setProductList(products).build()
        client.queryProductDetailsAsync(params) { result, queryResult ->
            onMain {
                val details = queryResult.productDetailsList.orEmpty()
                    .filter { it.productId in TIP_IDS }
                    .sortedBy { TIP_IDS.indexOf(it.productId) }
                if (result.responseCode != BillingClient.BillingResponseCode.OK || details.isEmpty()) {
                    set(emptyList(), TipStatus.UNAVAILABLE)
                } else {
                    val shown = details.map { d ->
                        val price = d.oneTimePurchaseOfferDetails?.formattedPrice
                        val name = d.name.ifBlank { d.productId }
                        TipChoice(d, if (price.isNullOrBlank()) name else S("%1\$s (%2\$s)", name, price))
                    }
                    set(shown, TipStatus.NONE)
                }
            }
        }
    }

    /** Finishes owned tip purchases; [done] gets true while one is still pending. */
    private fun queryOwned(client: BillingClient, done: (pending: Boolean) -> Unit) {
        val params = QueryPurchasesParams.newBuilder()
            .setProductType(BillingClient.ProductType.INAPP)
            .build()
        client.queryPurchasesAsync(params) { result, purchases ->
            onMain {
                if (result.responseCode != BillingClient.BillingResponseCode.OK) {
                    done(true)
                    return@onMain
                }
                val tips = purchases.filter { p -> p.products.any { it in TIP_IDS } }
                tips.filter { it.purchaseState == Purchase.PurchaseState.PURCHASED }.forEach { finishTip(client, it) }
                val pending = tips.any { it.purchaseState == Purchase.PurchaseState.PENDING }
                if (pending) set(choices, TipStatus.PENDING)
                done(pending)
            }
        }
    }

    private fun handle(purchase: Purchase) {
        when (purchase.purchaseState) {
            Purchase.PurchaseState.PURCHASED -> billing?.let { finishTip(it, purchase) }
            Purchase.PurchaseState.PENDING -> set(choices, TipStatus.PENDING)
            else -> Unit
        }
    }

    /** Acknowledge, then consume, so the same tip can be bought again. */
    private fun finishTip(client: BillingClient, purchase: Purchase) {
        val token = purchase.purchaseToken
        val consume = {
            client.consumeAsync(ConsumeParams.newBuilder().setPurchaseToken(token).build()) { result, _ ->
                onMain {
                    if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                        clearUnfinished()
                        set(choices, TipStatus.THANKS)
                    }
                }
            }
        }
        if (purchase.isAcknowledged) {
            consume()
        } else {
            val ack = AcknowledgePurchaseParams.newBuilder().setPurchaseToken(token).build()
            client.acknowledgePurchase(ack) { consume() }
        }
    }

    private fun markUnfinished() {
        activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_UNFINISHED, true).apply()
    }

    private fun clearUnfinished() {
        activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY_UNFINISHED).apply()
    }

    private fun set(newChoices: List<TipChoice>, newStatus: TipStatus) {
        choices = newChoices
        status = newStatus
        if (!closed) onChange(choices, status)
    }

    private fun onMain(block: () -> Unit) {
        activity.runOnUiThread { if (!closed) block() }
    }

    private companion object {
        const val PREFS = "play_tips"
        const val KEY_UNFINISHED = "unfinished"
    }
}
