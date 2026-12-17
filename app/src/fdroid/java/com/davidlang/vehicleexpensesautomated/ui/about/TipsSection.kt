package com.davidlang.vehicleexpensesautomated.ui.about

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.davidlang.vehicleexpensesautomated.ui.util.S

private const val PAYPAL_URL = "https://paypal.me/todlang"
private const val ZELLE_ADDRESS = "david@lang.hm"

/** F-Droid and sideload flavors (arm64, armv7, x86_64): optional tips by PayPal or Zelle. */
@Composable
fun TipsSection() {
    val context = LocalContext.current
    Spacer(modifier = Modifier.height(24.dp))
    Text(S("Tips"), style = MaterialTheme.typography.titleMedium)
    Text(S("Every feature works without a tip."))
    Spacer(modifier = Modifier.height(8.dp))
    Button(onClick = { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(PAYPAL_URL))) }) {
        Text(S("PayPal"))
    }
    OutlinedButton(
        onClick = {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText(S("Zelle"), ZELLE_ADDRESS))
            Toast.makeText(context, S("Zelle address copied"), Toast.LENGTH_SHORT).show()
        },
    ) {
        Text(S("Zelle: %1\$s", ZELLE_ADDRESS))
    }
}
