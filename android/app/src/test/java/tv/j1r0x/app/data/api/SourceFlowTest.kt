package tv.j1r0x.app.data.api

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
    private val key = KeyGenerator.getInstance("AES").generateKey()
    private fun encrypt(rows: List<SourceConfiguration>) = SourceCodec.encode(rows,
        Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE,key) })
    private fun decrypt(data: ByteArray) = SourceCodec.decode(data,
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE,key,GCMParameterSpec(128,data.copyOf(12)))
        })

    @Test fun encryptedRoundTripAndTamperDetection() {
        val a = SourceConfiguration(name="Test",base="https://example.org",auth=Auth.BEARER).copy(secret="fixture-value")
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
                    val role = path.pathSegments.first()
                    val expected = if (role == "v1") "valid" else role
                    if (auth != "Bearer $expected") return MockResponse().setResponseCode(if (auth == "Bearer expired") 403 else 401)
                    return MockResponse().setBody(when (path.encodedPath) {
                        "/images/info","/metadata/info","/playback/info" -> """{"api":"j1rox/1","features":["$role"]}"""
                        "/images/images" -> """{"items":[{"id":"42","poster":"https://example.org/a.png","backdrop":"https://example.org/b.png"}]}"""
                        "/metadata/metadata" -> """{"items":[{"id":"42","rating":"8.5","overview":"Demo"}]}"""
                        "/v1/info" -> """{"api":"j1rox/1","features":["catalog","search","details","playback"]}"""
                        "/v1/catalog" -> when {
                            path.queryParameter("page") == "2" -> """{"items":[]}"""
                            path.queryParameter("type") == "movie" -> """{"items":[$movie]}"""
                            else -> """{"items":[$tv]}"""
                        }
                        "/v1/search" -> if (path.queryParameter("q") == "А & Б") """{"items":[$movie,$tv]}""" else "{}"
                        "/v1/details/movie/42" -> movie
                        "/v1/details/tv/42" -> tv
                        "/playback/playback/movie/42" -> """{"translations":[{"id":"ru",$streams}]}"""
                        "/playback/playback/tv/42" -> """{"translations":[{"id":"ru","seasons":[{"season_number":1,"episodes":[{"episode_number":2,"data":{"id":"ep"}}]}]}]}"""
                        "/playback/streams/ep" -> """{$streams}"""
                        else -> return MockResponse().setResponseCode(404)
                    })
                }
            }
            val source = SourceConfiguration(name="Demo",base=base,auth=Auth.BEARER).copy(secret="valid")
            api.verify(source)
            val broken = source.copy(id="other",secret="expired")
            for (token in listOf("wrong","expired")) {
                val failure = runCatching { api.verify(broken.copy(secret=token)) }.exceptionOrNull()
                assertTrue(failure is AccessDenied && !failure.message.orEmpty().contains(token))
            }
            val denied = MediaRepository(SourceReader { listOf(broken) },api)
            assertTrue(runCatching { denied.catalog("movie") }.exceptionOrNull() is AccessDenied)
            val services = ApiRole.entries.drop(1).map { role ->
                source.copy(id=role.feature, role=role, catalogId=source.id, secret=role.feature,
                    base=server.url("/${role.feature}/").toString()).also { api.verify(it) }
            }
            val saved = encrypt(listOf(broken,source) + services)
            val empty = MediaRepository(SourceReader { emptyList() },api)
            val count = server.requestCount
            assertTrue(runCatching { empty.catalog("movie") }.isFailure)
            assertEquals(count,server.requestCount)
            val disabled = MediaRepository(SourceReader { listOf(source) + services.map { it.copy(enabled=false) } },api)
            val plain = disabled.catalog("movie").single()
            assertEquals("",plain.poster)
            assertTrue(runCatching { disabled.sources(plain) }.isFailure)
            val repo = MediaRepository(SourceReader { decrypt(saved) },api)
            assertTrue(repo.catalog("movie",2).isEmpty())
            val found = repo.search("А & Б")
            assertEquals(2,found.size)
            for (type in listOf("movie","tv")) {
                val item = repo.catalog(type).single()
                assertEquals("https://example.org/a.png",item.poster)
                assertEquals("https://example.org/b.png",item.backdrop)
                assertEquals("8.5",item.rating)
                assertEquals("Demo",repo.details(type,item.id).overview)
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
