package ai.videosearch.ai

import ai.videosearch.settings.RuntimeSettings
import ai.videosearch.settings.Setting
import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress

class ChatEndpointTest {
    private val official = ChatEndpoint("https://api.deepseek.com", "deepseek-flash", "sk-oficial")

    @Test
    fun `erro do provedor traz a mensagem dele, curta, para aparecer no aviso da busca`() {
        val mapper = ObjectMapper()
        val body = """{"error":{"message":"No active plan was found on this account and the wallet balance can't cover this model","type":"x"}}"""
        assertEquals("No active plan was found on this account and the wallet balance can't cover this model", DeepSeekClient.providerMessage(mapper, body))
        assertEquals("sem plano", DeepSeekClient.providerMessage(mapper, """{"error":"sem plano"}"""))
        assertEquals(200, DeepSeekClient.providerMessage(mapper, """{"error":{"message":"${"a".repeat(500)}"}}""")!!.length)
        // a AMD embrulha erros da plataforma em {"detail": ...}: texto simples, ou o erro no formato OpenAI dentro dele
        assertEquals("Invalid bearer token", DeepSeekClient.providerMessage(mapper, """{"detail":"Invalid bearer token"}"""))
        assertEquals("sem cota", DeepSeekClient.providerMessage(mapper, """{"detail":{"error":{"message":"sem cota"}}}"""))
        assertEquals("sem acesso", DeepSeekClient.providerMessage(mapper, """{"detail":{"message":"sem acesso"}}"""))
        // API nativa do Alibaba: {"code": ..., "message": ...} na raiz
        assertEquals("Invalid API-key provided.", DeepSeekClient.providerMessage(mapper, """{"code":"InvalidApiKey","message":"Invalid API-key provided.","request_id":"r"}"""))
        assertNull(DeepSeekClient.providerMessage(mapper, "<html>502 Bad Gateway</html>"))
        assertNull(DeepSeekClient.providerMessage(mapper, ""))
    }

    private fun clientWith(values: Map<Setting, String>) = DeepSeekClient().apply {
        mapper = ObjectMapper()
        settings = object : RuntimeSettings() { override fun get(s: Setting) = values[s] ?: s.default }
    }

    @Test
    fun `provedor AMD usa o endpoint e o modelo da AMD, sem mexer na busca`() {
        val values = mapOf(
            Setting.AI_PROVIDER to "amd",
            Setting.AI_AMD_KEY to "tl-abc",
            Setting.AI_DEEPSEEK_KEY to "sk-deep",
            Setting.AI_DEEPSEEK_MODEL to "deepseek-flash",
        )
        val client = clientWith(values)
        assertEquals(ChatEndpoint("https://api.tokenlab.amd.com/v1", "DeepSeek-V4.1-Flash", "tl-abc"), client.analysis)
        // a busca herda do DeepSeek, nunca da AMD: a ferramenta deepseek_web_search não existe lá e a chave não vai a outro host
        assertEquals(ChatEndpoint("https://api.deepseek.com", "deepseek-flash", "sk-deep"), client.search)
        assertEquals(ChatEndpoint("https://api.deepseek.com", "deepseek-flash", "sk-deep"), clientWith(values + (Setting.AI_PROVIDER to "deepseek")).analysis)
    }

    @Test
    fun `busca pela AMD usa o endpoint e a chave da AMD, e so quando escolhida`() {
        val values = mapOf(
            Setting.SEARCH_PROVIDER to "amd",
            Setting.AI_AMD_KEY to "tl-abc",
            Setting.AI_DEEPSEEK_KEY to "sk-deep",
            Setting.SEARCH_DEEPSEEK_KEY to "sk-busca",
        )
        val amd = ChatEndpoint("https://api.tokenlab.amd.com/v1", "DeepSeek-V4.1-Flash", "tl-abc")
        assertEquals(amd, clientWith(values).search)
        assertTrue(clientWith(values).search.isAmd)
        // com outro provedor de busca, a AMD nunca entra
        val deepseek = clientWith(values + (Setting.SEARCH_PROVIDER to "deepseek")).search
        assertFalse(deepseek.isAmd)
        assertEquals("sk-busca", deepseek.apiKey)
    }

    @Test
    fun `provedor Alibaba usa o endpoint, a chave e o modelo de analise do Alibaba`() {
        val values = mapOf(
            Setting.AI_PROVIDER to "alibaba",
            Setting.ALIBABA_KEY to "sk-ali",
            Setting.AI_DEEPSEEK_KEY to "sk-deep",
        )
        val client = clientWith(values)
        assertEquals(ChatEndpoint("https://dashscope-intl.aliyuncs.com/compatible-mode/v1", "qwen3-vl-plus", "sk-ali"), client.analysis)
        assertTrue(client.analysis.isAlibaba)
        assertEquals(
            "qwen3.7-plus",
            clientWith(values + (Setting.AI_ALIBABA_MODEL to "qwen3.7-plus")).analysis.model,
        )
        // a busca por DeepSeek nunca herda do Alibaba
        assertEquals(ChatEndpoint("https://api.deepseek.com", "deepseek-flash", "sk-deep"), client.search)
    }

    @Test
    fun `sem chave, Alibaba e AMD nao contam como configurados (so servidor proprio pode ficar sem)`() {
        assertFalse(ChatEndpoint("https://dashscope-intl.aliyuncs.com/compatible-mode/v1", "m", "").configured)
        assertFalse(ChatEndpoint("https://api.tokenlab.amd.com/v1", "m", "").configured)
        assertTrue(ChatEndpoint("https://dashscope-intl.aliyuncs.com/compatible-mode/v1", "m", "sk-x").configured)
        assertFalse(ChatEndpoint("https://dashscope-intl.aliyuncs.com.evil.example/v1", "m", "k").isAlibaba)
        assertTrue(ChatEndpoint("https://ws1.ap-southeast-1.maas.aliyuncs.com/compatible-mode/v1", "m", "k").isAlibaba)
    }

    @Test
    fun `provedor Groq usa o endpoint, a chave e o modelo de visao da Groq`() {
        val values = mapOf(Setting.AI_PROVIDER to "groq", Setting.GROQ_KEY to "gsk_abc", Setting.AI_DEEPSEEK_KEY to "sk-deep")
        val client = clientWith(values)
        assertEquals(ChatEndpoint("https://api.groq.com/openai/v1", "qwen/qwen3.8-27b", "gsk_abc"), client.analysis)
        assertTrue(client.analysis.isGroq)
        // a busca por DeepSeek nunca herda da Groq
        assertEquals(ChatEndpoint("https://api.deepseek.com", "deepseek-flash", "sk-deep"), client.search)
        assertFalse(ChatEndpoint("https://api.groq.com.evil.example/v1", "m", "k").isGroq)
        assertFalse(ChatEndpoint("https://api.groq.com/openai/v1", "m", "").configured)
    }

    @Test
    fun `busca pela Groq usa o modelo com busca da Groq`() {
        val values = mapOf(Setting.SEARCH_PROVIDER to "groq", Setting.GROQ_KEY to "gsk_abc")
        assertEquals(ChatEndpoint("https://api.groq.com/openai/v1", "openai/gpt-oss-120b", "gsk_abc"), clientWith(values).groqSearch)
    }

    @Test
    fun `Token Lab e Token Factory da AMD sao reconhecidos como AMD, e outros hosts nao`() {
        assertTrue(ChatEndpoint("https://api.tokenlab.amd.com/v1", "m", "k").isAmd)
        assertTrue(ChatEndpoint("https://developer.amd.com.cn/radeon/api/v1", "m", "k").isAmd)
        assertFalse(ChatEndpoint("https://api.deepseek.com", "m", "k").isAmd)
        assertFalse(ChatEndpoint("https://tokenlab.amd.com.evil.example/v1", "m", "k").isAmd)
    }

    @Test
    fun `limite de uso e instabilidade do provedor sao repetidos respeitando o Retry-After`() {
        val statuses = ArrayDeque(listOf(429, 503, 200))
        var calls = 0
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            calls++
            ex.requestBody.readAllBytes()
            val status = statuses.removeFirst()
            val out = (if (status == 200) """{"choices":[{"message":{"content":"ok"}}]}""" else """{"error":{"message":"limite"}}""").toByteArray()
            if (status != 200) ex.responseHeaders.add("Retry-After", "0")
            ex.sendResponseHeaders(status, out.size.toLong())
            ex.responseBody.use { it.write(out) }
        }
        server.start()
        try {
            val client = clientWith(emptyMap())
            val res = client.chat(ChatEndpoint("http://127.0.0.1:${server.address.port}/v1", "m", "k"), mapOf("messages" to emptyList<Any>()))
            assertEquals("ok", res.path("choices").path(0).path("message").path("content").asText())
            assertEquals(3, calls)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `erro que nao e passageiro nao e repetido`() {
        var calls = 0
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            calls++
            ex.requestBody.readAllBytes()
            val out = """{"error":{"message":"Requested model x not supported"}}""".toByteArray()
            ex.sendResponseHeaders(400, out.size.toLong())
            ex.responseBody.use { it.write(out) }
        }
        server.start()
        try {
            val e = org.junit.jupiter.api.assertThrows<IllegalStateException> {
                clientWith(emptyMap()).chat(ChatEndpoint("http://127.0.0.1:${server.address.port}/v1", "m", "k"), mapOf("messages" to emptyList<Any>()))
            }
            assertTrue(e.message!!.contains("400") && e.message!!.contains("not supported"), e.message)
            assertEquals(1, calls)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `monta a URL de chat a partir da base de qualquer provedor`() {
        assertEquals("https://api.deepseek.com/chat/completions", official.url.toString())
        assertEquals("https://openrouter.ai/api/v1/chat/completions", ChatEndpoint("https://openrouter.ai/api/v1/", "m", "k").url.toString())
    }

    @Test
    fun `sem chave so vale para servidor proprio`() {
        assertFalse(ChatEndpoint("https://api.deepseek.com", "m", "").configured)
        assertTrue(ChatEndpoint("http://ollama:11434/v1", "deepseek-r1", "").configured)
        assertTrue(official.configured)
    }

    @Test
    fun `busca herda da analise e nunca leva a chave para outro host`() {
        assertEquals(official, ChatEndpoint.forSearch(official, null, "", null))

        val other = ChatEndpoint.forSearch(official, "https://openrouter.ai/api/v1", null, null)
        assertEquals("deepseek-flash", other.model)
        assertEquals("", other.apiKey)

        val withKey = ChatEndpoint.forSearch(official, "https://openrouter.ai/api/v1", "deepseek/deepseek-chat", "sk-or")
        assertEquals(ChatEndpoint("https://openrouter.ai/api/v1", "deepseek/deepseek-chat", "sk-or"), withKey)

        val viaProxy = ChatEndpoint("https://openrouter.ai/api/v1", "deepseek/deepseek-chat", "sk-or")
        assertEquals("", ChatEndpoint.forSearch(viaProxy, "https://api.deepseek.com", "deepseek-flash", null).apiKey)
    }

    @Test
    fun `toString nao mostra a chave`() {
        assertFalse(official.toString().contains("sk-oficial"))
    }

    @Test
    fun `chama o provedor configurado com modelo e chave`() {
        val seen = mutableListOf<Triple<String, String?, String>>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            seen += Triple(ex.requestURI.path, ex.requestHeaders.getFirst("Authorization"), ex.requestBody.readAllBytes().decodeToString())
            val out = """{"choices":[{"message":{"content":"{}"}}]}""".toByteArray()
            ex.sendResponseHeaders(200, out.size.toLong())
            ex.responseBody.use { it.write(out) }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}/api/v1"
            val values = mapOf(
                Setting.AI_DEEPSEEK_KEY to "sk-teste",
                Setting.AI_DEEPSEEK_MODEL to "deepseek/deepseek-chat",
                Setting.AI_DEEPSEEK_BASE_URL to base,
            )
            val client = DeepSeekClient().apply {
                mapper = ObjectMapper()
                settings = object : RuntimeSettings() { override fun get(s: Setting) = values[s] ?: "" }
            }
            client.chat(client.analysis, mapOf("messages" to emptyList<Any>()))
            client.chat(ChatEndpoint(base, "local", ""), mapOf("messages" to emptyList<Any>()))

            assertEquals("/api/v1/chat/completions", seen[0].first)
            assertEquals("Bearer sk-teste", seen[0].second)
            assertEquals("deepseek/deepseek-chat", ObjectMapper().readTree(seen[0].third)["model"].asText())
            assertNull(seen[1].second)
            assertEquals("local", ObjectMapper().readTree(seen[1].third)["model"].asText())
        } finally {
            server.stop(0)
        }
    }
}
