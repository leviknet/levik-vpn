package com.leviknet.vpn.corehost

import com.leviknet.vpn.LevikVpnApplication
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LevikVpnApplicationProcessGuardTest {
    private val pkg = "com.leviknet.vpn"

    @Test
    fun `classifies main and isolated core host processes accurately`() {
        assertEquals(
            LevikVpnApplication.ProcessKind.MAIN,
            LevikVpnApplication.classifyProcessName(pkg, pkg),
        )
        assertEquals(
            LevikVpnApplication.ProcessKind.MAIN,
            LevikVpnApplication.classifyProcessName(null, pkg),
        )
        assertEquals(
            LevikVpnApplication.ProcessKind.CORE_HOST,
            LevikVpnApplication.classifyProcessName("$pkg:core_tsubasa", pkg),
        )
        assertEquals(
            LevikVpnApplication.ProcessKind.CORE_HOST,
            LevikVpnApplication.classifyProcessName("$pkg:core_tsubasa_standby", pkg),
        )
        assertEquals(
            LevikVpnApplication.ProcessKind.CORE_HOST,
            LevikVpnApplication.classifyProcessName("$pkg:core_probe", pkg),
        )
        assertEquals(
            LevikVpnApplication.ProcessKind.CORE_HOST,
            LevikVpnApplication.classifyProcessName("$pkg:core_tuic", pkg),
        )
        assertEquals(
            LevikVpnApplication.ProcessKind.CORE_HOST,
            LevikVpnApplication.classifyProcessName("$pkg:core_trusttunnel", pkg),
        )
        assertEquals(
            LevikVpnApplication.ProcessKind.YANDEX_GUEST,
            LevikVpnApplication.classifyProcessName("$pkg:yandex_guest", pkg),
        )
        assertEquals(
            LevikVpnApplication.ProcessKind.OTHER_ISOLATED,
            LevikVpnApplication.classifyProcessName("$pkg:other_service", pkg),
        )
        assertEquals(
            LevikVpnApplication.ProcessKind.OTHER_ISOLATED,
            LevikVpnApplication.classifyProcessName("com.other.app", pkg),
        )
    }

    @Test
    fun `parses proc self cmdline NUL-terminated bytes for API 26-27 detection`() {
        val cmdline = "com.leviknet.vpn.debug:core_tsubasa\u0000\u0000\u0000extra".toByteArray(Charsets.UTF_8)
        assertEquals(
            "com.leviknet.vpn.debug:core_tsubasa",
            LevikVpnApplication.parseProcCmdlineBytes(cmdline),
        )
        assertEquals(
            LevikVpnApplication.ProcessKind.CORE_HOST,
            LevikVpnApplication.classifyProcessName(
                LevikVpnApplication.parseProcCmdlineBytes(cmdline),
                "com.leviknet.vpn.debug",
            ),
        )
        assertNull(LevikVpnApplication.parseProcCmdlineBytes(byteArrayOf(0, 0, 0)))
        assertNull(LevikVpnApplication.parseProcCmdlineBytes(ByteArray(0)))
    }
}
