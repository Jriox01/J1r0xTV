package tv.j1r0x.app.data.api

import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.mockwebserver.*
import okhttp3.tls.*
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import tv.j1r0x.app.data.provider.*
import tv.j1r0x.app.data.provider.atodo.AtodoProvider
import tv.j1r0x.app.data.repository.*
import javax.crypto.*
import javax.crypto.spec.GCMParameterSpec

class SourceFlowTest {
    private fun config(base: String) =
        """{"version":1,"name":"Demo","base":"$base","auth":"BEARER"}"""

    private fun qr(json: String): SourceConfiguration {
        val bits = QRCodeWriter().encode(json,BarcodeFormat.QR_CODE,512,512)
        return SourceImport.qr(512,512,IntArray(512*512) { if (bits[it%512,it/512]) -16777216 else -1 })
    }

    @Test fun importRejectsSecretsAndUnsupportedVersions() {
        val json = config("https://example.org/v1")
        for (bad in listOf(json.replace(":1,",":2,"),json.replace("v1","v1?token=x"),
            json.replace("example","user:pass@example"), json.dropLast(1) + ""","secret":"x"}""",
            json.replace("https","http"),json.replace("BEARER","UNKNOWN"))) {
            assertThrows(IllegalArgumentException::class.java) { SourceImport.parse(bad) }
        }
        assertThrows(IllegalArgumentException::class.java) { SourceImport.read(ByteArray(4097).inputStream(),false) }
        assertEquals("",SourceImport.read(json.byteInputStream(),false).secret)
        assertEquals(Auth.BEARER,qr(json).auth)
        assertThrows(IllegalArgumentException::class.java) { qr(json.dropLast(1) + ""","token":"x"}""") }
    }

    private val key = KeyGenerator.getInstance("AES").generateKey()
    private fun encrypt(rows: List<SourceConfiguration>) = SourceCodec.encode(rows,
        Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE,key) })
    private fun decrypt(data: ByteArray) = SourceCodec.decode(data,
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE,key,GCMParameterSpec(128,data.copyOf(12)))
        })

    @Test fun encryptedRoundTripAndTamperDetection() {
        val a = SourceImport.parse(config("https://example.org")).copy(secret="fixture-value")
        val rows = listOf(a.copy(enabled=false),a.copy(id="second",name="Edited"))
        val file = java.io.File.createTempFile("sources-", ".bin")
        val bytes = try {
            file.writeBytes(encrypt(rows))
            file.readBytes()
        } finally { file.delete() }
        assertFalse(bytes.decodeToString().contains(a.secret))
        assertEquals(rows,decrypt(bytes))
        assertEquals(rows.drop(1),decrypt(encrypt(rows.drop(1))))
        assertTrue(decrypt(encrypt(emptyList())).isEmpty())
        bytes[14] = bytes[14].inc()
        assertThrows(AEADBadTagException::class.java) { decrypt(bytes) }
    }

    @Test fun httpsCatalogSearchAndPlayback() = runBlocking {
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").addSubjectAlternativeName("127.0.0.1").build()
        val tls = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        val builder = OkHttpClient.Builder().sslSocketFactory(trust.sslSocketFactory(),trust.trustManager)
        val api = MediaApi(builder)
        val video = requireNotNull(javaClass.getResourceAsStream("/pattern.mp4")).use { it.readBytes() }
        MockWebServer().use { server ->
            server.useHttps(tls.sslSocketFactory(),false)
            server.start()
            val url = server.url("/pattern.mp4")
            val base = server.url("/v1/").toString()
            val movie = """{"id":"42","media_type":"movie","title":"Pattern"}"""
            val tv = movie.replace("movie","tv")
            val streams = """"streams":[{"url":"$url"}]"""
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl!!
                    val auth = request.getHeader("Authorization")
                    if (path.encodedPath == "/pattern.mp4") {
                        if (auth != null) return MockResponse().setResponseCode(403)
                        return MockResponse().setBody(Buffer().write(video))
                    }
                    if (auth != "Bearer valid") return MockResponse().setResponseCode(if (auth == "Bearer expired") 403 else 401)
                    return MockResponse().setBody(when (path.encodedPath) {
                        "/v1/info" -> """{"api":"j1rox/1","features":["catalog","search","details","playback"]}"""
                        "/v1/catalog" -> when {
                            path.queryParameter("page") == "2" -> """{"items":[]}"""
                            path.queryParameter("type") == "movie" -> """{"items":[$movie]}"""
                            else -> """{"items":[$tv]}"""
                        }
                        "/v1/search" -> if (path.queryParameter("q") == "А & Б") """{"items":[$movie,$tv]}""" else "{}"
                        "/v1/details/movie/42" -> movie
                        "/v1/details/tv/42" -> tv
                        "/v1/playback/movie/42" -> """{"translations":[{"id":"ru",$streams}]}"""
                        "/v1/playback/tv/42" -> """{"translations":[{"id":"ru","seasons":[{"season_number":1,"episodes":[{"episode_number":2,"data":{"id":"ep"}}]}]}]}"""
                        "/v1/streams/ep" -> """{$streams}"""
                        else -> return MockResponse().setResponseCode(404)
                    })
                }
            }
            val source = qr(config(base)).copy(secret="valid")
            api.verify(source)
            val broken = source.copy(id="other",secret="expired")
            for (token in listOf("wrong","expired")) {
                val failure = runCatching { api.verify(broken.copy(secret=token)) }.exceptionOrNull()
                assertTrue(failure is AccessDenied && !failure.message.orEmpty().contains(token))
            }
            val denied = MediaRepository(SourceReader { listOf(broken) },api)
            assertTrue(runCatching { denied.catalog("movie") }.exceptionOrNull() is AccessDenied)
            val saved = encrypt(listOf(broken,source))
            val repo = MediaRepository(SourceReader { decrypt(saved) },api)
            assertTrue(repo.catalog("movie",2).isEmpty())
            val found = repo.search("А & Б")
            assertEquals(2,found.size)
            for (type in listOf("movie","tv")) {
                val item = repo.catalog(type).single()
                assertEquals(item,found.single { it.type == type })
                val req = PlaybackRequest(providerMediaId=item.id,resumePositionMs=300)
                val result = AtodoProvider(repo).resolve(item.toMediaIdentity(),req)
                val selection = requireNotNull(result.toPlaybackSelection(item,req))
                assertEquals(url.toString(),selection.streamUrl)
                assertEquals(300L,selection.resumePositionMs)
                if (type == "tv") {
                    assertEquals("1",selection.season)
                    assertEquals("2",selection.episode)
                }
                assertTrue(selection.streamHeaders.isEmpty())
                builder.build().newCall(Request.Builder().url(selection.streamUrl).build()).execute().use {
                    val received = it.body!!.bytes()
                    assertArrayEquals(video,received)
                    java.io.File("build/received.mp4").writeBytes(received)
                }
            }
        }
    }
}
