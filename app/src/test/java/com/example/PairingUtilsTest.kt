package com.example

import com.example.core.CameraFacing
import com.example.core.DeviceStatus
import com.example.core.OperatingMode
import com.example.core.PairingUtils
import com.example.core.RemoteCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingUtilsTest {

    @Test
    fun generatePairingCode_returnsSixValidUppercaseAlphanumericChars() {
        repeat(25) {
            val code = PairingUtils.generatePairingCode()
            assertEquals(6, code.length)
            assertTrue("Code $code should match [A-Z0-9]{6}", PairingUtils.isValidCode(code))
        }
    }

    @Test
    fun normalizeCode_stripsSymbolsAndUppercases() {
        assertEquals("K9M4X2", PairingUtils.normalizeCode("k9m-4x2"))
        assertEquals("ABCDEF", PairingUtils.normalizeCode("abcdef123"))
        assertFalse(PairingUtils.isValidCode("SHORT"))
        assertFalse(PairingUtils.isValidCode("AB$%12"))
    }

    @Test
    fun parsePairingCode_handlesQrUriAndBareCode() {
        val uri = PairingUtils.buildQrPayload("cam_abc123", "k9m4x2")
        assertEquals("officecam://pair?deviceId=cam_abc123&code=K9M4X2", uri)
        assertEquals("K9M4X2", PairingUtils.parsePairingCode(uri))
        assertEquals("R7T3P8", PairingUtils.parsePairingCode("r7t-3p8"))
        assertNull(PairingUtils.parsePairingCode("officecam://pair?deviceId=only_id"))
        assertNull(PairingUtils.parsePairingCode(""))
    }

    @Test
    fun enumParsing_fallsBackSafelyOnUnknownValues() {
        assertEquals(OperatingMode.UNSET, OperatingMode.fromRaw("UNKNOWN_FUTURE"))
        assertEquals(CameraFacing.BACK, CameraFacing.fromRaw(null))
        assertEquals(CameraFacing.FRONT, CameraFacing.BACK.toggled())
        assertEquals(DeviceStatus.OFFLINE, DeviceStatus.fromRaw("CORRUPTED"))
        assertEquals(RemoteCommand.NONE, RemoteCommand.fromRaw("BAD_CMD"))
    }

    @Test
    fun buildQrPayload_doesNotExposeHttpUrlsOrTokens() {
        val payload = PairingUtils.buildQrPayload("cam_123", "H4P8W2")
        assertFalse(payload.contains("http://"))
        assertFalse(payload.contains("https://"))
        assertFalse(payload.contains("token="))
        assertNotNull(PairingUtils.parsePairingCode(payload))
    }
}
