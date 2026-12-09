package ai.videosearch.search

import ai.videosearch.ai.DeepSeekClient
import ai.videosearch.settings.RuntimeSettings
import ai.videosearch.settings.Setting
import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.InetSocketAddress

class GroqProductSearchTest {
    private val mapper = ObjectMapper()

    private class Call(val path: String, val auth: String?, val body: String)

    private fun client(base: String, key: String = "gsk_teste", model: String = "") = GroqProductSearch().apply {
        val values = mapOf(Setting.GROQ_KEY to key, Setting.GROQ_BASE_URL to "$base/openai/v1", Setting.SEARCH_GROQ_MODEL to model)
        val settings = object : RuntimeSettings() { override fun get(s: Setting) = values[s]?.ifEmpty { s.default } ?: s.default }
        client = DeepSeekClient().apply { mapper = this@GroqProductSearchTest.mapper; this.settings = settings }
    }

    private fun <T> withServer(vararg replies: Pair<Int, String>, block: (base: String, calls: List<Call>) -> T): T {
        val calls = java.util.concurrent.CopyOnWriteArrayList<Call>()
        val queue = java.util.concurrent.ConcurrentLinkedQueue(replies.toList())
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            calls += Call(ex.requestURI.path, ex.requestHeaders.getFirst("Authorization"), ex.requestBody.readAllBytes().decodeToString())
            val (status, json) = queue.poll() ?: replies.last()
            val out = json.toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            if (status == 429) ex.responseHeaders.add("Retry-After", "0")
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

    private fun result(url: String, title: String = "T") = "{\"title\":\"$title\",\"url\":\"$url\",\"content\":\"...\",\"score\":0.9}"

    private fun reply(vararg urls: String) = 200 to
        "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\",\"executed_tools\":[{\"type\":\"search\",\"search_results\":{\"results\":[${urls.joinToString(",") { result(it) }}]}}]}}]," +
        "\"usage\":{\"prompt_tokens\":900,\"completion_tokens\":150,\"total_tokens\":1050}}"

    @Test
    fun `busca com a ferramenta browser_search obrigatoria e so devolve fontes da loja pedida`() = withServer(
        reply(
            "https://www.amazon.com.br/Forma/dp/B0AAAAAAA1",
            "https://blog.exemplo.com/x",
            "https://fake-amazon.com.br/dp/B0AAAAAAA2",
            "https://www.amazon.com.br/Outra/dp/B0AAAAAAA3",
        ),
    ) { base, calls ->
        val hits = client(base).searchInDomain("amazon.com.br", "forma de bolo furo central", 5)
        assertEquals(listOf("https://www.amazon.com.br/Forma/dp/B0AAAAAAA1", "https://www.amazon.com.br/Outra/dp/B0AAAAAAA3"), hits.map { it.url })

        val call = calls.single()
        assertEquals("/openai/v1/chat/completions", call.path)
        assertEquals("Bearer gsk_teste", call.auth)
        val body = mapper.readTree(call.body)
        assertEquals("openai/gpt-oss-120b", body["model"].asText())
        assertEquals("browser_search", body["tools"][0]["type"].asText())
        // sem isso o modelo pode responder de cabeça, sem pesquisar
        assertEquals("required", body["tool_choice"].asText())
        assertEquals("low", body["reasoning_effort"].asText())
        val prompt = body["messages"][0]["content"].asText()
        assertTrue(prompt.contains("amazon.com.br") && prompt.contains("forma de bolo furo central"), prompt)
    }

    @Test
    fun `o limite vale depois do filtro e o modelo vem das configuracoes`() = withServer(
        reply("https://shopee.com.br/a-i.1.2", "https://shopee.com.br/b-i.1.3", "https://shopee.com.br/c-i.1.4"),
    ) { base, calls ->
        assertEquals(2, client(base, model = "openai/gpt-oss-20b").searchInDomain("shopee.com.br", "x", 2).size)
        assertEquals("openai/gpt-oss-20b", mapper.readTree(calls.single().body)["model"].asText())
    }

    @Test
    fun `aceita tambem citacoes url_citation no formato OpenAI`() {
        val root = mapper.readTree("{\"choices\":[{\"message\":{\"content\":\"x\",\"annotations\":[{\"type\":\"url_citation\",\"url_citation\":{\"url\":\"https://a.com/p\",\"title\":\"A\"}}]}}]}")
        assertEquals(listOf("https://a.com/p"), GroqProductSearch.parseSources(root).map { it.url })
    }

    @Test
    fun `resposta sem ferramenta executada e falha, nao produto ausente`() =
        withServer(200 to "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"Procure na Amazon.\"}}]}") { base, _ ->
            val e = assertThrows<IllegalStateException> { client(base).searchInDomain("amazon.com.br", "x", 3) }
            assertTrue(e.message!!.contains("não pesquisou na web"), e.message)
        }

    @Test
    fun `busca que rodou sem fontes conhecidas volta vazia`() = withServer(reply()) { base, _ ->
        assertEquals(emptyList<SearchHit>(), client(base).searchInDomain("amazon.com.br", "x", 3))
    }

    @Test
    fun `erro e limite de uso vem do cliente de chat, com motivo e nova tentativa`() {
        withServer(401 to "{\"error\":{\"message\":\"Invalid API Key\",\"type\":\"invalid_request_error\"}}") { base, calls ->
            val e = assertThrows<IllegalStateException> { client(base).searchInDomain("amazon.com.br", "x", 3) }
            assertTrue(e.message!!.contains("401") && e.message!!.contains("Invalid API Key"), e.message)
            assertEquals(1, calls.size)
        }
        withServer(429 to "{\"error\":{\"message\":\"rate\"}}", reply("https://www.amazon.com.br/dp/B0AAAAAAA1")) { base, calls ->
            assertEquals(1, client(base).searchInDomain("amazon.com.br", "x", 3).size)
            assertEquals(2, calls.size)
        }
    }

    @Test
    fun `sem chave a busca nao roda, e imagem nao existe nesse provedor`() = withServer(reply()) { base, calls ->
        assertThrows<SearchNotConfiguredException> { client(base, key = "").searchInDomain("amazon.com.br", "x", 3) }
        assertTrue(calls.isEmpty())
        assertEquals(emptyList<SearchHit>(), client(base).visualSearch(VisualQuery("http://x/m", ByteArray(1)), 5))
    }
}
