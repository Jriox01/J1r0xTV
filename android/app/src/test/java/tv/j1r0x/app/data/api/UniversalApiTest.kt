package tv.j1r0x.app.data.api

import org.junit.Assert.*
import org.junit.Test

class UniversalApiTest {
    private val source = SourceConfiguration(name = "TV",base = "https://example.org/v1")
    private val info = """{"api":"j1rox/1","features":["catalog","search","details","playback"]}"""

    @Test fun rejectsUnsafeUrls() {
        for (url in listOf("http://server","file:///x","https://u:p@example.org","https://example.org/?key=a","https://example.org/#a"))
            assertThrows(IllegalArgumentException::class.java) { source.copy(base=url).request("info") }
    }

    @Test fun preservesPrefixAndEncodesSearch() {
        val url = source.request("search",mapOf("q" to "a&b")).url
        assertEquals("/v1/search",url.encodedPath)
        assertEquals("a&b",url.queryParameter("q"))
    }

    @Test fun isolatesCredentials() {
        val bearer = source.copy(auth=Auth.BEARER,secret="private")
        assertEquals("Bearer private",bearer.request("info").header("Authorization"))
        assertFalse(bearer.toString().contains("private"))
        val key = bearer.copy(auth=Auth.KEY).request("info")
        assertEquals("private",key.header("X-API-Key"))
        assertNull(key.header("Authorization"))
        assertNull(source.request("info").header("Authorization"))
        assertEquals("Basic dTpw",source.copy(auth=Auth.BASIC,login="u",secret="p").request("info").header("Authorization"))
    }

    @Test fun rejectsDeniedAndRedirectedResponses() {
        for (code in listOf(301,302,401,403,500))
            assertThrows(IllegalStateException::class.java) { UniversalApi.decode(code,info) }
    }

    @Test fun requiresContract() {
        UniversalApi.capabilities(UniversalApi.decode(200,info))
        for (body in listOf("{}",info.replace("/1","/2"),info.replace("search","other"),"invalid","[]"))
            assertThrows(IllegalStateException::class.java) { UniversalApi.capabilities(UniversalApi.decode(200,body)) }
    }

    @Test fun validatesPageSizeAndShape() {
        fun page(body: String) = UniversalApi.parsePage(source,"movie",null,UniversalApi.decode(200,body))
        assertTrue(page("""{"items":[]}""").isEmpty())
        val row = """{"id":"1","title":"Test","media_type":"movie"}"""
        fun rows(n: Int) = """{"items":[${List(n) { row }.joinToString()}]}"""
        assertEquals(100,page(rows(100)).size)
        assertThrows(IllegalArgumentException::class.java) { page(rows(101)) }
        assertThrows(IllegalStateException::class.java) { page("{}") }
        assertThrows(IllegalArgumentException::class.java) { page(rows(1).replace("movie","tv")) }
    }

    @Test fun identitiesAreScoped() {
        val item = UniversalApi.decode(200,"""{"id":"12","title":"Example","media_type":"tv"}""")
        assertNotEquals(UniversalApi.item(source,item).id,UniversalApi.item(SourceConfiguration(),item).id)
        assertEquals("tv",UniversalApi.item(source,item).type)
    }
}
