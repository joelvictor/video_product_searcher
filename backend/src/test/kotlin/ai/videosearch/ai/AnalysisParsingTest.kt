package ai.videosearch.ai

import ai.videosearch.search.ProductSearch
import ai.videosearch.search.ConfiguredSearch
import ai.videosearch.search.SearchHit
import ai.videosearch.search.VisualQuery
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AnalysisParsingTest {
    private val mapper = ObjectMapper()

    private val itemsJson = """{"spoken_summary":"fala do sérum","screen_text":null,"items":[
        {"label":"Sérum Vitamina C","brand":"Principia","search_query":"serum vitamina c principia","layer":"PRIMARY_FOCUS",
         "detection_type":"EXACT_BRANDED_PRODUCT","category":"beleza","frame_index":2,"box_2d":[100,200,500,600],"confidence":0.91,"evidence":["AUDIO","VISION_OCR"]},
        {"label":"","search_query":"x","layer":"SCENE_ITEM","detection_type":"VISUAL_FASHION_ITEM","frame_index":0,"box_2d":[],"confidence":0.3}]}"""

    @Test
    fun `o prompt proibe marca inventada e manda item sem marca legivel para a busca por imagem`() {
        val rules = AnalysisPrompt.RULES
        // a fala é transcrita e erra palavras ("puma", "innova"): marca só vale se estiver legível no produto ou na tela
        assertTrue(rules.contains("legível"), rules)
        assertTrue(rules.contains("transcrição"), rules)
        assertTrue(rules.contains("brand=null"), rules)
        assertTrue(rules.contains("VISUAL_FASHION_ITEM para todo item sem marca legível"), rules)
    }

    @Test
    fun `Gemini converte a resposta em itens e ignora item sem nome`() {
        val root = mapper.readTree(mapper.writeValueAsString(mapOf("candidates" to listOf(mapOf("content" to mapOf("parts" to listOf(mapOf("text" to itemsJson))))))))
        val r = GeminiProductAnalyzer.parseResponse(mapper, root)
        assertEquals(1, r.items.size)
        assertEquals("Principia", r.items[0].brand)
        assertEquals(2, r.items[0].frameIndex)
        assertEquals(listOf(100, 200, 500, 600), r.items[0].box)
        assertEquals("fala do sérum", r.spokenSummary)
        assertNull(r.screenText)
    }

    @Test
    fun `DeepSeek converte a resposta do chat, mesmo com bloco de codigo`() {
        val fenced = "```json\n$itemsJson\n```"
        val root = mapper.readTree(mapper.writeValueAsString(mapOf("choices" to listOf(mapOf("message" to mapOf("content" to fenced))))))
        val r = DeepSeekProductAnalyzer.parseResponse(mapper, root)
        assertEquals(listOf("Sérum Vitamina C"), r.items.map { it.label })
    }

    @Test
    fun `resposta vazia nao quebra`() {
        assertEquals(0, DeepSeekProductAnalyzer.parseResponse(mapper, mapper.readTree("{}")).items.size)
        assertEquals(0, GeminiProductAnalyzer.parseResponse(mapper, mapper.readTree("{}")).items.size)
    }

    @Test
    fun `contexto do prompt leva transcricao, legenda e aviso do modo manual`() {
        val ctx = AnalysisPrompt.context(AnalysisInput(emptyList(), transcript = "[00:05] esse tênis é da Nike", caption = "meu look", userSelected = true))
        assert(ctx.contains("esse tênis é da Nike"))
        assert(ctx.contains("meu look"))
        assert(ctx.contains("escolhidos pelo usuário"))
    }

    private class StubAnalyzer : ProductAnalyzer {
        override fun analyze(input: AnalysisInput) = AnalysisResult(emptyList())
        override fun transcribe(audio: ByteArray, mimeType: String) = ""
    }

    private class StubSearch : ProductSearch {
        override fun searchInDomain(domain: String, query: String, limit: Int) = emptyList<SearchHit>()
        override fun visualSearch(image: VisualQuery, limit: Int) = emptyList<SearchHit>()
    }

    @Test
    fun `Alibaba exige a palavra json no prompt e o pensamento desligado no modo JSON`() {
        // sem "json" no prompt a DashScope recusa o modo JSON; com enable_thinking ligado também
        assertTrue((AnalysisPrompt.RULES + AnalysisPrompt.JSON_FORMAT).contains("json", ignoreCase = true))
        assertEquals(mapOf("enable_thinking" to false), DeepSeekProductAnalyzer.extraParams(ChatEndpoint("https://dashscope-intl.aliyuncs.com/compatible-mode/v1", "m", "k")))
        assertEquals(emptyMap<String, Any>(), DeepSeekProductAnalyzer.extraParams(ChatEndpoint("https://api.deepseek.com", "m", "k")))
    }

    @Test
    fun `Groq aceita no maximo 3 imagens por pedido, os outros nao limitam`() {
        assertEquals(3, DeepSeekProductAnalyzer.framesPerCall(ChatEndpoint("https://api.groq.com/openai/v1", "m", "k")))
        assertEquals(Int.MAX_VALUE, DeepSeekProductAnalyzer.framesPerCall(ChatEndpoint("https://api.deepseek.com", "m", "k")))
        assertEquals(Int.MAX_VALUE, DeepSeekProductAnalyzer.framesPerCall(ChatEndpoint("https://api.tokenlab.amd.com/v1", "m", "k")))
    }

    @Test
    fun `provedores sao escolhidos por configuracao`() {
        val g = StubAnalyzer(); val d = StubAnalyzer()
        assertSame(g, ConfiguredAnalyzer.select("gemini", g, d))
        assertSame(d, ConfiguredAnalyzer.select(" DeepSeek ", g, d))
        // a AMD fala o formato OpenAI: usa o mesmo analisador do DeepSeek, só muda o endpoint
        assertSame(d, ConfiguredAnalyzer.select("amd", g, d))
        // o Alibaba também fala o formato OpenAI (modo compatível da DashScope)
        assertSame(d, ConfiguredAnalyzer.select("alibaba", g, d))
        assertSame(d, ConfiguredAnalyzer.select("groq", g, d))
        assertThrows(IllegalArgumentException::class.java) { ConfiguredAnalyzer.select("xyz", g, d) }

        val s = StubSearch(); val b = StubSearch(); val ds = StubSearch(); val al = StubSearch(); val gq = StubSearch()
        assertSame(s, ConfiguredSearch.select("serpapi", s, b, ds, al, gq))
        assertSame(b, ConfiguredSearch.select("Brave", s, b, ds, al, gq))
        assertSame(ds, ConfiguredSearch.select("deepseek", s, b, ds, al, gq))
        // a AMD usa a mesma busca do DeepSeek (mesmo pedido, outro endpoint)
        assertSame(ds, ConfiguredSearch.select("amd", s, b, ds, al, gq))
        assertSame(al, ConfiguredSearch.select(" Alibaba ", s, b, ds, al, gq))
        assertSame(gq, ConfiguredSearch.select("groq", s, b, ds, al, gq))
        assertThrows(IllegalArgumentException::class.java) { ConfiguredSearch.select("bing", s, b, ds, al, gq) }
    }
}
