package ai.videosearch.search

import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SearchProvidersTest {
    private val mapper = ObjectMapper()

    @Test
    fun `dominio exige fronteira de host`() {
        assertTrue(hostMatchesDomain("www.sephora.com.br", "sephora.com.br"))
        assertTrue(hostMatchesDomain("sephora.com.br", "www.sephora.com.br"))
        assertFalse(hostMatchesDomain("fake-sephora.com.br", "sephora.com.br"))
        assertFalse(hostMatchesDomain(null, "sephora.com.br"))
    }

    @Test
    fun `Brave filtra pelo dominio da loja e aplica o limite`() {
        val json = mapper.readTree(
            """{"web":{"results":[
              {"title":"Outra loja","url":"https://www.outra.com/p/1"},
              {"title":"Tênis A","url":"https://www.shopee.com.br/a","thumbnail":{"src":"https://img/a.jpg"},"description":"Por R$ 199,90 à vista"},
              {"title":"Tênis B","url":"https://shopee.com.br/b"},
              {"title":"Tênis C","url":"https://shopee.com.br/c"}]}}""",
        )
        val hits = BraveProductSearch.parseResults(json, "shopee.com.br", 2)
        assertEquals(listOf("Tênis A", "Tênis B"), hits.map { it.title })
        assertEquals("https://img/a.jpg", hits[0].imageUrl)
        assertEquals("R$ 199,90", hits[0].price)
    }

    @Test
    fun `Brave pede resultados em portugues do Brasil`() {
        // o Brave só aceita pt-br ou pt-pt; "pt" devolve 422 e a busca inteira falha
        val params = BraveProductSearch.queryParams("shopee.com.br", "pasta d'água")
        assertTrue("search_lang=pt-br" in params.split('&'), params)
        assertTrue("country=br" in params.split('&'), params)
        assertTrue(params.contains("q=site%3Ashopee.com.br+pasta+d%27%C3%A1gua"), params)
    }

    @Test
    fun `DeepSeek junta fontes da ferramenta e citacoes sem repetir URL`() {
        val root = mapper.readTree(
            """{"choices":[{"message":{"content":"Encontrei na Amazon.",
                "server_tool_calls":[
                  {"id":"c1","type":"server_tool","kind":"search","status":"completed","sources":[
                    {"url":"https://www.amazon.com.br/Serum/dp/B0SERUM001","title":"Sérum Vitamina C 30ml","snippet":"R$ 89,90 com frete grátis","site_name":"Amazon"},
                    {"url":"https://blog.exemplo.com/resenha","title":"Resenha do sérum"}]},
                  {"id":"c2","type":"server_tool","kind":"image_search","status":"completed","sources":[
                    {"url":"https://www.magazineluiza.com.br/serum/p/abc","title":"","site_name":"Magalu","image_url":"https://img.magalu/serum.jpg"}]}],
                "annotations":[
                  {"type":"url_citation","url_citation":{"url":"https://www.amazon.com.br/Serum/dp/B0SERUM001","title":"dup"}},
                  {"type":"url_citation","url_citation":{"url":"https://www.amazon.com.br/Outro/dp/B0OUTRO001","title":"Outro"}}]}}]}""",
        )
        val hits = DeepSeekProductSearch.parseSources(root)
        assertEquals(
            listOf(
                "https://www.amazon.com.br/Serum/dp/B0SERUM001",
                "https://blog.exemplo.com/resenha",
                "https://www.magazineluiza.com.br/serum/p/abc",
                "https://www.amazon.com.br/Outro/dp/B0OUTRO001",
            ),
            hits.map { it.url },
        )
        assertEquals("R$ 89,90", hits[0].price)
        assertEquals("Magalu", hits[2].title)
        assertEquals("https://img.magalu/serum.jpg", hits[2].imageUrl)
        // a busca por domínio filtra depois pelo host da loja
        assertEquals(2, hits.count { hostMatchesDomain(hostOf(it.url), "amazon.com.br") })
    }

    @Test
    fun `DeepSeek descreve os tokens consumidos pela busca`() {
        val completo = mapper.readTree("""{"usage":{"prompt_tokens":1200,"completion_tokens":300,"total_tokens":1500}}""")
        assertEquals("1500 tokens (entrada 1200, saída 300)", DeepSeekProductSearch.describeUsage(completo))
        // sem o total, soma entrada e saída
        val semTotal = mapper.readTree("""{"usage":{"prompt_tokens":10,"completion_tokens":5}}""")
        assertEquals("15 tokens (entrada 10, saída 5)", DeepSeekProductSearch.describeUsage(semTotal))
        // provedor que não informa o consumo
        assertEquals("consumo de tokens não informado pelo provedor", DeepSeekProductSearch.describeUsage(mapper.readTree("""{"choices":[]}""")))
    }

    @Test
    fun `resposta sem busca executada e erro, nao ausencia do produto`() {
        // provedor que ignorou a ferramenta deepseek_web_search e respondeu de cabeça: sem chamadas nem citações
        val semBusca = mapper.readTree("""{"choices":[{"message":{"content":"Procure na Amazon."}}]}""")
        val e = org.junit.jupiter.api.assertThrows<IllegalStateException> { DeepSeekProductSearch.ensureSearched(semBusca) }
        assertTrue(e.message!!.contains("não executou a busca"), e.message)
        // busca que rodou e não achou nada é um resultado vazio legítimo
        val vazia = mapper.readTree("""{"choices":[{"message":{"server_tool_calls":[{"kind":"search","sources":[]}]}}]}""")
        DeepSeekProductSearch.ensureSearched(vazia)
        val citada = mapper.readTree("""{"choices":[{"message":{"annotations":[{"url_citation":{"url":"https://a.com/p"}}]}}]}""")
        DeepSeekProductSearch.ensureSearched(citada)
    }

    @Test
    fun `pedido de busca nao manda thinking para a AMD, que o recusa`() {
        val content = listOf(mapOf("type" to "text", "text" to "x"))
        val padrao = DeepSeekProductSearch.requestBody(content, amd = false)
        assertEquals(mapOf("type" to "disabled"), padrao["thinking"])
        val amd = DeepSeekProductSearch.requestBody(content, amd = true)
        assertFalse(amd.containsKey("thinking"))
        // a ferramenta de busca vai nos dois: sem ela não há busca
        assertEquals(listOf(mapOf("type" to "deepseek_web_search")), amd["tools"])
    }

    @Test
    fun `DeepSeek sem fontes devolve vazio`() {
        assertTrue(DeepSeekProductSearch.parseSources(mapper.readTree("""{"choices":[{"message":{"content":"nada"}}]}""")).isEmpty())
    }

    @Test
    fun `preco em reais e extraido do texto`() {
        assertEquals("R$ 1.299,00", findPrice("de R$1.299,00 por"))
        assertNull(findPrice("sem preço"))
    }
}
