package com.v2ray.ang.ui.main

import com.v2ray.ang.AppResources
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.AetherProtocol
import com.v2ray.ang.enums.EConfigType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import com.v2ray.ang.ui.mobile.main.component.aetherProtocolLabels
import com.v2ray.ang.ui.mobile.main.component.serverProtocolDescription

class MainServerRowModelsTest {

    private fun aether(block: ProfileItem.() -> Unit = {}) = ProfileItem.create(EConfigType.AETHER).apply(block)

    /** The names the editor's protocol list gives, as the main screen reads them. */
    private val labels = aetherProtocolLabels(AppResources.stringArray("aether_protocol_entries"), AppResources.stringArray("aether_protocol_values"))

    private fun description(profile: ProfileItem) = serverProtocolDescription(profile, labels)


    @Test
    fun everyWarpProtocolHasTheNameTheEditorGivesIt() {
        val entries = AppResources.stringArray("aether_protocol_entries")
        val values = AppResources.stringArray("aether_protocol_values")
        assertEquals(entries.size, values.size)
        for (protocol in AetherProtocol.entries) {
            assertEquals(entries[values.indexOf(protocol.type)], labels(protocol), protocol.name)
        }
        // A protocol the list lacks keeps its own name, as when the names cannot be read.
        assertEquals("WG_OVER_MASQUE", aetherProtocolLabels(emptyList(), emptyList())(AetherProtocol.WG_OVER_MASQUE))
    }
}
