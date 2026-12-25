package com.parallelarc.jarvis.core.connection

import com.parallelarc.jarvis.core.identity.BundleCredentials
import com.parallelarc.jarvis.core.identity.IdentityBundle
import com.parallelarc.jarvis.core.identity.IdentityTrustExchange
import com.parallelarc.jarvis.core.session.DataXConnection
import com.parallelarc.jarvis.core.session.GlassesSession
import com.parallelarc.jarvis.core.session.LinkMove
import com.parallelarc.jarvis.core.session.Responder
import com.parallelarc.jarvis.core.session.SecureLink
import com.parallelarc.jarvis.core.session.SessionCommand
import com.parallelarc.jarvis.core.session.SessionEvent
import com.parallelarc.jarvis.core.session.TrustExchange
import com.parallelarc.jarvis.core.transport.Transport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow

/** The real session, behind the seam the connection is written against. */
class GlassesSessionHost(
    private val session: GlassesSession,
    // A second link's byte pipe and its trust exchange, for [addLink].
    private val transports: ((GlassesLink) -> Transport)? = null,
    private val trust: () -> TrustExchange? = { null },
) : SessionHost {

    override val events: Flow<SessionEvent> get() = session.events

    override val trustComplete: Boolean get() = session.trustResult?.complete == true

    override val credentialReceived: Boolean get() = session.trustResult?.rxOk == true

    override val handshake: String? get() = session.handshake
    override val link: SecureLink? get() = session.link

    override fun start(scope: CoroutineScope) = session.start(scope)

    override val onAddedLink: Boolean get() = session.onExtraLink

    override suspend fun addLink(link: GlassesLink): LinkMove {
        val pipes = transports ?: return LinkMove(false, "this session cannot add a link")
        return session.addLink(pipes(link), trust())
    }

    override suspend fun dropLink(): LinkMove = session.dropLink()

    override suspend fun stop() = session.stop()

    override fun submit(work: suspend (DataXConnection) -> Unit) {
        session.submit(
            SessionCommand { running ->
                // `connection` is null between attempts. A command queued then runs when the
                // next attempt has one, and there is nothing useful to do with a null.
                running.connection?.let { work(it) }
            },
        )
    }
}

/** Builds a real session on a real transport, with the svc36 exchange the bundle's key needs. */
class RealSessionHostFactory(
    private val transports: TransportFactory,
    // Services this app hosts, by service id.
    private val responders: Map<Int, Responder> = emptyMap(),
) : SessionHostFactory {

    override fun create(target: GlassesTarget, bundle: IdentityBundle?): SessionHost {
        val transport = transports.create(target.link)
        val trust = bundle?.let { IdentityTrustExchange(BundleCredentials(it)) }
        val session = GlassesSession(transport, trust)
        responders.forEach(session::addResponder)
        return GlassesSessionHost(session, transports::create) { bundle?.let { IdentityTrustExchange(BundleCredentials(it)) } }
    }
}
