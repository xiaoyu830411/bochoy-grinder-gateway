package com.yanglinkui.bochoy.grinder.core.ble

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Executes the normative shared codec vectors; values are not duplicated as test expectations. */
class CrystalCodecVectorTest {
    private val json = Json

    private fun vector(name: String) = json.parseToJsonElement(
        File(System.getProperty("contractRoot"), "vectors/device/$name.json").readText(),
    ).jsonObject

    @Test
    fun `shared big endian vector decodes and encodes exactly`() {
        val vector = vector("decode-big-endian")
        val bytes = vector.getValue("given").jsonObject.getValue("bytes").jsonArray
            .map { it.jsonPrimitive.int.toByte() }.toByteArray()
        val expected = vector.getValue("expected").jsonObject
        assertEquals(expected.getValue("value").jsonPrimitive.int, CrystalCodec.decode(bytes))
        assertArrayEquals(
            expected.getValue("encoded").jsonArray.map { it.jsonPrimitive.int.toByte() }.toByteArray(),
            CrystalCodec.encode(expected.getValue("value").jsonPrimitive.int),
        )
    }

    @Test
    fun `shared malformed lengths are all rejected without a zero fallback`() {
        val vector = vector("decode-rejects-length")
        val arrays = vector.getValue("given").jsonObject.getValue("byteArrays").jsonArray
        assertEquals(true, vector.getValue("expected").jsonObject.getValue("allRejected").jsonPrimitive.content.toBoolean())
        for (array in arrays) {
            val bytes = array.jsonArray.map { it.jsonPrimitive.int.toByte() }.toByteArray()
            assertNull(CrystalCodec.decode(bytes))
        }
    }
}
