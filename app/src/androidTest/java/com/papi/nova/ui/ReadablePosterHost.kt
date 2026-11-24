package com.papi.nova.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.res.AssetManager
import com.papi.nova.binding.crypto.AndroidCryptoProvider
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.net.InetAddress
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.Executors
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import kotlin.concurrent.thread

/** A paired, loopback-only host. The normal Library reads real TLS responses and PNGs. */
internal class ReadablePosterHost(context: Context, assets: AssetManager) : Closeable {
    private val certDir = File(context.cacheDir, "poster-host-" + java.util.UUID.randomUUID()).apply { check(mkdir()) }
    private val identity = AndroidCryptoProvider(object : ContextWrapper(context) {
        override fun getFilesDir(): File = certDir
    })
    val cert = identity.clientCertificate
    private val peer = AndroidCryptoProvider(context).clientCertificate
    private val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null)
        setKeyEntry("host", identity.clientPrivateKey, charArrayOf(), arrayOf(cert))
    }
    private val trust = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null)
        setCertificateEntry("paired-client", peer)
    }
    private val tls = SSLContext.getInstance("TLS").apply {
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, charArrayOf()) }
        val peers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trust) }
        init(keys.keyManagers, peers.trustManagers, null)
    }
    private val server = (tls.serverSocketFactory.createServerSocket(0, 16, InetAddress.getByName("127.0.0.1")) as SSLServerSocket)
        .apply { needClientAuth = true }
    val port = server.localPort
    private val files = listOf("games.json", "stock.png", "manual.png", "textless.png").associateWith { name ->
        assets.open("readable-posters/$name").use { it.readBytes() }
    }
    val original = JSONObject(files.getValue("games.json").decodeToString()).getJSONArray("games")
    val ids = (0 until original.length()).map { original.getJSONObject(it).getString("id") }
    val names = (0 until original.length()).map { original.getJSONObject(it).getString("name") }
    @Volatile var savedRevision = 0
    private val records = Collections.synchronizedList(mutableListOf<String>())
    fun trace(): List<String> = synchronized(records) { records.toList() }
    private val pool = Executors.newFixedThreadPool(4)
    private val accepting = thread(isDaemon = true, name = "poster-fixture") {
        while (!server.isClosed) {
            val socket = try { server.accept() as SSLSocket } catch (_: java.net.SocketException) { break }
            pool.execute { socket.use { runCatching { serve(it) }.onFailure { e -> records.add("TLS ${e.javaClass.simpleName} ${e.message}") } } }
        }
    }

    private fun games(): ByteArray {
        val page = JSONObject(files.getValue("games.json").decodeToString())
        if (savedRevision > 0) {
            val game = page.getJSONArray("games").getJSONObject(0)
            val asset = JSONObject().put("cached", true)
                .put("url", "/polaris/v1/games/${ids[0]}/artwork/poster?revision=saved-$savedRevision")
            game.put("poster_available", true).put("artwork", JSONObject().put("version", 1)
                .put("revision", "saved-$savedRevision").put("assets", JSONObject().put("poster", asset)))
        }
        return page.toString().encodeToByteArray()
    }

    private fun serve(socket: SSLSocket) {
        socket.soTimeout = 5000
        socket.startHandshake()
        check(socket.session.peerCertificates.first() == peer)
        val reader = socket.inputStream.bufferedReader(Charsets.US_ASCII)
        val line = reader.readLine()?.split(' ') ?: return
        while (!reader.readLine().isNullOrEmpty()) Unit
        val path = line[1]
        val route = path.substringBefore('?')
        val index = ids.indexOfFirst { route.startsWith("/polaris/v1/games/$it/") }
        var mime = "image/png"
        val bytes = when {
            route == "/polaris/v1/games" -> { mime = "application/json"; games() }
            route.endsWith("/cover") && index in 0..1 -> files.getValue("stock.png")
            route.endsWith("/cover") && index == 2 -> files.getValue("stock.png").copyOf(25)
            route.endsWith("/cover") && index == 4 -> files.getValue("textless.png")
            route.endsWith("/artwork/poster") && index == 5 -> files.getValue("manual.png")
            route.endsWith("/artwork/poster") && index == 0 && savedRevision > 0 ->
                files.getValue(if (path.endsWith("saved-1")) "manual.png" else "textless.png")
            else -> null
        }
        val status = if (bytes == null) 404 else 200
        val body = bytes ?: byteArrayOf()
        val digest = MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) }
        records.add("${line[0]} $path $status ${body.size} $digest")
        val header = "HTTP/1.1 $status ${if (bytes == null) "Not Found" else "OK"}\r\nContent-Type: $mime\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        socket.outputStream.write(header.toByteArray(Charsets.US_ASCII))
        socket.outputStream.write(body)
        socket.outputStream.flush()
    }

    override fun close() {
        server.close()
        accepting.join(5000)
        pool.shutdownNow()
        certDir.deleteRecursively()
    }
}
