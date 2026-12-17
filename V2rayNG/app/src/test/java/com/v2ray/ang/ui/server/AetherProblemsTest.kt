package com.v2ray.ang.ui.server

import com.v2ray.ang.R
import com.v2ray.ang.core.AetherCoreManager
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.fmt.AetherFmt
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import com.v2ray.ang.ui.mobile.server.EditorMessage
import com.v2ray.ang.ui.mobile.server.messageOfAetherProblem

class AetherProblemsTest {

    /** An Aether profile carrying [text] as its command, or built from its settings without one. */
    private fun profile(text: String? = null) = ProfileItem.create(EConfigType.AETHER).apply { aetherCommand = text }

    private val listenerProblems = setOf(
        AetherFmt.Problem.LISTEN_PORT_TAKEN,
        AetherFmt.Problem.LISTEN_PORT_SHARED,
        AetherFmt.Problem.LISTEN_PORT_INVALID,
        AetherFmt.Problem.LISTEN_ADDRESS_INVALID,
        AetherFmt.Problem.LISTEN_ADDRESS_UNREACHABLE,
    )



    @Test
    fun withNothingElseToNameAMessageNamesTheListenPort() {
        // A profile built from its settings listens on the listen port alone, and has no command to name another.
        val settings = profile()
        assertEquals(
            EditorMessage(R.string.aether_listen_port_taken, 20808),
            messageOfAetherProblem(AetherFmt.Problem.LISTEN_PORT_TAKEN, settings, emptySet(), 20808),
        )
        assertEquals(
            EditorMessage(R.string.aether_listen_port_shared, 20808),
            messageOfAetherProblem(AetherFmt.Problem.LISTEN_PORT_SHARED, settings, emptySet(), 20808),
        )
        assertEquals(
            EditorMessage(R.string.aether_listen_port_invalid, 20808),
            messageOfAetherProblem(AetherFmt.Problem.LISTEN_PORT_INVALID, settings, emptySet(), 20808),
        )
        assertEquals(
            EditorMessage(R.string.aether_listen_address_invalid, ""),
            messageOfAetherProblem(AetherFmt.Problem.LISTEN_ADDRESS_INVALID, profile("   "), emptySet(), 20808),
        )
        assertEquals(
            EditorMessage(R.string.aether_listen_address_unreachable, ""),
            messageOfAetherProblem(AetherFmt.Problem.LISTEN_ADDRESS_UNREACHABLE, settings, emptySet(), 20808),
        )
    }
}
