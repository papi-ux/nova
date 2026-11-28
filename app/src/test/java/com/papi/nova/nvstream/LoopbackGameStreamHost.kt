package com.papi.nova.nvstream

import androidx.test.core.app.ApplicationProvider
import com.papi.nova.nvstream.http.ComputerDetails
import com.papi.nova.nvstream.http.LimelightCryptoProvider
import com.papi.nova.nvstream.http.NvApp
import com.papi.nova.nvstream.http.NvHTTP
import com.papi.nova.nvstream.jni.MoonBridge
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.mockito.Mockito
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.Date
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

/**
 * A paired GameStream host on loopback, for NvHTTP's own requests and replies in the owner-session test. It serves
 * HTTPS with its own certificate, which NvHTTP pins as it pins a paired host's, and answers each request
 * with [answer]. A null answer closes the connection unanswered, as a reply lost on the network is. Every
 * request is kept, in order. Only the native client's own launch parameters are stood in for
 * by the test; the request is serialized by the real NvHTTP.
 */
internal class LoopbackGameStreamHost(private val answer: (Asked) -> String?) : AutoCloseable {
    /** One request: its path and its query, as the host read them. */
    data class Asked(val path: String, val query: Map<String, String>)

    val certificate: X509Certificate
    private val server: ServerSocket
    private val tls: SSLContext
    val port: Int get() = server.localPort
    val requests = CopyOnWriteArrayList<Asked>()

    private val nativeParameters = NvHTTP.launchUrlQueryParameters

    init {
        val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val name = X500Name("CN=NVIDIA GameStream Server")
        val now = System.currentTimeMillis()
        val holder = JcaX509v3CertificateBuilder(name, BigInteger.valueOf(now), Date(now - 86_400_000L), Date(now + 86_400_000L),
            name, keys.public).build(JcaContentSignerBuilder("SHA256withRSA").build(keys.private))
        certificate = JcaX509CertificateConverter().getCertificate(holder)
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setKeyEntry("host", keys.private, CharArray(0), arrayOf(certificate))
        }
        val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, CharArray(0)) }.keyManagers
        tls = SSLContext.getInstance("TLS").apply { init(keyManagers, null, null) }
        server = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
        NvHTTP.launchUrlQueryParameters = { "" }
        Thread({ serve() }, "loopback-gamestream-host").apply { isDaemon = true }.start()
    }

    private fun serve() {
        while (!server.isClosed) {
            val raw = try { server.accept() } catch (_: IOException) { return }
            // TLS over the accepted socket, with the peer's host named: Robolectric's Conscrypt would otherwise
            // look it up by reflection this JDK refuses.
            val socket = (tls.socketFactory.createSocket(raw, "127.0.0.1", raw.port, true) as SSLSocket).apply { useClientMode = false }
            socket.use {
                runCatching {
                    val reader = BufferedReader(InputStreamReader(it.getInputStream(), Charsets.ISO_8859_1))
                    val line = reader.readLine() ?: return@runCatching
                    while (reader.readLine()?.isNotEmpty() == true) Unit
                    val url = ("http://host" + line.split(" ")[1]).toHttpUrl()
                    val asked = Asked(url.encodedPath.trimStart('/'), url.queryParameterNames.associateWith { name -> url.queryParameter(name).orEmpty() })
                    requests += asked
                    val body = (answer(asked) ?: return@runCatching).toByteArray()
                    it.getOutputStream().apply {
                        write(("HTTP/1.1 200 OK\r\nContent-Type: application/xml\r\nContent-Length: ${body.size}\r\n" +
                            "Connection: close\r\n\r\n").toByteArray())
                        write(body)
                        flush()
                    }
                }.onFailure { failure -> System.err.println("loopback host: $failure"); failure.printStackTrace() }
            }
        }
    }

    /** The paths asked, in order. */
    fun paths(): List<String> = requests.map { it.path }

    /** The /cancel requests that reached the host. */
    fun cancels(): List<Asked> = requests.filter { it.path == "cancel" }

    /** A connection to this host for [config], with [listener]: the same constructor Game uses. */
    fun connection(config: StreamConfiguration, listener: NvConnectionListener = Mockito.mock(NvConnectionListener::class.java)): NvConnection {
        val crypto = Mockito.mock(LimelightCryptoProvider::class.java)
        val connection = NvConnection(ApplicationProvider.getApplicationContext(), ComputerDetails.AddressTuple("127.0.0.1", 47989),
            port, "synthetic-client", config, crypto, certificate)
        NvConnection::class.java.getDeclaredField("context").run { isAccessible = true; get(connection) as ConnectionContext }
            .connListener = listener
        return connection
    }

    override fun close() {
        server.close()
        NvHTTP.launchUrlQueryParameters = nativeParameters
    }

    companion object {
        /** A launch of [app] as Game builds one, for a local stream with the stereo layout Nova sends. */
        fun launchOf(app: NvApp): StreamConfiguration.Builder = StreamConfiguration.Builder().setApp(app)
            .setRemoteConfiguration(StreamConfiguration.STREAM_CFG_LOCAL)
            .setAudioConfiguration(MoonBridge.AudioConfiguration(2, 0x3))

        /** startApp(), the connection's own launch, run once on this thread. */
        fun startApp(connection: NvConnection): Boolean =
            NvConnection::class.java.getDeclaredMethod("startApp").run { isAccessible = true; invoke(connection) as Boolean }

        /**
         * serverinfo as a paired host serves it: idle, or busy with [game], and on a Polaris host the running
         * game's [uuid], its [token] (served to its owner only) and whether this device [owned] it.
         */
        fun serverInfo(httpsPort: Int, game: Int = 0, uuid: String? = null, token: String? = null, owned: Boolean? = null): String =
            """<?xml version="1.0" encoding="utf-8"?>
            |<root status_code="200">
            |<hostname>Host</hostname>
            |<appversion>7.1.431.-1</appversion>
            |<GfeVersion>3.23.0.74</GfeVersion>
            |<uniqueid>0123456789ABCDEF</uniqueid>
            |<HttpsPort>$httpsPort</HttpsPort>
            |<ExternalPort>47989</ExternalPort>
            |<mac>00:00:00:00:00:00</mac>
            |<LocalIP>127.0.0.1</LocalIP>
            |<ServerCodecModeSupport>259</ServerCodecModeSupport>
            |<PairStatus>1</PairStatus>
            |<currentgame>$game</currentgame>
            |${uuid?.let { "<currentgameuuid>$it</currentgameuuid>" }.orEmpty()}
            |${token?.let { "<currentgamesessiontoken>$it</currentgamesessiontoken>" }.orEmpty()}
            |${owned?.let { "<currentgameowned>${if (it) 1 else 0}</currentgameowned>" }.orEmpty()}
            |<state>${if (game != 0) "SUNSHINE_SERVER_BUSY" else "SUNSHINE_SERVER_FREE"}</state>
            |</root>""".trimMargin()

    }
}
