package com.omnilink.transport

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

/**
 * `_transport.unpair` is how a peer asks to be forgotten. It is transport-level on purpose: a peer
 * that has decided to stop trusting the other end must be able to say so without depending on the
 * application grants it is asking to drop.
 */
class UnpairTest {

    @Test
    fun `a peer can ask to be forgotten and the request is acknowledged`() = runBlocking {
        val serverIdentity = JvmEcSigningIdentity.generate("phone", PeerRole.ANDROID)
        val clientIdentity = JvmEcSigningIdentity.generate("desktop", PeerRole.DESKTOP)

        val serverTrust = InMemoryPeerTrustStore(listOf(record(clientIdentity)))
        val clientTrust = InMemoryPeerTrustStore(listOf(record(serverIdentity)))
        val serverError = CompletableDeferred<Throwable>()

        val server = OmniTcpServer(
            serverIdentity,
            serverTrust,
            bindAddress = InetAddress.getLoopbackAddress(),
            port = 0
        )
        server.start(
            onSession = { session ->
                try {
                    session.receive()
                } catch (error: Throwable) {
                    serverError.complete(error)
                }
            },
            onError = {}
        )

        val client = OmniTcpClient.connect("127.0.0.1", server.localPort, clientIdentity, clientTrust)
        val connection = OmniMultiplexedConnection(client)

        val response = connection.request(
            capability = TRANSPORT_UNPAIR,
            payload = byteArrayOf(),
            timeoutMillis = 5_000
        )

        assertEquals(TRANSPORT_UNPAIRED, response.capability)
        val error = withTimeout(5_000) { serverError.await() }
        assertTrue(
            "expected PeerUnpairedException, got ${error::class.java.simpleName}",
            error is PeerUnpairedException
        )
        assertNull(serverTrust.get(clientIdentity.peerId))

        connection.close()
        server.close()
    }

    private fun record(peer: JvmEcSigningIdentity) = PeerTrustRecord(
        peerId = peer.peerId,
        publicKeySha256 = peer.publicKeySha256(),
        trustLevel = TransportTrustLevel.FIRST_PARTY,
        inboundCapabilities = setOf("desktop.*"),
        outboundCapabilities = setOf("desktop.*")
    )
}
