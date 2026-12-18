package com.davidlang.vehicleexpensesautomated.data.repository

import android.content.Context
import androidx.room.withTransaction
import com.davidlang.vehicleexpensesautomated.VehicleExpensesApplication
import com.davidlang.vehicleexpensesautomated.data.batch.BatchImportPendingStore
import com.davidlang.vehicleexpensesautomated.data.batch.StageCSkipLedger
import com.davidlang.vehicleexpensesautomated.data.dao.FuelEntryDao
import com.davidlang.vehicleexpensesautomated.data.dao.TorqueFillDao
import com.davidlang.vehicleexpensesautomated.data.db.AppDatabase
import com.davidlang.vehicleexpensesautomated.data.db.Exporting
import com.davidlang.vehicleexpensesautomated.data.db.Importing
import com.davidlang.vehicleexpensesautomated.data.sync.CorruptIncoming
import com.davidlang.vehicleexpensesautomated.data.sync.tabular.TabularSchema
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** What [LocalFillDataClear.clear] removed. */
data class LocalFillDataClearResult(
    val fuelRowsDeleted: Int,
    val outboxRowsDeleted: Int,
    val corruptFuelItemsRemoved: Int,
)

/**
 * Removes the local fill data and nothing else, so a later sync from a cleaned sheet
 * repopulates the fills.
 *
 * Removed:
 * - every `fuel_entries` row, live and deleted (tombstones), by direct SQL, so no
 *   Torque void revisions are queued for the removed rows;
 * - every `torque_fill_outbox` row (pending fill payloads for those rows).
 *
 * Kept: vehicles, expenses, stations, merge acks, the Torque producer id and revision
 * high-water marks, local photo files, and every preference and sync destination.
 * After the rows are gone, the fill-only review leftovers are dropped: "Corrupt incoming
 * data" items on `Fuel - ` tabs, the batch import pending questions, and the Stage C
 * skip ledger.
 */
@Singleton
class LocalFillDataClear @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val database: AppDatabase,
    private val fuelEntryDao: FuelEntryDao,
    private val torqueFillDao: TorqueFillDao,
) {
    class BusyException(message: String) : IllegalStateException(message)

    suspend fun clear(): LocalFillDataClearResult {
        val state = (context.applicationContext as? VehicleExpensesApplication)?.dbState?.states?.value
        if (state is Exporting || state is Importing) {
            throw BusyException("data transfer in progress")
        }
        var fuel = 0
        var outbox = 0
        database.withTransaction {
            fuel = fuelEntryDao.deleteAllFuelRows()
            outbox = torqueFillDao.deleteAllOutbox()
        }
        val corrupt = CorruptIncoming.dropFuelTabItems()
        BatchImportPendingStore.clear(context)
        StageCSkipLedger.clear(context)
        return LocalFillDataClearResult(fuel, outbox, corrupt)
    }

    companion object {
        /** True for a corrupt-incoming item recorded on a per-vehicle fuel tab. */
        fun isFuelTabItem(item: CorruptIncoming.Item): Boolean =
            item.sheet.startsWith(TabularSchema.FUEL_TAB_PREFIX)

        /** The corrupt-incoming items that stay after the fuel-tab items are dropped. */
        fun keepNonFuelItems(items: List<CorruptIncoming.Item>): List<CorruptIncoming.Item> =
            items.filterNot(::isFuelTabItem)
    }
}
