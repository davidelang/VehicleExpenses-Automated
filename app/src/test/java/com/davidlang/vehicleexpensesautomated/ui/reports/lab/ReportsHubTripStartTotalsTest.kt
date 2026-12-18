package com.davidlang.vehicleexpensesautomated.ui.reports.lab

import com.davidlang.vehicleexpensesautomated.data.model.FuelEntry
import org.junit.Assert.assertEquals
import org.junit.Test

class ReportsHubTripStartTotalsTest {

    private fun fill(vehicleId: Int, gallons: Double, cost: Double, currency: String = "USD") =
        FuelEntry(vehicleId = vehicleId, odometer = 1000, gallons = gallons, cost = cost, currency = currency, timestamp = 1L)

    // Mirrors rows seen in real data: trip-start rows whose currency column holds the text "false".
    private fun tripStart(vehicleId: Int, gallons: Double) =
        FuelEntry(
            vehicleId = vehicleId, odometer = 0, gallons = gallons, cost = 0.0, currency = "false",
            timestamp = 2L, tripType = "Business",
        )

    private val fuel = listOf(
        fill(1, 10.0, 30.0),
        fill(1, 5.0, 20.0, currency = ""),
        fill(2, 8.0, 25.0),
        tripStart(1, 42.81),
        tripStart(2, 0.0),
    )

    @Test
    fun vehicleCardsTotalOnlyFills() {
        val cards = hubVehicleSummaries(fuel, emptyList(), mapOf(1 to "A", 2 to "B"), "USD")
        val a = cards.first { it.vehicleId == 1 }
        assertEquals(mapOf("USD" to 50.0), a.fuelCostByCurrency)
        assertEquals(15.0, a.gallons, 1e-9)
        assertEquals(2, a.fillCount)
        val b = cards.first { it.vehicleId == 2 }
        assertEquals(mapOf("USD" to 25.0), b.fuelCostByCurrency)
        assertEquals(8.0, b.gallons, 1e-9)
    }

    @Test
    fun realMixedCurrenciesStaySeparate() {
        val mixed = fuel + fill(2, 4.0, 12.0, currency = "EUR")
        val b = hubVehicleSummaries(mixed, emptyList(), mapOf(1 to "A", 2 to "B"), "USD")
            .first { it.vehicleId == 2 }
        assertEquals(mapOf("USD" to 25.0, "EUR" to 12.0), b.fuelCostByCurrency)
    }
}
