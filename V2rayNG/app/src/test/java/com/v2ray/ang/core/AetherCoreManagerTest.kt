package com.v2ray.ang.core

import android.util.Log
import com.google.gson.JsonParser
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.dto.V2rayConfig
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.AetherFingerprint
import com.v2ray.ang.enums.AetherIpVersion
import com.v2ray.ang.enums.AetherObfuscation
import com.v2ray.ang.enums.AetherProtocol
import com.v2ray.ang.enums.AetherScanMode
import com.v2ray.ang.enums.AetherTransport
import com.v2ray.ang.enums.EConfigType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class AetherCoreManagerTest {

    private fun profile(
        protocol: AetherProtocol = AetherProtocol.MASQUE,
        transport: AetherTransport = AetherTransport.HTTP3,
        server: String? = null,
        port: String? = null,
        outer: String? = null,
        inner: String? = null,
        fragment: Boolean? = null,
    ) = ProfileItem(
        configType = EConfigType.AETHER,
        remarks = "test",
        server = server,
        serverPort = port,
        aetherProtocol = protocol.type,
        aetherTransport = transport.type,
        aetherScanMode = AetherScanMode.VERIFIED.type,
        aetherObfuscation = AetherObfuscation.AGGRESSIVE.type,
        aetherIpVersion = AetherIpVersion.DUAL.type,
        aetherWiwOuter = outer,
        aetherWiwInner = inner,
        aetherFragment = fragment,
    )

    private fun valueAfter(arguments: List<String>, flag: String): String? =
        arguments.indexOf(flag).takeIf { it >= 0 }?.let { arguments.getOrNull(it + 1) }

    @Test
    fun bindsToTheLoopbackPortItIsGiven() {
        assertEquals("127.0.0.1:10819", valueAfter(AetherCoreManager.buildArguments(profile(), 10819), "--bind"))
        assertEquals("127.0.0.1:0", valueAfter(AetherCoreManager.buildArguments(profile(), 0, scan = true), "--bind"))
    }

    @Test
    fun theChosenModesAreForwarded() {
        val arguments = AetherCoreManager.buildArguments(profile(), 10819)
        assertEquals("masque", valueAfter(arguments, "--protocol"))
        assertEquals("verified", valueAfter(arguments, "--scan"))
        assertEquals("aggressive", valueAfter(arguments, "--noize"))
        assertEquals("both", valueAfter(arguments, "--ip"))
        assertEquals("info", valueAfter(arguments, "--log-level"))
    }

    @Test
    fun eachProtocolIsNamedToTheCore() {
        assertEquals("wg", valueAfter(AetherCoreManager.buildArguments(profile(AetherProtocol.WIREGUARD), 10819), "--protocol"))
        assertEquals("gool", valueAfter(AetherCoreManager.buildArguments(profile(AetherProtocol.GOOL), 10819), "--protocol"))
        assertEquals("mim", valueAfter(AetherCoreManager.buildArguments(profile(AetherProtocol.MIM), 10819), "--protocol"))
        // Gool is WireGuard over MASQUE to the core; WARP-in-WARP is its classic gool, asked for by name.
        assertEquals("gool", valueAfter(AetherCoreManager.buildArguments(profile(AetherProtocol.WG_OVER_MASQUE), 10819), "--protocol"))
        assertTrue("--gool-classic" in AetherCoreManager.buildArguments(profile(AetherProtocol.GOOL), 10819))
        assertTrue("--gool-classic" in AetherCoreManager.buildArguments(profile(AetherProtocol.GOOL), 0, scan = true))
        for (protocol in AetherProtocol.entries - AetherProtocol.GOOL) {
            assertFalse("--gool-classic" in AetherCoreManager.buildArguments(profile(protocol), 10819), protocol.type)
        }
    }

    @Test
    fun theProtocolOfTheArgumentsOfAProfileIsTheProfiles() {
        for (protocol in AetherProtocol.entries) {
            for (scan in listOf(false, true)) {
                val hopless = AetherCoreManager.buildArguments(profile(protocol), 10819, scan)
                assertEquals(protocol, AetherCoreManager.protocolOf(hopless), "${protocol.type} scan=$scan")
                val hops = AetherCoreManager.buildArguments(profile(protocol, outer = "162.159.192.1:443", inner = "188.114.96.1:2408"), 10819, scan)
                assertEquals(protocol, AetherCoreManager.protocolOf(hops), "${protocol.type} hops scan=$scan")
            }
        }
    }

    @Test
    fun http2AndFragmentationOnlyApplyToTunnelsOverMasque() {
        assertFalse(AetherCoreManager.buildArguments(profile(fragment = true), 10819).contains("--h2"))
        assertFalse(AetherCoreManager.buildArguments(profile(fragment = true), 10819).contains("--fragment"))

        val http2 = AetherCoreManager.buildArguments(profile(transport = AetherTransport.HTTP2), 10819)
        assertTrue(http2.contains("--h2"))
        // Off is no flag at all: the core fragments nothing unless told to, and has no flag for off.
        assertFalse(http2.contains("--fragment"))
        assertFalse(http2.contains("--no-fragment"))

        val fragmented = AetherCoreManager.buildArguments(profile(transport = AetherTransport.HTTP2, fragment = true), 10819)
        assertTrue(fragmented.contains("--fragment"))

        val wireguard = AetherCoreManager.buildArguments(
            profile(AetherProtocol.WIREGUARD, AetherTransport.HTTP2, fragment = true),
            10819
        )
        assertFalse(wireguard.contains("--h2"))
        assertFalse(wireguard.contains("--fragment"))

        // WireGuard over MASQUE rides the MASQUE carrier chosen here, as the WireGuard inside it does.
        val goolOverMasque = AetherCoreManager.buildArguments(profile(AetherProtocol.WG_OVER_MASQUE, AetherTransport.HTTP2, fragment = true), 10819)
        assertTrue(goolOverMasque.contains("--h2"))
        assertTrue(goolOverMasque.contains("--fragment"))
        assertFalse(AetherCoreManager.buildArguments(profile(AetherProtocol.WG_OVER_MASQUE, AetherTransport.HTTP2), 10819).contains("--fragment"))

        // Both masque-in-masque hops ride on the carrier chosen here.
        val mim = AetherCoreManager.buildArguments(profile(AetherProtocol.MIM, AetherTransport.HTTP2, fragment = true), 10819)
        assertTrue(mim.contains("--h2"))
        assertTrue(mim.contains("--fragment"))
        assertFalse(AetherCoreManager.buildArguments(profile(AetherProtocol.MIM, fragment = true), 10819).contains("--h2"))
    }

    @Test
    fun fragmentValuesReachTheCoreOnlyWhenFragmentingIsOn() {
        val tuned = profile(transport = AetherTransport.HTTP2, fragment = true).apply {
            aetherFragmentSize = "32-16"
            aetherFragmentDelay = "5"
        }
        val arguments = AetherCoreManager.buildArguments(tuned, 10819)
        assertEquals("16-32", valueAfter(arguments, "--fragment-size"))
        assertEquals("5", valueAfter(arguments, "--fragment-delay"))

        val off = AetherCoreManager.buildArguments(tuned.copy(aetherFragment = false), 10819)
        assertFalse(off.contains("--fragment"))
        assertFalse(off.contains("--fragment-size"))
        assertFalse(off.contains("--fragment-delay"))

        val invalid = AetherCoreManager.buildArguments(tuned.copy(aetherFragmentSize = "0", aetherFragmentDelay = "x"), 10819)
        assertTrue(invalid.contains("--fragment"))
        assertFalse(invalid.contains("--fragment-size"))
        assertFalse(invalid.contains("--fragment-delay"))
    }

    @Test
    fun aPinnedEndpointIsForwardedInTheCoreFormat() {
        assertEquals(
            "162.159.198.1:443",
            valueAfter(AetherCoreManager.buildArguments(profile(server = "162.159.198.1", port = "443"), 10819), "--peer")
        )
        assertEquals(
            "[2606:4700:d0::a29f:c001]:2408",
            valueAfter(
                AetherCoreManager.buildArguments(
                    profile(AetherProtocol.WIREGUARD, server = "2606:4700:d0::a29f:c001", port = "2408"),
                    10819
                ),
                "--peer"
            )
        )
    }

    @Test
    fun anEndpointTheCoreCannotReadIsLeftToTheScan() {
        assertNull(valueAfter(AetherCoreManager.buildArguments(profile(), 10819), "--peer"))
        assertNull(valueAfter(AetherCoreManager.buildArguments(profile(server = "162.159.198.1"), 10819), "--peer"))
        assertNull(valueAfter(AetherCoreManager.buildArguments(profile(port = "443"), 10819), "--peer"))
        assertNull(valueAfter(AetherCoreManager.buildArguments(profile(server = "162.159.198.1", port = "0"), 10819), "--peer"))
        assertNull(
            valueAfter(AetherCoreManager.buildArguments(profile(server = "engage.cloudflareclient.com", port = "2408"), 10819), "--peer")
        )
    }

    @Test
    fun bothGoolHopsReachTheCoreWhenNamedByHand() {
        val arguments = AetherCoreManager.buildArguments(
            profile(AetherProtocol.GOOL, outer = "162.159.192.1:2408", inner = "188.114.96.1:894"),
            10819
        )
        assertEquals("162.159.192.1:2408", valueAfter(arguments, "--wiw-outer"))
        assertEquals("188.114.96.1:894", valueAfter(arguments, "--wiw-inner"))
        assertFalse(arguments.contains("--wiw-scan"))
        assertFalse(arguments.contains("--peer"))
        assertTrue(arguments.contains("--gool-classic"))
        assertFalse(arguments.contains("--gool-peer"))
    }

    @Test
    fun wireGuardOverMasqueDialsItsGatewayAndItsWireGuardEndpointByTheirOwnFlags() {
        val named = AetherCoreManager.buildArguments(
            profile(AetherProtocol.WG_OVER_MASQUE, outer = "162.159.198.1:443", inner = "162.159.192.1:2408"),
            10819
        )
        assertEquals("162.159.198.1:443", valueAfter(named, "--peer"))
        assertEquals("162.159.192.1:2408", valueAfter(named, "--gool-peer"))
        // No classic gool word: any of them would turn the core to WireGuard in WireGuard.
        for (flag in listOf("--gool-classic", "--wiw-outer", "--wiw-inner", "--wiw-scan", "--mim-outer", "--mim-inner", "--mim-scan")) {
            assertFalse(named.contains(flag), flag)
        }
        // The same address on both hops is no problem for the core here.
        val shared = AetherCoreManager.buildArguments(
            profile(AetherProtocol.WG_OVER_MASQUE, outer = "162.159.192.1:443", inner = "162.159.192.1:2408"),
            10819
        )
        assertEquals("162.159.192.1:443", valueAfter(shared, "--peer"))
        assertEquals("162.159.192.1:2408", valueAfter(shared, "--gool-peer"))

        // Left blank, the gateway is scanned for and the WireGuard endpoint is the one WARP assigns.
        val blank = AetherCoreManager.buildArguments(profile(AetherProtocol.WG_OVER_MASQUE, server = "162.159.198.1", port = "443"), 10819)
        assertFalse(blank.contains("--peer"))
        assertFalse(blank.contains("--gool-peer"))
        assertFalse(blank.contains("--wiw-scan"))
        val malformed = AetherCoreManager.buildArguments(profile(AetherProtocol.WG_OVER_MASQUE, outer = "162.159.198.1", inner = "x:2408"), 10819)
        assertFalse(malformed.contains("--peer"))
        assertFalse(malformed.contains("--gool-peer"))

        // A scan looks for the gateway afresh and keeps the WireGuard endpoint the session dials.
        val scan = AetherCoreManager.buildArguments(
            profile(AetherProtocol.WG_OVER_MASQUE, outer = "162.159.198.1:443", inner = "162.159.192.1:2408"),
            0,
            scan = true
        )
        assertFalse(scan.contains("--peer"))
        assertEquals("162.159.192.1:2408", valueAfter(scan, "--gool-peer"))
        assertTrue(scan.contains("--no-quick-reconnect"))
    }

    @Test
    fun namingOneGoolHopLeavesTheOtherToTheScan() {
        val arguments = AetherCoreManager.buildArguments(profile(AetherProtocol.GOOL, inner = "188.114.96.1:894"), 10819)
        assertNull(valueAfter(arguments, "--wiw-outer"))
        assertEquals("188.114.96.1:894", valueAfter(arguments, "--wiw-inner"))
        assertFalse(arguments.contains("--wiw-scan"))
    }

    @Test
    fun goolScansForHopsItCannotUse() {
        assertTrue(AetherCoreManager.buildArguments(profile(AetherProtocol.GOOL), 10819).contains("--wiw-scan"))
        assertTrue(AetherCoreManager.buildArguments(profile(AetherProtocol.GOOL), 10819).contains("--gool-classic"))

        val malformed = AetherCoreManager.buildArguments(profile(AetherProtocol.GOOL, outer = "162.159.192.1"), 10819)
        assertNull(valueAfter(malformed, "--wiw-outer"))
        assertTrue(malformed.contains("--wiw-scan"))

        val pinnedEndpoint = AetherCoreManager.buildArguments(
            profile(AetherProtocol.GOOL, server = "162.159.198.1", port = "443"),
            10819
        )
        assertFalse(pinnedEndpoint.contains("--peer"))
        assertTrue(pinnedEndpoint.contains("--wiw-scan"))
    }

    @Test
    fun aRunReusesTheLastGatewayButAScanLooksAfresh() {
        val run = AetherCoreManager.buildArguments(profile(server = "162.159.198.1", port = "443"), 10819)
        assertTrue(run.contains("--quick-reconnect"))
        assertFalse(run.contains("--no-quick-reconnect"))

        val scan = AetherCoreManager.buildArguments(profile(server = "162.159.198.1", port = "443"), 0, scan = true)
        assertTrue(scan.contains("--no-quick-reconnect"))
        assertFalse(scan.contains("--quick-reconnect"))
        assertFalse(scan.contains("--peer"))
    }

    @Test
    fun mimHopsReachTheCoreUnderTheirOwnFlags() {
        val both = AetherCoreManager.buildArguments(
            profile(AetherProtocol.MIM, outer = "162.159.192.1:443", inner = "188.114.96.1:443"),
            10819
        )
        assertEquals("162.159.192.1:443", valueAfter(both, "--mim-outer"))
        assertEquals("188.114.96.1:443", valueAfter(both, "--mim-inner"))
        assertFalse(both.contains("--mim-scan"))
        assertFalse(both.contains("--peer"))
        assertFalse(both.contains("--wiw-outer"))

        val innerOnly = AetherCoreManager.buildArguments(profile(AetherProtocol.MIM, inner = "188.114.96.1:443"), 10819)
        assertNull(valueAfter(innerOnly, "--mim-outer"))
        assertEquals("188.114.96.1:443", valueAfter(innerOnly, "--mim-inner"))
        assertFalse(innerOnly.contains("--mim-scan"))
    }

    @Test
    fun mimScansForHopsItCannotUse() {
        assertTrue(AetherCoreManager.buildArguments(profile(AetherProtocol.MIM), 10819).contains("--mim-scan"))

        val malformed = AetherCoreManager.buildArguments(profile(AetherProtocol.MIM, outer = "162.159.192.1"), 10819)
        assertNull(valueAfter(malformed, "--mim-outer"))
        assertTrue(malformed.contains("--mim-scan"))

        val pinnedEndpoint = AetherCoreManager.buildArguments(
            profile(AetherProtocol.MIM, server = "162.159.198.1", port = "443"),
            10819
        )
        assertFalse(pinnedEndpoint.contains("--peer"))
        assertTrue(pinnedEndpoint.contains("--mim-scan"))

        val scan = AetherCoreManager.buildArguments(
            profile(AetherProtocol.MIM, outer = "162.159.192.1:443", inner = "188.114.96.1:443"),
            0,
            scan = true
        )
        assertFalse(scan.contains("--mim-outer"))
        assertFalse(scan.contains("--mim-inner"))
        assertTrue(scan.contains("--mim-scan"))
    }

    @Test
    fun aGoolScanIgnoresTheHopsItWasGiven() {
        val scan = AetherCoreManager.buildArguments(
            profile(AetherProtocol.GOOL, outer = "162.159.192.1:2408", inner = "188.114.96.1:894"),
            0,
            scan = true
        )
        assertFalse(scan.contains("--wiw-outer"))
        assertFalse(scan.contains("--wiw-inner"))
        assertTrue(scan.contains("--wiw-scan"))
        assertTrue(scan.contains("--gool-classic"))
    }

    @Test
    fun coreOutputKeepsItsLogLevel() {
        assertEquals(Log.ERROR, AetherCoreManager.outputPriority("[2026-09-11T10:00:00.000Z ERROR aether] config parse failed"))
        assertEquals(Log.WARN, AetherCoreManager.outputPriority("[2026-09-11T10:00:00.000Z WARN  aether] [-] tunnel ended"))
        assertEquals(Log.INFO, AetherCoreManager.outputPriority("[2026-09-11T10:00:00.000Z INFO  aether] [+] identity ready"))
        assertEquals(Log.DEBUG, AetherCoreManager.outputPriority("[2026-09-11T10:00:00.000Z DEBUG aether::quic] packet"))
        assertEquals(Log.DEBUG, AetherCoreManager.outputPriority("[2026-09-11T10:00:00.000Z TRACE aether] packet"))
    }

    @Test
    fun theTestWaitsUntilTheCoreStartsListening() = runBlocking {
        var polls = 0
        assertTrue(AetherCoreManager.awaitReady(5_000, 10, { true }, { ++polls >= 3 }))
        assertEquals(3, polls)
    }

    @Test
    fun theTestGivesUpWhenTheCoreStopsOrTakesTooLong() = runBlocking {
        assertFalse(AetherCoreManager.awaitReady(5_000, 10, { false }, { true }))

        var polls = 0
        assertFalse(AetherCoreManager.awaitReady(5_000, 10, { polls < 2 }, { polls++; false }))

        assertFalse(AetherCoreManager.awaitReady(100, 10, { true }, { false }))
    }

    @Test
    fun theWarmUpReportsAListenerACoreExitOrNothingAtAll() {
        assertEquals(
            AetherCoreManager.WarmUpOutcome.LISTENING,
            AetherCoreManager.warmUpOutcome(listening = true, active = true, serviceRunning = true)
        )
        assertEquals(
            AetherCoreManager.WarmUpOutcome.CORE_EXITED,
            AetherCoreManager.warmUpOutcome(listening = false, active = true, serviceRunning = true)
        )
        assertEquals(
            AetherCoreManager.WarmUpOutcome.ABANDONED,
            AetherCoreManager.warmUpOutcome(listening = false, active = false, serviceRunning = true)
        )
        assertEquals(
            AetherCoreManager.WarmUpOutcome.ABANDONED,
            AetherCoreManager.warmUpOutcome(listening = true, active = true, serviceRunning = false)
        )
        assertEquals(
            AetherCoreManager.WarmUpOutcome.ABANDONED,
            AetherCoreManager.warmUpOutcome(listening = true, active = false, serviceRunning = true)
        )
    }

    @Test
    fun aFatalErrorFromTheCoreIsAnError() {
        assertEquals(Log.ERROR, AetherCoreManager.outputPriority("Error: Api(\"too many registrations\")"))
    }

    @Test
    fun theLogHeaderIsStrippedFromCoreOutput() {
        assertEquals(
            "[+] candidate ok 162.159.197.3:443 rtt=84ms",
            AetherCoreManager.outputMessage("[2026-09-11T10:00:00.000Z INFO  aether::prober] [+] candidate ok 162.159.197.3:443 rtt=84ms")
        )
        assertEquals("[+] selected protocol: MASQUE", AetherCoreManager.outputMessage("[+] selected protocol: MASQUE"))
        assertEquals("fallback over tcp 443", AetherCoreManager.outputMessage("  fallback over tcp 443  "))
        assertEquals("", AetherCoreManager.outputMessage("   "))
    }

    @Test
    fun outputWithoutALogHeaderIsInformational() {
        assertEquals(Log.INFO, AetherCoreManager.outputPriority("  fallback over tcp 443 (--masque-http2) on this network."))
        assertEquals(Log.INFO, AetherCoreManager.outputPriority("[unterminated header"))
        assertEquals(Log.INFO, AetherCoreManager.outputPriority("[]"))
    }

    @Test
    fun theSessionLogLevelFollowsTheAppSetting() {
        assertEquals("debug", AetherCoreManager.coreLogLevel("debug"))
        assertEquals("info", AetherCoreManager.coreLogLevel("info"))
        assertEquals("warn", AetherCoreManager.coreLogLevel("warning"))
        assertEquals("warn", AetherCoreManager.coreLogLevel("Warn"))
        assertEquals("error", AetherCoreManager.coreLogLevel("error"))
        assertEquals("error", AetherCoreManager.coreLogLevel("none"))
        assertEquals("info", AetherCoreManager.coreLogLevel(null))
        assertEquals("info", AetherCoreManager.coreLogLevel("verbose"))

        assertEquals("warn", valueAfter(AetherCoreManager.buildArguments(profile(), 10819, logLevel = "warn"), "--log-level"))
        assertEquals("info", valueAfter(AetherCoreManager.buildArguments(profile(), 0, scan = true), "--log-level"))
    }

    @Test
    fun aLeftoverCoreIsRecognisedByItsPortOrItsDeadOwner() {
        val session = listOf("/data/app/lib/libaether.so", "--bind", "127.0.0.1:10819", "--protocol", "masque")
        val scan = listOf("/data/app/lib/libaether.so", "--bind", "127.0.0.1:0", "--protocol", "masque")

        assertEquals("127.0.0.1:10819", AetherCoreManager.bindAddressOf(session))
        assertNull(AetherCoreManager.bindAddressOf(listOf("/data/app/lib/libaether.so", "--bind")))
        assertNull(AetherCoreManager.bindAddressOf(emptyList()))

        assertTrue(AetherCoreManager.isStale(session, ownerAlive = true, bindAddress = "127.0.0.1:10819"))
        assertTrue(AetherCoreManager.isStale(session, ownerAlive = null, bindAddress = "127.0.0.1:10819"))
        assertFalse(AetherCoreManager.isStale(scan, ownerAlive = true, bindAddress = "127.0.0.1:10819"))
        assertFalse(AetherCoreManager.isStale(scan, ownerAlive = null, bindAddress = "127.0.0.1:10819"))
        assertTrue(AetherCoreManager.isStale(scan, ownerAlive = false, bindAddress = "127.0.0.1:10819"))
        assertTrue(AetherCoreManager.isStale(scan, ownerAlive = false, bindAddress = null))
        assertFalse(AetherCoreManager.isStale(session, ownerAlive = true, bindAddress = null))
        assertFalse(AetherCoreManager.isStale(session, ownerAlive = null, bindAddress = null))
    }

    @Test
    fun theSessionIsRecognisedWhileItScansAndWhileItListens() {
        val session = listOf("/data/app/lib/libaether.so", "--bind", "127.0.0.1:10819", "--protocol", "masque")
        val scan = listOf("/data/app/lib/libaether.so", "--bind", "127.0.0.1:0", "--protocol", "masque")

        assertTrue(AetherCoreManager.isSession(session, ownerAlive = true, sessionMarked = true, sessionAddress = "127.0.0.1:10819"))
        assertFalse(AetherCoreManager.isSession(session, ownerAlive = false, sessionMarked = true, sessionAddress = "127.0.0.1:10819"))
        assertFalse(AetherCoreManager.isSession(scan, ownerAlive = true, sessionMarked = false, sessionAddress = "127.0.0.1:10819"))
        assertFalse(AetherCoreManager.isSession(emptyList(), ownerAlive = true, sessionMarked = false, sessionAddress = "127.0.0.1:10819"))
    }

    @Test
    fun theSessionOfACustomConfigurationIsRecognisedOnWhateverPortItListens() {
        val session = listOf("/data/app/lib/libaether.so", "--bind", "127.0.0.1:20808", "--protocol", "wg")
        val test = listOf("/data/app/lib/libaether.so", "--bind", "127.0.0.1:41234", "--protocol", "wg")

        // The mark tells them apart, not the port: a test core listens on a port of its own as well.
        assertTrue(AetherCoreManager.isSession(session, ownerAlive = true, sessionMarked = true, sessionAddress = "127.0.0.1:10819"))
        assertFalse(AetherCoreManager.isSession(test, ownerAlive = true, sessionMarked = false, sessionAddress = "127.0.0.1:10819"))
        assertEquals(20808, AetherCoreManager.bindPortOf(session))
        assertNull(AetherCoreManager.bindPortOf(listOf("/data/app/lib/libaether.so", "--bind")))
        assertNull(AetherCoreManager.bindPortOf(listOf("/data/app/lib/libaether.so", "--bind", "20808")))
    }

    @Test
    fun withoutAReadableEnvironmentTheSessionIsToldByTheAddressEveryProfileUses() {
        val session = listOf("/data/app/lib/libaether.so", "--bind", "127.0.0.1:10819", "--protocol", "masque")
        val scan = listOf("/data/app/lib/libaether.so", "--bind", "127.0.0.1:0", "--protocol", "masque")

        assertTrue(AetherCoreManager.isSession(session, ownerAlive = null, sessionMarked = null, sessionAddress = "127.0.0.1:10819"))
        assertFalse(AetherCoreManager.isSession(scan, ownerAlive = null, sessionMarked = null, sessionAddress = "127.0.0.1:10819"))
    }

    @Test
    fun theSessionMarkIsReadFromTheEnvironmentTheAppGaveTheCore() {
        assertTrue(AetherCoreManager.isSessionMarked(listOf("HOME=/x", "${AetherCoreManager.OWNER_ENV}=4242", "${AetherCoreManager.SESSION_ENV}=1")))
        assertFalse(AetherCoreManager.isSessionMarked(listOf("HOME=/x", "${AetherCoreManager.OWNER_ENV}=4242")))
        assertFalse(AetherCoreManager.isSessionMarked(emptyList()))
    }

    @Test
    fun theSessionProtocolIsReadFromItsArguments() {
        val gool = listOf("/data/app/lib/libaether.so", "--bind", "127.0.0.1:10819", "--protocol", "gool", "--scan", "balanced")
        assertEquals(AetherProtocol.WG_OVER_MASQUE, AetherCoreManager.protocolOf(gool))
        assertEquals(AetherProtocol.GOOL, AetherCoreManager.protocolOf(gool + "--gool-classic"))
        assertEquals(AetherProtocol.WIREGUARD, AetherCoreManager.protocolOf(listOf("/data/app/lib/libaether.so", "--protocol", "wg")))
        assertEquals(AetherProtocol.MASQUE, AetherCoreManager.protocolOf(listOf("/data/app/lib/libaether.so", "--protocol")))
        assertEquals(AetherProtocol.MASQUE, AetherCoreManager.protocolOf(emptyList()))
    }

    @Test
    fun theProtocolOfAHandWrittenCommandIsReadTheWayTheCoreReadsIt() {
        val bin = "/data/app/lib/libaether.so"
        assertEquals(AetherProtocol.WIREGUARD, AetherCoreManager.protocolOf(listOf(bin, "--wg")))
        assertEquals(AetherProtocol.WIREGUARD, AetherCoreManager.protocolOf(listOf(bin, "--warp")))
        // Gool is WireGuard over MASQUE, as aether 2.3.0 reads it.
        assertEquals(AetherProtocol.WG_OVER_MASQUE, AetherCoreManager.protocolOf(listOf(bin, "--wiw")))
        assertEquals(AetherProtocol.WG_OVER_MASQUE, AetherCoreManager.protocolOf(listOf(bin, "--gool")))
        assertEquals(AetherProtocol.MIM, AetherCoreManager.protocolOf(listOf(bin, "--mim")))
        assertEquals(AetherProtocol.MIM, AetherCoreManager.protocolOf(listOf(bin, "--masque-in-masque")))
        assertEquals(AetherProtocol.MIM, AetherCoreManager.protocolOf(listOf(bin, "--protocol", "mim")))
        // After --protocol the core takes other names as well, in any case; an unknown one is masque.
        assertEquals(AetherProtocol.MIM, AetherCoreManager.protocolOf(listOf(bin, "--protocol", "M2")))
        assertEquals(AetherProtocol.WG_OVER_MASQUE, AetherCoreManager.protocolOf(listOf(bin, "--protocol", "warp-in-warp")))
        // The app's own word for it is no word of the core's, which runs MASQUE on it.
        assertEquals(AetherProtocol.MASQUE, AetherCoreManager.protocolOf(listOf(bin, "--protocol", "wg-over-masque")))
        assertEquals(AetherProtocol.WIREGUARD, AetherCoreManager.protocolOf(listOf(bin, "--protocol", "WireGuard")))
        assertEquals(AetherProtocol.WIREGUARD, AetherCoreManager.protocolOf(listOf(bin, "--protocol", "warp")))
        assertEquals(AetherProtocol.MASQUE, AetherCoreManager.protocolOf(listOf(bin, "--wg", "--protocol", "something-else")))
        // The last word wins, as it does for the core.
        assertEquals(AetherProtocol.WG_OVER_MASQUE, AetherCoreManager.protocolOf(listOf(bin, "--wg", "--protocol", "gool")))
        assertEquals(AetherProtocol.WIREGUARD, AetherCoreManager.protocolOf(listOf(bin, "--protocol", "gool", "--wg")))
        assertEquals(AetherProtocol.MASQUE, AetherCoreManager.protocolOf(listOf(bin, "--gool-classic", "--masque")))
        assertEquals(AetherProtocol.GOOL, AetherCoreManager.protocolOf(listOf(bin, "--wg", "--gool-classic")))
        // --gool-peer selects gool as well, WireGuard over MASQUE unless something makes it the classic one.
        assertEquals(AetherProtocol.WG_OVER_MASQUE, AetherCoreManager.protocolOf(listOf(bin, "--gool-peer", "162.159.192.1:2408")))
        // --gool-classic, a warp-in-warp hop or a scan of the hops makes it the classic gool, wherever they stand.
        assertEquals(AetherProtocol.GOOL, AetherCoreManager.protocolOf(listOf(bin, "--gool-classic")))
        assertEquals(AetherProtocol.GOOL, AetherCoreManager.protocolOf(listOf(bin, "--gool-classic", "--protocol", "gool")))
        assertEquals(AetherProtocol.GOOL, AetherCoreManager.protocolOf(listOf(bin, "--gool", "--wiw-scan")))
        assertEquals(AetherProtocol.GOOL, AetherCoreManager.protocolOf(listOf(bin, "--gool-scan", "--protocol", "gool")))
        assertEquals(AetherProtocol.GOOL, AetherCoreManager.protocolOf(listOf(bin, "--protocol", "gool", "--gool-peers", "auto")))
        assertEquals(AetherProtocol.GOOL, AetherCoreManager.protocolOf(listOf(bin, "--gool", "--wiw-inner", "188.114.96.1:894")))
        assertEquals(AetherProtocol.GOOL, AetherCoreManager.protocolOf(listOf(bin, "--gool-peer", "162.159.192.1:2408", "--wiw-scan")))
        // A blank value sets nothing for the core.
        assertEquals(AetherProtocol.WG_OVER_MASQUE, AetherCoreManager.protocolOf(listOf(bin, "--gool", "--wiw-outer", " ")))
        assertEquals(AetherProtocol.MASQUE, AetherCoreManager.protocolOf(listOf(bin, "--wiw-peers", "")))
        // A warp-in-warp hop named without a protocol selects gool; asking for a scan of the hops does not.
        assertEquals(AetherProtocol.GOOL, AetherCoreManager.protocolOf(listOf(bin, "--wiw-outer", "162.159.192.1:2408")))
        assertEquals(AetherProtocol.GOOL, AetherCoreManager.protocolOf(listOf(bin, "--wiw-peers", "162.159.192.1:2408,188.114.96.1:2408")))
        assertEquals(AetherProtocol.MASQUE, AetherCoreManager.protocolOf(listOf(bin, "--wiw-peers", "auto")))
        assertEquals(AetherProtocol.MASQUE, AetherCoreManager.protocolOf(listOf(bin, "--wiw-scan")))
        assertEquals(AetherProtocol.WIREGUARD, AetherCoreManager.protocolOf(listOf(bin, "--wg", "--wiw-outer", "162.159.192.1:2408")))
        // A masque-in-masque hop selects mim the same way, and a warp-in-warp hop comes first when both are named.
        assertEquals(AetherProtocol.MIM, AetherCoreManager.protocolOf(listOf(bin, "--mim-outer", "162.159.192.1:443")))
        assertEquals(AetherProtocol.MIM, AetherCoreManager.protocolOf(listOf(bin, "--mim-peers", "162.159.192.1:443,188.114.96.1:443")))
        assertEquals(AetherProtocol.MASQUE, AetherCoreManager.protocolOf(listOf(bin, "--mim-peers", "auto")))
        assertEquals(AetherProtocol.MASQUE, AetherCoreManager.protocolOf(listOf(bin, "--mim-scan")))
        assertEquals(AetherProtocol.GOOL, AetherCoreManager.protocolOf(listOf(bin, "--mim-outer", "162.159.192.1:443", "--wiw-inner", "188.114.96.1:894")))
        assertEquals(AetherProtocol.MASQUE, AetherCoreManager.protocolOf(listOf(bin, "--masque", "--mim-outer", "162.159.192.1:443")))
        // A blank masque-in-masque hop sets nothing either, and the core runs MASQUE.
        assertEquals(AetherProtocol.MASQUE, AetherCoreManager.protocolOf(listOf(bin, "--mim-outer", "")))
        assertEquals(AetherProtocol.MASQUE, AetherCoreManager.protocolOf(listOf(bin, "--mim-peers", " ")))
        assertEquals(AetherProtocol.MASQUE, AetherCoreManager.protocolOf(listOf(bin, "--mim-peers", " auto ")))
        // Each hop setting is the last value given for it, as the variable the core reads: a blank one clears it.
        assertEquals(AetherProtocol.WG_OVER_MASQUE, AetherCoreManager.protocolOf(listOf(bin, "--gool", "--wiw-outer", "162.159.192.1:2408", "--wiw-outer", "")))
        assertEquals(AetherProtocol.GOOL, AetherCoreManager.protocolOf(listOf(bin, "--gool", "--wiw-outer", "", "--gool-outer", "162.159.192.1:2408")))
        assertEquals(AetherProtocol.MASQUE, AetherCoreManager.protocolOf(listOf(bin, "--mim-peers", "162.159.192.1:443,188.114.96.1:443", "--mim-scan")))
    }

    @Test
    fun theWordsOfACommandLineFromProcKeepItsEmptyArguments() {
        assertEquals(listOf("/data/app/lib/libaether.so", "--gool", "--wiw-outer", "", "--bind", "127.0.0.1:10819"), AetherCoreManager.nulSeparated("/data/app/lib/libaether.so\u0000--gool\u0000--wiw-outer\u0000\u0000--bind\u0000127.0.0.1:10819\u0000"))
        // Read as the core runs: WireGuard over MASQUE, the blank hop setting nothing.
        assertEquals(AetherProtocol.WG_OVER_MASQUE, AetherCoreManager.protocolOf(AetherCoreManager.nulSeparated("aether\u0000--gool\u0000--wiw-outer\u0000\u0000--bind\u0000127.0.0.1:10819\u0000")))
        assertEquals(listOf("HOME=/x", "PATTNG_AETHER_SESSION=1"), AetherCoreManager.nulSeparated("HOME=/x\u0000PATTNG_AETHER_SESSION=1\u0000"))
        assertEquals(emptyList<String>(), AetherCoreManager.nulSeparated(""))
        // A last word without its NUL stays.
        assertEquals(listOf("aether", "--wg"), AetherCoreManager.nulSeparated("aether\u0000--wg"))
    }

    @Test
    fun theSessionTakesTheAppLogLevelUnlessItsCommandNamesOne() {
        assertEquals(listOf("--wg", "--log-level", "warn"), AetherCoreManager.withLogLevel(listOf("--wg"), "warn"))
        assertEquals(listOf("--wg", "--log-level", "debug"), AetherCoreManager.withLogLevel(listOf("--wg", "--log-level", "debug"), "warn"))
        assertEquals(listOf("--wg", "--verbose"), AetherCoreManager.withLogLevel(listOf("--wg", "--verbose"), "warn"))
    }

    @Test
    fun theListenerIsReplacedWhereverItStands() {
        assertEquals(listOf("--wg", "--bind", "127.0.0.1:41234"), AetherCoreManager.withListener(listOf("--bind", "127.0.0.1:10819", "--wg"), "--bind", 41234))
        assertEquals(listOf("--wg", "--bind", "127.0.0.1:41234"), AetherCoreManager.withListener(listOf("--wg"), "--bind", 41234))
        assertEquals(
            listOf("--wg", "--bind", "127.0.0.1:41234"),
            AetherCoreManager.withListener(listOf("--wg", "--bind", "127.0.0.1:1", "--bind", "127.0.0.1:2"), "--bind", 41234)
        )
        assertEquals(41234, AetherCoreManager.bindPortOf(AetherCoreManager.withListener(listOf("--bind", "127.0.0.1:10819", "--wg"), "--bind", 41234)))
    }











    @Test
    fun theTunnelIsToldApartWithoutItsListenersOrLogLevel() {
        assertEquals(
            listOf("--wg"),
            AetherCoreManager.tunnelArguments(listOf("--wg", "--bind", "127.0.0.1:1819", "--log-level", "info"))
        )
    }

    @Test
    fun aListenerCountsOnceItAnswersTheSocksGreeting() {
        // Bound but not served yet, as Tor's listener is before Tor has bootstrapped: the connection is taken, nothing is said.
        ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { silent ->
            assertFalse(AetherCoreManager.answersSocks(silent.localPort))
        }
        val closedPort = ServerSocket(0).use { it.localPort }
        assertFalse(AetherCoreManager.answersSocks(closedPort))
        SocksGreeter().use { assertTrue(AetherCoreManager.answersSocks(it.port)) }
    }

    private fun valuesAfter(arguments: List<String>, flag: String): List<String> =
        arguments.indices.filter { arguments[it] == flag }.mapNotNull { arguments.getOrNull(it + 1) }

    /** Answers the SOCKS5 greeting and nothing more, as a served listener does. */
    private class SocksGreeter : AutoCloseable {
        private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        val port: Int get() = server.localPort

        init {
            thread(isDaemon = true) {
                while (true) {
                    val client = try {
                        server.accept()
                    } catch (_: IOException) {
                        return@thread
                    }
                    thread(isDaemon = true) {
                        runCatching {
                            client.use {
                                val input = DataInputStream(it.getInputStream())
                                input.readByte()
                                repeat(input.readUnsignedByte()) { input.readByte() }
                                it.getOutputStream().write(byteArrayOf(5, 0))
                            }
                        }
                    }
                }
            }
        }

        override fun close() = server.close()
    }


    @Test
    fun theFingerprintShapesEveryMasqueTunnelAndNoOther() {
        for (protocol in listOf(AetherProtocol.MASQUE, AetherProtocol.MIM, AetherProtocol.WG_OVER_MASQUE)) {
            for (transport in AetherTransport.entries) {
                // Chrome's rule is named, whatever the core's default; BoringSSL orders it by the phone's AES
                // instructions as it does the TLS 1.3 suites. So are Chrome's groups, the post-quantum one first. Chrome
                // sends GREASE.
                val chrome = AetherCoreManager.buildArguments(profile(protocol, transport), 10819)
                assertEquals("ALL:!aPSK:!ECDSA+SHA1:!3DES", valueAfter(chrome, "--tls-ciphers"))
                assertEquals("X25519MLKEM768:X25519:P-256:P-384", valueAfter(chrome, "--tls-groups"))
                assertFalse("--disable-grease" in chrome)
                // BoringSSL's TLS 1.3 order and key shares are Chrome's.
                assertFalse("--tls13-ciphers" in chrome)
                assertFalse("--tls-key-shares" in chrome)
                // And GREASE among the signature algorithms, which Chrome alone sends.
                assertTrue("--enable-grease-sigalgs" in chrome)
                // Chrome 120's: the same rule, groups without a post-quantum one, GREASE but none among the signature
                // algorithms.
                val chrome120 = AetherCoreManager.buildArguments(profile(protocol, transport).copy(aetherFingerprint = "chrome-120"), 10819)
                assertEquals("ALL:!aPSK:!ECDSA+SHA1:!3DES", valueAfter(chrome120, "--tls-ciphers"))
                assertEquals("X25519:P-256:P-384", valueAfter(chrome120, "--tls-groups"))
                assertFalse("--disable-grease" in chrome120)
                assertFalse("--enable-grease-sigalgs" in chrome120)
                assertFalse("--tls13-ciphers" in chrome120)
                assertFalse("--tls-key-shares" in chrome120)
                for (fingerprint in listOf(AetherFingerprint.FIREFOX, AetherFingerprint.SEMI_PYTHON, AetherFingerprint.GO)) {
                    val arguments = AetherCoreManager.buildArguments(profile(protocol, transport).copy(aetherFingerprint = fingerprint.type), 10819)
                    assertEquals(fingerprint.ciphers, valueAfter(arguments, "--tls-ciphers"))
                    assertEquals(fingerprint.tls13Ciphers, valueAfter(arguments, "--tls13-ciphers"))
                    assertEquals(fingerprint.groups, valueAfter(arguments, "--tls-groups"))
                    assertEquals(fingerprint.keyShares, valueAfter(arguments, "--tls-key-shares"))
                    assertTrue("--disable-grease" in arguments)
                    assertFalse("--enable-grease-sigalgs" in arguments)
                    // One order of the extensions, as these clients keep.
                    assertTrue("--disable-extension-permutation" in arguments)
                }
                // Every option of every fingerprint goes to the core, in the fingerprint's order: the signature
                // algorithms, the extensions and the rest.
                for (fingerprint in AetherFingerprint.entries) {
                    val arguments = AetherCoreManager.buildArguments(profile(protocol, transport).copy(aetherFingerprint = fingerprint.type), 10819)
                    assertTrue(
                        java.util.Collections.indexOfSubList(arguments, fingerprint.arguments) >= 0,
                        "${fingerprint.type}, $protocol over $transport"
                    )
                }
            }
        }
        // A profile from before the setting is Chrome's.
        val older = AetherCoreManager.buildArguments(profile().copy(aetherFingerprint = null), 10819)
        assertEquals(AetherCoreManager.buildArguments(profile().copy(aetherFingerprint = "chrome"), 10819), older)
        assertEquals(AetherFingerprint.CHROME.ciphers, valueAfter(older, "--tls-ciphers"))
        // WireGuard has no TLS handshake of its own to shape.
        for (protocol in listOf(AetherProtocol.WIREGUARD, AetherProtocol.GOOL)) {
            val arguments = AetherCoreManager.buildArguments(profile(protocol, AetherTransport.HTTP2).copy(aetherFingerprint = "go"), 10819)
            assertFalse("--tls-ciphers" in arguments)
            assertFalse("--disable-grease" in arguments)
            assertFalse("--tls-groups" in AetherCoreManager.buildArguments(profile(protocol, AetherTransport.HTTP2), 10819))
            val firefox = AetherCoreManager.buildArguments(profile(protocol, AetherTransport.HTTP2).copy(aetherFingerprint = "firefox"), 10819)
            assertFalse("--tls13-ciphers" in firefox)
            assertFalse("--tls-key-shares" in firefox)
            assertFalse("--enable-grease-sigalgs" in AetherCoreManager.buildArguments(profile(protocol, AetherTransport.HTTP2), 10819))
            for (fingerprint in AetherFingerprint.entries) {
                val arguments = AetherCoreManager.buildArguments(profile(protocol, AetherTransport.HTTP2).copy(aetherFingerprint = fingerprint.type), 10819)
                val flags = fingerprint.arguments.filter { it.startsWith("--") }
                assertTrue(flags.none { it in arguments }, "${fingerprint.type}, $protocol")
            }
        }
        // A scan's probes send the ClientHello the tunnel will.
        assertTrue("--disable-grease" in AetherCoreManager.buildArguments(profile().copy(aetherFingerprint = "firefox"), 0, scan = true))
    }

    @Test
    fun obfuscationIsTheCoresOwnChoiceUnlessAProfileNamesIt() {
        // The core takes firewall for MASQUE and balanced for WireGuard and gool; automatic says nothing.
        assertNull(valueAfter(AetherCoreManager.buildArguments(profile().copy(aetherObfuscation = "auto"), 10819), "--noize"))
        assertNull(valueAfter(AetherCoreManager.buildArguments(profile().copy(aetherObfuscation = null), 10819), "--noize"))
        assertEquals("firewall", valueAfter(AetherCoreManager.buildArguments(profile().copy(aetherObfuscation = "firewall"), 10819), "--noize"))
        assertEquals("gfw", valueAfter(AetherCoreManager.buildArguments(profile().copy(aetherObfuscation = "gfw"), 10819), "--noize"))
        assertEquals("off", valueAfter(AetherCoreManager.buildArguments(profile().copy(aetherObfuscation = "off"), 10819), "--noize"))
    }







    @Test
    fun aCoreThatStoppedForWantOfAnEchKeyIsReportedSo() {
        // The core's last line as its main prints the error it ends with (fork aether/src/lib.rs, session_ech_key).
        val stopped = "Error: Ech(\"ECH is on but there is no ECH key to offer (udp://1.1.1.1:53 did not answer for " +
            "cloudflare-ech.com); stopping rather than send the server name in the clear\")"
        assertTrue(AetherCoreManager.isNoEchKeyWord(stopped))
        assertEquals(Log.ERROR, AetherCoreManager.outputPriority(stopped))
        assertFalse(AetherCoreManager.isNoEchKeyWord("[2026-10-01T10:00:00.000Z INFO  aether] [+] fetched ECHConfigList automatically (71 bytes)"))
        assertFalse(AetherCoreManager.isNoEchKeyWord("[2026-10-01T10:00:00.000Z INFO  aether] [+] ECH off; the server name goes out in cleartext"))
        assertFalse(AetherCoreManager.isNoEchKeyWord("Error: Api(\"too many registrations\")"))

        assertEquals(R.string.aether_core_stopped_no_ech_key, AetherCoreManager.stoppedMessage(noEchKey = true))
        assertEquals(R.string.aether_core_stopped, AetherCoreManager.stoppedMessage(noEchKey = false))
    }









    @Test
    fun aProfileThatNamesNoIpVersionConnectsOverIPv4() {
        // IPv4 works on an IPv4-only network and on a dual-stack one; a profile says so when it wants more.
        assertEquals("v4", valueAfter(AetherCoreManager.buildArguments(profile().copy(aetherIpVersion = null), 0), "--ip"))
        assertEquals("v4", valueAfter(AetherCoreManager.buildArguments(profile().copy(aetherIpVersion = null), 0, scan = true), "--ip"))
        assertEquals("both", valueAfter(AetherCoreManager.buildArguments(profile().copy(aetherIpVersion = "both"), 0), "--ip"))
    }




    @Test
    fun aRunThatWaitsForAnInfoLineIsNeverQuieterThanInfo() {
        val run = listOf("--register", "all")
        // The core writes its info lines unless told otherwise.
        assertEquals(run, AetherCoreManager.withInfoLines(run))
        assertEquals(run + listOf("--log-level", "debug"), AetherCoreManager.withInfoLines(run + listOf("--log-level", "debug")))
        assertEquals(run + "--verbose", AetherCoreManager.withInfoLines(run + "--verbose"))
        // A quieter level gives way, wherever it stands.
        assertEquals(run + listOf("--log-level", "info"), AetherCoreManager.withInfoLines(listOf("--log-level", "warn") + run))
        assertEquals(run + listOf("--log-level", "info"), AetherCoreManager.withInfoLines(run + listOf("--log-level", "error")))
    }


    @Test
    fun theRunningProfileIsToldByTheArgumentsOfItsSession() {
        val pinned = profile(server = "162.159.198.1", port = "443")
        val session = AetherCoreManager.buildArguments(pinned, 10819, logLevel = "warn")
        assertTrue(AetherCoreManager.runsProfile(session, pinned))
        assertTrue(AetherCoreManager.runsProfile(session, pinned.copy(remarks = "another name")))
        assertFalse(AetherCoreManager.runsProfile(session, pinned.copy(serverPort = "2408")))
        assertFalse(AetherCoreManager.runsProfile(session, profile(AetherProtocol.WIREGUARD, server = "162.159.198.1", port = "443")))
        assertFalse(AetherCoreManager.runsProfile(AetherCoreManager.buildArguments(pinned, 0, scan = true), pinned))
        assertFalse(AetherCoreManager.runsProfile(emptyList(), pinned))
        // A custom configuration runs the same tunnel behind a port of its own.
        assertTrue(AetherCoreManager.runsProfile(AetherCoreManager.buildArguments(pinned, 20808), pinned))
        assertFalse(AetherCoreManager.runsProfile(AetherCoreManager.buildArguments(pinned, 20808), pinned.copy(serverPort = "2408")))
    }

    @Test
    fun theOwnerIsReadFromTheEnvironmentTheAppGaveTheCore() {
        val environ = listOf("HOME=/data/user/0/app/files/aether", "${AetherCoreManager.OWNER_ENV}=4242", "TMPDIR=/tmp")
        assertEquals(4242, AetherCoreManager.ownerPid(environ))
        assertNull(AetherCoreManager.ownerPid(listOf("HOME=/x", "${AetherCoreManager.OWNER_ENV}=")))
        assertNull(AetherCoreManager.ownerPid(listOf("HOME=/x")))
        assertNull(AetherCoreManager.ownerPid(null))
    }

    @Test
    fun theAetherListenPortIsAPortAnAppCanListenOnWithOneMoreAfterIt() {
        assertEquals(20808, AetherCoreManager.listenPortOf(" 20808 "))
        assertEquals(1024, AetherCoreManager.listenPortOf("1024"))
        assertEquals(65534, AetherCoreManager.listenPortOf("65534"))
        for (text in listOf(null, "", "socks", "0", "80", "1023", "65535", "70000", "-1", "10819.5")) {
            assertEquals(10819, AetherCoreManager.listenPortOf(text), text.toString())
        }
    }

    @Test
    fun theAetherListenPortAndTheOneAfterItStayClearOfTheLocalProxy() {
        val local = setOf(10820)
        assertNull(AetherCoreManager.listenPortProblem("10805", local))
        assertNull(AetherCoreManager.listenPortProblem(" 10810 ", local))
        assertNull(AetherCoreManager.listenPortProblem("10818", local))
        for (text in listOf("10819", "10820")) {
            assertEquals(AetherCoreManager.ListenPortProblem.LOCAL_PROXY, AetherCoreManager.listenPortProblem(text, local), text)
        }
        for (text in listOf("", "socks", "1023", "65535")) {
            assertEquals(AetherCoreManager.ListenPortProblem.NOT_A_PORT, AetherCoreManager.listenPortProblem(text, local), text)
        }
        // A local proxy on a port picked anew at every start is no matter here.
        assertNull(AetherCoreManager.listenPortProblem("10808", emptySet()))
    }

    @Test
    fun theExitOfACoreOfItsOwnOpensWithItsExitNode() {
        val plain = JsonParser.parseString(
            AetherCoreManager.exitConfiguration(AetherExit(dialMode = "code-1"), configuration = """{"outbounds": []}""", logLevel = "none")
        ).asJsonObject
        val exitNode = plain.getAsJsonArray("outbounds").single().asJsonObject
        assertEquals("exit-node", exitNode.get("tag").asString)
        assertEquals("freedom", exitNode.get("protocol").asString)
        assertEquals("code-1", exitNode.getAsJsonObject("streamSettings").getAsJsonObject("sockopt").get("dialMode").asString)
        // It logs at the level of the app, should it start the shared Xray of the process.
        assertEquals("none", plain.getAsJsonObject("log").get("loglevel").asString)

        // A core that dials out through a hop of its chain takes the hop from the configuration under test.
        val chained = """{"outbounds": [{"tag": "proxy", "protocol": "socks"}, {"tag": "exit-node", "protocol": "vless"}]}"""
        assertEquals(chained, AetherCoreManager.exitConfiguration(AetherExit.through(listOf(profile())), chained, "warning"))
        // So does the core of a custom configuration exported from a session, whose exit-node it carries.
        assertEquals(chained, AetherCoreManager.exitConfiguration(AetherExit.PLAIN, chained, "warning"))
        // A configuration without one gives its core the plain exit-node, whatever its core is.
        val bare = """{"outbounds": [{"tag": "proxy", "protocol": "socks"}]}"""
        for (configuration in listOf(bare, null, "not json {", "[]")) {
            assertEquals(
                AetherCoreManager.exitConfiguration(AetherExit.through(listOf(profile())), configuration = null, logLevel = "warning"),
                AetherCoreManager.exitConfiguration(AetherExit.through(listOf(profile())), configuration, "warning"),
            )
        }
    }

    @Test
    fun theExitOfACoreOfItsOwnOpensWithTheOutboundOfItsNode() {
        val ech = """{"tag": "ech-query", "protocol": "freedom"}"""
        val node = V2rayConfig.OutboundBean(
            tag = "proxy",
            protocol = "vless",
            streamSettings = V2rayConfig.OutboundBean.StreamSettingsBean(
                network = "tcp",
                security = "tls",
                tlsSettings = V2rayConfig.OutboundBean.StreamSettingsBean.TlsSettingsBean(echConfigList = "AEX+DQ", echOutbound = ech),
            ),
        )
        val opened = JsonParser.parseString(
            AetherCoreManager.exitConfiguration(AetherExit(node = "germany"), configuration = null, logLevel = "warning") {
                if (it == "germany") ExitNodeOutbound.Built(node) else ExitNodeOutbound.NotFound
            }
        ).asJsonObject
        val outbounds = opened.getAsJsonArray("outbounds").map { it.asJsonObject }
        // The node's outbound under the tag of the exit-node, and its ECH outbound linked to it, as in a session.
        assertEquals(listOf("exit-node", "ech-query"), outbounds.map { it.get("tag").asString })
        assertEquals("vless", outbounds.first().get("protocol").asString)
        val tls = outbounds.first().getAsJsonObject("streamSettings").getAsJsonObject("tlsSettings")
        assertEquals("ech-query", tls.getAsJsonObject("echSockopt").get("dialerProxy").asString)
        assertEquals("warning", opened.getAsJsonObject("log").get("loglevel").asString)

        // A node that gives no outbound opens no exit: the core would reach the internet without it.
        for (problem in listOf(ExitNodeOutbound.NotFound, ExitNodeOutbound.SameName, ExitNodeOutbound.NoOutbound)) {
            assertNull(AetherCoreManager.exitConfiguration(AetherExit(node = "gone"), configuration = null, logLevel = "warning") { problem })
        }
        // A configuration under test that has the exit-node, a chain's hop, keeps it, as for any exit.
        val chained = """{"outbounds": [{"tag": "proxy", "protocol": "socks"}, {"tag": "exit-node", "protocol": "trojan"}]}"""
        assertEquals(chained, AetherCoreManager.exitConfiguration(AetherExit(node = "gone"), chained, "warning") { ExitNodeOutbound.NotFound })
    }

    @Test
    fun theKeyOfTheExitNodeIsReadFromTheEnvironmentOfACore() {
        assertEquals("abc", AetherCoreManager.exitKeyOf(listOf("HOME=/x", "${AetherCoreManager.EXIT_ENV}=abc")))
        assertNull(AetherCoreManager.exitKeyOf(listOf("HOME=/x", "${AetherCoreManager.SESSION_ENV}=1")))
        assertNull(AetherCoreManager.exitKeyOf(listOf("${AetherCoreManager.EXIT_ENV}=")))
    }

    /** An exit that opens on [port], or not at all with null, and what was done with it, in order. */
    private class CountedExit(private val port: Int? = 41234) {
        val events: MutableList<String> = Collections.synchronizedList(mutableListOf())

        fun open(): Int? = port.also { events += "open" }

        fun close() {
            events += "close"
        }
    }

    @Test
    fun theExitOfACoreOfItsOwnClosesOnceTheCoreIsOver() = runBlocking {
        val exit = CountedExit()
        val found = AetherCoreManager.throughExit(Mutex(), exit::open, exit::close) { port ->
            exit.events += "core on $port"
            "endpoint"
        }
        assertEquals("endpoint", found)
        assertEquals(listOf("open", "core on 41234", "close"), exit.events)
    }

    @Test
    fun theExitClosesWhenTheCoreDoesNotStart() = runBlocking {
        // withProcess has nothing to give back then.
        val exit = CountedExit()
        assertNull(AetherCoreManager.throughExit<String>(Mutex(), exit::open, exit::close) { null })
        assertEquals(listOf("open", "close"), exit.events)
    }

    @Test
    fun anExitThatDoesNotOpenRunsNoCoreAndIsNotClosed() = runBlocking {
        val exit = CountedExit(port = null)
        val found = AetherCoreManager.throughExit(Mutex(), exit::open, exit::close) { _ ->
            exit.events += "core"
            "endpoint"
        }
        assertNull(found)
        assertEquals(listOf("open"), exit.events)
    }

    @Test
    fun theExitClosesWhenTheCoreFails() {
        val exit = CountedExit()
        assertThrows(IllegalStateException::class.java) {
            runBlocking { AetherCoreManager.throughExit<String>(Mutex(), exit::open, exit::close) { error("the core failed") } }
        }
        assertEquals(listOf("open", "close"), exit.events)
    }

    @Test
    fun theExitClosesWhenTheScanIsCancelled() = runBlocking {
        val exit = CountedExit()
        val running = CompletableDeferred<Unit>()
        val scan = launch(Dispatchers.Default) {
            AetherCoreManager.throughExit<String>(Mutex(), exit::open, exit::close) {
                running.complete(Unit)
                awaitCancellation()
            }
        }
        running.await()
        scan.cancelAndJoin()
        assertEquals(listOf("open", "close"), exit.events)
    }

    @Test
    fun theExitClosesWhenTheCancellationLandsWhileItOpens() = runBlocking {
        // The exit opens on a thread a cancellation does not stop, so it opens after the scan was
        // cancelled: nothing runs through it, and it is closed all the same.
        val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val opening = CountDownLatch(1)
        val mayOpen = CountDownLatch(1)
        val open = {
            opening.countDown()
            mayOpen.await()
            events += "open"
            41234
        }
        val scan = launch(Dispatchers.Default) {
            AetherCoreManager.throughExit(Mutex(), open, { events += "close" }) { _ ->
                events += "core"
                "endpoint"
            }
        }
        withContext(Dispatchers.IO) { opening.await() }
        scan.cancel()
        mayOpen.countDown()
        scan.join()
        assertEquals(listOf("open", "close"), events)
    }

    @Test
    fun theCoresOfAProcessTakeTurnsAtTheExit() = runBlocking {
        val turns = Mutex()
        val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val firstRuns = CompletableDeferred<Unit>()
        val firstMayEnd = CompletableDeferred<Unit>()
        val secondOpened = CompletableDeferred<Unit>()
        val first = launch(Dispatchers.Default) {
            AetherCoreManager.throughExit(turns, { events += "open 1"; 1 }, { events += "close 1" }) { _ ->
                firstRuns.complete(Unit)
                firstMayEnd.await()
                "one"
            }
        }
        firstRuns.await()
        val second = launch(Dispatchers.Default) {
            AetherCoreManager.throughExit(turns, { events += "open 2"; secondOpened.complete(Unit); 2 }, { events += "close 2" }) { _ -> "two" }
        }
        // While the first core runs, the second waits for its turn.
        assertNull(withTimeoutOrNull(300) { secondOpened.await() })
        firstMayEnd.complete(Unit)
        first.join()
        second.join()
        assertEquals(listOf("open 1", "close 1", "open 2", "close 2"), events)
    }

    /** A core process that ends when asked, or, without [endsOnRequest], only when it is killed. */
    private class FakeCoreProcess(private val endsOnRequest: Boolean) : Process() {
        @Volatile
        private var running = true

        @Volatile
        var killed = false
            private set

        override fun destroy() {
            if (endsOnRequest) running = false
        }

        override fun destroyForcibly(): Process {
            killed = true
            running = false
            return this
        }

        override fun exitValue(): Int = if (running) throw IllegalThreadStateException("running") else 0
        override fun isAlive(): Boolean = running
        override fun waitFor(): Int = 0
        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
    }

    @Test
    fun aCoreThatEndsWhenAskedIsNotKilled() {
        val core = FakeCoreProcess(endsOnRequest = true)
        assertTrue(AetherCoreManager.endProcess(core, waitMs = 300))
        assertFalse(core.killed)
        assertFalse(core.isAlive)
    }

    @Test
    fun aCoreThatDoesNotEndWhenAskedIsKilled() {
        val core = FakeCoreProcess(endsOnRequest = false)
        assertFalse(AetherCoreManager.endProcess(core, waitMs = 300))
        assertTrue(core.killed)
        assertFalse(core.isAlive)
    }

    @Test
    fun aCoreOfItsOwnDialsOutThroughTheExit() {
        val scan = AetherCoreManager.buildArguments(profile(), 0, scan = true)
        assertEquals(
            scan + listOf(AetherCoreManager.UPSTREAM, "socks5://127.0.0.1:41234"),
            AetherCoreManager.standaloneArguments(scan, 41234)
        )
        // A command exported from a session names the session's Xray, which a core of its own does not dial.
        val exported = listOf("--wg", AetherCoreManager.UPSTREAM, "socks5://127.0.0.1:10822", "--bind", "127.0.0.1:10820")
        assertEquals(
            listOf("--wg", "--bind", "127.0.0.1:10820", AetherCoreManager.UPSTREAM, "socks5://127.0.0.1:41234"),
            AetherCoreManager.standaloneArguments(exported, 41234)
        )
    }



    @Test
    fun anAddressTheCoreTakesIsAnIpAddressAndAPort() {
        listOf(
            "127.0.0.1:10819", "0.0.0.0:0", "255.255.255.255:65535", "[::1]:10819", "[::]:1", "[fe80::1%2]:10819",
            "[::ffff:127.0.0.1]:1", "[1:2:3:4:5:6:7:8]:1", "[1:2:3:4:5:6:1.2.3.4]:1", "[1::]:1", "[1:2:3:4:5:6:7::]:1",
            // Rust reads a port, and a scope, with any number of leading zeros.
            "127.0.0.1:000080", "127.0.0.1:0000000000000065535", "[::1%0004294967295]:1",
        ).forEach { assertTrue(AetherCoreManager.isSocketAddress(it), it) }
        listOf(
            "localhost:10819", "10819", "127.0.0.1", "127.0.0.1:", "127.0.0.1:65536", "127.0.0.1:-1", "127.0.0.01:1", "1.2.3:1",
            "256.0.0.1:1", "::1:10819", "[::1]", "[:::1]:1", "[1:2:3:4:5:6:7:8:9]:1", "[1:2:3:4:5:6:7:8::]:1", "[1.2.3.4::]:1",
            "[1::2::3]:1", "[fe80::1%]:1", "[gggg::1]:1", "[12345::1]:1", " 127.0.0.1:1", "127.0.0.1:1 ",
            "127.0.0.1:0065536", "127.0.0.1:+80", "[::1%4294967296]:1", "[::1%eth0]:1", "127.0.0.1:۱۰۸۱۹",
        ).forEach { assertFalse(AetherCoreManager.isSocketAddress(it), it) }
    }



    @Test
    fun aListenerAnswersTheAppOnLoopbackOrOnEveryAddress() {
        listOf(
            "127.0.0.1", "0.0.0.0", "[::]", "[0:0:0:0:0:0:0:0]", "[::0]", "[::ffff:127.0.0.1]", "[::FFFF:7f00:1]",
            "[0:0:0:0:0:ffff:127.0.0.1]", "[::ffff:0.0.0.0]",
        ).forEach { assertTrue(AetherCoreManager.reachesLoopback(it), it) }
        listOf("127.0.0.2", "192.168.1.5", "[::1]", "[::ffff:127.0.0.2]", "[::ffff:10.0.0.1]", "[1::]", "[fe80::1%2]", "[::ffff:0:1]")
            .forEach { assertFalse(AetherCoreManager.reachesLoopback(it), it) }
    }

    @Test
    fun theGroupsOfAnIpv6AddressAreReadAsRustReadsThem() {
        assertEquals(listOf(0, 0, 0, 0, 0, 0xFFFF, 0x7F00, 1), AetherCoreManager.ipv6Groups("::ffff:127.0.0.1")!!.toList())
        assertEquals(listOf(1, 2, 0, 0, 0, 0, 0, 8), AetherCoreManager.ipv6Groups("1:2::8")!!.toList())
        assertEquals(listOf(1, 2, 3, 4, 5, 6, 7, 8), AetherCoreManager.ipv6Groups("1:2:3:4:5:6:7:8")!!.toList())
        assertNull(AetherCoreManager.ipv6Groups("1::2::3"))
        assertNull(AetherCoreManager.ipv6Groups("fe80::1%2"))
    }

    @Test
    fun aStartRefusesACommandTheCoreCannotRunAsTheEditorDoesAndInItsOrder() {
        fun refusal(command: String, content: String = "{}") = AetherCoreManager.refusalOf(AetherCore.ofCommand(command)!!, content)
        val inbound = """{"inbounds": [{"protocol": "socks", "port": 20808}]}"""
        // A number that is no port first, then an address the core does not take, one the app does not reach, a port
        // two listeners share, and a port an inbound of the configuration listens on.
        assertEquals(R.string.aether_listen_port_invalid to 70000, refusal("aether --wg --bind localhost:70000", inbound)?.let { it.message to it.argument })
        assertEquals(
            R.string.aether_listen_address_invalid to "--bind",
            refusal("aether --wg --bind localhost:20808 --http-proxy 127.0.0.1:20808", inbound)?.let { it.message to it.argument },
        )
        assertEquals(
            R.string.aether_listen_address_unreachable to "--bind",
            refusal("aether --wg --bind [::1]:20808 --http-proxy 127.0.0.1:20808", inbound)?.let { it.message to it.argument },
        )
        assertEquals(
            R.string.aether_listen_port_shared to 20808,
            refusal("aether --wg --bind 127.0.0.1:20808 --http-proxy 127.0.0.1:20808", inbound)?.let { it.message to it.argument },
        )
        assertEquals(R.string.aether_listen_port_taken to 20808, refusal("aether --wg --bind 127.0.0.1:20808", inbound)?.let { it.message to it.argument })
        // The log names the port or the option, never the address written.
        assertEquals("the Aether command gives --bind an address the app does not dial", refusal("aether --wg --bind [::1]:20808")?.reason)
        assertNull(refusal("aether --wg --bind 127.0.0.1:20808"))
        assertNull(refusal("aether --wg --bind [::]:20808", inbound.replace("20808", "20809")))
    }

    @Test
    fun aNumberACommandNamesThatIsNoPortIsFoundBeforeThePortsAreChecked() {
        val core = AetherCore.ofCommand(
            "aether --wg --bind 127.0.0.1:10819 --http-proxy 127.0.0.1:70000"
        )!!
        assertEquals(listOf(10819, 70000), core.ports)
        assertEquals(70000, AetherCoreManager.invalidPort(core))
        assertNull(AetherCoreManager.invalidPort(AetherCore.ofCommand("aether --wg --bind 127.0.0.1:1 --http-proxy 127.0.0.1:65535")!!))
        // The listener the app dials cannot take 0, any port; another listener can.
        assertEquals(0, AetherCoreManager.invalidPort(AetherCore.ofCommand("aether --wg --bind 127.0.0.1:0")!!))
        assertNull(
            AetherCoreManager.invalidPort(AetherCore.ofCommand("aether --masque --psiphon-reverse --psiphon-bind 127.0.0.1:0 --bind 127.0.0.1:10819")!!)
        )
    }

    @Test
    fun aPortSomethingListensOnIsTakenAndAFreeOneIsNot() {
        val listener = ServerSocket(0, 50, InetAddress.getByName(AppConfig.LOOPBACK))
        val port = AetherCoreManager.SessionPort(listener.localPort, secondary = false)
        listener.use {
            assertFalse(AetherCoreManager.isFree(port))
        }
        assertTrue(AetherCoreManager.isFree(port))
    }

    @Test
    fun theSecondaryInboundNeedsItsUdpPortFreeAsWell() {
        udpWithFreeTcpTwin().use { udp ->
            // Xray's mixed inbound opens UDP on its port too; the listeners of the core take TCP alone.
            assertFalse(AetherCoreManager.isFree(AetherCoreManager.SessionPort(udp.localPort, secondary = true)))
            assertTrue(AetherCoreManager.isFree(AetherCoreManager.SessionPort(udp.localPort, secondary = false)))
        }
    }

    /**
     * A UDP socket on the loopback address whose port number is free over TCP. Another TCP socket of the machine,
     * a client's among them, may hold the same number now and then, so a few are tried.
     */
    private fun udpWithFreeTcpTwin(): DatagramSocket {
        val loopback = InetAddress.getByName(AppConfig.LOOPBACK)
        repeat(20) {
            val udp = DatagramSocket(0, loopback)
            val tcpFree = try {
                ServerSocket().use { tcp ->
                    tcp.reuseAddress = true
                    tcp.bind(InetSocketAddress(loopback, udp.localPort))
                }
                true
            } catch (_: IOException) {
                false
            }
            if (tcpFree) return udp
            udp.close()
        }
        error("no loopback UDP port whose number is free over TCP")
    }

    @Test
    fun theFirstTakenPortInTheOrderOfTheSessionIsReported() {
        val ports = listOf(
            AetherCoreManager.SessionPort(10819, secondary = false),
            AetherCoreManager.SessionPort(10820, secondary = false),
            AetherCoreManager.SessionPort(10822, secondary = true),
        )
        val looked = mutableListOf<Int>()
        assertEquals(ports[1], AetherCoreManager.firstTaken(ports) { looked += it.port; it.port != 10820 })
        assertEquals(listOf(10819, 10820), looked)
        assertNull(AetherCoreManager.firstTaken(ports) { true })
    }

    @Test
    fun aTakenPortIsNamedAsTheCoresOrAsTheSecondaryInbound() {
        assertEquals(
            R.string.aether_listen_port_in_use,
            AetherCoreManager.takenMessage(AetherCoreManager.PortCheck.Taken(10819, secondary = false))
        )
        assertEquals(
            R.string.aether_secondary_port_in_use,
            AetherCoreManager.takenMessage(AetherCoreManager.PortCheck.Taken(10822, secondary = true))
        )
    }

    @Test
    fun theCheckRunsAfterWhatTheExecutorWasGivenBeforeIt() {
        val executor = Executors.newSingleThreadExecutor()
        try {
            val order = Collections.synchronizedList(mutableListOf<String>())
            executor.execute {
                Thread.sleep(100)
                order += "stop of the previous core"
            }
            assertEquals("free", AetherCoreManager.awaitOn(executor, timeoutMs = 2_000) { order += "check"; "free" })
            assertEquals(listOf("stop of the previous core", "check"), order)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun aCheckThatHasNotBegunInTimeGivesNothingAndNeverRuns() {
        val executor = Executors.newSingleThreadExecutor()
        val busy = CountDownLatch(1)
        val ran = AtomicBoolean(false)
        try {
            executor.execute { busy.await() }
            assertNull(AetherCoreManager.awaitOn(executor, timeoutMs = 100) { ran.set(true); "late" })
            busy.countDown()
            // The executor goes on with what comes next; the check, not begun in time, is skipped.
            assertEquals("next", AetherCoreManager.awaitOn(executor, timeoutMs = 2_000) { "next" })
            assertFalse(ran.get())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun aCheckThatHasBegunButNotEndedInTimeGivesNothingAndIsInterrupted() {
        val begun = CountDownLatch(1)
        val release = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val ranOn = AtomicBoolean(false)
        // Runs the check on a thread of its own and comes back once the check has begun.
        val executor = Executor { command ->
            thread(isDaemon = true) { command.run() }
            begun.await()
        }
        try {
            val result = AetherCoreManager.awaitOn(executor, timeoutMs = 100) {
                begun.countDown()
                try {
                    release.await()
                } catch (e: InterruptedException) {
                    interrupted.countDown()
                    throw e
                }
                ranOn.set(true)
                "late"
            }
            assertNull(result)
            // No one waits for it any more: its wait ends it, and what would follow the wait is left undone.
            assertTrue(interrupted.await(2, TimeUnit.SECONDS))
            assertFalse(ranOn.get())
        } finally {
            release.countDown()
        }
    }

    @Test
    fun aCheckThatFailsGivesNothing() {
        val executor = Executors.newSingleThreadExecutor()
        try {
            assertNull(AetherCoreManager.awaitOn<String>(executor, timeoutMs = 2_000) { throw IllegalStateException("broken") })
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun aWireGuardPeerNamedWithoutAProtocolSelectsWireGuardAfterTheHopsOfTheTwoHopProtocols() {
        val bin = "/data/app/lib/libaether.so"
        assertEquals(AetherProtocol.WIREGUARD, AetherCoreManager.protocolOf(listOf(bin, "--wg-peer", "162.159.192.1:2408")))
        // Any value sets the core's variable, a blank one included.
        assertEquals(AetherProtocol.WIREGUARD, AetherCoreManager.protocolOf(listOf(bin, "--wg-peer", "")))
        assertEquals(AetherProtocol.GOOL, AetherCoreManager.protocolOf(listOf(bin, "--wg-peer", "162.159.192.1:2408", "--wiw-outer", "162.159.192.1:2408")))
        assertEquals(AetherProtocol.MIM, AetherCoreManager.protocolOf(listOf(bin, "--mim-outer", "162.159.192.1:443", "--wg-peer", "162.159.192.1:2408")))
        assertEquals(AetherProtocol.MASQUE, AetherCoreManager.protocolOf(listOf(bin, "--masque", "--wg-peer", "162.159.192.1:2408")))
    }


    @Test
    fun nat64ReachesTheCoreForWireGuardOverMasqueAlone() {
        val gool = profile(AetherProtocol.WG_OVER_MASQUE, inner = "162.159.192.1:2408")
        assertNull(valueAfter(AetherCoreManager.buildArguments(gool, 10819), "--nat64"))
        assertEquals("NL,GB", valueAfter(AetherCoreManager.buildArguments(gool.copy(aetherNat64 = "NL,GB"), 10819), "--nat64"))
        assertEquals("off", valueAfter(AetherCoreManager.buildArguments(gool.copy(aetherNat64 = "off"), 10819), "--nat64"))
        // A scan finds a gateway that reaches the WireGuard endpoint the same way.
        assertEquals("off", valueAfter(AetherCoreManager.buildArguments(gool.copy(aetherNat64 = "off"), 0, scan = true), "--nat64"))
        assertNull(valueAfter(AetherCoreManager.buildArguments(profile().copy(aetherNat64 = "NL"), 10819), "--nat64"))
        assertNull(valueAfter(AetherCoreManager.buildArguments(profile(AetherProtocol.GOOL).copy(aetherNat64 = "NL"), 10819), "--nat64"))
    }


}
