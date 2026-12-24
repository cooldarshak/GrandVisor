package app.grandvisor.cast.local

import app.grandvisor.cast.BakedAacAdts
import app.grandvisor.cast.BakedCastHlsSession
import app.grandvisor.cast.BakedCastTransportStream
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket

/** Real loopback TLS handshake with ephemeral software test identities.
 * Android production generates non-exportable installation keys instead. */
class PitwallTlsTest {
    private fun identity(dir: File, name: String): PitwallTls.Identity {
        val file = File(dir, "$name.p12")
        val password = "test-only-password"
        val keytool = File(System.getProperty("java.home"), "bin/keytool")
        val process = ProcessBuilder(keytool.absolutePath, "-genkeypair", "-alias", name,
            "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=$name",
            "-validity", "2", "-storetype", "PKCS12", "-keystore", file.absolutePath,
            "-storepass", password, "-keypass", password, "-noprompt")
            .redirectErrorStream(true).start()
        assertTrue(process.waitFor(30, TimeUnit.SECONDS))
        assertEquals(process.inputStream.bufferedReader().readText(), 0, process.exitValue())
        val store = KeyStore.getInstance("PKCS12")
        file.inputStream().use { store.load(it, password.toCharArray()) }
        return PitwallTls.Identity(store.getKey(name, password.toCharArray()) as PrivateKey,
            store.getCertificate(name) as X509Certificate)
    }

    @Test fun rememberedTrustBindsBothInstallationCertificatesAndRole() {
        val phone=byteArrayOf(1,2,3)
        val tv=byteArrayOf(4,5,6)
        val key=PitwallRememberedPeers.key(phone,tv)
        assertEquals(key,PitwallRememberedPeers.key(phone.copyOf(),tv.copyOf()))
        assertNotEquals(key,PitwallRememberedPeers.key(tv,phone))
        assertNotEquals(key,PitwallRememberedPeers.key(phone,byteArrayOf(4,5,7)))
        assertNotEquals(key,PitwallRememberedPeers.key(byteArrayOf(1,2,4),tv))
        assertEquals(64,key.length)
        val keys=(0..40).map { PitwallRememberedPeers.key(phone,byteArrayOf(it.toByte())) }
        val bounded=keys.fold(emptySet<String>()) { old,next -> PitwallRememberedPeers.add(old,next) }
        assertEquals(32,bounded.size)
        assertTrue(keys.last() in bounded)
    }

    @Test fun handshakeDiagnosticsContainTypesNotSecretExceptionText() {
        val failure = javax.net.ssl.SSLHandshakeException("private peer details").apply {
            initCause(java.security.cert.CertificateException("secret certificate"))
        }
        assertEquals("SSLHandshakeException>CertificateException", PitwallTls.failureClasses(failure))
    }

    @Test fun bakedHandoffKeepsTheSameSegmentsAcrossTwoPairedRelays() {
        val dir = Files.createTempDirectory("grandvisor-baked-handoff").toFile()
        try {
            val phone = identity(dir, "phone")
            val firstTv = identity(dir, "first-tv")
            val nextTv = identity(dir, "next-tv")
            val loopback = InetAddress.getByName("127.0.0.1")
            val firstSender = PitwallTls.Session(phone, firstTv.certificate, "test")
            val nextSender = PitwallTls.Session(phone, nextTv.certificate, "test")
            val firstReceiver = PitwallTls.Session(firstTv, phone.certificate, "test")
            val nextReceiver = PitwallTls.Session(nextTv, phone.certificate, "test")
            fun read(url: String, receiver: PitwallTls.Session): ByteArray {
                val uri = java.net.URI(url)
                return receiver.socketFactory.createSocket(loopback, uri.port).use { socket ->
                    socket.soTimeout = 5_000
                    socket.getOutputStream().apply {
                        write("GET ${uri.path} HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray())
                        flush()
                    }
                    val response = socket.getInputStream().readBytes()
                    val headers = response.toString(Charsets.ISO_8859_1)
                    assertTrue(headers.startsWith("HTTP/1.1 200 "))
                    response.copyOfRange(headers.indexOf("\r\n\r\n") + 4, response.size)
                }
            }
            BakedCastHlsSession(loopback.hostAddress, loopback, firstSender).use { producer ->
                fun append(sequence: Long) {
                    val timeUs = 2_000_000L * sequence
                    producer.append(listOf(
                        BakedCastTransportStream.Sample(timeUs, byteArrayOf(0, 0, 0, 1, 0x65), true, true),
                        BakedCastTransportStream.Sample(timeUs, BakedAacAdts.wrap(byteArrayOf(1), 48_000, 2), false),
                    ), 2_000_000L)
                }
                append(0)
                val oldUrl = producer.url
                val candidate = producer.stageReceiver(loopback.hostAddress, loopback, nextSender)
                assertNotEquals(oldUrl, candidate.url)
                assertEquals(oldUrl, producer.url)
                append(1)
                val firstPlaylist = read(oldUrl, firstReceiver)
                assertArrayEquals(firstPlaylist, read(candidate.url, nextReceiver))
                assertArrayEquals(read(oldUrl.substringBeforeLast('/') + "/view-1.ts", firstReceiver),
                    read(candidate.url.substringBeforeLast('/') + "/view-1.ts", nextReceiver))
                val retired = requireNotNull(producer.adoptReceiver(candidate))
                retired.close()
                assertEquals(candidate.url, producer.url)
                append(2)
                assertTrue(read(producer.url, nextReceiver).decodeToString().contains("view-2.ts"))
                assertEquals(4_000L, producer.sequenceStartMs(2L))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun bothControlPeersSeeSameCodeAndOnlyPairedClientReadsMedia() {
        val dir = Files.createTempDirectory("pitwall-tls-test").toFile()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val phone = identity(dir, "phone")
            val tv = identity(dir, "tv")
            val stranger = identity(dir, "stranger")
            assertThrows(java.security.cert.CertificateException::class.java) {
                PitwallTls.PeerTrust(tv.certificate).checkServerTrusted(arrayOf(stranger.certificate), "EC")
            }
            PitwallTls.PeerTrust(tv.certificate).checkServerTrusted(arrayOf(tv.certificate), "EC")
            val loopback = InetAddress.getLoopbackAddress()
            val pair = PitwallTls.controlServer(tv, 0).use { server ->
                val accepted = executor.submit<PitwallTls.Provisional> {
                    PitwallTls.accept(tv, server.accept())
                }
                val sender = PitwallTls.connect(phone, loopback, server.localPort)
                val receiver = accepted.get(12, TimeUnit.SECONDS)
                assertEquals(sender.session.code, receiver.session.code)
                sender.socket.close(); receiver.socket.close()
                sender.session to receiver.session
            }
            pair.first.mediaServer(loopback).use { server ->
                val read = executor.submit<Int> {
                    server.accept().use { socket ->
                        socket.soTimeout = 8_000
                        (socket as SSLSocket).startHandshake()
                        socket.getInputStream().read()
                    }
                }
                pair.second.socketFactory.createSocket(loopback, server.localPort).use { socket ->
                    socket.soTimeout = 8_000
                    (socket as SSLSocket).startHandshake()
                    socket.getOutputStream().write(73); socket.getOutputStream().flush()
                    assertEquals(73, read.get(10, TimeUnit.SECONDS))
                }
                val reject = executor.submit<Boolean> {
                    server.accept().use { socket ->
                        socket.soTimeout = 8_000
                        runCatching { (socket as SSLSocket).startHandshake() }.isFailure
                    }
                }
                val wrong = PitwallTls.Session(stranger, phone.certificate, "test")
                runCatching {
                    wrong.socketFactory.createSocket(loopback, server.localPort).use { socket ->
                        socket.soTimeout = 8_000
                        (socket as SSLSocket).startHandshake()
                        socket.getOutputStream().write(1); socket.getOutputStream().flush()
                        socket.getInputStream().read()
                    }
                }
                assertTrue(reject.get(10, TimeUnit.SECONDS))
            }
        } finally {
            executor.shutdownNow()
            dir.deleteRecursively()
        }
    }
}
