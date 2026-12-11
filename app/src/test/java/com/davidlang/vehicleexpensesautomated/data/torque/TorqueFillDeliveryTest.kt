package com.davidlang.vehicleexpensesautomated.data.torque

import com.davidlang.vehicleexpensesautomated.data.model.FuelEntry
import com.davidlang.vehicleexpensesautomated.data.model.Vehicle
import com.davidlang.vehicleexpensesautomated.data.repository.VehicleRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contract samples and the fill-delivery rules.
 * Hashes are SHA-256 of the canonical lines in docs/specs/TORQUE_FILL_CONTRACT.md.
 */
class TorqueFillDeliveryTest {
    @Test
    fun contractSampleHashes() {
        val samples = contractSamples()
        assertEquals(3, samples.size)
        for (sample in samples) {
            assertEquals(sample.sha, TorqueFillJson.sha256(sample.json))
            assertEquals(sample.length, sample.json.toByteArray(Charsets.UTF_8).size)
            assertEquals(sample.json, TorqueFillJson.canonical(TorqueFillJson.parse(sample.json)))
        }
    }

    @Test
    fun incompleteUpsertMatchesSampleA() {
        val entry = FuelEntry(
            vehicleId = 1,
            odometer = 0,
            gallons = 0.0,
            cost = 0.0,
            timestamp = 0L,
            syncId = "fill-1",
        )
        val vehicle = Vehicle(
            id = 1,
            name = "Example vehicle",
            syncId = "vehicle-1",
            odometerUnit = "mi",
        )
        assertEquals(contractSamples()[0].json, TorqueFillPayload.upsert(entry, vehicle, null).canonical)
    }

    @Test
    fun voidMatchesSampleB() {
        val entry = FuelEntry(
            vehicleId = 1,
            odometer = 0,
            gallons = 0.0,
            cost = 0.0,
            timestamp = 0L,
            syncId = "fill-1",
        )
        val vehicle = Vehicle(
            id = 1,
            name = "Example vehicle",
            syncId = "vehicle-1",
        )
        assertEquals(contractSamples()[1].json, TorqueFillPayload.void(entry, vehicle, "deleted", null).canonical)
    }

    @Test
    fun wireUnitsAndExtent() {
        assertEquals("38.800470786", TorqueFillPayload.liters(10.25))
        assertEquals("68825.2", TorqueFillPayload.tenthsToKm("688252"))
        assertNull(TorqueFillPayload.tenthsToKm("0"))
        assertNull(TorqueFillPayload.tenthsToKm(null))
        assertEquals("16.09344", TorqueFillPayload.storedToKm(10, "mi"))
        assertEquals("10", TorqueFillPayload.storedToKm(10, "km"))
        assertNull(TorqueFillPayload.storedToKm(0, "mi"))

        val full = fuel(odometer = 100, gallons = 10.25, cost = 42.5, partial = false, ignored = true)
        assertEquals("full", TorqueFillPayload.extent(full))
        assertEquals("partial", TorqueFillPayload.extent(full.copy(isPartialFill = true, economyIgnored = false)))
        assertEquals("unknown", TorqueFillPayload.extent(full.copy(gallons = 0.0)))

        val torque = fuel(
            odometer = 42770,
            gallons = 10.25,
            cost = 42.5,
            source = "torque",
            raw = "688252",
            timestamp = 1_794_096_000_000L,
        )
        val frozen = wire(TorqueFillPayload.upsert(torque, car(), null).canonical)
        val frozenOdometer = asMap(frozen["odometer"])
        assertEquals("68825.2", frozenOdometer["value"])
        assertEquals("68825.2", asMap(frozen["rawTorqueOdometer"])["kilometers"])
        assertEquals("full", frozen["fillExtent"])
        assertEquals(false, frozen["economyIgnored"])
        assertTrue(frozen.containsKey("odometer"))
        assertTrue(frozen["odometer"] != null)
        val ignored = wire(TorqueFillPayload.upsert(torque.copy(economyIgnored = true), car(), null).canonical)
        assertEquals("full", ignored["fillExtent"])
        assertEquals(true, ignored["economyIgnored"])

        val zero = wire(TorqueFillPayload.upsert(fuel(odometer = 0, gallons = 1.0, cost = 1.0), car(), null).canonical)
        assertTrue(zero.containsKey("odometer"))
        assertNull(zero["odometer"])
        assertTrue(zero.containsKey("rawTorqueOdometer"))
        assertNull(zero["rawTorqueOdometer"])
        assertEquals("unknown", zero["fillExtent"])

        val email = wire(
            TorqueFillPayload.upsert(
                fuel(odometer = 10, gallons = 10.25, cost = 42.5).copy(costSource = "email", volumeSource = "email"),
                car(),
                null,
            ).canonical,
        )
        val fields = asMap(asMap(email["provenance"])["fields"])
        assertTrue(fields.containsKey("/cost"))
        assertTrue(fields.containsKey("/quantity"))
        assertEquals("email", asMap(fields["/cost"])["source"])
        assertEquals("email", asMap(fields["/quantity"])["source"])
        val emailVehicle = asMap(email["vehicle"])
        assertEquals("imperial", emailVehicle["displayUnits"])
        assertTrue(emailVehicle.containsKey("vin"))
        assertNull(emailVehicle["vin"])
        assertFalse(emailVehicle.containsKey("odometerUnit"))
        assertFalse(containsKeyDeep(email, "odometerUnit"))

        val kilometers = wire(
            TorqueFillPayload.upsert(
                fuel(odometer = 10, gallons = 10.25, cost = 42.5),
                car().copy(odometerUnit = "km"),
                null,
            ).canonical,
        )
        val kilometerVehicle = asMap(kilometers["vehicle"])
        assertEquals("metric", kilometerVehicle["displayUnits"])
        assertFalse(kilometerVehicle.containsKey("odometerUnit"))
        assertFalse(containsKeyDeep(kilometers, "odometerUnit"))
    }

    @Test
    fun highWaterAndAck() {
        val off = TorqueFillRules.decide(true, eligible = false, highWater = 3, deleted = false, trip = false, hardRemoved = false)
        assertEquals(TorqueFillRules.Kind.NONE, off.kind)
        val on = TorqueFillRules.decide(true, eligible = true, highWater = 3, deleted = false, trip = false, hardRemoved = false)
        assertEquals(TorqueFillRules.Kind.UPSERT, on.kind)
        val noop = TorqueFillRules.decide(false, eligible = true, highWater = 3, deleted = false, trip = false, hardRemoved = false)
        assertEquals(TorqueFillRules.Kind.NONE, noop.kind)
        val unsent = TorqueFillRules.decide(true, eligible = true, highWater = 0, deleted = false, trip = false, hardRemoved = true)
        assertEquals(TorqueFillRules.Kind.NONE, unsent.kind)
        val sent = TorqueFillRules.decide(true, eligible = true, highWater = 2, deleted = false, trip = false, hardRemoved = true)
        assertEquals(TorqueFillRules.Kind.VOID, sent.kind)
        assertEquals("deleted", sent.voidReason)
        val offDelete = TorqueFillRules.decide(true, eligible = false, highWater = 2, deleted = true, trip = false, hardRemoved = false)
        assertEquals(TorqueFillRules.Kind.NONE, offDelete.kind)

        val pending = TorqueFillOutboxEntity(
            syncId = "fill-1",
            revision = 4,
            payloadHash = "abc",
            canonicalPayload = "{}",
            vehicleId = 1,
            held = false,
        )
        assertNull(TorqueFillRules.applyAck(pending, "ACCEPTED", 4, "abc"))
        assertNull(TorqueFillRules.applyAck(pending, "DUPLICATE", 4, "abc"))
        assertNull(TorqueFillRules.applyAck(pending, "STALE", 4, "abc"))
        assertTrue(TorqueFillRules.applyAck(pending, "CONFLICT", 4, "abc")!!.held)
        assertTrue(TorqueFillRules.applyAck(pending, "INVALID_EVENT", 4, "abc")!!.held)
        assertFalse(TorqueFillRules.applyAck(pending, "RETRY_LATER", 4, "abc")!!.held)
        assertFalse(TorqueFillRules.applyAck(pending, "ACCEPTED", 3, "abc")!!.held)
        assertNull(TorqueFillRules.applyAck(null, "ACCEPTED", 4, "abc"))
        assertFalse(TorqueFillRules.eligible(car().copy(integrateWithTorque = false)))
        assertFalse(
            TorqueFillRules.eligible(
                car().copy(
                    id = 0,
                    syncId = VehicleRepository.UNASSIGNED_VEHICLE_SYNC_ID,
                    integrateWithTorque = true,
                ),
            ),
        )
    }

    private fun car() = Vehicle(
        id = 7,
        name = "Example vehicle",
        syncId = "vehicle-1",
        vin = "opaque-vin",
        odometerUnit = "mi",
        integrateWithTorque = true,
    )

    private fun fuel(
        odometer: Int,
        gallons: Double,
        cost: Double,
        partial: Boolean = false,
        ignored: Boolean = false,
        source: String = "manual",
        raw: String? = null,
        timestamp: Long = 1_794_096_000_000L,
    ) = FuelEntry(
        vehicleId = 7,
        odometer = odometer,
        gallons = gallons,
        cost = cost,
        currency = "USD",
        timestamp = timestamp,
        isPartialFill = partial,
        economyIgnored = ignored,
        syncId = "fill-1",
        odometerSource = source,
        torqueOdometerRawKm = raw,
    )

    private data class ContractSample(val sha: String, val length: Int, val json: String)

    private fun contractSamples(): List<ContractSample> = listOf(SAMPLE_A, SAMPLE_B, SAMPLE_C)

    private fun wire(canonical: String): Map<String, Any?> = asMap(TorqueFillJson.parse(canonical))

    private fun asMap(value: Any?): Map<String, Any?> {
        assertTrue(value is Map<*, *>)
        @Suppress("UNCHECKED_CAST")
        return value as Map<String, Any?>
    }

    private fun containsKeyDeep(value: Any?, key: String): Boolean = when (value) {
        is Map<*, *> -> value.containsKey(key) || value.values.any { containsKeyDeep(it, key) }
        is List<*> -> value.any { containsKeyDeep(it, key) }
        else -> false
    }

    private companion object {
        // Spec samples A, B, and C (docs/specs/TORQUE_FILL_CONTRACT.md). The test holds the bytes.
        val SAMPLE_A = ContractSample(
            sha = "e78bf8d8508dc01a44f1efd66fd73578c575561505a05475045e1ed8c6947930",
            length = 485,
            json = """{"cost":null,"economyIgnored":false,"fillExtent":"unknown","occurredAtEpochMs":0,"odometer":null,"operation":"upsert","provenance":{"fields":{},"occurrenceTimeQuality":"unknown","originDeviceId":null,"producerBuildAtResolution":null,"sourceKind":"legacy_unknown","sourceUpdatedAtEpochMs":null},"quantity":null,"rawTorqueOdometer":null,"vehicle":{"displayUnits":"imperial","make":null,"model":null,"name":"Example vehicle","syncId":"vehicle-1","vin":null,"year":null},"voidReason":null}""",
        )
        val SAMPLE_B = ContractSample(
            sha = "e84b4fe0b51f0e5cf10ebf75cad2cab93531d233b1dd1ad5d2e5e5e185d3a3b4",
            length = 488,
            json = """{"cost":null,"economyIgnored":false,"fillExtent":"unknown","occurredAtEpochMs":0,"odometer":null,"operation":"void","provenance":{"fields":{},"occurrenceTimeQuality":"unknown","originDeviceId":null,"producerBuildAtResolution":null,"sourceKind":"legacy_unknown","sourceUpdatedAtEpochMs":null},"quantity":null,"rawTorqueOdometer":null,"vehicle":{"displayUnits":"imperial","make":null,"model":null,"name":"Example vehicle","syncId":"vehicle-1","vin":null,"year":null},"voidReason":"deleted"}""",
        )
        val SAMPLE_C = ContractSample(
            sha = "c66fe7883b30567f0370f2d3ca2727b24b45c5317635fd27cf88357073b83a7d",
            length = 987,
            json = """{"cost":{"currency":"USD","value":"42.5"},"economyIgnored":false,"fillExtent":"full","occurredAtEpochMs":1794096000000,"odometer":{"observedAtEpochMs":1794096000000,"source":"torque","unit":"km","value":"68825.2"},"operation":"upsert","provenance":{"fields":{"/cost":{"confirmed":null,"observedAtEpochMs":null,"source":"email","sourceRef":null},"/odometer":{"confirmed":null,"observedAtEpochMs":1794096000000,"source":"torque","sourceRef":null},"/quantity":{"confirmed":null,"observedAtEpochMs":null,"source":"email","sourceRef":"café-1"}},"occurrenceTimeQuality":"source_reported","originDeviceId":null,"producerBuildAtResolution":null,"sourceKind":"mixed","sourceUpdatedAtEpochMs":null},"quantity":{"unit":"L","value":"38.800470786"},"rawTorqueOdometer":{"kilometers":"68825.2","observedAtEpochMs":1794096000000,"resolutionKm":"0.1"},"vehicle":{"displayUnits":"imperial","make":null,"model":null,"name":"Example vehicle","syncId":"vehicle-1","vin":null,"year":null},"voidReason":null}""",
        )
    }
}
