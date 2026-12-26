package com.yanglinkui.bochoy.grinder.core.gateway

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ContractModelTest {
    private val json = Json { ignoreUnknownKeys = false }

    @Test
    fun `complete parameters retain all three native integer ranges`() {
        val parameters = Parameters(830, 1200, 100)
        assertTrue(parameters.isValid())
        val encoded = json.encodeToString(Parameters.serializer(), parameters)
        assertEquals(
            setOf("targetGrindSetting", "motorSetting", "feedSetting"),
            json.parseToJsonElement(encoded).jsonObject.keys,
        )
        assertTrue(Parameters(0, 0, 0).isValid())
        assertTrue(Parameters(1500, 1500, 150).isValid())
        assertFalse(Parameters(-1, 1200, 100).isValid())
        assertFalse(Parameters(1501, 1200, 100).isValid())
        assertFalse(Parameters(830, 1501, 100).isValid())
        assertFalse(Parameters(830, 1200, -1).isValid())
        assertFalse(Parameters(830, 1200, 151).isValid())
    }

    @Test
    fun `operation request requires the payload belonging to its kind`() {
        assertTrue(CreateOperationRequest("client", "request", OperationKind.LOAD_PARAMETERS, parameters = Parameters(1, 2, 3)).validate().isEmpty())
        assertTrue(CreateOperationRequest("client", "request", OperationKind.LOAD_PARAMETERS).validate().isNotEmpty())
        assertTrue(CreateOperationRequest("client", "request", OperationKind.SMART_START, parametersRevision = "revision").validate().isEmpty())
        assertTrue(CreateOperationRequest("client", "request", OperationKind.SMART_START).validate().isNotEmpty())
        assertTrue(CreateOperationRequest("client", "request", OperationKind.BIND, discoveryOperationId = "discovery", candidateId = "candidate").validate().isEmpty())
        assertTrue(CreateOperationRequest("client", "request", OperationKind.BIND).validate().isNotEmpty())
        assertTrue(CreateOperationRequest("", "request", OperationKind.STOP).validate().isNotEmpty())
        assertTrue(CreateOperationRequest("client", "", OperationKind.STOP).validate().isNotEmpty())
    }

    @Test
    fun `wire enum names are stable`() {
        assertEquals("loadParameters", json.encodeToString(OperationKind.serializer(), OperationKind.LOAD_PARAMETERS).trim('"'))
        assertEquals("smartStart", json.encodeToString(OperationKind.serializer(), OperationKind.SMART_START).trim('"'))
        assertEquals("not_executed_requires_retry", ErrorCode.NOT_EXECUTED_REQUIRES_RETRY.wireValue)
        assertEquals("result_unconfirmed", ErrorCode.RESULT_UNCONFIRMED.wireValue)
    }
}
