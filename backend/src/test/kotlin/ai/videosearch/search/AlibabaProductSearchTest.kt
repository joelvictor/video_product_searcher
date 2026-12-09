package ai.videosearch.search

import ai.videosearch.settings.RuntimeSettings
import ai.videosearch.settings.Setting
import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.InetSocketAddress

class AlibabaProductSearchTest {
    private val mapper = ObjectMapper()

    private class Call(val path: String, val auth: String?, val body: String, val sse: String? = null)

    private fun client(base: String, key: String = "sk-teste", model: String = "", visualModel: String = "") = AlibabaProductSearch().apply {
        mapper = this@AlibabaProductSearchTest.mapper
        settings = object : RuntimeSettings() {
            override fun get(s: Setting) = when (s) {
                Setting.ALIBABA_KEY -> key
                Setting.ALIBABA_BASE_URL -> "$base/compatible-mode/v1"
                Setting.SEARCH_ALIBABA_MODEL -> model.ifEmpty { s.default }
                Setting.SEARCH_ALIBABA_VISUAL_MODEL -> visualModel.ifEmpty { s.default }
                else -> ""
            }
        }
    }

    private fun <T> withServer(vararg replies: Pair<Int, String>, block: (base: String, calls: List<Call>) -> T): T {
        val calls = java.util.concurrent.CopyOnWriteArrayList<Call>()
        val queue = java.util.concurrent.ConcurrentLinkedQueue(replies.toList())
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            calls += Call(ex.requestURI.path, ex.requestHeaders.getFirst("Authorization"), ex.requestBody.readAllBytes().decodeToString(), ex.requestHeaders.getFirst("X-DashScope-SSE"))
            val (status, json) = queue.poll() ?: replies.last()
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

    private fun reply(vararg results: String, usage: String = """"usage":{"input_tokens":2004,"output_tokens":203,"plugins":{"search":{"count":1}}}""") =
        200 to """{"output":{"choices":[{"message":{"content":"ok"}}],"search_info":{"search_results":[${results.joinToString(",")}]}},$usage}"""

    private fun source(i: Int, url: String, title: String = "Produto $i") = """{"index":$i,"title":"$title","url":"$url"}"""

    @Test
    fun `busca usa a API nativa com enable_source, que e a unica a devolver as fontes`() = withServer(
        reply(
            source(1, "https://www.amazon.com.br/Forma-Bolo/dp/B0AAAAAAA1", "Forma de bolo"),
            source(2, "https://blog.exemplo.com/resenha"),
            source(3, "https://fake-amazon.com.br/dp/B0AAAAAAA2"),
            source(4, "https://www.amazon.com.br/Outra/dp/B0AAAAAAA3"),
        ),
    ) { base, calls ->
        val hits = client(base).searchInDomain("amazon.com.br", "forma de bolo furo central", 5)

        // só a loja pedida, pelo host (fake-amazon.com.br não vale), na ordem em que vieram
        assertEquals(listOf("https://www.amazon.com.br/Forma-Bolo/dp/B0AAAAAAA1", "https://www.amazon.com.br/Outra/dp/B0AAAAAAA3"), hits.map { it.url })
        assertEquals("Forma de bolo", hits[0].title)

        val call = calls.single()
        assertEquals("/api/v1/services/aigc/text-generation/generation", call.path)
        assertEquals("Bearer sk-teste", call.auth)
        val body = mapper.readTree(call.body)
        assertEquals("qwen-plus", body["model"].asText())
        val params = body["parameters"]
        assertTrue(params["enable_search"].asBoolean())
        assertTrue(params["search_options"]["enable_source"].asBoolean())
        // `agent` liga o pensamento por dentro e então a busca exige streaming; `turbo` atende o pedido simples
        assertEquals("turbo", params["search_options"]["search_strategy"].asText())
        assertEquals("message", params["result_format"].asText())
        // com o pensamento ligado a busca na web só aceita streaming ("...in thinking mode"): o pedido de texto não faz streaming
        assertFalse(params["enable_thinking"].asBoolean(true))
        val prompt = body["input"]["messages"][0]["content"].asText()
        assertTrue(prompt.contains("amazon.com.br") && prompt.contains("forma de bolo furo central"), prompt)
    }

    @Test
    fun `o limite e aplicado depois do filtro pela loja`() = withServer(
        reply(source(1, "https://shopee.com.br/a-i.1.2"), source(2, "https://shopee.com.br/b-i.1.3"), source(3, "https://shopee.com.br/c-i.1.4")),
    ) { base, _ -> assertEquals(2, client(base).searchInDomain("shopee.com.br", "x", 2).size) }

    @Test
    fun `o modelo da busca vem das configuracoes`() = withServer(reply()) { base, calls ->
        client(base, model = "deepseek-v4.1-flash-1017").searchInDomain("amazon.com.br", "x", 3)
        assertEquals("deepseek-v4.1-flash-1017", mapper.readTree(calls.single().body)["model"].asText())
    }

    @Test
    fun `busca que rodou e nao achou nada e vazia, mas resposta sem busca e falha`() {
        withServer(reply()) { base, _ -> assertEquals(emptyList<SearchHit>(), client(base).searchInDomain("amazon.com.br", "x", 3)) }
        // sem search_info o modelo respondeu de cabeça: não é "a loja não tem o produto"
        withServer(200 to """{"output":{"choices":[{"message":{"content":"Procure na Amazon."}}]},"usage":{"input_tokens":5,"output_tokens":5}}""") { base, _ ->
            val e = assertThrows<IllegalStateException> { client(base).searchInDomain("amazon.com.br", "x", 3) }
            assertTrue(e.message!!.contains("não pesquisou na web"), e.message)
        }
    }

    @Test
    fun `erro da API aparece com o motivo dela`() = withServer(401 to """{"code":"InvalidApiKey","message":"Invalid API-key provided.","request_id":"r1"}""") { base, calls ->
        val e = assertThrows<IllegalStateException> { client(base).searchInDomain("amazon.com.br", "x", 3) }
        assertTrue(e.message!!.contains("401") && e.message!!.contains("Invalid API-key provided"), e.message)
        assertEquals(1, calls.size)
    }

    @Test
    fun `url error da DashScope explica que o modelo nao serve para a busca de texto`() = withServer(
        400 to """{"request_id":"r","code":"InvalidParameter","message":"url error, please check url！ For details, see: https://x/error-code#error-url"}""",
    ) { base, _ ->
        val e = assertThrows<IllegalStateException> { client(base, model = "deepseek-v4.1-flash-1017").searchInDomain("amazon.com.br", "x", 3) }
        assertTrue(e.message!!.contains("400") && e.message!!.contains("url error"), e.message)
        // o motivo provável e a saída: modelo multimodal não atende o endpoint de texto
        assertTrue(e.message!!.contains("deepseek-v4.1-flash-1017") && e.message!!.contains("qwen-plus"), e.message)
    }

    @Test
    fun `limite de uso e repetido e depois funciona`() = withServer(
        429 to """{"code":"Throttling.RateQuota","message":"Requests rate limit exceeded"}""",
        reply(source(1, "https://www.amazon.com.br/dp/B0AAAAAAA1")),
    ) { base, calls ->
        val search = client(base).apply { retryWaitMillis = 0 }
        assertEquals(1, search.searchInDomain("amazon.com.br", "x", 3).size)
        assertEquals(2, calls.size)
    }

    @Test
    fun `sem chave a busca nao roda e diz por que`() = withServer(reply()) { base, calls ->
        val e = assertThrows<SearchNotConfiguredException> { client(base, key = "").searchInDomain("amazon.com.br", "x", 3) }
        assertTrue(e.message!!.contains("Alibaba"), e.message)
        assertTrue(calls.isEmpty())
    }

    private fun chunk(i: Int, extra: String = "") =
        "id:$i\nevent:result\n:HTTP_STATUS/200\ndata:{\"output\":{\"choices\":[{\"message\":{\"content\":[{\"text\":\"x\"}],\"role\":\"assistant\"},\"finish_reason\":\"null\"}]$extra},\"usage\":{\"input_tokens\":${100 * i},\"output_tokens\":${10 * i}},\"request_id\":\"r\"}\n\n"

    private fun searchInfo(vararg urls: String) =
        ",\"search_info\":{\"search_results\":[" + urls.mapIndexed { i, u -> "{\"index\":${i + 1},\"title\":\"T$i\",\"url\":\"$u\"}" }.joinToString(",") + "]}"

    @Test
    fun `busca por imagem usa o endpoint multimodal por streaming e devolve as fontes`() = withServer(
        200 to chunk(1) + chunk(2, searchInfo("https://www.amazon.com.br/Forma/dp/B0AAAAAAA1", "https://blog.exemplo.com/x")) +
            chunk(3, searchInfo("https://www.amazon.com.br/Forma/dp/B0AAAAAAA1", "https://shopee.com.br/forma-i.1.2")),
    ) { base, calls ->
        val hits = client(base).visualSearch(VisualQuery("http://x/m", byteArrayOf(1, 2, 3)), 10)

        // sem filtro de loja (quem chama filtra), sem repetir URL, na ordem em que vieram nos pedaços
        assertEquals(
            listOf("https://www.amazon.com.br/Forma/dp/B0AAAAAAA1", "https://blog.exemplo.com/x", "https://shopee.com.br/forma-i.1.2"),
            hits.map { it.url },
        )
        val call = calls.single()
        assertEquals("/api/v1/services/aigc/multimodal-generation/generation", call.path)
        assertEquals("enable", call.sse)
        assertEquals("Bearer sk-teste", call.auth)
        val body = mapper.readTree(call.body)
        assertEquals("qwen3.5-plus", body["model"].asText())
        val content = body["input"]["messages"][0]["content"]
        assertEquals("data:image/jpeg;base64,AQID", content[0]["image"].asText())
        assertTrue(content[1]["text"].asText().contains("Brasil"), content.toString())
        val params = body["parameters"]
        assertTrue(params["enable_search"].asBoolean())
        assertTrue(params["incremental_output"].asBoolean())
        assertTrue(params["search_options"]["enable_source"].asBoolean())
        // `agent` não existe na API multimodal de vários modelos; `turbo` vale para todos os multimodais
        assertEquals("turbo", params["search_options"]["search_strategy"].asText())
    }

    @Test
    fun `um prompt so leva imagem, descricao e lojas habilitadas`() = withServer(200 to chunk(1, searchInfo())) { base, calls ->
        val q = VisualQuery("http://x/m", ByteArray(1), "tigela de inox martelada 24cm", listOf("shopee.com.br", "amazon.com.br"))
        client(base).visualSearch(q, 5)
        val text = mapper.readTree(calls.single().body)["input"]["messages"][0]["content"][1]["text"].asText()
        assertTrue("tigela de inox martelada 24cm" in text, text)
        assertTrue("shopee.com.br, amazon.com.br" in text, text)
        assertTrue("disponíveis para compra" in text && "link direto" in text, text)
    }

    @Test
    fun `prompt sem lojas nem descricao ainda pede produto disponivel no Brasil`() {
        val text = ProductPrompts.visual(VisualQuery("u", ByteArray(0)))
        assertFalse("Descrição do produto" in text, text)
        assertTrue("lojas online brasileiras" in text && "disponíveis para compra" in text, text)
    }

    @Test
    fun `o modelo da busca por imagem vem das configuracoes e e separado do de texto`() = withServer(200 to chunk(1, searchInfo())) { base, calls ->
        client(base, model = "qwen-plus", visualModel = "qwen3.7-plus").visualSearch(VisualQuery("http://x/m", ByteArray(1)), 5)
        assertEquals("qwen3.7-plus", mapper.readTree(calls.single().body)["model"].asText())
    }

    @Test
    fun `busca por imagem sem nenhum pedaco com fontes e falha, nao produto ausente`() = withServer(200 to chunk(1) + chunk(2)) { base, _ ->
        val e = assertThrows<IllegalStateException> { client(base).visualSearch(VisualQuery("http://x/m", ByteArray(1)), 5) }
        assertTrue(e.message!!.contains("não pesquisou na web"), e.message)
    }

    @Test
    fun `erro no meio do streaming aparece com o motivo`() = withServer(
        200 to chunk(1) + "id:2\nevent:error\n:HTTP_STATUS/400\ndata:{\"code\":\"InvalidParameter\",\"message\":\"Non-streaming mode does not support Web Search\"}\n\n",
    ) { base, _ ->
        val e = assertThrows<IllegalStateException> { client(base).visualSearch(VisualQuery("http://x/m", ByteArray(1)), 5) }
        assertTrue(e.message!!.contains("Non-streaming mode does not support Web Search"), e.message)
    }

    @Test
    fun `busca por imagem sem chave nao roda`() = withServer(200 to chunk(1, searchInfo())) { base, calls ->
        assertThrows<SearchNotConfiguredException> { client(base, key = "").visualSearch(VisualQuery("http://x/m", ByteArray(1)), 5) }
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `le o streaming SSE e o consumo do ultimo pedaco`() {
        val sse = chunk(1) + chunk(2, searchInfo("https://a.com/p")) + "data:[DONE]\n\n"
        val parsed = AlibabaProductSearch.parseStream(mapper, sse)
        assertEquals(listOf("https://a.com/p"), parsed.hits.map { it.url })
        // o consumo cresce a cada pedaço: vale o do último
        assertEquals("220 tokens (entrada 200, saída 20)", AlibabaProductSearch.describeUsage(parsed.usage))
    }

    @Test
    fun `URL multimodal vem do mesmo host`() {
        assertEquals(
            "https://dashscope-intl.aliyuncs.com/api/v1/services/aigc/multimodal-generation/generation",
            AlibabaProductSearch.multimodalUrl("https://dashscope-intl.aliyuncs.com/compatible-mode/v1"),
        )
    }

    @Test
    fun `URL nativa vem do host da URL compativel, qualquer regiao`() {
        assertEquals("https://dashscope-intl.aliyuncs.com/api/v1/services/aigc/text-generation/generation", AlibabaProductSearch.nativeUrl("https://dashscope-intl.aliyuncs.com/compatible-mode/v1"))
        assertEquals("https://ws1.ap-southeast-1.maas.aliyuncs.com/api/v1/services/aigc/text-generation/generation", AlibabaProductSearch.nativeUrl("https://ws1.ap-southeast-1.maas.aliyuncs.com/compatible-mode/v1/"))
    }

    @Test
    fun `descreve tokens e buscas do consumo`() {
        val root = mapper.readTree("""{"usage":{"input_tokens":2004,"output_tokens":203,"plugins":{"search":{"count":2}}}}""")
        assertEquals("2207 tokens (entrada 2004, saída 203), 2 buscas na web", AlibabaProductSearch.describeUsage(root.path("usage")))
        assertEquals("consumo de tokens não informado pelo provedor", AlibabaProductSearch.describeUsage(mapper.readTree("{}").path("usage")))
    }
}
