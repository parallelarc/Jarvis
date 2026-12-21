package com.macedonga.visor.core.session

import com.macedonga.visor.core.protocol.HeaderFlags
import com.macedonga.visor.core.protocol.MessageInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class ClosedResponseTest {
    @Test fun closingStatusReachesTheServiceThatOpenedTheRequest() {
        val registry = ChannelRegistry()
        val outbound = registry.nextLocalChannel()
        registry.bindLocal(outbound, 23464)
        val reply = DataXConnection.mirror(outbound)
        val closed = registry.closeInbound(reply)
        val status = MessageInfo(HeaderFlags(hasError = true, isClosed = true), 4, reply, errorId = 0xc001)
        assertEquals(23464, registry.serviceForMessage(DataXMessage(status, byteArrayOf(), closed)))
        assertEquals(0, registry.localService(outbound))
    }

    @Test fun finalPayloadDoesNotReopenPeerChannelOrOverwriteNewMapping() {
        val registry = ChannelRegistry()
        val request = MessageInfo(HeaderFlags(), 8, 0x8020, serviceId = 55074)
        assertEquals(55074, registry.serviceForMessage(DataXMessage(request, byteArrayOf(1))))
        val saved = registry.closeInbound(request.channelId)
        val last = request.copy(flags = HeaderFlags(isClosed = true), serviceId = 0)
        val payload = DataXMessage(last, byteArrayOf(1, 2), saved)
        assertEquals(55074, registry.serviceForMessage(payload))
        assertEquals(0, registry.serviceForInbound(request.channelId))
        registry.bindInbound(request.channelId, 31)
        assertEquals(55074, registry.serviceForMessage(payload))
        assertEquals(31, registry.serviceForInbound(request.channelId))
    }

    @Test fun selfContainedCloseAndUnknownStatusDoNotCreateABinding() {
        val registry = ChannelRegistry()
        val info = MessageInfo(HeaderFlags(isClosed = true), 0, 2, serviceId = 23464)
        assertEquals(23464, registry.serviceForMessage(DataXMessage(info, byteArrayOf())))
        assertEquals(0, registry.serviceForInbound(2))
        assertEquals(0, registry.serviceForMessage(DataXMessage(info.copy(serviceId = 0), byteArrayOf())))
    }
}
