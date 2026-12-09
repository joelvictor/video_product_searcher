package ai.videosearch.pipeline

import ai.videosearch.affiliate.AffiliatePlatform
import ai.videosearch.search.OfferResolver
import ai.videosearch.search.SearchHit
import ai.videosearch.storage.MediaStorage
import ai.videosearch.support.FakeCatalog
import ai.videosearch.support.FakeSearch
import io.quarkus.narayana.jta.QuarkusTransaction
import io.quarkus.test.junit.QuarkusTest
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import jakarta.inject.Inject
import org.hamcrest.Matchers.containsString
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID

/** Refazer a busca de uma busca que já existe, depois de trocar o provedor ou o modelo em Configurações. */
@QuarkusTest
class SearchRetryTest {
    @Inject lateinit var pipeline: SearchPipeline
    @Inject lateinit var search: FakeSearch
    @Inject lateinit var catalog: FakeCatalog
    @Inject lateinit var storage: MediaStorage

    private val created = mutableListOf<UUID>()

    private fun api() = given().header("Authorization", "Bearer senha-de-teste")

    @BeforeEach
    fun setUp() {
        search.results.clear()
        search.visualResults = emptyList()
        search.visualCalls.clear()
        search.failure = null
        catalog.reset()
        val amazon = api().get("/api/stores").jsonPath().getList<Map<String, Any>>("").first { it["slug"] == "amazon-br" }["id"]
        api().contentType(ContentType.JSON).body(mapOf("values" to mapOf("amazon_tag" to "conta-20"), "enabled" to true, "priority" to 1))
            .put("/api/stores/$amazon/credential").then().statusCode(200)
    }

    @AfterEach
    fun cleanUp() {
        created.forEach { id ->
            QuarkusTransaction.requiringNew().run { SearchItem.delete("searchId", id); Search.deleteById(id) }
            storage.deletePrefix(SearchPipeline.base(id))
        }
        created.clear()
    }

    private fun newSearch(mode: SearchMode = SearchMode.AUTO, status: SearchStatus = SearchStatus.DONE, videoKey: String? = null, mediaDeleted: Boolean = false): UUID =
        QuarkusTransaction.requiringNew().call {
            Search().also {
                it.sourceType = SourceType.URL
                it.sourceUrl = "https://exemplo.com/v"
                it.mode = mode
                it.status = status
                it.videoKey = videoKey
                it.mediaDeleted = mediaDeleted
                it.persist()
            }.id
        }.also { created += it }

    private fun newItem(
        searchId: UUID,
        number: Int,
        status: ItemStatus = ItemStatus.NOT_FOUND,
        origin: SearchMode = SearchMode.AUTO,
        confidence: String = "0.9",
        withCrop: Boolean = true,
        note: String? = "A busca nas lojas falhou: tokenharbor.ai respondeu 402",
    ): UUID {
        val cropKey = SearchPipeline.base(searchId) + "/crops/c$number.jpg"
        if (withCrop) storage.put(cropKey, byteArrayOf(1, 2, 3))
        return QuarkusTransaction.requiringNew().call {
            SearchItem().also {
                it.searchId = searchId
                it.itemNumber = number
                it.origin = origin
                it.label = "Sérum $number"
                it.searchQuery = "serum principia"
                it.relevanceLayer = "PRIMARY_FOCUS"
                it.detectionType = "EXACT_BRANDED_PRODUCT"
                it.confidence = BigDecimal(confidence)
                it.cropKey = cropKey
                it.status = status
                it.note = note
                if (status == ItemStatus.FOUND) {
                    it.platformId = AffiliatePlatform.find("slug", "amazon-br").firstResult()!!.id
                    it.productTitle = "Produto antigo"
                    it.originalUrl = "https://www.amazon.com.br/Antigo/dp/B0ANTIGO01"
                    it.affiliateUrl = "https://www.amazon.com.br/dp/B0ANTIGO01?tag=conta-20"
                }
                it.persist()
            }.id
        }
    }

    private fun item(id: UUID): SearchItem = QuarkusTransaction.requiringNew().call { SearchItem.findById(id)!! }
    private fun searchOf(id: UUID): Search = QuarkusTransaction.requiringNew().call { Search.findById(id)!! }

    @Test
    fun `refaz so os itens que falharam e deixa os achados como estao`() {
        val s = newSearch()
        val failed = newItem(s, 1)
        val found = newItem(s, 2, ItemStatus.FOUND, note = null)
        search.results["serum"] = SearchHit("Sérum novo", "https://www.amazon.com.br/Novo/dp/B0NOVO0001")

        pipeline.retryItems(s, onlyFailed = true)

        val a = item(failed)
        assertEquals(ItemStatus.FOUND, a.status)
        assertEquals("https://www.amazon.com.br/dp/B0NOVO0001?tag=conta-20", a.affiliateUrl)
        // a imagem não achou nada (a busca falsa não tem) e o texto foi a segunda tentativa: com aviso
        assertEquals(1, search.visualCalls.size)
        assertEquals(OfferResolver.TEXT_ONLY_NOTE, a.note)
        assertEquals("Produto antigo", item(found).productTitle)
        assertEquals(SearchStatus.DONE, searchOf(s).status)
        assertNull(searchOf(s).progress)
    }

    @Test
    fun `refazer tudo atualiza tambem os itens ja achados`() {
        val s = newSearch()
        val found = newItem(s, 1, ItemStatus.FOUND, note = null)
        search.visualResults = listOf(SearchHit("Sérum", "https://www.amazon.com.br/Novo/dp/B0NOVO0001"))

        pipeline.retryItems(s, onlyFailed = false)

        val i = item(found)
        assertEquals("https://www.amazon.com.br/dp/B0NOVO0001?tag=conta-20", i.affiliateUrl)
        assertNull(i.note, "achado pela imagem, sem aviso")
    }

    @Test
    fun `sem o recorte guardado cai no texto e avisa, sem chamar a busca por imagem`() {
        val s = newSearch()
        val id = newItem(s, 1, withCrop = false)
        search.results["serum"] = SearchHit("Sérum", "https://www.amazon.com.br/Novo/dp/B0NOVO0001")

        pipeline.retryItems(s, onlyFailed = true)

        assertTrue(search.visualCalls.isEmpty())
        assertEquals(ItemStatus.FOUND, item(id).status)
        assertEquals(OfferResolver.TEXT_ONLY_NOTE, item(id).note)
    }

    @Test
    fun `erro do provedor nao apaga a oferta que ja funcionava`() {
        val s = newSearch()
        val found = newItem(s, 1, ItemStatus.FOUND, note = null)
        search.failure = IllegalStateException("Limite diário do provedor")

        pipeline.retryItems(s, onlyFailed = false)

        val i = item(found)
        assertEquals(ItemStatus.FOUND, i.status)
        assertEquals("Produto antigo", i.productTitle)
        assertNull(i.note)
    }

    @Test
    fun `erro do provedor num item sem oferta mostra o motivo atual`() {
        val s = newSearch()
        val id = newItem(s, 1)
        search.failure = IllegalStateException("Chave da Groq não configurada")

        pipeline.retryItems(s, onlyFailed = true)

        assertEquals(ItemStatus.NOT_FOUND, item(id).status)
        assertTrue(item(id).note!!.contains("Chave da Groq não configurada"), item(id).note)
    }

    @Test
    fun `sem oferta de verdade o item perde os dados antigos`() {
        val s = newSearch()
        val id = newItem(s, 1, ItemStatus.FOUND, note = null)

        pipeline.retryItems(s, onlyFailed = false)

        val i = item(id)
        assertEquals(ItemStatus.NOT_FOUND, i.status)
        assertNull(i.affiliateUrl)
        assertNull(i.productTitle)
        assertNull(i.platformId)
        assertTrue(i.note!!.isNotBlank())
    }

    @Test
    fun `item de confianca baixa continua sem busca`() {
        val s = newSearch()
        val id = newItem(s, 1, confidence = "0.3")
        search.results["serum"] = SearchHit("Sérum", "https://www.amazon.com.br/Novo/dp/B0NOVO0001")

        pipeline.retryItems(s, onlyFailed = true)

        assertEquals(ItemStatus.NOT_FOUND, item(id).status)
        assertTrue(search.visualCalls.isEmpty())
        assertTrue(item(id).note!!.contains("Confiança baixa"))
    }

    @Test
    fun `endpoint de refazer enfileira e valida o estado da busca`() {
        val s = newSearch()
        newItem(s, 1)
        api().contentType(ContentType.JSON).body("""{"all":false}""").post("/api/searches/$s/retry").then().statusCode(202)
        assertEquals(SearchStatus.PROCESSING, searchOf(s).status)
        assertEquals("Na fila", searchOf(s).progress)

        // em andamento não aceita outro pedido
        api().contentType(ContentType.JSON).body("""{}""").post("/api/searches/$s/retry").then().statusCode(409).body("error", containsString("andamento"))
        api().contentType(ContentType.JSON).body("""{}""").post("/api/searches/${UUID.randomUUID()}/retry").then().statusCode(404)
    }

    @Test
    fun `busca sem itens nao tem o que refazer`() {
        val s = newSearch()
        api().contentType(ContentType.JSON).body("""{}""").post("/api/searches/$s/retry").then().statusCode(409).body("error", containsString("nenhum produto"))
    }

    @Test
    fun `reanalisar apaga so os itens automaticos, mantem os manuais e volta para a fila`() {
        val s = newSearch(videoKey = SearchPipeline.base(UUID.randomUUID()) + "/video.mp4")
        val auto = newItem(s, 1)
        val manual = newItem(s, 2, origin = SearchMode.MANUAL)

        api().post("/api/searches/$s/reanalyze").then().statusCode(202)

        QuarkusTransaction.requiringNew().run {
            assertNull(SearchItem.findById(auto))
            assertNotNull(SearchItem.findById(manual))
            assertEquals(SearchStatus.RECEIVED, Search.findById(s)!!.status)
        }
    }

    @Test
    fun `reanalisar exige o video guardado e uma busca automatica`() {
        api().post("/api/searches/${newSearch(videoKey = "x/video.mp4", mediaDeleted = true)}/reanalyze").then().statusCode(409).body("error", containsString("vídeo"))
        api().post("/api/searches/${newSearch(videoKey = null)}/reanalyze").then().statusCode(409).body("error", containsString("vídeo"))
        api().post("/api/searches/${newSearch(mode = SearchMode.MANUAL, videoKey = "x/video.mp4")}/reanalyze").then().statusCode(400).body("error", containsString("automática"))
    }

    @Test
    fun `excluir um produto tira so ele e apaga o recorte que mais ninguem usa`() {
        val s = newSearch()
        val a = newItem(s, 1)
        val b = newItem(s, 2)
        val cropA = item(a).cropKey!!
        val cropB = item(b).cropKey!!

        api().delete("/api/searches/$s/items/$a").then().statusCode(204)

        QuarkusTransaction.requiringNew().run {
            assertNull(SearchItem.findById(a))
            assertNotNull(SearchItem.findById(b))
        }
        assertFalse(storage.exists(cropA))
        assertTrue(storage.exists(cropB))
        assertEquals(1, api().get("/api/searches/$s").then().statusCode(200).extract().path<List<Any>>("items").size)
    }

    @Test
    fun `excluir produto de outra busca ou inexistente da 404 e busca em andamento pede para esperar`() {
        val s = newSearch()
        val other = newSearch()
        val inOther = newItem(other, 1)
        api().delete("/api/searches/$s/items/$inOther").then().statusCode(404)
        api().delete("/api/searches/$s/items/${UUID.randomUUID()}").then().statusCode(404)

        val running = newSearch(status = SearchStatus.PROCESSING)
        val item = newItem(running, 1)
        api().delete("/api/searches/$running/items/$item").then().statusCode(409).body("error", containsString("Aguarde"))
        QuarkusTransaction.requiringNew().run { assertNotNull(SearchItem.findById(item)) }
    }
}
