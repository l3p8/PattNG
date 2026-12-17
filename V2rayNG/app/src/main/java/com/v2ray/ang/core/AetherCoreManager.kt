package com.v2ray.ang.core

import android.content.Context
import android.util.Log
import androidx.annotation.StringRes
import com.google.gson.JsonParser
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.dto.AetherEndpoint
import com.v2ray.ang.dto.AetherRange
import com.v2ray.ang.dto.V2rayConfig
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.AetherFingerprint
import com.v2ray.ang.enums.AetherIpVersion
import com.v2ray.ang.enums.AetherObfuscation
import com.v2ray.ang.enums.AetherOpener
import com.v2ray.ang.enums.AetherProtocol
import com.v2ray.ang.enums.AetherScanMode
import com.v2ray.ang.enums.AetherTransport
import com.v2ray.ang.fmt.AetherFmt
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketAddress
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Owns the Aether core process of the daemon: one live session at a time, an exit callback the
 * service reacts to, output relayed into the app log, readiness probing, and cleanup of leftover
 * processes. `service/ProcessService` is a fire-and-forget wrapper with none of that lifecycle,
 * which is why this is a separate owner rather than an extension of it.
 */
object AetherCoreManager {

    private const val BINARY_NAME = "libaether.so"

    /**
     * The option that names the HTTP proxy a command written by hand may open beside the SOCKS listener. The app
     * names none, but the port it names is the core's as well.
     */
    internal const val HTTP_PROXY = "--http-proxy"

    /**
     * PattNG: the port the core's SOCKS listener takes where a command written by hand does not name it (aether
     * cli.rs): 1819. The HTTP proxy is off unless named, and the app's own commands name every listener they run.
     */
    internal val defaultListenerPorts = mapOf("--bind" to 1819)

    /** The option that names the proxy the core dials out through. */
    internal const val UPSTREAM = "--upstream"

    private const val PROBE_TIMEOUT_MS = 1000
    private const val READY_POLL_MS = 500L
    private const val DEFAULT_LOG_LEVEL = "info"

    /**
     * Environment variable naming the app process that spawned a core process. Rust ignores
     * SIGPIPE and the core has no parent-death handling, so a core whose owner was killed keeps
     * running until something else kills it; [reapStale] recognises such orphans by this value.
     */
    internal const val OWNER_ENV = "PATTNG_AETHER_OWNER"

    /**
     * Environment variable set on the daemon's session core and on no other. A profile and a custom
     * configuration choose the port their core listens on, so the port does not tell the session
     * from a scan or a test core; this does, for the processes that have to leave the session's key
     * alone.
     */
    internal const val SESSION_ENV = "PATTNG_AETHER_SESSION"

    /**
     * Environment variable on the daemon's session core that tells its exit-node apart, see
     * [AetherExit.key]. The same tunnel can dial out through a plain exit-node or through a hop of a
     * proxy chain, so the arguments do not tell whether a latency test measures what the session runs.
     */
    internal const val EXIT_ENV = "PATTNG_AETHER_EXIT"

    /** How long a session start waits for the cores of cancelled tests to be gone, and how often it looks. */
    private const val PROBE_EXIT_WAIT_MS = 3_000L
    private const val PROBE_POLL_MS = 100L

    /**
     * How long a session start waits for the check of the ports its session takes, see [checkSessionPorts]: what
     * runs on the core's executor before it is bounded by the waits there, and a start on the main thread stays
     * well within the system's limit for a service start.
     */
    internal const val PORT_CHECK_WAIT_MS = 10_000L

    /** How long a stop waits for a core, and then for the programs it started, to be gone before force is used. */
    private const val EXIT_WAIT_MS = 2_000L
    private const val EXIT_POLL_MS = 50L
    private const val SIGTERM = 15

    /** PattNG: asks the loopback SOCKS listeners whether they answer, over one connection per port at a time. */
    private val socksAnswers = SocksAnswers(PROBE_TIMEOUT_MS)

    /**
     * The core's word that it did not start the session for want of an ECH key: ECH is on, and it had no key it
     * could offer, so it stopped rather than send the server name in the clear.
     */
    private val noEchKey = Regex("""ECH is on but there is no ECH key to offer""")

    /** The label an error of the core starts its words with, the kind it is of (aether error.rs, AetherError). */
    private val errorLabel = Regex("""^(?:io|quic|h3|tls|ech|masque|capsule|api|other|identity refused): """)

    /** The levels at which the core writes its info lines, the ready word among them. */
    private val infoLevels = setOf("info", "debug", "trace")

    private val logLevels = setOf("ERROR", "WARN", "INFO", "DEBUG", "TRACE")
    private val procDir = File("/proc")

    private val lifecycle = Executors.newSingleThreadExecutor { task ->
        Thread(task, "aether-core").apply { isDaemon = true }
    }

    /**
     * Where the loopback port every Aether core listens on comes from: the setting, see
     * SettingsManager.getAetherListenPort, which the application points this at as each of its
     * processes starts. Until then, as in a JVM test, the default port.
     */
    @Volatile
    var listenPortSource: () -> Int = { AppConfig.PORT_AETHER_SOCKS.toInt() }

    /**
     * The loopback port every Aether core listens on, whatever its profile, and every Aether outbound
     * dials, unless a command written by hand names another. The app runs one core at a time on it:
     * a session's, or a latency test's while no session runs on Aether.
     */
    val socksPort: Int get() = listenPortSource()

    /**
     * The port of the secondary-socks inbound, which the core of a session dials out through: one
     * above [socksPort].
     */
    val secondarySocksPort: Int get() = socksPort + SECONDARY_SOCKS_OFFSET
    private const val SECONDARY_SOCKS_OFFSET = 1

    /** Ports below this one are the system's; an app cannot listen there. */
    private const val FIRST_LISTEN_PORT = 1024

    /** The highest Aether listen port: the port after it is the core's as well. */
    private const val LAST_LISTEN_PORT = 65535 - SECONDARY_SOCKS_OFFSET

    /**
     * The Aether listen port the setting [text] names: a port an app can listen on, with the
     * port after it ports as well; the default port for anything else.
     */
    internal fun listenPortOf(text: String?): Int =
        text?.trim()?.toIntOrNull()?.takeIf { it in FIRST_LISTEN_PORT..LAST_LISTEN_PORT } ?: AppConfig.PORT_AETHER_SOCKS.toInt()

    /** Why [text] cannot be the Aether listen port beside a local proxy on [localPorts]; null when it can. */
    internal fun listenPortProblem(text: String, localPorts: Set<Int>): ListenPortProblem? {
        val port = text.trim().toIntOrNull()?.takeIf { it in FIRST_LISTEN_PORT..LAST_LISTEN_PORT } ?: return ListenPortProblem.NOT_A_PORT
        return ListenPortProblem.LOCAL_PROXY.takeIf { (port..port + SECONDARY_SOCKS_OFFSET).any { it in localPorts } }
    }

    internal enum class ListenPortProblem {
        /** No port an app can listen on, with the port after it ports as well. */
        NOT_A_PORT,

        /** The port, or the one after it, which the core takes as well, is the local proxy's. */
        LOCAL_PROXY,
    }

    /**
     * Whether a tunnel over MASQUE runs over HTTP/2: chosen so, and not over HTTP/3, which has no handshake to hand
     * over.
     */
    fun masqueOverHttp2(protocol: AetherProtocol, transport: AetherTransport): Boolean =
        protocol.overMasque && transport == AetherTransport.HTTP2

    /**
     * PattNG: whether the core connects out over TCP, which is what it dials through the exit-node: a tunnel over
     * MASQUE that runs over HTTP/2 ([masqueOverHttp2]); not WireGuard, WARP-in-WARP or MASQUE over HTTP/3, which reach
     * WARP over UDP. Where it does, the tcpUserTimeout of the profile counts, see [TcpUserTimeoutRule].
     */
    fun connectsOverTcp(protocol: AetherProtocol, transport: AetherTransport): Boolean =
        !protocol.overMasque || masqueOverHttp2(protocol, transport)

    /** PattNG: [connectsOverTcp] for the tunnel [argv] runs. */
    internal fun connectsOverTcp(argv: List<String>): Boolean =
        connectsOverTcp(protocolOf(argv), masqueTransportOf(argv))

    /**
     * PattNG: the MASQUE transport [argv] selects, read the way the core reads it: the last of --h2 and --http2, for
     * HTTP/2, and --h3 and --quic, for HTTP/3, wins, and nothing at all is HTTP/3 (aether cli.rs).
     */
    internal fun masqueTransportOf(argv: List<String>): AetherTransport = argv.fold(AetherTransport.HTTP3) { transport, word ->
        when (word) {
            "--h2", "--http2" -> AetherTransport.HTTP2
            "--h3", "--quic" -> AetherTransport.HTTP3
            else -> transport
        }
    }

    @Volatile
    private var session: Session? = null

    /** Whether the session core that ended on its own last stopped for want of an ECH key; see [stoppedMessage]. */
    @Volatile
    private var stoppedForEchKey = false

    val isRunning: Boolean get() = session != null

    fun isSupported(context: Context): Boolean = binary(context).canExecute()

    /**
     * The text of a setting as the value of an option of the core: trimmed, and null when it is blank or
     * starts with '-'. No value of these settings starts so, and one that did would read as an option of its
     * own wherever the app looks options up word by word: a link carrying dns=--upstream would leave the core
     * without the upstream the app gives it, so that it dialled out around Xray.
     */
    private fun settingValue(value: String?): String? = value?.trim()?.takeUnless { it.isEmpty() || it.startsWith('-') }

    fun buildArguments(
        profile: ProfileItem,
        port: Int,
        scan: Boolean = false,
        logLevel: String = DEFAULT_LOG_LEVEL,
    ): List<String> {
        val protocol = AetherProtocol.fromString(profile.aetherProtocol)
        return buildList {
            addAll(listOf("--bind", "${AppConfig.LOOPBACK}:$port"))
            addAll(listOf("--protocol", protocol.core))
            // gool has meant WireGuard over MASQUE since aether 2.3.0; WARP-in-WARP is the classic gool, asked for
            // by name rather than left to the hop settings that select it as well.
            if (protocol == AetherProtocol.GOOL) add("--gool-classic")
            addAll(listOf("--scan", AetherScanMode.fromString(profile.aetherScanMode).type))
            // Automatic obfuscation is the core's own choice per protocol, so nothing is said about it; MASQUE over
            // HTTP/2 takes none at all, since obfuscation shapes the UDP of WireGuard and HTTP/3 alone.
            val transport = AetherTransport.fromString(profile.aetherTransport)
            AetherObfuscation.fromString(profile.aetherObfuscation)
                .takeUnless { it == AetherObfuscation.AUTO || masqueOverHttp2(protocol, transport) }
                ?.let { addAll(listOf("--noize", it.type)) }
            addAll(listOf("--ip", AetherIpVersion.fromString(profile.aetherIpVersion).type))
            settingValue(profile.aetherDns)?.let { addAll(listOf("--dns", it)) }
            // A scan keeps the exit rule as well, so that it ends on an endpoint the session will accept.
            settingValue(profile.aetherExitLoc)?.let { addAll(listOf("--exit-loc", it)) }

            // The server name the MASQUE handshakes put in their ClientHello, on either carrier and both hops, the
            // default named as well, so that the command shows what is sent; the HTTP host stays the core's.
            if (protocol.overMasque) {
                addAll(listOf("--masque-sni", settingValue(profile.aetherMasqueSni) ?: AppConfig.AETHER_MASQUE_SNI))
            }
            if (protocol.overMasque && transport == AetherTransport.HTTP2) {
                add("--h2")
                // The ClientHello of the MASQUE handshake, and of the calls to the WARP API the core makes for a
                // key it does not have; without the flag the core sends both whole.
                if (profile.aetherFragment == true) {
                    add("--fragment")
                    AetherRange.parse(profile.aetherFragmentSize, AetherRange.FRAGMENT_SIZE)
                        ?.let { addAll(listOf("--fragment-size", it.toString())) }
                    AetherRange.parse(profile.aetherFragmentDelay, AetherRange.FRAGMENT_DELAY)
                        ?.let { addAll(listOf("--fragment-delay", it.toString())) }
                }
            }
            // Encrypted Client Hello hides the server name of the MASQUE handshake, on either carrier and both hops,
            // with the key of the HTTPS record of the ECH domain, asked of the ECH resolver.
            if (protocol.overMasque && profile.aetherEch == true) {
                addAll(listOf("--ech", "auto"))
                addAll(listOf("--ech-dns", settingValue(profile.aetherEchDns) ?: AppConfig.AETHER_ECH_DNS))
                addAll(listOf("--ech-domain", settingValue(profile.aetherEchDomain) ?: AppConfig.AETHER_ECH_DOMAIN))
            }
            // The ClientHello of the MASQUE handshakes, and of the WARP API calls and the ECH key lookup the core makes:
            // over HTTP/3, which carries TLS 1.3 alone, all of it shows but its TLS 1.2 suites and the extensions only
            // TLS 1.2 uses.
            if (protocol.overMasque) addAll(AetherFingerprint.fromString(profile.aetherFingerprint).arguments)
            // What goes ahead of every HTTP/3 handshake, which MASQUE over HTTP/2 makes none of; auto is the core's own
            // choice and needs no word.
            if (protocol.overMasque && !masqueOverHttp2(protocol, transport)) {
                AetherOpener.fromString(profile.aetherOpener).takeUnless { it == AetherOpener.AUTO }
                    ?.let { addAll(listOf("--opener", it.type)) }
            }

            if (protocol == AetherProtocol.WG_OVER_MASQUE) {
                // The outer hop is a MASQUE gateway, which a scan looks for afresh. The inner one is the WireGuard
                // endpoint dialled inside the tunnel, the one WARP assigned the key unless one is named; no scan looks
                // for it, so a scan keeps the profile's own and finds a gateway that works with it.
                AetherEndpoint.parse(profile.aetherWiwOuter).takeUnless { scan }?.let { addAll(listOf("--peer", it.toString())) }
                AetherEndpoint.parse(profile.aetherWiwInner)?.let { addAll(listOf("--gool-peer", it.toString())) }
                // How the WireGuard hop is reached inside the tunnel; auto, through a public NAT64, needs no word.
                settingValue(profile.aetherNat64)?.let { addAll(listOf("--nat64", it)) }
            } else if (protocol.twoHops) {
                val hop = if (protocol == AetherProtocol.MIM) "--mim" else "--wiw"
                val outer = AetherEndpoint.parse(profile.aetherWiwOuter).takeUnless { scan }
                val inner = AetherEndpoint.parse(profile.aetherWiwInner).takeUnless { scan }
                outer?.let { addAll(listOf("$hop-outer", it.toString())) }
                inner?.let { addAll(listOf("$hop-inner", it.toString())) }
                if (outer == null && inner == null) add("$hop-scan")
            } else if (!scan) {
                AetherEndpoint.of(profile.server, profile.serverPort)?.let { addAll(listOf("--peer", it.toString())) }
            }

            add(if (scan) "--no-quick-reconnect" else "--quick-reconnect")
            addAll(listOf("--log-level", logLevel))
        }
    }

    /**
     * Maps the app's core log level setting onto the levels the core accepts. Only the session
     * follows the setting: scans and key renewals keep the default because they read info lines.
     */
    internal fun coreLogLevel(appLevel: String?): String = when (appLevel?.lowercase(Locale.US)) {
        "debug" -> "debug"
        "info" -> "info"
        "warning", "warn" -> "warn"
        "error", "none" -> "error"
        else -> DEFAULT_LOG_LEVEL
    }

    /** [arguments] at [logLevel], unless they name a level of their own, as a hand-written command may. */
    internal fun withLogLevel(arguments: List<String>, logLevel: String): List<String> =
        if ("--log-level" in arguments || "--verbose" in arguments) arguments else arguments + listOf("--log-level", logLevel)

    /**
     * [arguments] at a level that writes the core's info lines, which a run that waits for one of
     * them needs: as they are, unless they name a quieter level, which gives way to the default.
     */
    internal fun withInfoLines(arguments: List<String>): List<String> =
        if (showsInfo(arguments)) arguments else withoutOption(arguments, "--log-level") + listOf("--log-level", DEFAULT_LOG_LEVEL)

    /**
     * True for a core that a test, a scan or a renewal of a living app process runs: owned by a
     * process that is not known to be dead, and not marked as the session. A core whose
     * environment could not be read is not counted; it cannot be told apart.
     */
    internal fun isProbe(ownerAlive: Boolean?, sessionMarked: Boolean?): Boolean =
        ownerAlive != false && sessionMarked == false

    /**
     * Waits until [done] holds, looking every [pollMs], for at most [timeoutMs]; true when it held
     * in time. A bounded wait at a start, not a watch: it ends with the condition or the deadline.
     */
    internal fun awaitUntil(timeoutMs: Long, pollMs: Long, done: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (!done()) {
            if (System.nanoTime() >= deadline) return false
            Thread.sleep(pollMs)
        }
        return true
    }

    /**
     * Waits, briefly, until no probe core is left, see [isProbe]. The daemon has just asked the test
     * service to cancel its workers; the session's core must not come up beside one of theirs, on
     * the same key. True when none is left in time.
     */
    private fun awaitProbeCores(context: Context): Boolean =
        awaitUntil(PROBE_EXIT_WAIT_MS, PROBE_POLL_MS) { coreProcesses(context).none { isProbe(it.ownerAlive, it.sessionMarked) } }

    /**
     * True for a probe core, see [isProbe], that listens on one of [ports], ports a session's core takes. PattNG: on
     * the listener the session dials, or on another of its listeners, among them the core's default for a listener
     * a command leaves out, which two commands written by hand share; see [AetherCore.ports].
     */
    internal fun isProbeOn(argv: List<String>, ownerAlive: Boolean?, sessionMarked: Boolean?, ports: Set<Int>): Boolean =
        isProbe(ownerAlive, sessionMarked) && AetherCore(argv).ports.any { it in ports }

    /**
     * Waits, briefly, until no probe core holds one of [ports], see [isProbeOn]; true when none does in time. A
     * start has just asked the test service to cancel its tests, and a test's core on those ports ends on its own
     * then: the test is left cancelled, where a kill would have it stored as failed.
     */
    private fun awaitProbesOff(context: Context, ports: Set<Int>): Boolean =
        awaitUntil(PROBE_EXIT_WAIT_MS, PROBE_POLL_MS) {
            coreProcesses(context).none { isProbeOn(it.argv, it.ownerAlive, it.sessionMarked, ports) }
        }

    /**
     * A loopback port a session takes as it starts: a listener of its core or, [secondary], the secondary-socks
     * inbound of its configuration, which Xray opens for UDP as well.
     */
    internal data class SessionPort(val port: Int, val secondary: Boolean)

    /** What [checkSessionPorts] found. */
    internal sealed interface PortCheck {
        /** Every port the session takes can be bound. */
        data object Free : PortCheck

        /** Something else holds [port], the first of the session's ports that could not be bound. */
        data class Taken(val port: Int, val secondary: Boolean) : PortCheck

        /** The check did not end within its bound, or failed with [cause]; nothing is known about the ports. */
        data class Unchecked(val cause: Exception? = null) : PortCheck
    }

    /**
     * The loopback ports a session on [core] takes: the core's listeners and, when the configuration [content]
     * has an inbound on [secondaryPort], that inbound, which is the secondary-socks one. A command that names an
     * upstream of its own has none, and the program it names there has to be listening. A start refuses a core told
     * to listen on a number that is no port before it looks at them, see [invalidPort].
     */
    internal fun sessionPorts(core: AetherCore, content: String, secondaryPort: Int = secondarySocksPort): List<SessionPort> =
        core.ports.map { SessionPort(it, secondary = false) } +
            listOfNotNull(SessionPort(secondaryPort, secondary = true).takeIf { AetherDependency.inboundListensOn(content, secondaryPort) })

    /**
     * The first number [core] is told to listen on that is no port, outside 1..65535, as a command written by hand
     * may name; null when there is none. The core cannot listen there: it fails, or leaves such an HTTP proxy out
     * without a word. The listener the app dials cannot take 0 either, which has the core listen on a port the app
     * does not know.
     */
    internal fun invalidPort(core: AetherCore): Int? =
        core.port.takeIf { it !in 1..65535 } ?: core.ports.firstOrNull { it !in 1..65535 }

    /** PattNG: why a start refuses its session: [reason] for the log, [message] with [argument] for the main screen. */
    internal data class Refusal(val reason: String, @StringRes val message: Int, val argument: Any)

    /**
     * PattNG: why a start refuses a session on [core], whose configuration is [content], before it looks at the ports
     * other programs hold; null when it does not. A command written by hand may name a number that is no port, an address
     * the core does not take, where it would quietly listen on its default instead, a listener the app dials where it
     * does not reach it, where the session would stay connecting, or one port for two of its listeners: the core could not
     * run as told, and the session would fail only once Xray had started. Then a port an inbound of the configuration
     * listens on: Xray would take it first, and the Aether outbound would dial the configuration's own inbound, or the
     * core could not open the HTTP proxy a command names there. In this order, the editor's too (AetherFmt.normalize).
     */
    internal fun refusalOf(core: AetherCore, content: String): Refusal? {
        invalidPort(core)?.let { return Refusal("the Aether command names $it, which is no port", R.string.aether_listen_port_invalid, it) }
        core.invalidListener?.let {
            return Refusal("the Aether command gives $it an address the core does not take", R.string.aether_listen_address_invalid, it)
        }
        core.unreachableListener?.let {
            return Refusal("the Aether command gives $it an address the app does not dial", R.string.aether_listen_address_unreachable, it)
        }
        core.sharedPort?.let { return Refusal("the Aether command names port $it for two of its listeners", R.string.aether_listen_port_shared, it) }
        core.ports.firstOrNull { AetherDependency.inboundListensOn(content, it) }?.let {
            return Refusal("an inbound of the configuration listens on the Aether port $it", R.string.aether_listen_port_taken, it)
        }
        return null
    }

    /**
     * True when [port] can be bound on the loopback address now: over TCP, and over UDP as well for the
     * secondary-socks inbound. The TCP probe reuses the address as the listeners of the core and of Xray do, so
     * a connection of the previous session still in TIME_WAIT does not count; a listener does.
     */
    internal fun isFree(port: SessionPort): Boolean = try {
        ServerSocket().use { socket ->
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(AppConfig.LOOPBACK, port.port))
        }
        if (port.secondary) {
            DatagramSocket(null as SocketAddress?).use { it.bind(InetSocketAddress(AppConfig.LOOPBACK, port.port)) }
        }
        true
    } catch (_: IOException) {
        false
    }

    /** The first of [ports], in their order, that [free] says cannot be bound; null when all can. */
    internal fun firstTaken(ports: List<SessionPort>, free: (SessionPort) -> Boolean = ::isFree): SessionPort? =
        ports.firstOrNull { !free(it) }

    /** The message that refuses a session whose port [taken] something else holds. */
    @StringRes
    internal fun takenMessage(taken: PortCheck.Taken): Int =
        if (taken.secondary) R.string.aether_secondary_port_in_use else R.string.aether_listen_port_in_use

    /**
     * Checks, before Xray starts a session on [core], that nothing else holds the loopback [ports] the session
     * takes. Xray's Aether outbounds dial the core's port as soon as Xray runs, before the core binds it, so a
     * program already listening there would take that traffic until the core failed to bind the port and the
     * session stopped. The check runs on the core's executor, behind the stop of the previous session's core.
     * With [afterProbes], as a start passes, it first waits briefly for a test's core on one of the core's ports to
     * end on its own, see [awaitProbesOff]; cores of tests and scans elsewhere are not waited for, as a start
     * waits on the main thread. It then ends a leftover core of the app that holds the listener, as the spawn of
     * a session's core does, and waits for it and the helpers it had to kill to be gone. The caller waits for
     * the check at most [timeoutMs].
     */
    internal fun checkSessionPorts(
        context: Context,
        core: AetherCore,
        ports: List<SessionPort>,
        afterProbes: Boolean,
        timeoutMs: Long,
    ): PortCheck {
        val appContext = context.applicationContext
        val listener = listenerAddressOf(core.arguments)
        val corePorts = ports.filterNot { it.secondary }.map { it.port }.toSet()
        return awaitOn(lifecycle, timeoutMs) {
            try {
                if (afterProbes && !awaitProbesOff(appContext, corePorts)) {
                    LogUtil.w(AppConfig.TAG, "AetherCore: a core of a test or scan still holds a port of the session as its ports are checked")
                }
                val killed = reapStale(appContext, listener)
                if (!awaitGone(killed)) {
                    LogUtil.w(AppConfig.TAG, "AetherCore: a process killed as a leftover is still there as the ports of the session are checked, pids=$killed")
                }
                firstTaken(ports)?.let { PortCheck.Taken(it.port, it.secondary) } ?: PortCheck.Free
            } catch (e: Exception) {
                PortCheck.Unchecked(e)
            }
        } ?: PortCheck.Unchecked()
    }

    /**
     * Runs [task] on [executor] and waits for its result at most [timeoutMs]; null when it did not end in time,
     * failed, or the wait was interrupted. A task that has not begun by then never runs; one that has is
     * interrupted, so that its next wait ends it and it does nothing more that no one waits for.
     */
    internal fun <T : Any> awaitOn(executor: Executor, timeoutMs: Long, task: () -> T): T? {
        val future = FutureTask(Callable { task() })
        executor.execute(future)
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
            null
        } catch (_: ExecutionException) {
            null
        } catch (_: InterruptedException) {
            future.cancel(true)
            Thread.currentThread().interrupt()
            null
        }
    }

    /**
     * Starts a core on [arguments]. It uses, or registers where there are none, the keys in the
     * identity folder, or in [keysDir] instead, where a renewal gathers new keys apart from the keys
     * in use.
     */
    internal fun startProcess(
        context: Context,
        arguments: List<String>,
        markSession: Boolean = false,
        keysDir: File? = null,
        exitKey: String? = null,
    ): Process {
        val workDir = AetherIdentityManager.workDir(context).apply { mkdirs() }
        // A renewal stopped while it moved its new keys into place is finished before a core reads them.
        if (!AetherIdentityManager.settle(context)) {
            LogUtil.w(AppConfig.TAG, "AetherCore: the renewed keys could not all be moved into place; the keys not moved yet stay in use")
        }
        val keys = keysDir ?: workDir
        val builder = ProcessBuilder(listOf(binary(context).absolutePath) + arguments)
            .directory(workDir)
            .redirectErrorStream(true)
        builder.environment().apply {
            put(OWNER_ENV, android.os.Process.myPid().toString())
            if (markSession) put(SESSION_ENV, "1")
            exitKey?.let { put(EXIT_ENV, it) }
            put("HOME", workDir.absolutePath)
            put("TMPDIR", context.cacheDir.absolutePath)
            put("AETHER_CONFIG", File(workDir, AetherIdentityManager.BASE_FILE).absolutePath)
            put("AETHER_MASQUE_CONFIG", File(keys, AetherIdentityManager.MASQUE_FILE).absolutePath)
            put("AETHER_WG_CONFIG", File(keys, AetherIdentityManager.WIREGUARD_FILE).absolutePath)
        }
        return builder.start()
    }

    /**
     * Runs a core of its own, one that serves no session: a scan, a key renewal, a latency test. It
     * dials out through the exit of this process's Xray, whose traffic leaves by the exit-node [exit],
     * as the session's core dials out through the session's, see [CoreNativeManager.openExit]. For a
     * core that dials out through a hop of a proxy chain, [configuration] is the configuration under
     * test, whose exit-node that hop is; see [exitConfiguration]. The exit takes one core at a time, so
     * the cores of a process take turns; it opens before the core starts and closes once the core has
     * ended.
     */
    internal suspend fun <T> withProcess(
        context: Context,
        arguments: List<String>,
        exit: AetherExit,
        source: String,
        onOutput: (String) -> Unit,
        keysDir: File? = null,
        configuration: String? = null,
        block: suspend (output: ReceiveChannel<String>) -> T?,
    ): T? = throughExit(
        turns = exitTurns,
        open = {
            val logLevel = MmkvManager.decodeSettingsString(AppConfig.PREF_LOGLEVEL) ?: DEFAULT_XRAY_LOG_LEVEL
            val exitConfiguration = exitConfiguration(exit, configuration, logLevel)
            if (exitConfiguration == null) {
                LogUtil.w(AppConfig.TAG, "AetherCore: the exit-node $source dials out through gives no outbound: no profile or several have its name, it gives none, or its ECH outbound is unusable; no core runs")
                null
            } else {
                openExit(context, exitConfiguration, source)
            }
        },
        close = { CoreNativeManager.closeExit() },
    ) { exitPort ->
        coroutineScope { runCore(context, standaloneArguments(arguments, exitPort), source, onOutput, keysDir, block) }
    }

    /** One core of its own at a time in this process, as the exit of its Xray takes; see [withProcess]. */
    private val exitTurns = Mutex()

    /**
     * [run] with the port of the exit that [open] opens, null when it does not open, in which case
     * nothing runs. The exit is taken in turns by [turns], and [close] closes it once [run] is over,
     * however it ends: with a result, with none, with an error, or cancelled.
     */
    internal suspend fun <T> throughExit(
        turns: Mutex,
        open: () -> Int?,
        close: () -> Unit,
        run: suspend (exitPort: Int) -> T?,
    ): T? = turns.withLock {
        // A cancellation can land while the exit opens or while its port is on the way back to this
        // coroutine; whether it opened is kept aside, so that it is closed on that path as well.
        val opened = AtomicBoolean(false)
        try {
            val exitPort = withContext(Dispatchers.IO) { open()?.also { opened.set(true) } } ?: return@withLock null
            run(exitPort)
        } finally {
            if (opened.getAndSet(false)) withContext(NonCancellable + Dispatchers.IO) { close() }
        }
    }

    /** A core of its own on [arguments], ended once [block] is over; null when it does not start. See [withProcess]. */
    private suspend fun <T> CoroutineScope.runCore(
        context: Context,
        arguments: List<String>,
        source: String,
        onOutput: (String) -> Unit,
        keysDir: File?,
        block: suspend (output: ReceiveChannel<String>) -> T?,
    ): T? {
        // A cancellation can land while the spawn runs or while its result is on the way back to this
        // coroutine; either way the core would keep running with nobody holding its handle, so the
        // handle is kept aside and the core is ended on that path as on any other, before the exit
        // closes and the next core may take the port.
        val spawned = AtomicReference<Process?>()
        val process = try {
            withContext(Dispatchers.IO) {
                try {
                    reapStale(context, null)
                    startProcess(context, arguments, keysDir = keysDir).also(spawned::set)
                } catch (e: IOException) {
                    LogUtil.e(AppConfig.TAG, "AetherCore: failed to launch $source", e)
                    null
                }
            }
        } catch (e: CancellationException) {
            spawned.get()?.let { core -> withContext(NonCancellable + Dispatchers.IO) { end(core) } }
            throw e
        } ?: return null

        val output = Channel<String>(Channel.UNLIMITED)
        launch(Dispatchers.IO) { forward(process, source, onOutput, output) }
        try {
            ensureActive()
            return block(output)
        } finally {
            // The ending waits for the core to be gone; a scan or a renewal calls from the main thread.
            withContext(NonCancellable + Dispatchers.IO) { end(process) }
        }
    }

    /**
     * The arguments of a core of its own, see [withProcess]: [arguments] dialling out through the exit
     * on [exitPort]. An upstream they name, as a configuration exported from a session names the
     * session's Xray, gives way to it.
     */
    internal fun standaloneArguments(arguments: List<String>, exitPort: Int): List<String> =
        AetherCore(withoutOption(arguments, UPSTREAM)).through(exitPort).arguments

    /**
     * The port of the exit of this process's Xray, opened for [source] with the exit-node of
     * [configuration], see [CoreNativeManager.openExit]; null, with the reason in the log, when it
     * does not open.
     */
    private fun openExit(context: Context, configuration: String, source: String): Int? = try {
        CoreNativeManager.openExit(context, configuration)
    } catch (e: Exception) {
        LogUtil.e(AppConfig.TAG, "AetherCore: the Xray $source dials out through did not open", e)
        null
    }

    /**
     * The configuration the exit of a core of its own opens with, whose outbound tagged exit-node the
     * core dials out by: [configuration], the configuration under test, when it has such an outbound,
     * as that of a core dialling out through a hop of its proxy chain has, or a custom configuration
     * exported from a session; otherwise one with the exit-node of [exit] alone, see
     * [CoreOutboundBuilder.toOutboundAetherExit], with the ECH outbound of a node linked as in a session,
     * which logs at [logLevel], the Xray log level of the app, should it start the shared Xray of the
     * process. Null when the node [nodeOutbound] looks up gives none, see [ExitNodeOutbound.Problem], or its
     * ECH outbound is unusable.
     */
    internal fun exitConfiguration(
        exit: AetherExit,
        configuration: String?,
        logLevel: String,
        nodeOutbound: (String) -> ExitNodeOutbound = CoreOutboundBuilder::toOutboundOfNode,
    ): String? {
        configuration?.takeIf(::hasExitNode)?.let { return it }
        val exitNode = CoreOutboundBuilder.toOutboundAetherExit(exit, nodeOutbound) ?: return null
        val config = V2rayConfig(
            log = V2rayConfig.LogBean(loglevel = logLevel),
            inbounds = arrayListOf(),
            outbounds = arrayListOf(exitNode),
            routing = V2rayConfig.RoutingBean(domainStrategy = "AsIs", rules = arrayListOf()),
        )
        return (EchOutbound.serialize(config) as? EchOutbound.Result.Done)?.content
    }

    /** Whether the configuration [content] has an outbound tagged exit-node. */
    private fun hasExitNode(content: String): Boolean = try {
        JsonParser.parseString(content).takeIf { it.isJsonObject }?.asJsonObject
            ?.get("outbounds")?.takeIf { it.isJsonArray }?.asJsonArray
            ?.any { outbound ->
                val tag = outbound.takeIf { it.isJsonObject }?.asJsonObject?.get("tag")
                tag != null && tag.isJsonPrimitive && tag.asString == AppConfig.TAG_EXIT_NODE
            } == true
    } catch (_: RuntimeException) {
        false
    }

    /** The Xray log level the app uses unless the settings name another. */
    private const val DEFAULT_XRAY_LOG_LEVEL = "warning"

    internal suspend fun <T : Any> runUntil(
        context: Context,
        arguments: List<String>,
        exit: AetherExit,
        timeoutMs: Long,
        source: String,
        onOutput: (String) -> Unit,
        keysDir: File? = null,
        match: (String) -> T?,
    ): T? = withProcess(context, arguments, exit, source, onOutput, keysDir) { output ->
        withTimeoutOrNull(timeoutMs) { output.receiveAsFlow().mapNotNull(match).firstOrNull() }
    }

    /**
     * Starts the session core [core], at the log level of the app setting unless its arguments name
     * one. With [afterProbes], the start first waits for the cores of tests and scans to be gone,
     * for the caller has just told the test service to cancel them.
     */
    @Synchronized
    fun start(context: Context, core: AetherCore, afterProbes: Boolean = false, onExit: () -> Unit) {
        stop()
        val appContext = context.applicationContext
        val logLevel = coreLogLevel(MmkvManager.decodeSettingsString(AppConfig.PREF_LOGLEVEL))
        val arguments = withLogLevel(core.arguments, logLevel)
        val next = Session(
            core.port,
            arguments,
            context = appContext,
            onExit = onExit,
        )
        session = next
        stoppedForEchKey = false
        lifecycle.execute { open(next, appContext, arguments, afterProbes, core.exit.key) }
    }

    /** True when [line] is the core's word that it stopped for want of an ECH key; see [noEchKey]. */
    internal fun isNoEchKeyWord(line: String): Boolean = noEchKey.containsMatchIn(line)

    /** What to tell the user of the session core that ended on its own last, or was ended for it, in the words it ended with. */
    fun stoppedMessage(context: Context): String =
        context.getString(stoppedMessage(stoppedForEchKey))

    /** What to tell the user of a session core that ended, with [noEchKey] when it ended for want of an ECH key. */
    @StringRes
    internal fun stoppedMessage(noEchKey: Boolean): Int = when {
        noEchKey -> R.string.aether_core_stopped_no_ech_key
        else -> R.string.aether_core_stopped
    }

    /** True when a core started with [arguments] writes its info lines, at the level named or at the default. */
    internal fun showsInfo(arguments: List<String>): Boolean =
        "--verbose" in arguments || (valueAfter(arguments, "--log-level") ?: DEFAULT_LOG_LEVEL) in infoLevels

    /**
     * Stops the session core. The work runs on the core's executor, so a start that follows queues
     * behind it and comes up only once the old core is gone, with its listener.
     */
    @Synchronized
    fun stop() {
        val current = session ?: return
        session = null
        lifecycle.execute { current.process?.let { end(it) } }
    }

    suspend fun awaitListening(timeoutMs: Long): Boolean =
        awaitReady(timeoutMs, READY_POLL_MS, { isRunning }, { session?.let { answersSocks(it.port) } == true })

    internal suspend fun awaitReady(
        timeoutMs: Long,
        pollMs: Long,
        running: () -> Boolean,
        listening: () -> Boolean,
    ): Boolean = withTimeoutOrNull(timeoutMs) {
        while (running()) {
            if (withContext(Dispatchers.IO) { listening() }) return@withTimeoutOrNull true
            delay(pollMs)
        }
        false
    } ?: false

    /** What the daemon's warm-up wait ends with once it stops polling. */
    internal enum class WarmUpOutcome {
        /** The listener accepts connections; the profile can carry traffic. */
        LISTENING,

        /** The core exited before its listener came up while the service still runs. */
        CORE_EXITED,

        /** The wait was cancelled or the service stopped meanwhile; nothing is left to report. */
        ABANDONED,
    }

    /**
     * Decides what the warm-up wait reports. A core that died before its listener came up is reported
     * here as well as by its exit callback, and the service stops on whichever comes first.
     */
    internal fun warmUpOutcome(listening: Boolean, active: Boolean, serviceRunning: Boolean): WarmUpOutcome = when {
        !active || !serviceRunning -> WarmUpOutcome.ABANDONED
        listening -> WarmUpOutcome.LISTENING
        else -> WarmUpOutcome.CORE_EXITED
    }

    /**
     * True when a SOCKS server answers on the loopback [port]: the connection is taken and the
     * greeting gets its reply. A listener bound before anything serves it, as Tor's is bound before
     * Tor has bootstrapped and a core's own is until its tunnel is up, takes the connection into its
     * backlog and says nothing, so it does not count until it does. PattNG: that greeting is kept
     * waiting, and the next question about the port reads on, rather than queue another connection
     * there each time, see [SocksAnswers].
     */
    internal fun answersSocks(port: Int): Boolean = socksAnswers.answers(port)

    internal fun relay(line: String, source: String) {
        val text = line.trim()
        if (text.isEmpty()) return
        val message = "[$source] $text"
        when (outputPriority(text)) {
            Log.ERROR -> LogUtil.e(AppConfig.TAG, message)
            Log.WARN -> LogUtil.w(AppConfig.TAG, message)
            Log.DEBUG -> LogUtil.d(AppConfig.TAG, message)
            else -> LogUtil.i(AppConfig.TAG, message)
        }
    }

    internal fun outputPriority(line: String): Int {
        if (line.startsWith("Error:")) return Log.ERROR
        return when (logHeader(line)?.get(1)) {
            "ERROR" -> Log.ERROR
            "WARN" -> Log.WARN
            "DEBUG", "TRACE" -> Log.DEBUG
            else -> Log.INFO
        }
    }

    internal fun outputMessage(line: String): String {
        val text = line.trim()
        return if (logHeader(text) != null) text.substringAfter(']').trim() else text
    }

    private fun logHeader(line: String): List<String>? {
        if (!line.startsWith('[')) return null
        val headerEnd = line.indexOf(']').takeIf { it > 0 } ?: return null
        return line.substring(1, headerEnd)
            .split(' ')
            .filter(String::isNotEmpty)
            .takeIf { it.size >= 3 && it[1] in logLevels }
    }

    /**
     * Kills leftover core processes of this app: any whose owning app process is gone and, when
     * [bindAddress] is given, any still holding that listener address. Android can kill the
     * daemon, the editor or the test service without their child processes following, and a
     * survivor on the session port would otherwise make every later start fail until a reboot.
     * Returns the pids of the processes it killed: a killed process holds its listeners until it is
     * gone, see [awaitGone].
     */
    internal fun reapStale(context: Context, bindAddress: String?): Set<Int> {
        val killed = mutableSetOf<Int>()
        for (core in coreProcesses(context)) {
            if (!isStale(core.argv, core.ownerAlive, bindAddress)) continue
            LogUtil.w(
                AppConfig.TAG,
                "AetherCore: killing a leftover core process, pid=${core.pid} bind=${bindAddressOf(core.argv)} ownerAlive=${core.ownerAlive}"
            )
            android.os.Process.killProcess(core.pid)
            killed += core.pid
        }
        return killed
    }

    /** Waits, at most [EXIT_WAIT_MS], until none of the processes [pids] is left in /proc; false when one still is. */
    private fun awaitGone(pids: Set<Int>): Boolean =
        awaitUntil(EXIT_WAIT_MS, EXIT_POLL_MS) { pids.none { File(procDir, it.toString()).isDirectory } }

    /** Ends [process], a core. */
    private fun end(process: Process) {
        endProcess(process)
    }

    /**
     * Asks [process] to end and, when it has not ended within [waitMs], kills it, which it cannot
     * refuse; the kill is waited for as long again. True when it ended on request.
     */
    internal fun endProcess(process: Process, waitMs: Long = EXIT_WAIT_MS): Boolean {
        process.destroy()
        if (awaitUntil(waitMs, EXIT_POLL_MS) { !isAlive(process) }) return true
        process.destroyForcibly()
        awaitUntil(waitMs, EXIT_POLL_MS) { !isAlive(process) }
        return false
    }

    private fun isAlive(process: Process): Boolean = try {
        process.exitValue()
        false
    } catch (_: IllegalThreadStateException) {
        true
    }

    /**
     * The arguments of the daemon's live session core, without the binary, or null when no core
     * owned by a living app process is the session. They are read from /proc, so they are
     * available during the scanning phase before the listener exists, which is exactly when the
     * shared key files must not be replaced and no second tunnel must be opened on the same key.
     */
    fun sessionArguments(context: Context): List<String>? = sessionProcess(context)?.argv?.drop(1)

    /**
     * Whether this process can list the processes in /proc, where the session's core is told apart from
     * the cores of tests and scans. Where it cannot, only a listener on the Aether port can stand in for
     * a session, and a core of a test or a scan listens on that port as well.
     */
    internal fun canListProcesses(): Boolean = procDir.listFiles() != null

    /** The daemon's live session core as /proc shows it, or null without one; see [sessionArguments]. */
    internal fun sessionProcess(context: Context): CoreProcess? =
        coreProcesses(context).firstOrNull { isSession(it.argv, it.ownerAlive, it.sessionMarked, sessionAddress) }

    /** The protocol of the daemon's live session, or null without one; see [sessionArguments]. */
    fun sessionProtocol(context: Context): AetherProtocol? = sessionArguments(context)?.let(::protocolOf)

    /**
     * True when [arguments] are those the daemon starts [profile] with, apart from the log level,
     * which follows a setting that can change while the session runs, and from the listener: the
     * same tunnel behind another port, as another profile or a custom configuration may run it,
     * serves the profile just as well. This is how another process tells the running profile from
     * a merely selected one.
     */
    fun runsProfile(arguments: List<String>, profile: ProfileItem): Boolean = AetherCore.of(profile).runsAs(arguments)

    /**
     * [arguments] without the SOCKS listeners, the log level and the upstream proxy: what tells one tunnel
     * from another. The session's core dials out through Xray and its profile does not say so.
     */
    internal fun tunnelArguments(arguments: List<String>): List<String> =
        listOf("--log-level", "--bind", UPSTREAM).fold(arguments, ::withoutOption)

    /** [arguments] without every [flag] and the value after it. */
    internal fun withoutOption(arguments: List<String>, flag: String): List<String> {
        val kept = mutableListOf<String>()
        var index = 0
        while (index < arguments.size) {
            if (arguments[index] == flag) index += 2 else kept.add(arguments[index++])
        }
        return kept
    }

    /** [arguments] with the listener [flag] names on the loopback port [port], in place of whatever they named for it. */
    internal fun withListener(arguments: List<String>, flag: String, port: Int): List<String> =
        withoutOption(arguments, flag) + listOf(flag, "${AppConfig.LOOPBACK}:$port")

    /** The tunnel [argv] runs, named by [label]. */
    internal fun pathOf(argv: List<String>, label: (AetherProtocol) -> String = AetherProtocol::name): List<String> =
        listOf(label(protocolOf(argv)))

    /** A core process is stale when its owner is known to be dead or it holds the address we are about to bind. */
    internal fun isStale(argv: List<String>, ownerAlive: Boolean?, bindAddress: String?): Boolean =
        ownerAlive == false || (bindAddress != null && listenerAddressOf(argv) == bindAddress)

    /**
     * A core process counts as the session while its owner is not known to be dead and it carries
     * the session mark. When its environment could not be read, [sessionMarked] is null and the
     * address a session holds by default stands in for the mark.
     */
    internal fun isSession(argv: List<String>, ownerAlive: Boolean?, sessionMarked: Boolean?, sessionAddress: String): Boolean =
        ownerAlive != false && (sessionMarked ?: (listenerAddressOf(argv) == sessionAddress))

    private val sessionAddress: String get() = "${AppConfig.LOOPBACK}:$socksPort"

    /**
     * A core process of this app found in /proc; [ownerAlive] is null when its owner could not be
     * read, [sessionMarked] when its environment could not. [exit] is the key of the exit-node of a
     * session core, see [EXIT_ENV]; null when its environment could not be read or names none.
     */
    internal class CoreProcess(
        val pid: Int,
        val argv: List<String>,
        val ownerAlive: Boolean?,
        val sessionMarked: Boolean?,
        val exit: String? = null,
    )

    private fun coreProcesses(context: Context): List<CoreProcess> {
        val binary = binary(context).absolutePath
        val entries = procDir.listFiles() ?: return emptyList()
        return entries.mapNotNull { entry ->
            val pid = entry.name.toIntOrNull() ?: return@mapNotNull null
            val argv = readNulSeparated(File(entry, "cmdline")) ?: return@mapNotNull null
            if (argv.firstOrNull() != binary) return@mapNotNull null
            val environ = readNulSeparated(File(entry, "environ"))
            val ownerAlive = ownerPid(environ)?.let { File(procDir, it.toString()).isDirectory }
            CoreProcess(pid, argv, ownerAlive, environ?.let(::isSessionMarked), environ?.let(::exitKeyOf))
        }
    }

    internal fun bindAddressOf(argv: List<String>): String? = valueAfter(argv, "--bind")

    /** The port of the core's own listener, null when [argv] names none. */
    internal fun bindPortOf(argv: List<String>): Int? = portAfter(argv, "--bind")

    /**
     * The address of the listener the app dials, as the core reads it, see [listenerAddressAfter];
     * null when [argv] names none.
     */
    internal fun listenerAddressOf(argv: List<String>): String? = listenerAddressAfter(argv, "--bind")

    /** The port of the listener the app dials, null when [argv] names none. */
    internal fun listenerPortOf(argv: List<String>): Int? =
        listenerAddressOf(argv)?.substringAfterLast(':', "")?.toIntOrNull()

    /** The port of the address after the listener option [flag], as the core reads it; null when there is none or it cannot be read. */
    internal fun portAfter(argv: List<String>, flag: String): Int? =
        listenerAddressAfter(argv, flag)?.substringAfterLast(':', "")?.toIntOrNull()

    /**
     * PattNG: the address after the listener option [flag] in [argv], as the core reads it: the listener's as
     * written, or the HTTP proxy's, trimmed (aether lib.rs); null when there is none. Every reader of a
     * listener's address or port goes by it, so that the app and the core agree on it.
     */
    internal fun listenerAddressAfter(argv: List<String>, flag: String): String? =
        valueAfter(argv, flag)?.let { if (flag == "--bind") it else it.trim(::isRustWhitespace) }

    /**
     * PattNG: whitespace as the core trims it, Rust's char::is_whitespace, the Unicode White_Space property. Kotlin's
     * trim() takes U+001C to U+001F as well and leaves U+0085 out, so an address it trims could be one the core does not.
     */
    internal fun isRustWhitespace(c: Char): Boolean =
        c in '\u0009'..'\u000D' || c == ' ' || c == '\u0085' || c == '\u00A0' || c == '\u1680' || c in '\u2000'..'\u200A' ||
            c == '\u2028' || c == '\u2029' || c == '\u202F' || c == '\u205F' || c == '\u3000'

    /**
     * PattNG: whether a listener bound on [host], an IPv4 address, or an IPv6 one in brackets, as [isSocketAddress] takes
     * it, answers a connection to 127.0.0.1, where the app dials the core: 127.0.0.1 itself and every IPv4 address,
     * 0.0.0.0; and, since Android, as Linux, opens an IPv6 socket to IPv4 as well unless told otherwise, which the core
     * never does (tokio and mio set no IPV6_V6ONLY), every address of IPv6, ::, and the IPv4-mapped spellings of those two.
     */
    internal fun reachesLoopback(host: String): Boolean {
        if (!host.startsWith('[')) return host == AppConfig.LOOPBACK || host == "0.0.0.0"
        val groups = ipv6Groups(host.removePrefix("[").removeSuffix("]").substringBefore('%')) ?: return false
        if (groups.all { it == 0 }) return true
        val mapped = (0..4).all { groups[it] == 0 } && groups[5] == 0xFFFF
        return mapped && ((groups[6] == 0x7F00 && groups[7] == 0x0001) || (groups[6] == 0 && groups[7] == 0))
    }

    /** PattNG: the eight 16-bit groups of the IPv6 address [text], as [isIpv6Literal] takes it without a scope; null for none. */
    internal fun ipv6Groups(text: String): IntArray? {
        if ('%' in text || !isIpv6Literal(text)) return null
        fun groupsOf(part: String): List<Int> = if (part.isEmpty()) emptyList() else part.split(':').flatMap { group ->
            if ('.' in group) {
                val octets = group.split('.').map { it.toInt() }
                listOf((octets[0] shl 8) or octets[1], (octets[2] shl 8) or octets[3])
            } else {
                listOf(group.toInt(16))
            }
        }
        val halves = text.split("::")
        val head = groupsOf(halves[0])
        val tail = if (halves.size == 2) groupsOf(halves[1]) else emptyList()
        val zeros = if (halves.size == 2) 8 - head.size - tail.size else 0
        return (head + List(zeros) { 0 } + tail).toIntArray()
    }

    /**
     * PattNG: true when the core takes [address] for a listener, as Rust's SocketAddr reads it: an IPv4 address, or an
     * IPv6 one in brackets, then a colon and a port from 0 to 65535, leading zeros allowed. A host name is no such address.
     */
    internal fun isSocketAddress(address: String): Boolean {
        val colon = address.lastIndexOf(':')
        if (colon <= 0 || !isDecimalUpTo(address.substring(colon + 1), 65_535)) return false
        val host = address.substring(0, colon)
        return if (host.startsWith('[') && host.endsWith(']')) isIpv6Literal(host.substring(1, host.length - 1)) else isIpv4Literal(host)
    }

    /** PattNG: four numbers from 0 to 255, joined by dots, none with a leading zero, as Rust reads an IPv4 address. */
    internal fun isIpv4Literal(text: String): Boolean {
        val parts = text.split('.')
        return parts.size == 4 && parts.all { part ->
            part.isNotEmpty() && part.length <= 3 && part.all { it in '0'..'9' } && (part == "0" || !part.startsWith('0')) &&
                part.toInt() <= 255
        }
    }

    /**
     * PattNG: an IPv6 address as Rust reads one: up to eight groups of one to four hex digits joined by colons, one "::"
     * at most standing for one or more groups of zeros, an IPv4 address in place of the last two groups, and a scope
     * after a "%", a number a u32 holds.
     */
    internal fun isIpv6Literal(text: String): Boolean {
        val address = text.substringBefore('%')
        if ('%' in text && !isDecimalUpTo(text.substringAfter('%'), 4_294_967_295)) return false
        val halves = address.split("::")
        if (halves.size > 2) return false
        val head = if (halves[0].isEmpty()) emptyList() else halves[0].split(':')
        val tail = if (halves.size < 2 || halves[1].isEmpty()) emptyList() else halves[1].split(':')
        val groups = head + tail
        var count = 0
        for ((index, group) in groups.withIndex()) {
            count += when {
                '.' in group -> if (index == groups.lastIndex && isIpv4Literal(group) && (halves.size == 1 || tail.isNotEmpty())) 2 else return false
                group.isNotEmpty() && group.length <= 4 && group.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' } -> 1
                else -> return false
            }
        }
        return if (halves.size == 2) count <= 7 else count == 8
    }

    /** PattNG: one or more ASCII digits whose value, leading zeros and all, is at most [max], as Rust reads a port or a scope. */
    private fun isDecimalUpTo(text: String, max: Long): Boolean {
        if (text.isEmpty() || !text.all { it in '0'..'9' }) return false
        val significant = text.trimStart('0')
        return significant.length <= 10 && (significant.isEmpty() || significant.toLong() <= max)
    }

    /**
     * The protocol [argv] selects, read the way the core reads it: the last of --protocol and the
     * protocol flags wins, a hop named without any of them selects the two-hop protocol it belongs
     * to, warp-in-warp before masque-in-masque, then --wg-peer selects WireGuard, and nothing at all
     * is masque (aether prompt.rs). Gool is WireGuard over MASQUE unless --gool-classic or a
     * warp-in-warp hop setting, a scan of the hops included, makes it WARP-in-WARP, the classic gool,
     * wherever they stand.
     */
    internal fun protocolOf(argv: List<String>): AetherProtocol {
        var chosen: AetherProtocol? = null
        var classicMode = false
        // Any value, a blank one included, sets the core's variable, which then selects WireGuard.
        var wireguardPeer = false
        // Each hop setting is a variable of the core's environment, so the last value given counts, a blank one included.
        val hops = HashMap<HopSetting, String>()
        for ((index, word) in argv.withIndex()) {
            val value = argv.getOrNull(index + 1)
            when (word) {
                "--protocol" -> chosen = value?.let(::protocolNamed) ?: chosen
                "--masque" -> chosen = AetherProtocol.MASQUE
                "--wg", "--wireguard", "--warp" -> chosen = AetherProtocol.WIREGUARD
                "--gool", "--wiw", "--gool-peer" -> chosen = AetherProtocol.WG_OVER_MASQUE
                "--gool-classic" -> {
                    chosen = AetherProtocol.WG_OVER_MASQUE
                    classicMode = true
                }
                "--mim", "--masque-in-masque" -> chosen = AetherProtocol.MIM
                "--wiw-outer", "--gool-outer", "--outer-peer" -> value?.let { hops[HopSetting.WIW_OUTER] = it }
                "--wiw-inner", "--gool-inner", "--inner-peer" -> value?.let { hops[HopSetting.WIW_INNER] = it }
                "--wiw-peers", "--gool-peers" -> value?.let { hops[HopSetting.WIW_PEERS] = it }
                "--wiw-scan", "--gool-scan" -> hops[HopSetting.WIW_PEERS] = "auto"
                "--mim-outer" -> value?.let { hops[HopSetting.MIM_OUTER] = it }
                "--mim-inner" -> value?.let { hops[HopSetting.MIM_INNER] = it }
                "--mim-peers" -> value?.let { hops[HopSetting.MIM_PEERS] = it }
                "--mim-scan" -> hops[HopSetting.MIM_PEERS] = "auto"
                "--wg-peer" -> if (value != null) wireguardPeer = true
            }
        }
        // A blank value sets nothing for the core; a list of peers names hops unless it asks for a scan.
        fun given(setting: HopSetting) = hops[setting]?.trim()?.takeIf { it.isNotEmpty() }
        fun pinned(outer: HopSetting, inner: HopSetting, peers: HopSetting) =
            given(outer) != null || given(inner) != null || namesHops(given(peers))
        val classicGool = classicMode || given(HopSetting.WIW_OUTER) != null || given(HopSetting.WIW_INNER) != null || given(HopSetting.WIW_PEERS) != null
        return when (chosen) {
            AetherProtocol.WG_OVER_MASQUE -> if (classicGool) AetherProtocol.GOOL else AetherProtocol.WG_OVER_MASQUE
            null -> when {
                pinned(HopSetting.WIW_OUTER, HopSetting.WIW_INNER, HopSetting.WIW_PEERS) -> AetherProtocol.GOOL
                pinned(HopSetting.MIM_OUTER, HopSetting.MIM_INNER, HopSetting.MIM_PEERS) -> AetherProtocol.MIM
                wireguardPeer -> AetherProtocol.WIREGUARD
                else -> AetherProtocol.MASQUE
            }

            else -> chosen
        }
    }

    /** The hop settings [protocolOf] reads, each the variable of the core's environment its flags set. */
    private enum class HopSetting { WIW_OUTER, WIW_INNER, WIW_PEERS, MIM_OUTER, MIM_INNER, MIM_PEERS }

    /**
     * The protocol the core selects for [name] after --protocol, under any of the names it accepts; gool is WireGuard
     * over MASQUE until [protocolOf] finds what makes it the classic one.
     */
    private fun protocolNamed(name: String): AetherProtocol = when (name.trim().lowercase(Locale.US)) {
        "wg", "wireguard", "warp" -> AetherProtocol.WIREGUARD
        "gool", "wiw", "warp-in-warp", "warpinwarp" -> AetherProtocol.WG_OVER_MASQUE
        "mim", "m2", "masque-in-masque", "masqueinmasque" -> AetherProtocol.MIM
        else -> AetherProtocol.MASQUE
    }

    /** Whether a value of --wiw-peers or --mim-peers names hops rather than asking for a scan, as the core reads it. */
    private fun namesHops(value: String?): Boolean = value != null && value.lowercase(Locale.US) !in scanKeywords

    /** The values of --wiw-peers and --mim-peers that ask for a scan instead of naming hops, as the core reads them. */
    private val scanKeywords = setOf("auto", "scan", "none", "off", "0")

    /** The value after the last [flag] in [argv]; the last one is the one the core keeps. */
    internal fun valueAfter(argv: List<String>, flag: String): String? =
        argv.lastIndexOf(flag).takeIf { it >= 0 }?.let { argv.getOrNull(it + 1) }

    internal fun ownerPid(environ: List<String>?): Int? =
        environ?.firstOrNull { it.startsWith("$OWNER_ENV=") }?.substringAfter('=')?.toIntOrNull()

    internal fun isSessionMarked(environ: List<String>): Boolean = environ.any { it.startsWith("$SESSION_ENV=") }

    internal fun exitKeyOf(environ: List<String>): String? =
        environ.firstOrNull { it.startsWith("$EXIT_ENV=") }?.substringAfter('=')?.takeIf { it.isNotEmpty() }

    private fun readNulSeparated(file: File): List<String>? = try {
        nulSeparated(file.readBytes().toString(Charsets.UTF_8))
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

    /**
     * The words of [text], a command line or an environment as /proc gives them, each ended by a NUL: an empty word
     * stays, as an empty argument does in the command, which the word after a flag may be.
     */
    internal fun nulSeparated(text: String): List<String> =
        text.split('\u0000').let { words -> if (words.last().isEmpty()) words.dropLast(1) else words }

    private fun binary(context: Context): File =
        File(context.applicationInfo.nativeLibraryDir, BINARY_NAME)

    private fun open(target: Session, context: Context, arguments: List<String>, afterProbes: Boolean, exitKey: String) {
        if (session !== target) return
        if (afterProbes && !awaitProbeCores(context)) {
            LogUtil.w(AppConfig.TAG, "AetherCore: a core of a test or scan is still up; the session starts beside it")
        }
        if (session !== target) return
        reapStale(context, listenerAddressOf(arguments))
        val process = try {
            startProcess(context, arguments, markSession = true, exitKey = exitKey)
        } catch (e: IOException) {
            LogUtil.e(AppConfig.TAG, "AetherCore: failed to launch the core", e)
            if (release(target)) target.onExit()
            return
        }
        target.process = process
        thread(name = "aether-core-output", isDaemon = true) { watch(target, process) }
    }

    private fun forward(process: Process, source: String, onOutput: (String) -> Unit, output: Channel<String>) {
        try {
            process.inputStream.bufferedReader().forEachLine { line ->
                relay(line, source)
                onOutput(line)
                output.trySend(line)
            }
        } catch (e: IOException) {
            LogUtil.d(AppConfig.TAG, "AetherCore: $source output closed: ${e.message}")
        } finally {
            output.close()
        }
    }

    private fun watch(target: Session, process: Process) {
        try {
            process.inputStream.bufferedReader().forEachLine { line ->
                relay(line, "aether")
                if (isNoEchKeyWord(line)) target.noEchKey = true
            }
        } catch (e: IOException) {
            LogUtil.d(AppConfig.TAG, "AetherCore: output closed: ${e.message}")
        }
        val exitCode = process.waitFor()
        if (!release(target)) return
        LogUtil.e(AppConfig.TAG, "AetherCore: the core exited on its own with code $exitCode")
        target.onExit()
    }

    @Synchronized
    private fun release(target: Session): Boolean {
        if (session !== target) return false
        // Set before the session goes and the exit is reported, which reads them: the warm-up wait reports the exit
        // too, as soon as it sees no session. The core has written its last line by now.
        stoppedForEchKey = target.noEchKey
        session = null
        return true
    }

    /** A session core started with [arguments]. */
    private class Session(
        val port: Int,
        val arguments: List<String>,
        val context: Context,
        val onExit: () -> Unit,
    ) {
        var process: Process? = null

        /** Whether the core said it stopped for want of an ECH key. */
        @Volatile
        var noEchKey: Boolean = false
    }
}
