package ai.videosearch.pipeline

import ai.videosearch.ai.DetectedProduct
import ai.videosearch.search.OfferResolver
import ai.videosearch.search.SearchHit
import ai.videosearch.search.VisualQuery
import ai.videosearch.support.FakeAnalyzer
import ai.videosearch.support.FakeCatalog
import ai.videosearch.support.FakeSearch
import ai.videosearch.support.ffmpegAvailable
import ai.videosearch.support.testVideo
import io.quarkus.test.junit.QuarkusTest
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.path.json.JsonPath
import jakarta.inject.Inject
import org.hamcrest.Matchers.equalTo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.URI
import java.util.UUID

@QuarkusTest
class SearchFlowTest {
    @Inject lateinit var pipeline: SearchPipeline
    @Inject lateinit var analyzer: FakeAnalyzer
    @Inject lateinit var search: FakeSearch
    @Inject lateinit var resolver: OfferResolver
    @Inject lateinit var catalog: FakeCatalog

    private val auth = "Bearer senha-de-teste"

    private fun api() = given().header("Authorization", auth)

    @BeforeEach
    fun stores() {
        analyzer.calls.clear()
        search.results.clear()
        search.visualCalls.clear()
        search.visualResults = emptyList()
        search.failure = null
        catalog.reset()
        val amazon = api().get("/api/stores").jsonPath().getList<Map<String, Any>>("").first { it["slug"] == "amazon-br" }["id"]
        api().contentType(ContentType.JSON).body(mapOf("values" to mapOf("amazon_tag" to "conta-20"), "enabled" to true, "priority" to 1))
            .put("/api/stores/$amazon/credential").then().statusCode(200).body("configured", equalTo(true))
    }

    private fun upload(mode: String): UUID {
        val video = testVideo(6)
        try {
            val id = api().multiPart("file", video.toFile(), "video/mp4").multiPart("mode", mode)
                .post("/api/searches").then().statusCode(201).extract().path<String>("id")
            return UUID.fromString(id)
        } finally {
            video.parent.toFile().deleteRecursively()
        }
    }

    private fun detail(id: UUID): JsonPath = api().get("/api/searches/$id").then().statusCode(200).extract().jsonPath()

    @Test
    fun `oferta e sempre pagina de produto, mesmo com busca e lista vindo primeiro nos resultados`() {
        // o buscador devolve páginas de busca/lista/categoria antes (e em maior número que o limite) da página do produto
        search.results["vaselina"] = SearchHit("Busca vaselina", "https://www.amazon.com.br/vaselina/s?k=vaselina")
        search.results["pura"] = SearchHit("Lista pura", "https://www.amazon.com.br/vaselina-pura/s?k=vaselina+pura")
        search.results["pomada"] = SearchHit("Categoria", "https://www.amazon.com.br/b/?ie=UTF8&node=16754366011")
        search.results["solida"] = SearchHit("Vaselina Sólida 90g", "https://www.amazon.com.br/Rioquimica-Vaselina-Solida-90g/dp/B0D77V3GT9")
        val r = resolver.resolve("vaselina pura pomada solida")
        assertEquals("https://www.amazon.com.br/Rioquimica-Vaselina-Solida-90g/dp/B0D77V3GT9", r.primary?.url)
        assertEquals("https://www.amazon.com.br/dp/B0D77V3GT9?tag=conta-20", r.link?.affiliateUrl)
    }

    /** Liga a Shopee só durante [block], para não mudar a loja escolhida nos outros testes. */
    private fun <T> withShopee(block: () -> T): T {
        val shopee = api().get("/api/stores").jsonPath().getList<Map<String, Any>>("").first { it["slug"] == "shopee-br" }["id"]
        fun credential(enabled: Boolean) = api().contentType(ContentType.JSON)
            .body(mapOf("values" to mapOf("affiliate_id" to "123"), "enabled" to enabled, "priority" to 2))
            .put("/api/stores/$shopee/credential").then().statusCode(200)
        credential(true)
        try {
            return block()
        } finally {
            credential(false)
        }
    }

    @Test
    fun `com a API de afiliados a Shopee e buscada nela e so traz anuncio ativo`() {
        catalog.enabled = true
        // o buscador da web ainda indexa um anúncio que a Shopee já encerrou: não deve ser usado
        search.results["respingo"] = SearchHit("Tela antiga", "https://shopee.com.br/Tela-antiga-i.1.2")
        catalog.searchResults += SearchHit("Tela Anti Respingo", "https://shopee.com.br/product/10/20", "https://img/tela.jpg", "R$ 29,90")
        val r = withShopee { resolver.resolve("tela anti respingo") }
        assertEquals("https://shopee.com.br/product/10/20", r.primary?.url)
        assertEquals("R$ 29,90", r.primary?.price)
        assertTrue(r.alternatives.none { "i.1.2" in it.url }, r.alternatives.toString())
        assertEquals(listOf("tela anti respingo"), catalog.searches)
    }

    @Test
    fun `com a Creators API a Amazon e buscada nela e produto esgotado nao vira oferta`() {
        catalog.enabled = true
        catalog.slugs = setOf("amazon-br")
        // o buscador da web ainda indexa um produto que a Amazon já não vende
        search.results["garrafa"] = SearchHit("Garrafa esgotada", "https://www.amazon.com.br/Garrafa-Esgotada/dp/B0ESGOTADO")
        catalog.searchResults += SearchHit("Garrafa Térmica 1L", "https://www.amazon.com.br/dp/B0DISPONIV", "https://img/g.jpg", "R$ 59,90")
        val r = resolver.resolve("garrafa térmica")
        assertEquals("https://www.amazon.com.br/dp/B0DISPONIV", r.primary?.url)
        assertEquals("https://www.amazon.com.br/dp/B0DISPONIV?tag=conta-20", r.link?.affiliateUrl)
        assertTrue(r.alternatives.none { "B0ESGOTADO" in it.url }, r.alternatives.toString())
    }

    @Test
    fun `anuncio da Shopee achado pela imagem e conferido e o encerrado e descartado`() {
        catalog.enabled = true
        search.visualResults = listOf(
            SearchHit("Encerrado", "https://shopee.com.br/Encerrado-i.1.111"),
            SearchHit("Ativo", "https://shopee.com.br/Ativo-i.1.222"),
        )
        catalog.live["https://shopee.com.br/Ativo-i.1.222"] = SearchHit("Ativo atualizado", "https://shopee.com.br/product/1/222", "https://img/a.jpg", "R$ 10,00")
        val r = withShopee { resolver.resolveVisual(VisualQuery("http://localhost/m/x", ByteArray(1)), "tela") }
        assertEquals("https://shopee.com.br/Ativo-i.1.222", r.primary?.url)
        assertEquals("R$ 10,00", r.primary?.price)
        assertEquals("https://img/a.jpg", r.primary?.imageUrl)
        assertTrue(r.alternatives.isEmpty(), r.alternatives.toString())
        assertNull(r.note)
    }

    private fun product(type: String, confidence: Double = 0.9) =
        DetectedProduct("Sérum Vitamina C", "Principia", "serum principia vitamina c", "PRIMARY_FOCUS", type, null, 0, emptyList(), confidence)

    @Test
    fun `todo item vai primeiro pela imagem, tenha marca legivel ou nao`() {
        search.visualResults = listOf(SearchHit("Sérum", "https://www.amazon.com.br/Serum/dp/B0SERUM001"))
        search.results["serum"] = SearchHit("Sérum por texto", "https://www.amazon.com.br/Outro/dp/B0TEXTO0001")
        for (type in listOf("EXACT_BRANDED_PRODUCT", "VISUAL_FASHION_ITEM")) {
            search.visualCalls.clear()
            val r = pipeline.resolveProduct(product(type), "crops/x.jpg", ByteArray(1))!!
            assertEquals(1, search.visualCalls.size, type)
            // o achado pela imagem vence o do texto, e não leva o aviso de "só pelo texto"
            assertEquals("https://www.amazon.com.br/Serum/dp/B0SERUM001", r.primary?.url, type)
            assertNull(r.note, type)
        }
    }

    @Test
    fun `se a imagem nao acha nada o texto e a segunda tentativa e avisa`() {
        search.results["serum"] = SearchHit("Sérum por texto", "https://www.amazon.com.br/Outro/dp/B0TEXTO0001")
        val r = pipeline.resolveProduct(product("EXACT_BRANDED_PRODUCT"), "crops/x.jpg", ByteArray(1))!!
        assertEquals(1, search.visualCalls.size)
        assertEquals("https://www.amazon.com.br/Outro/dp/B0TEXTO0001", r.primary?.url)
        assertEquals(OfferResolver.TEXT_ONLY_NOTE, r.note)
    }

    @Test
    fun `confianca baixa nao busca nem por imagem`() {
        val r = pipeline.resolveProduct(product("EXACT_BRANDED_PRODUCT", confidence = 0.3), "crops/x.jpg", ByteArray(1))!!
        assertNull(r.primary)
        assertTrue(search.visualCalls.isEmpty())
    }

    @Test
    fun `item visual sem busca por imagem cai no texto e avisa que a oferta e aproximada`() {
        search.results["bolsa"] = SearchHit("Bolsa de palha", "https://www.amazon.com.br/Bolsa/dp/B0BOLSA001")
        val r = resolver.resolveVisual(VisualQuery("http://localhost/m/x", ByteArray(1)), "bolsa de palha")
        assertEquals("https://www.amazon.com.br/Bolsa/dp/B0BOLSA001", r.primary?.url)
        assertEquals(OfferResolver.TEXT_ONLY_NOTE, r.note)
    }

    @Test
    fun `item visual achado pela imagem nao leva aviso`() {
        search.visualResults = listOf(SearchHit("Bolsa de palha", "https://www.amazon.com.br/Bolsa/dp/B0BOLSA001"))
        val r = resolver.resolveVisual(VisualQuery("http://localhost/m/x", ByteArray(1)), "bolsa de palha")
        assertEquals("https://www.amazon.com.br/Bolsa/dp/B0BOLSA001", r.primary?.url)
        assertNull(r.note)
    }

    @Test
    fun `se so ha paginas de busca a oferta nao e inventada`() {
        search.results["vaselina"] = SearchHit("Busca vaselina", "https://www.amazon.com.br/vaselina/s?k=vaselina")
        val r = resolver.resolve("vaselina")
        assertNull(r.primary)
        assertNull(r.link)
    }

    @Test
    fun `busca que falha em todas as lojas explica o motivo em vez de dizer que nenhuma loja tem o produto`() {
        search.failure = IllegalStateException("Chave do SerpAPI não configurada")
        val r = resolver.resolve("vaselina pura")
        assertNull(r.primary)
        assertEquals("A busca nas lojas falhou: Chave do SerpAPI não configurada", r.note)
    }

    @Test
    fun `modo automatico varre o video, junta o produto repetido e gera o link afiliado`() {
        assumeTrue(ffmpegAvailable(), "ffmpeg ausente")
        search.results["serum principia"] = SearchHit("Sérum Vitamina C Principia 30ml", "https://www.amazon.com.br/Serum/dp/B0SERUM001", "https://img/s.jpg", "R$ 89,90")
        analyzer.respond = { input ->
            listOf(DetectedProduct("Sérum Vitamina C", "Principia", "serum principia vitamina c", "PRIMARY_FOCUS", "EXACT_BRANDED_PRODUCT", "beleza", 0, listOf(100, 100, 600, 600), 0.9))
                .takeIf { input.frames.isNotEmpty() } ?: emptyList()
        }
        pipeline.batchSize = 2
        val id = upload("AUTO")
        pipeline.process(id)

        val d = detail(id)
        assertEquals("DONE", d.getString("status"))
        assertTrue(d.getInt("framesSampled") >= 10)
        assertTrue(analyzer.calls.size >= 2, "vários lotes: ${analyzer.calls.size}")
        assertTrue(analyzer.calls.all { it.transcript == analyzer.transcript }, "transcrição única vai para todos os lotes")
        assertTrue(analyzer.calls.all { c -> c.frames.all { it.label.startsWith("tempo ") } })

        val items = d.getList<Map<String, Any>>("items")
        assertEquals(1, items.size, "o mesmo sérum de vários lotes vira um item")
        val item = items.single()
        assertEquals("FOUND", item["status"])
        assertEquals("Amazon Brasil", item["platformName"])
        assertEquals("https://www.amazon.com.br/dp/B0SERUM001?tag=conta-20", item["affiliateUrl"])
        assertTrue((item["timestamps"] as List<*>).size >= 2)
        assertTrue((item["cropUrl"] as String).startsWith("/m/"))

        // link curto redireciona para o link afiliado e conta o clique
        val code = URI(item["shortUrl"] as String).path
        given().redirects().follow(false).get(code).then().statusCode(302).header("Location", "https://www.amazon.com.br/dp/B0SERUM001?tag=conta-20")
        // a mídia assinada abre sem senha e some se a assinatura for adulterada
        given().get(item["cropUrl"] as String).then().statusCode(200).header("Content-Type", "image/jpeg")
        given().get((item["cropUrl"] as String).dropLast(3) + "abc").then().statusCode(404)
    }

    @Test
    fun `modo manual espera a escolha, analisa so os quadros escolhidos e usa a area marcada na busca visual`() {
        assumeTrue(ffmpegAvailable(), "ffmpeg ausente")
        analyzer.respond = { emptyList() } // a IA não reconhece nada: a área marcada ainda vira busca por imagem
        search.visualResults = listOf(
            SearchHit("Loja fora da lista", "https://www.outraloja.com/p/1"),
            SearchHit("Bolsa de palha", "https://www.amazon.com.br/Bolsa/dp/B0BOLSA001", null, "R$ 120,00"),
        )
        val id = upload("MANUAL")
        pipeline.process(id)
        val ready = detail(id)
        assertEquals("READY", ready.getString("status"))
        assertEquals(0, ready.getList<Any>("items").size)
        assertTrue(analyzer.calls.isEmpty(), "modo manual não chama a IA antes da escolha")

        // o player consegue pedir pedaços do vídeo
        val videoUrl = ready.getString("videoUrl")
        given().header("Range", "bytes=0-99").get(videoUrl).then().statusCode(206).header("Content-Range", org.hamcrest.Matchers.startsWith("bytes 0-99/"))

        val frames = listOf(mapOf("time" to 1.0, "box" to listOf(200, 200, 800, 800)), mapOf("time" to 4.5))
        api().contentType(ContentType.JSON).body(mapOf("frames" to frames)).post("/api/searches/$id/frames").then().statusCode(202)
        assertEquals("PROCESSING", detail(id).getString("status"))
        // o worker do JobRunr fica desligado nos testes: roda o job direto
        pipeline.analyzeManual(id, """[{"time":1.0,"box":[200,200,800,800]},{"time":4.5}]""")

        assertEquals(1, analyzer.calls.size)
        assertTrue(analyzer.calls.single().userSelected)
        assertEquals(2, analyzer.calls.single().frames.size)
        val d = detail(id)
        assertEquals("DONE", d.getString("status"))
        val item = d.getList<Map<String, Any>>("items").single()
        assertEquals("MANUAL", item["origin"])
        assertEquals("FOUND", item["status"])
        assertEquals("https://www.amazon.com.br/dp/B0BOLSA001?tag=conta-20", item["affiliateUrl"])
        assertTrue(search.visualCalls.single().jpeg.isNotEmpty())
        assertEquals(listOf(1.0), (item["timestamps"] as List<*>).map { (it as Number).toDouble() })
    }

    @Test
    fun `trocar a oferta gera o link da alternativa`() {
        assumeTrue(ffmpegAvailable(), "ffmpeg ausente")
        search.results["tenis"] = SearchHit("Tênis A", "https://www.amazon.com.br/A/dp/B0TENIS00A")
        analyzer.respond = { input ->
            if (input.frames.isEmpty()) emptyList()
            else listOf(DetectedProduct("Tênis branco", "Nike", "tenis nike branco", "PRIMARY_FOCUS", "EXACT_BRANDED_PRODUCT", null, 0, emptyList(), 0.9))
        }
        // segunda oferta na mesma loja para virar alternativa
        val extra = SearchHit("Tênis B", "https://www.amazon.com.br/B/dp/B0TENIS00B")
        search.results["nike"] = extra
        val id = upload("AUTO")
        pipeline.process(id)
        val item = detail(id).getList<Map<String, Any>>("items").single()
        val alternatives = item["alternatives"] as List<*>
        assertEquals(1, alternatives.size)
        val updated = api().contentType(ContentType.JSON).body(mapOf("index" to 0))
            .post("/api/searches/$id/items/${item["id"]}/offer").then().statusCode(200).extract().jsonPath()
        assertEquals("https://www.amazon.com.br/dp/B0TENIS00B?tag=conta-20", updated.getString("affiliateUrl"))
        assertEquals("Tênis A", (updated.getList<Map<String, Any>>("alternatives")).single()["title"])
    }

    @Test
    fun `painel exige a senha e recusa links internos`() {
        given().get("/api/searches").then().statusCode(401)
        given().header("Authorization", "Bearer errada").get("/api/config").then().statusCode(401)
        api().get("/api/config").then().statusCode(200).body("searchProvider", equalTo("serpapi"))
        api().contentType(ContentType.JSON).body(mapOf("url" to "http://localhost:8080/video.mp4", "mode" to "AUTO"))
            .post("/api/searches/url").then().statusCode(400).body("error", equalTo("Host não permitido."))
        api().contentType(ContentType.JSON).body(mapOf("frames" to listOf(mapOf("time" to 1.0, "box" to listOf(900, 0, 100, 100)))))
            .post("/api/searches/${UUID.randomUUID()}/frames").then().statusCode(400)
    }
}
