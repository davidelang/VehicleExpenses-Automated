package com.davidlang.vehicleexpensesautomated.data.repository

import com.davidlang.vehicleexpensesautomated.data.sync.CorruptIncoming
import org.junit.Assert.assertEquals
import org.junit.Test

class LocalFillDataClearCorruptItemsTest {

    private fun item(sheet: String, syncId: String, disposition: String = CorruptIncoming.LEAVE) =
        CorruptIncoming.Item(
            sheet = sheet,
            syncId = syncId,
            column = "Cloud Manifest",
            raw = "shifted",
            localValue = "",
            disposition = disposition,
        )

    @Test
    fun dropsFuelTabItemsAndKeepsOtherTabs() {
        val hondaShifted = item("Fuel - Honda", "100")
        val fordShifted = item("Fuel - Ford Van", "219", CorruptIncoming.WRITE_BACK)
        val vehicles = item("Vehicles", "v1")
        val expenses = item("Expenses", "e1", CorruptIncoming.ACCEPT)
        val stations = item("Stations", "s1")
        val acks = item("Merge acks", "a1")

        val kept = LocalFillDataClear.keepNonFuelItems(
            listOf(hondaShifted, vehicles, fordShifted, expenses, stations, acks),
        )

        assertEquals(listOf(vehicles, expenses, stations, acks), kept)
    }

    @Test
    fun keepsEverythingWhenNoFuelTabItems() {
        val items = listOf(item("Vehicles", "v1"), item("Expenses", "e1"))
        assertEquals(items, LocalFillDataClear.keepNonFuelItems(items))
        assertEquals(emptyList<CorruptIncoming.Item>(), LocalFillDataClear.keepNonFuelItems(emptyList()))
    }
}
