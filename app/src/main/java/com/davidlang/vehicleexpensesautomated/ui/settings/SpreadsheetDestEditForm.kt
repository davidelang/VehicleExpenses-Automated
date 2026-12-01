package com.davidlang.vehicleexpensesautomated.ui.settings

import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.browser.customtabs.CustomTabsIntent
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.davidlang.vehicleexpensesautomated.data.sync.DriveAuthRecovery
import com.davidlang.vehicleexpensesautomated.data.sync.DriveRecoverableAuthException
import com.davidlang.vehicleexpensesautomated.data.sync.GoogleSheetsClient
import com.davidlang.vehicleexpensesautomated.data.sync.SheetsAuthRecovery
import com.davidlang.vehicleexpensesautomated.data.sync.SheetsRecoverableAuthException
import com.davidlang.vehicleexpensesautomated.data.sync.SpreadsheetDestination
import com.davidlang.vehicleexpensesautomated.data.sync.SpreadsheetProvider
import com.davidlang.vehicleexpensesautomated.data.sync.SyncDestinationStore
import com.davidlang.vehicleexpensesautomated.data.sync.SyncFailureStore
import com.davidlang.vehicleexpensesautomated.data.sync.SyncFrequencyUi
import com.davidlang.vehicleexpensesautomated.data.sync.SyncRateLimit
import com.davidlang.vehicleexpensesautomated.data.sync.TabularOtherProviderCatalog
import com.davidlang.vehicleexpensesautomated.ui.util.SyncSetupDocs
import com.davidlang.vehicleexpensesautomated.BuildConfig
import com.davidlang.vehicleexpensesautomated.data.sync.tabular.internal.FirebaseTabularConfig
import com.davidlang.vehicleexpensesautomated.data.sync.tabular.internal.ZohoSheetConfig
import org.json.JSONObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.davidlang.vehicleexpensesautomated.ui.util.S

@Composable
internal fun SpreadsheetDestEditForm(
    destId: String,
    totalDestCount: Int,
    store: SyncDestinationStore,
    viewModel: SpreadsheetSyncViewModel,
    onBack: () -> Unit,
    onRemoved: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val isNew = destId.startsWith("new")
    val newProvider = TabularOtherProviderCatalog.providerFromNewDestId(destId)
        ?: when (destId) {
            "new:excel-graph", "new:excel" -> SpreadsheetProvider.EXCEL_GRAPH // legacy: new:excel
            "new:ethercalc" -> SpreadsheetProvider.ETHERCALC
            else -> SpreadsheetProvider.GOOGLE_SHEETS
        }
    val existing = remember(destId) {
        if (isNew) null else store.allSpreadsheet().find { it.id == destId }
    }
    val provider = existing?.provider ?: newProvider

    var id by remember { mutableStateOf(existing?.id ?: java.util.UUID.randomUUID().toString()) }
    var targetId by remember { mutableStateOf(existing?.targetId ?: "") }
    var targetUrl by remember {
        mutableStateOf(
            existing?.let { dest ->
                dest.targetUrl.ifBlank {
                    if (dest.targetId.isNotBlank()) {
                        GoogleSheetsClient.spreadsheetUrlFromId(dest.targetId)
                    } else {
                        ""
                    }
                }
            } ?: "",
        )
    }
    var configJson by remember { mutableStateOf(existing?.configJson ?: "") }
    val rowDbInitial = remember(destId, existing?.configJson) {
        hydrateRowDbFormFields(existing?.configJson.orEmpty(), existing?.targetUrl.orEmpty(), provider)
    }
    var rowDbBaseUrl by remember { mutableStateOf(rowDbInitial.baseUrl) }
    var rowDbToken by remember { mutableStateOf(rowDbInitial.token) }
    var rowDbDatabaseId by remember { mutableStateOf(rowDbInitial.databaseId) }
    var rowDbProjectId by remember { mutableStateOf(rowDbInitial.projectId) }
    var rowDbBaseId by remember { mutableStateOf(rowDbInitial.baseId) }
    var rowDbVehiclesTableId by remember { mutableStateOf(rowDbInitial.vehiclesTableId) }
    var rowDbExpensesTableId by remember { mutableStateOf(rowDbInitial.expensesTableId) }
    var rowDbFuelTableIds by remember { mutableStateOf(rowDbInitial.fuelTableIds) }
    val firebaseInitial = remember(destId, existing?.configJson) {
        FirebaseTabularConfig.hydrateFormState(existing?.configJson.orEmpty(), existing?.targetUrl.orEmpty())
    }
    var firebaseProjectId by remember { mutableStateOf(firebaseInitial.projectId) }
    var firebaseToken by remember { mutableStateOf(firebaseInitial.token) }
    var firebaseVehiclesCollection by remember { mutableStateOf(firebaseInitial.vehiclesCollection) }
    var firebaseExpensesCollection by remember { mutableStateOf(firebaseInitial.expensesCollection) }
    var firebaseFuelCollections by remember { mutableStateOf(firebaseInitial.fuelCollections) }
    val zohoInitial = remember(destId, existing?.configJson) {
        ZohoSheetConfig.hydrateFormState(existing?.configJson.orEmpty(), existing?.targetId.orEmpty())
    }
    var zohoWorkbookId by remember { mutableStateOf(zohoInitial.workbookId) }
    var zohoClientId by remember { mutableStateOf(zohoInitial.clientId) }
    var zohoClientSecret by remember { mutableStateOf(zohoInitial.clientSecret) }
    var zohoAccessToken by remember { mutableStateOf(zohoInitial.accessToken) }
    var zohoRefreshToken by remember { mutableStateOf(zohoInitial.refreshToken) }
    var zohoApiDomain by remember { mutableStateOf(zohoInitial.apiDomain) }
    var zohoAccountsServer by remember { mutableStateOf(zohoInitial.accountsServer) }
    var zohoVehiclesSheet by remember { mutableStateOf(zohoInitial.vehiclesSheet) }
    var zohoExpensesSheet by remember { mutableStateOf(zohoInitial.expensesSheet) }
    var zohoFuelSheets by remember { mutableStateOf(zohoInitial.fuelSheets) }
    var displayName by remember { mutableStateOf(existing?.displayName ?: "") }
    var accountHint by remember {
        mutableStateOf(
            existing?.accountHint ?: when (provider) {
                SpreadsheetProvider.EXCEL_GRAPH -> viewModel.msAuth.getPersistedAccountEmail().orEmpty()
                SpreadsheetProvider.GOOGLE_SHEETS -> viewModel.auth.getPersistedAccountEmail().orEmpty()
                else -> ""
            },
        )
    }
    var etherCalcBaseUrl by remember {
        mutableStateOf(
            existing?.let {
                if (it.configJson.isNotBlank()) {
                    JSONObject(it.configJson).optString("baseUrl", it.targetUrl)
                } else {
                    it.targetUrl
                }
            }.orEmpty(),
        )
    }
    var etherCalcRoomPrefix by remember {
        mutableStateOf(
            existing?.let {
                if (it.configJson.isNotBlank()) {
                    JSONObject(it.configJson).optString("roomPrefix", "ve")
                } else {
                    it.targetId.ifBlank { "ve" }
                }
            } ?: "ve",
        )
    }
    var enabled by remember { mutableStateOf(existing?.enabled ?: false) }
    var wifiOnly by remember { mutableStateOf(existing?.wifiOnly ?: true) }
    var chargingOnly by remember { mutableStateOf(existing?.chargingOnly ?: false) }
    var frequencyHours by remember {
        mutableFloatStateOf(
            SyncFrequencyUi.minutesToDisplayHours(existing?.resolvedFrequencyMinutes() ?: 60),
        )
    }
    var statusText by remember { mutableStateOf("") }
    var statusIsError by remember { mutableStateOf(false) }
    val failureStore = remember { SyncFailureStore(context) }
    var storedFailureDetail by remember {
        mutableStateOf(if (isNew) null else failureStore.spreadsheetFailure(id)?.message)
    }
    val isDeferredStub = provider == SpreadsheetProvider.ONLYOFFICE ||
        provider == SpreadsheetProvider.COLLABORA
    val syncInProgress by viewModel.manualSyncInProgress.collectAsState()
    val vmSyncStatus by viewModel.manualSyncStatus.collectAsState()
    val vmSyncIsError by viewModel.manualSyncIsError.collectAsState()
    val syncResult by viewModel.manualSyncResult.collectAsState()
    val footerStatus = if (syncInProgress || vmSyncStatus.isNotBlank()) vmSyncStatus else statusText
    val footerIsError = if (syncInProgress || vmSyncStatus.isNotBlank()) vmSyncIsError else statusIsError

    LaunchedEffect(syncResult) {
        val result = syncResult ?: return@LaunchedEffect
        statusText = result.message
        statusIsError = !result.success
        storedFailureDetail = failureStore.spreadsheetFailure(id)?.message
        Toast.makeText(
            context,
            if (result.success) {
                S("Sync complete")
            } else {
                SyncRateLimit.shortTitle(result.message) ?: S("Sync failed — open Details")
            },
            Toast.LENGTH_SHORT,
        ).show()
        viewModel.clearManualSyncResult()
    }

    LaunchedEffect(isDeferredStub) {
        if (isDeferredStub && enabled) {
            enabled = false
        }
    }
    var showBrowseDialog by remember { mutableStateOf(false) }
    var driveBrowseReloadNonce by remember { mutableIntStateOf(0) }
    val consentRecovery = rememberConsentRecoveryHandle { data -> viewModel.completeConsentRecovery(data) }
    val displayNameRequired = totalDestCount > 1
    val formTitle = if (isNew) S("Add %1\$s", provider.displayLabel()) else S("Edit %1\$s", provider.displayLabel())

    LaunchedEffect(targetUrl) {
        if (targetUrl.isNotBlank()) {
            GoogleSheetsClient.parseSpreadsheetIdFromUrl(targetUrl)?.let { parsed ->
                if (parsed != targetId) targetId = parsed
            }
        }
    }

    LaunchedEffect(
        targetId, targetUrl, configJson, displayName, accountHint, enabled, wifiOnly, chargingOnly,
        frequencyHours, id, provider, etherCalcBaseUrl, etherCalcRoomPrefix,
        rowDbBaseUrl, rowDbToken, rowDbDatabaseId, rowDbProjectId, rowDbBaseId,
        rowDbVehiclesTableId, rowDbExpensesTableId, rowDbFuelTableIds,
        firebaseProjectId, firebaseToken, firebaseVehiclesCollection, firebaseExpensesCollection, firebaseFuelCollections,
        zohoWorkbookId, zohoClientId, zohoClientSecret, zohoAccessToken, zohoRefreshToken,
        zohoApiDomain, zohoAccountsServer, zohoVehiclesSheet, zohoExpensesSheet, zohoFuelSheets,
    ) {
        val resolvedConfig = when (provider) {
            SpreadsheetProvider.ETHERCALC -> JSONObject().apply {
                put("baseUrl", etherCalcBaseUrl.trim())
                put("roomPrefix", etherCalcRoomPrefix.trim().ifBlank { "ve" })
            }.toString()
            SpreadsheetProvider.BASEROW,
            SpreadsheetProvider.NOCODB,
            SpreadsheetProvider.POCKETBASE,
            SpreadsheetProvider.SUPABASE,
            SpreadsheetProvider.AIRTABLE,
            -> buildRowDbConfigJson(
                provider,
                rowDbBaseUrl,
                rowDbToken,
                rowDbDatabaseId,
                rowDbProjectId,
                rowDbBaseId,
                rowDbVehiclesTableId,
                rowDbExpensesTableId,
                rowDbFuelTableIds,
            )
            SpreadsheetProvider.FIREBASE -> FirebaseTabularConfig.toJson(
                firebaseProjectId,
                firebaseToken,
                firebaseVehiclesCollection,
                firebaseExpensesCollection,
                firebaseFuelCollections,
            )
            SpreadsheetProvider.ZOHO_SHEET -> ZohoSheetConfig.buildJson(
                zohoWorkbookId,
                zohoClientId,
                zohoClientSecret,
                zohoAccessToken,
                zohoRefreshToken,
                zohoApiDomain,
                zohoAccountsServer,
                zohoVehiclesSheet,
                zohoExpensesSheet,
                zohoFuelSheets,
            )
            else -> configJson
        }
        val candidate = SpreadsheetDestination(
            id = id,
            provider = provider,
            targetId = when (provider) {
                SpreadsheetProvider.ETHERCALC -> etherCalcRoomPrefix.trim().ifBlank { "ve" }
                SpreadsheetProvider.BASEROW,
                SpreadsheetProvider.NOCODB,
                SpreadsheetProvider.POCKETBASE,
                SpreadsheetProvider.SUPABASE,
                SpreadsheetProvider.AIRTABLE,
                -> rowDbDatabaseId.ifBlank { rowDbBaseUrl.trim() }
                SpreadsheetProvider.FIREBASE -> firebaseProjectId.trim()
                SpreadsheetProvider.ZOHO_SHEET -> zohoWorkbookId.trim()
                else -> targetId
            },
            targetUrl = when (provider) {
                SpreadsheetProvider.ETHERCALC -> etherCalcBaseUrl.trim()
                SpreadsheetProvider.BASEROW,
                SpreadsheetProvider.NOCODB,
                SpreadsheetProvider.POCKETBASE,
                SpreadsheetProvider.SUPABASE,
                SpreadsheetProvider.AIRTABLE,
                -> rowDbBaseUrl.trim()
                SpreadsheetProvider.FIREBASE -> firebaseProjectId.trim()
                SpreadsheetProvider.ZOHO_SHEET -> ZohoSheetConfig.DEFAULT_API_DOMAIN
                else -> targetUrl
            },
            configJson = resolvedConfig,
            displayName = displayName,
            accountHint = accountHint,
            enabled = enabled && !isDeferredStub,
            wifiOnly = wifiOnly,
            chargingOnly = chargingOnly,
            frequencyMinutes = SyncFrequencyUi.hoursToMinutes(frequencyHours),
        )
        if (isNew && !SyncDestinationStore.isSpreadsheetConfigured(candidate)) return@LaunchedEffect
        if (displayNameRequired && displayName.isBlank()) return@LaunchedEffect
        store.upsertSpreadsheet(candidate)
        viewModel.rescheduleBackgroundSync()
    }

    var driveReadonlyGranted by remember { mutableStateOf(viewModel.driveAuth.hasReadonlyBrowseScope()) }

    val signInLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        scope.launch {
            try {
                val email = viewModel.auth.completeSignIn(result.data)
                viewModel.auth.persistAccountEmail(email)
                viewModel.driveAuth.persistAccountEmail(email)
                accountHint = email
                driveReadonlyGranted = viewModel.driveAuth.hasReadonlyBrowseScope(email)
                statusText = S("Signed in as %1\$s", email)
                Toast.makeText(context, S("Signed in as %1\$s", email), Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                statusText = e.message ?: S("Sign-in failed — try again or pick a Google account with Sheets access")
                Toast.makeText(context, statusText, Toast.LENGTH_LONG).show()
            }
        }
    }

    val driveReadonlyLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        scope.launch {
            try {
                val email = viewModel.driveAuth.completeSignIn(result.data)
                if (email.isNotBlank()) {
                    viewModel.driveAuth.persistAccountEmail(email)
                }
                driveReadonlyGranted = viewModel.driveAuth.hasReadonlyBrowseScope(accountHint.ifBlank { email })
                if (driveReadonlyGranted) {
                    statusText = S("Drive browse access granted")
                } else {
                    statusText = S("Drive browse access not granted — try again")
                }
            } catch (e: Exception) {
                statusText = e.message ?: S("Drive browse sign-in failed")
                Toast.makeText(context, statusText, Toast.LENGTH_LONG).show()
            }
        }
    }

    val msSignInLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        scope.launch {
            try {
                val authResult = withContext(Dispatchers.IO) {
                    viewModel.msAuth.completeSignIn(result.data)
                }
                accountHint = authResult.email
                statusText = S("Signed in as %1\$s", authResult.email)
                Toast.makeText(context, S("Signed in as %1\$s", authResult.email), Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                statusText = e.message ?: S("Microsoft sign-in failed")
                Toast.makeText(context, statusText, Toast.LENGTH_LONG).show()
            }
        }
    }

    SyncDestinationEditScaffold(onBack = onBack, title = formTitle) {
        when (provider) {
            SpreadsheetProvider.GOOGLE_SHEETS -> {
                var googleClientId by remember { mutableStateOf(viewModel.getGoogleUserClientId()) }
                OutlinedTextField(
                    value = googleClientId,
                    onValueChange = {
                        googleClientId = it
                        viewModel.setGoogleUserClientId(it)
                    },
                    label = { Text(S("Google OAuth client ID")) },
                    supportingText = {
                        Text(
                            S("Redirect URI: %1\$s", "${BuildConfig.APPLICATION_ID}:/oauth2redirect") +
                                if (BuildConfig.GOOGLE_OAUTH_CLIENT_ID.isNotBlank()) S(" (build default present)") else ""
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = {
                        try {
                            signInLauncher.launch(viewModel.auth.spreadsheetDestinationSignInIntent(accountHint.ifBlank { null }))
                        } catch (e: Exception) {
                            statusText = e.message ?: S("Sign-in failed")
                            Toast.makeText(context, statusText, Toast.LENGTH_LONG).show()
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (accountHint.isBlank()) S("Sign in with Google") else S("Signed in: %1\$s", accountHint))
                }
                Text(
                    S("One sign-in covers Sheets and browsing spreadsheets you own or that are shared with you."),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 4.dp),
                )
                Spacer(modifier = Modifier.height(16.dp))
            }
            SpreadsheetProvider.EXCEL_GRAPH -> {
                var msClientId by remember { mutableStateOf(viewModel.getMicrosoftUserClientId()) }
                OutlinedTextField(
                    value = msClientId,
                    onValueChange = {
                        msClientId = it
                        viewModel.setMicrosoftUserClientId(it)
                    },
                    label = { Text(S("Microsoft OAuth client ID")) },
                    supportingText = {
                        Text(
                            S("Redirect URI: %1\$s", "${BuildConfig.APPLICATION_ID}://oauth2redirect/microsoft") +
                                if (BuildConfig.MICROSOFT_OAUTH_CLIENT_ID.isNotBlank()) S(" (build default present)") else ""
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = {
                        try {
                            msSignInLauncher.launch(viewModel.msAuth.signInIntent(accountHint.ifBlank { null }))
                        } catch (e: Exception) {
                            statusText = e.message ?: S("Microsoft sign-in failed")
                            Toast.makeText(context, statusText, Toast.LENGTH_LONG).show()
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (accountHint.isBlank()) S("Sign in with Microsoft") else S("Signed in: %1\$s", accountHint))
                }
                Spacer(modifier = Modifier.height(16.dp))
            }
            SpreadsheetProvider.ETHERCALC -> Unit
            SpreadsheetProvider.BASEROW,
            SpreadsheetProvider.NOCODB,
            SpreadsheetProvider.POCKETBASE,
            SpreadsheetProvider.SUPABASE,
            SpreadsheetProvider.AIRTABLE,
            SpreadsheetProvider.FIREBASE,
            -> Unit
            SpreadsheetProvider.ZOHO_SHEET -> Unit
            SpreadsheetProvider.ONLYOFFICE,
            SpreadsheetProvider.COLLABORA,
            SpreadsheetProvider.OTHER,
            -> {
                Text(
                    S("%1\$s is not yet implemented. Pick an implemented provider under Other.", provider.displayLabel()),
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(modifier = Modifier.height(8.dp))
            }
        }

        SyncDestinationDisplayNameField(
            value = displayName,
            onValueChange = { displayName = it },
            required = displayNameRequired,
        )
        when (provider) {
            SpreadsheetProvider.GOOGLE_SHEETS -> {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    OutlinedTextField(
                        value = targetUrl,
                        onValueChange = { targetUrl = it },
                        label = { Text(S("Sheet URL")) },
                        supportingText = { Text(S("Paste a link or use browse")) },
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(
                        onClick = {
                            if (accountHint.isBlank() && viewModel.auth.getLastAccount() == null) {
                                Toast.makeText(context, S("Sign in first"), Toast.LENGTH_SHORT).show()
                            } else {
                                showBrowseDialog = true
                            }
                        },
                    ) {
                        Icon(Icons.Default.Search, contentDescription = S("Browse spreadsheets"))
                    }
                }

                if (showBrowseDialog) {
                    GoogleDriveBrowserDialog(
                        mode = GoogleDriveBrowserMode.SPREADSHEETS,
                        accountHint = accountHint,
                        onDismiss = { showBrowseDialog = false },
                        onSelect = { item ->
                            targetId = item.id
                            targetUrl = GoogleSheetsClient.spreadsheetUrlFromId(item.id)
                            if (displayName.isBlank()) displayName = item.name
                            showBrowseDialog = false
                            statusText = S("Selected: %1\$s", item.name)
                        },
                        enableHybridCatalog = true,
                        readonlyAccessGranted = driveReadonlyGranted,
                        onRequestReadonlyAccess = {
                            try {
                                driveReadonlyLauncher.launch(viewModel.driveAuth.readonlyBrowseSignInIntent(accountHint.ifBlank { null }))
                            } catch (e: Exception) {
                                statusText = e.message ?: S("Drive browse sign-in failed")
                                Toast.makeText(context, statusText, Toast.LENGTH_LONG).show()
                            }
                        },
                        onRecoverableDriveAuth = { intent ->
                            consentRecovery.launch(intent) { driveBrowseReloadNonce++ }
                        },
                        reloadKey = driveBrowseReloadNonce,
                        listItems = { search, catalog ->
                            try {
                                viewModel.listSpreadsheetsForBrowse(accountHint, search, catalog)
                            // kept: failure stays on this call so the screen or caller can continue
                            } catch (e: DriveRecoverableAuthException) {
                                throw e
                            // kept: failure stays on this call so the screen or caller can continue
                            } catch (e: SheetsRecoverableAuthException) {
                                throw e
                            // kept: failure stays on this call so the screen or caller can continue
                            } catch (e: Exception) {
                                throw DriveAuthRecovery.wrapIfRecoverable(
                                    SheetsAuthRecovery.wrapIfRecoverable(e),
                                )
                            }
                        },
                        createItem = { title ->
                            try {
                                viewModel.createSpreadsheetForBrowse(accountHint, title)
                            // kept: failure stays on this call so the screen or caller can continue
                            } catch (e: SheetsRecoverableAuthException) {
                                throw e
                            // kept: failure stays on this call so the screen or caller can continue
                            } catch (e: Exception) {
                                throw SheetsAuthRecovery.wrapIfRecoverable(e)
                            }
                        },
                        emptyMessage =
                            S("No spreadsheets visible. Create one here or open an existing sheet in this app first."),
                    )
                }
            }
            SpreadsheetProvider.EXCEL_GRAPH -> {
                OutlinedTextField(
                    value = targetId,
                    onValueChange = { targetId = it },
                    label = { Text(S("Workbook item ID")) },
                    supportingText = { Text(S("OneDrive/SharePoint drive item id for the .xlsx workbook")) },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = targetUrl,
                    onValueChange = { targetUrl = it },
                    label = { Text(S("Workbook URL (optional)")) },
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                )
            }
            SpreadsheetProvider.ETHERCALC -> {
                TextButton(onClick = { SyncSetupDocs.open(context, SyncSetupDocs.tabular("ethercalc")) }) {
                    Text(S("Setup help — EtherCalc"))
                }
                OutlinedTextField(
                    value = etherCalcBaseUrl,
                    onValueChange = { etherCalcBaseUrl = it },
                    label = { Text(S("EtherCalc base URL")) },
                    supportingText = { Text(S("e.g. https://ethercalc.example.com")) },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = etherCalcRoomPrefix,
                    onValueChange = { etherCalcRoomPrefix = it },
                    label = { Text(S("Room prefix")) },
                    supportingText = { Text(S("Each tab maps to a room: prefix-tabname")) },
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                )
            }
            SpreadsheetProvider.BASEROW,
            SpreadsheetProvider.NOCODB,
            SpreadsheetProvider.POCKETBASE,
            SpreadsheetProvider.SUPABASE,
            SpreadsheetProvider.AIRTABLE,
            -> {
                RowDbSpreadsheetForm(
                    provider = provider,
                    baseUrl = rowDbBaseUrl,
                    onBaseUrlChange = { rowDbBaseUrl = it },
                    token = rowDbToken,
                    onTokenChange = { rowDbToken = it },
                    databaseId = rowDbDatabaseId,
                    onDatabaseIdChange = { rowDbDatabaseId = it },
                    projectId = rowDbProjectId,
                    onProjectIdChange = { rowDbProjectId = it },
                    baseId = rowDbBaseId,
                    onBaseIdChange = { rowDbBaseId = it },
                    vehiclesTableId = rowDbVehiclesTableId,
                    onVehiclesTableIdChange = { rowDbVehiclesTableId = it },
                    expensesTableId = rowDbExpensesTableId,
                    onExpensesTableIdChange = { rowDbExpensesTableId = it },
                    fuelTableIds = rowDbFuelTableIds,
                    onFuelTableIdsChange = { rowDbFuelTableIds = it },
                )
            }
            SpreadsheetProvider.FIREBASE -> {
                FirebaseSpreadsheetForm(
                    projectId = firebaseProjectId,
                    onProjectIdChange = { firebaseProjectId = it },
                    token = firebaseToken,
                    onTokenChange = { firebaseToken = it },
                    vehiclesCollection = firebaseVehiclesCollection,
                    onVehiclesCollectionChange = { firebaseVehiclesCollection = it },
                    expensesCollection = firebaseExpensesCollection,
                    onExpensesCollectionChange = { firebaseExpensesCollection = it },
                    fuelCollections = firebaseFuelCollections,
                    onFuelCollectionsChange = { firebaseFuelCollections = it },
                )
            }
            SpreadsheetProvider.ZOHO_SHEET -> {
                ZohoSheetSpreadsheetForm(
                    workbookId = zohoWorkbookId,
                    onWorkbookIdChange = { zohoWorkbookId = it },
                    clientId = zohoClientId,
                    onClientIdChange = { zohoClientId = it },
                    clientSecret = zohoClientSecret,
                    onClientSecretChange = { zohoClientSecret = it },
                    accessToken = zohoAccessToken,
                    onAccessTokenChange = { zohoAccessToken = it },
                    refreshToken = zohoRefreshToken,
                    onRefreshTokenChange = { zohoRefreshToken = it },
                    vehiclesSheet = zohoVehiclesSheet,
                    onVehiclesSheetChange = { zohoVehiclesSheet = it },
                    expensesSheet = zohoExpensesSheet,
                    onExpensesSheetChange = { zohoExpensesSheet = it },
                    fuelSheets = zohoFuelSheets,
                    onFuelSheetsChange = { zohoFuelSheets = it },
                    signedIn = zohoAccessToken.isNotBlank(),
                    onSignIn = {
                        if (zohoClientId.isBlank()) {
                            Toast.makeText(context, S("Enter OAuth client id first"), Toast.LENGTH_SHORT).show()
                        } else {
                            scope.launch {
                                try {
                                    val authUrl = viewModel.zohoAuth.buildAuthorizationUrl(
                                        zohoClientId,
                                        zohoAccountsServer.ifBlank { ZohoSheetConfig.DEFAULT_ACCOUNTS_SERVER },
                                    )
                                    CustomTabsIntent.Builder().build()
                                        .launchUrl(context, Uri.parse(authUrl))
                                    val result = viewModel.zohoAuth.awaitRedirectResult()
                                    zohoAccessToken = result.accessToken
                                    if (result.refreshToken.isNotBlank()) {
                                        zohoRefreshToken = result.refreshToken
                                    }
                                    if (result.apiDomain.isNotBlank()) {
                                        zohoApiDomain = result.apiDomain
                                    }
                                    zohoAccountsServer = result.accountsServer
                                    accountHint = "zoho"
                                    statusText = S("Signed in with Zoho")
                                    Toast.makeText(context, statusText, Toast.LENGTH_SHORT).show()
                                // kept: failure stays on this call so the screen or caller can continue
                                } catch (e: Exception) {
                                    statusText = e.message ?: S("Zoho sign-in failed")
                                    Toast.makeText(context, statusText, Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    },
                )
            }
            SpreadsheetProvider.ONLYOFFICE,
            SpreadsheetProvider.COLLABORA,
            SpreadsheetProvider.OTHER,
            -> Unit
        }

        SyncBackgroundScheduleSection(
            title = S("Background sync"),
            enableLabel = S("Enable background sync"),
            intervalSliderLabel = S("Background sync interval (hours)"),
            state = SyncScheduleUiState(
                enabled = enabled,
                wifiOnly = wifiOnly,
                chargingOnly = chargingOnly,
                frequencyHours = frequencyHours,
            ),
            onEnabledChange = { if (!isDeferredStub) enabled = it },
            onWifiOnlyChange = { wifiOnly = it },
            onChargingOnlyChange = { chargingOnly = it },
            onFrequencyHoursChange = { frequencyHours = SyncFrequencyUi.snapHours(it) },
            enableSwitchEnabled = !isDeferredStub,
            deferredStubMessage = if (isDeferredStub) {
                S("%1\$s is not yet available — background sync cannot be enabled.", provider.displayLabel())
            } else {
                null
            },
        )

        Spacer(modifier = Modifier.height(16.dp))
        val canSyncThisDest = !isNew &&
            !isDeferredStub &&
            store.allSpreadsheet().find { it.id == id }?.let {
                SyncDestinationStore.isSpreadsheetConfigured(it)
            } == true
        SyncDestinationEditFooter(
            testButtonLabel = S("Test connection (this destination)"),
            onTest = {
                fun runTest(allowRecovery: Boolean) {
                    scope.launch {
                        val testDest = SpreadsheetDestination(
                            provider = provider,
                            targetId = when (provider) {
                                SpreadsheetProvider.ETHERCALC -> etherCalcRoomPrefix.trim().ifBlank { "ve" }
                                SpreadsheetProvider.BASEROW,
                                SpreadsheetProvider.NOCODB,
                                SpreadsheetProvider.POCKETBASE,
                                SpreadsheetProvider.SUPABASE,
                                SpreadsheetProvider.AIRTABLE,
                                -> rowDbDatabaseId.ifBlank { rowDbBaseUrl.trim() }
                                SpreadsheetProvider.FIREBASE -> firebaseProjectId.trim()
                                SpreadsheetProvider.ZOHO_SHEET -> zohoWorkbookId.trim()
                                else -> targetId
                            },
                            targetUrl = when (provider) {
                                SpreadsheetProvider.ETHERCALC -> etherCalcBaseUrl.trim()
                                SpreadsheetProvider.BASEROW,
                                SpreadsheetProvider.NOCODB,
                                SpreadsheetProvider.POCKETBASE,
                                SpreadsheetProvider.SUPABASE,
                                SpreadsheetProvider.AIRTABLE,
                                -> rowDbBaseUrl.trim()
                                SpreadsheetProvider.FIREBASE -> firebaseProjectId.trim()
                                SpreadsheetProvider.ZOHO_SHEET -> zohoApiDomain.ifBlank { ZohoSheetConfig.DEFAULT_API_DOMAIN }
                                else -> targetUrl
                            },
                            configJson = when (provider) {
                                SpreadsheetProvider.ETHERCALC -> JSONObject().apply {
                                    put("baseUrl", etherCalcBaseUrl.trim())
                                    put("roomPrefix", etherCalcRoomPrefix.trim().ifBlank { "ve" })
                                }.toString()
                                SpreadsheetProvider.BASEROW,
                                SpreadsheetProvider.NOCODB,
                                SpreadsheetProvider.POCKETBASE,
                                SpreadsheetProvider.SUPABASE,
                                SpreadsheetProvider.AIRTABLE,
                                -> buildRowDbConfigJson(
                                    provider,
                                    rowDbBaseUrl,
                                    rowDbToken,
                                    rowDbDatabaseId,
                                    rowDbProjectId,
                                    rowDbBaseId,
                                    rowDbVehiclesTableId,
                                    rowDbExpensesTableId,
                                    rowDbFuelTableIds,
                                )
                                SpreadsheetProvider.FIREBASE -> FirebaseTabularConfig.toJson(
                                    firebaseProjectId,
                                    firebaseToken,
                                    firebaseVehiclesCollection,
                                    firebaseExpensesCollection,
                                    firebaseFuelCollections,
                                )
                                SpreadsheetProvider.ZOHO_SHEET -> ZohoSheetConfig.buildJson(
                                    zohoWorkbookId,
                                    zohoClientId,
                                    zohoClientSecret,
                                    zohoAccessToken,
                                    zohoRefreshToken,
                                    zohoApiDomain,
                                    zohoAccountsServer,
                                    zohoVehiclesSheet,
                                    zohoExpensesSheet,
                                    zohoFuelSheets,
                                )
                                else -> configJson
                            },
                            accountHint = accountHint,
                        )
                        if (!SyncDestinationStore.isSpreadsheetConfigured(testDest)) {
                            Toast.makeText(context, S("Configure a destination first"), Toast.LENGTH_SHORT).show()
                            return@launch
                        }
                        try {
                            val ok = withContext(Dispatchers.IO) {
                                viewModel.testConnection(testDest)
                            }
                            statusIsError = !ok
                            statusText = if (ok) S("Connection test passed") else S("Connection test failed")
                            Toast.makeText(context, statusText, Toast.LENGTH_SHORT).show()
                        // kept: failure stays on this call so the screen or caller can continue
                        } catch (e: SheetsRecoverableAuthException) {
                            statusIsError = true
                            statusText = e.message ?: SheetsAuthRecovery.NEED_REMOTE_CONSENT_MESSAGE
                            if (allowRecovery) {
                                consentRecovery.launch(e.recoveryIntent) { runTest(allowRecovery = false) }
                            } else {
                                Toast.makeText(context, statusText, Toast.LENGTH_LONG).show()
                            }
                        // kept: failure stays on this call so the screen or caller can continue
                        } catch (e: Exception) {
                            statusIsError = true
                            statusText = SheetsAuthRecovery.userMessage(e)
                            Toast.makeText(context, statusText, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                runTest(allowRecovery = true)
            },
            onSyncNow = if (isNew || isDeferredStub) {
                null
            } else {
                {
                    if (!canSyncThisDest) {
                        Toast.makeText(
                            context,
                            S("Save a configured destination first"),
                            Toast.LENGTH_SHORT,
                        ).show()
                    } else {
                        viewModel.startManualSync(accountHint = accountHint, destId = id)
                    }
                }
            },
            syncInProgress = syncInProgress,
            syncNowEnabled = canSyncThisDest,
            statusIsError = footerIsError,
            failureDetailMessage = storedFailureDetail,
            failureDialogTitle = displayName.ifBlank { S("Spreadsheet sync failure") },
            showRemove = !isNew,
            onRemove = {
                store.removeSpreadsheet(id)
                viewModel.rescheduleBackgroundSync()
                Toast.makeText(context, S("Destination removed"), Toast.LENGTH_SHORT).show()
                onRemoved()
            },
            statusText = footerStatus,
        )
    }
}
