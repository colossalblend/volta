package com.ars3nb.volta.desktop.ui.components

import com.ars3nb.volta.data.model.ProtocolType
import com.ars3nb.volta.data.model.ServerEntity
import org.junit.Assert.assertEquals
import org.junit.Test

class ServerRowPresentationTest {
    @Test fun actualTransportDistinguishesServersWithTheSameTitle() {
        val tcp = ServerEntity(remark = "Italy | TCP-2", address = "test.invalid", port = 443)
        assertEquals("VLESS · TCP", transportLabel(tcp))
        assertEquals("VLESS · XHTTP · Reality", transportLabel(tcp.copy(network = "splithttp", security = "reality")))
        assertEquals("Hysteria2", transportLabel(tcp.copy(protocol = ProtocolType.HYSTERIA2)))
    }
}
