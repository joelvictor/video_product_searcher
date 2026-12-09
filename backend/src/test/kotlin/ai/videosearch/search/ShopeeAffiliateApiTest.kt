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

class ShopeeAffiliateApiTest {
    private val mapper = ObjectMapper()

    private fun client(url: String, id: String = "app-1", secret: String = "segredo") = ShopeeAffiliateApi().apply {
        mapper = this@ShopeeAffiliateApiTest.mapper
        settings = object : RuntimeSettings() {
            override fun get(s: Setting) = when (s) {
                Setting.SHOPEE_APP_ID -> id
                Setting.SHOPEE_APP_SECRET -> secret
                else -> ""
            }
        }
        apiUrl = url
    }

    /** Servidor GraphQL falso: guarda (Authorization, corpo) de cada pedido e responde [response]. */
    private fun <T> withServer(response: String, block: (url: String, seen: List<Pair<String?, String>>) -> T): T {
        val seen = mutableListOf<Pair<String?, String>>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            seen += ex.requestHeaders.getFirst("Authorization") to ex.requestBody.readAllBytes().decodeToString()
            val out = response.toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, out.size.toLong())
            ex.responseBody.use { it.write(out) }
        }
        server.start()
        try {
            return block("http://127.0.0.1:${server.address.port}/graphql", seen)
        } finally {
            server.stop(0)
        }
    }

    private val oneOffer = """{"data":{"productOfferV2":{"nodes":[{"itemId":22293926194,"shopId":1512936581,
        "productName":"Tela Protetora Anti Respingo","priceMin":"29.9","imageUrl":"https://cf.shopee.com.br/file/abc",
        "productLink":"https://shopee.com.br/product/1512936581/22293926194","offerLink":"https://s.shopee.com.br/x"}]}}}"""

    @Test
    fun `busca assina o pedido e traz o anuncio com preco e foto`() = withServer(oneOffer) { url, seen ->
        val hits = client(url).search("tela \"anti\" respingo", 5)
        assertEquals(
            listOf(SearchHit("Tela Protetora Anti Respingo", "https://shopee.com.br/product/1512936581/22293926194", "https://cf.shopee.com.br/file/abc", "R$ 29,90")),
            hits,
        )
        val (auth, body) = seen.single()
        val m = Regex("""^SHA256 Credential=app-1, Timestamp=(\d+), Signature=([0-9a-f]{64})$""").find(auth.orEmpty())
        assertTrue(m != null, auth)
        assertEquals(ShopeeAffiliateApi.signature("app-1", m!!.groupValues[1], body, "segredo"), m.groupValues[2])
        val query = mapper.readTree(body)["query"].asText()
        assertTrue(query.contains("""keyword: "tela \"anti\" respingo""""), query)
        assertTrue(query.contains("limit: 5"), query)
    }

    @Test
    fun `assinatura e o SHA256 de app id, timestamp, corpo e segredo`() {
        assertEquals(
            "02daf43e096ad42f05b6c0794209b83f5fb268c5fbf2a84c224f0a34dcd418e5",
            ShopeeAffiliateApi.signature("app-1", "1700000000", """{"query":"{}"}""", "segredo"),
        )
    }

    @Test
    fun `consulta o anuncio pela loja e pelo item da URL`() = withServer(oneOffer) { url, seen ->
        val hit = client(url).lookup("https://shopee.com.br/Tela-Protetora-i.1512936581.22293926194?sp_atk=x")
        assertEquals("R$ 29,90", hit?.price)
        val query = mapper.readTree(seen.single().second)["query"].asText()
        assertTrue(query.contains("shopId: 1512936581") && query.contains("itemId: 22293926194"), query)
    }

    @Test
    fun `anuncio encerrado ou fora do programa de afiliados volta vazio`() =
        withServer("""{"data":{"productOfferV2":{"nodes":[]}}}""") { url, _ ->
            assertNull(client(url).lookup("https://shopee.com.br/product/1/2"))
        }

    @Test
    fun `erro da API aparece com o motivo dela`() =
        withServer("""{"errors":[{"message":"error","extensions":{"code":10020,"message":"Invalid Signature"}}]}""") { url, _ ->
            val e = assertThrows<IllegalStateException> { client(url).search("garrafa", 2) }
            assertTrue(e.message!!.contains("Invalid Signature"), e.message)
        }

    @Test
    fun `so cuida da Shopee e so com as duas chaves`() {
        val shopee = AffiliatePlatform().apply { slug = "shopee-br" }
        val amazon = AffiliatePlatform().apply { slug = "amazon-br" }
        assertTrue(client("http://x").handles(shopee))
        assertFalse(client("http://x").handles(amazon))
        assertFalse(client("http://x", secret = "").handles(shopee))
        assertFalse(client("http://x", id = "").handles(shopee))
    }

    @Test
    fun `preco em reais e ids da URL`() {
        assertEquals("R$ 1.299,00", ShopeeAffiliateApi.formatPrice("1299"))
        assertEquals("R$ 29,90", ShopeeAffiliateApi.formatPrice("29.9"))
        assertNull(ShopeeAffiliateApi.formatPrice(""))
        assertNull(ShopeeAffiliateApi.formatPrice("abc"))
        assertEquals(1512936581L to 22293926194L, ShopeeAffiliateApi.idsOf("https://shopee.com.br/x-i.1512936581.22293926194"))
        assertEquals(10L to 20L, ShopeeAffiliateApi.idsOf("https://shopee.com.br/product/10/20?x=1"))
        assertNull(ShopeeAffiliateApi.idsOf("https://shopee.com.br/search?keyword=x"))
    }
}
