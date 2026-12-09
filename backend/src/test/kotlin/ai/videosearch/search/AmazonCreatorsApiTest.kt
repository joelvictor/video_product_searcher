package ai.videosearch.search

import ai.videosearch.affiliate.AffiliatePlatform
import ai.videosearch.settings.RuntimeSettings
import ai.videosearch.settings.Setting
import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.InetSocketAddress

class AmazonCreatorsApiTest {
    private val mapper = ObjectMapper()

    private class Call(val path: String, val headers: Map<String, String?>, val body: String)

    private fun client(base: String, id: String = "id-1", secret: String = "segredo", tag: String? = "conta-20") = AmazonCreatorsApi().apply {
        mapper = this@AmazonCreatorsApiTest.mapper
        settings = object : RuntimeSettings() {
            override fun get(s: Setting) = when (s) {
                Setting.AMAZON_CREATORS_ID -> id
                Setting.AMAZON_CREATORS_SECRET -> secret
                else -> ""
            }
        }
        tokenUrl = "$base/auth/o2/token"
        apiUrl = base
        partnerTag = { tag }
    }

    /** Servidor falso do token e da API: [api] devolve (status, corpo) por caminho; guarda cada chamada. */
    private fun <T> withServer(api: (String) -> Pair<Int, String>, block: (base: String, calls: List<Call>) -> T): T {
        val calls = java.util.concurrent.CopyOnWriteArrayList<Call>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            val body = ex.requestBody.readAllBytes().decodeToString()
            calls += Call(path, mapOf("Authorization" to ex.requestHeaders.getFirst("Authorization"), "x-marketplace" to ex.requestHeaders.getFirst("x-marketplace")), body)
            val (status, json) = if (path == "/auth/o2/token") 200 to """{"access_token":"Atc|tok","token_type":"bearer","expires_in":3600}""" else api(path)
            val out = json.toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(status, out.size.toLong())
            ex.responseBody.use { it.write(out) }
        }
        server.start()
        try {
            return block("http://127.0.0.1:${server.address.port}", calls)
        } finally {
            server.stop(0)
        }
    }

    private fun item(asin: String, availability: String?, buyBox: Boolean = true, amount: Double = 59.49) = """
        {"asin":"$asin","detailPageURL":"https://www.amazon.com.br/dp/$asin?tag=conta-20&linkCode=ogi",
         "images":{"primary":{"medium":{"url":"https://m.media-amazon.com/images/$asin.jpg"}}},
         "itemInfo":{"title":{"displayValue":"Produto $asin"}},
         "offersV2":{"listings":[${if (availability == null) "" else """{"availability":{"type":"$availability"},"isBuyBoxWinner":$buyBox,
            "price":{"money":{"amount":$amount,"currency":"BRL","displayAmount":"R$ $amount"}}}"""}]}}"""

    @Test
    fun `busca pega o token, chama a API com o marketplace do Brasil e so devolve o que esta a venda`() = withServer(
        { 200 to """{"searchResult":{"items":[${item("B0AAAAAAA1", "IN_STOCK")},${item("B0AAAAAAA2", "OUT_OF_STOCK")},${item("B0AAAAAAA3", null)},${item("B0AAAAAAA4", "IN_STOCK_SCARCE", amount = 1299.0)}]}}""" },
    ) { base, calls ->
        val hits = client(base).search("garrafa térmica", 10)

        assertEquals(listOf("https://www.amazon.com.br/dp/B0AAAAAAA1", "https://www.amazon.com.br/dp/B0AAAAAAA4"), hits.map { it.url })
        assertEquals("Produto B0AAAAAAA1", hits[0].title)
        assertEquals("https://m.media-amazon.com/images/B0AAAAAAA1.jpg", hits[0].imageUrl)
        assertEquals(listOf("R$ 59,49", "R$ 1.299,00"), hits.map { it.price })

        val (token, search) = calls
        assertEquals("/auth/o2/token", token.path)
        assertEquals("client_credentials", mapper.readTree(token.body)["grant_type"].asText())
        assertEquals("id-1", mapper.readTree(token.body)["client_id"].asText())
        assertEquals("creatorsapi::default", mapper.readTree(token.body)["scope"].asText())
        assertEquals("/catalog/v1/searchItems", search.path)
        assertEquals("Bearer Atc|tok", search.headers["Authorization"])
        assertEquals("www.amazon.com.br", search.headers["x-marketplace"])
        val body = mapper.readTree(search.body)
        assertEquals("conta-20", body["partnerTag"].asText())
        assertEquals("garrafa térmica", body["keywords"].asText())
        assertEquals("www.amazon.com.br", body["marketplace"].asText())
        assertEquals("pt_BR", body["languagesOfPreference"][0].asText())
        assertEquals(10, body["itemCount"].asInt())
        assertTrue(body["resources"].map { it.asText() }.contains("offersV2.listings.availability"))
    }

    @Test
    fun `o token e reaproveitado entre chamadas`() = withServer({ 200 to """{"searchResult":{"items":[]}}""" }) { base, calls ->
        val api = client(base)
        api.search("a", 5)
        api.search("b", 5)
        assertEquals(1, calls.count { it.path == "/auth/o2/token" })
        assertEquals(2, calls.count { it.path == "/catalog/v1/searchItems" })
    }

    @Test
    fun `sem oferta ativa o anuncio nao conta como a venda, mesmo aparecendo na busca`() {
        val json = mapper.readTree("""{"items":[${item("B0AAAAAAA1", "IN_STOCK", buyBox = false)},${item("B0AAAAAAA2", "UNAVAILABLE")},${item("B0AAAAAAA3", "PREORDER")}]}""")
        assertEquals(emptyList<String>(), AmazonCreatorsApi.parseItems(json).map { it.url })
    }

    @Test
    fun `aceita os nomes de chave que a documentacao da Amazon usa`() {
        val one = """[${item("B0AAAAAAA1", "IN_STOCK")}]"""
        for (key in listOf("searchResult", "itemResults", "itemsResult")) {
            val hits = AmazonCreatorsApi.parseItems(mapper.readTree("""{"$key":{"items":$one}}"""))
            assertEquals(1, hits.size, key)
        }
    }

    @Test
    fun `consulta o anuncio pelo ASIN da URL e descarta o indisponivel`() {
        withServer({ 200 to """{"itemResults":{"items":[${item("B0AAAAAAA1", "OUT_OF_STOCK")}]}}""" }) { base, calls ->
            assertNull(client(base).lookup("https://www.amazon.com.br/Garrafa-Termica/dp/B0AAAAAAA1/ref=sr_1_1?crid=x"))
            val body = mapper.readTree(calls.last().body)
            assertEquals("B0AAAAAAA1", body["itemIds"][0].asText())
            assertEquals("/catalog/v1/getItems", calls.last().path)
        }
        withServer({ 200 to """{"itemResults":{"items":[${item("B0AAAAAAA1", "IN_STOCK")}]}}""" }) { base, _ ->
            assertEquals("R$ 59,49", client(base).lookup("https://www.amazon.com.br/dp/B0AAAAAAA1")?.price)
        }
    }

    @Test
    fun `busca sem resultado e 404 na API e volta vazia, nao como falha`() =
        withServer({ 404 to """{"type":"ResourceNotFoundException","message":"No results found for your search request"}""" }) { base, _ ->
            assertEquals(emptyList<SearchHit>(), client(base).search("xyzzy", 10))
            assertNull(client(base).lookup("https://www.amazon.com.br/dp/B0AAAAAAA1"))
        }

    @Test
    fun `erro da API aparece com o motivo dela`() =
        withServer({ 403 to """{"type":"AccessDeniedException","reason":"AssociateNotEligible","message":"Not eligible"}""" }) { base, _ ->
            val e = assertThrows<IllegalStateException> { client(base).search("garrafa", 5) }
            assertTrue(e.message!!.contains("403") && e.message!!.contains("AssociateNotEligible"), e.message)
        }

    @Test
    fun `so cuida da Amazon e so com credencial e tag`() {
        val amazon = AffiliatePlatform().apply { slug = "amazon-br" }
        val shopee = AffiliatePlatform().apply { slug = "shopee-br" }
        assertTrue(client("http://x").handles(amazon))
        assertFalse(client("http://x").handles(shopee))
        assertFalse(client("http://x", secret = "").handles(amazon))
        assertFalse(client("http://x", id = "").handles(amazon))
        assertFalse(client("http://x", tag = null).handles(amazon))
        assertFalse(client("http://x", tag = " ").handles(amazon))
    }

    @Test
    fun `ASIN vem de qualquer formato de URL de produto`() {
        assertEquals("B0D77V3GT9", AmazonCreatorsApi.asinOf("https://www.amazon.com.br/Rioquimica-Vaselina/dp/B0D77V3GT9?th=1"))
        assertEquals("B0D77V3GT9", AmazonCreatorsApi.asinOf("https://www.amazon.com.br/gp/product/B0D77V3GT9/ref=x"))
        assertNull(AmazonCreatorsApi.asinOf("https://www.amazon.com.br/s?k=vaselina"))
    }
}
