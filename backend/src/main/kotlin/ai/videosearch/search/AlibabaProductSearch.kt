package ai.videosearch.search

import ai.videosearch.ai.DeepSeekClient
import ai.videosearch.settings.RuntimeSettings
import ai.videosearch.settings.Setting
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Typed
import jakarta.inject.Inject
import org.jboss.logging.Logger
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.Base64

/**
 * Busca na web pelos modelos Qwen (e DeepSeek hospedado) do Alibaba Cloud Model Studio, com `enable_search`.
 * O modo compatível com a OpenAI não devolve as fontes da busca ("does not support returning search sources"),
 * então a busca usa a API nativa da DashScope com `enable_source`, que devolve `search_info.search_results[]`.
 * Como nos outros provedores, só valem as fontes devolvidas pela busca, nunca URLs escritas pelo modelo, e o filtro
 * por loja é feito aqui pelo host. A busca por imagem usa um modelo multimodal (Qwen 3.5 em diante) no endpoint
 * multimodal da API nativa, que só faz busca na web por streaming (SSE).
 * Referência: https://www.alibabacloud.com/help/en/model-studio/web-search
 */
@ApplicationScoped
@Typed(AlibabaProductSearch::class)
class AlibabaProductSearch : ProductSearch {
    private val log = Logger.getLogger(AlibabaProductSearch::class.java)
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

    @Inject lateinit var mapper: ObjectMapper

    @Inject lateinit var settings: RuntimeSettings

    /** Espera entre tentativas após limite de uso (429) ou instabilidade (503). A DashScope não manda `Retry-After`. */
    var retryWaitMillis = 2000L

    override fun searchInDomain(domain: String, query: String, limit: Int): List<SearchHit> {
        val key = settings.get(Setting.ALIBABA_KEY).trim()
        if (key.isEmpty()) throw SearchNotConfiguredException("Chave do Alibaba Cloud não configurada")
        val model = settings.get(Setting.SEARCH_ALIBABA_MODEL).trim().ifEmpty { Setting.SEARCH_ALIBABA_MODEL.default }
        val prompt = "Pesquise na loja online $domain (site:$domain) a página de compra deste produto: $query. " +
            "Quero páginas de produto do Brasil nesse domínio, não artigos ou resenhas."
        val root = post(nativeUrl(settings.get(Setting.ALIBABA_BASE_URL)), key, requestBody(model, prompt), model)
        log.infof("busca Alibaba em %s: %s", domain, describeUsage(root.path("usage")))
        return parseSources(root).filter { hostMatchesDomain(hostOf(it.url), domain) }.take(limit)
    }

    /**
     * Busca pela imagem: o modelo multimodal vê o recorte e pesquisa na web, e as fontes que a busca devolve (de
     * qualquer site) vão para quem chama filtrar pelas lojas. Só por streaming; a estratégia `turbo` vale para todos
     * os modelos multimodais, e `agent` não existe na API multimodal de vários deles.
     */
    override fun visualSearch(image: VisualQuery, limit: Int): List<SearchHit> {
        val key = settings.get(Setting.ALIBABA_KEY).trim()
        if (key.isEmpty()) throw SearchNotConfiguredException("Chave do Alibaba Cloud não configurada")
        val model = settings.get(Setting.SEARCH_ALIBABA_VISUAL_MODEL).trim().ifEmpty { Setting.SEARCH_ALIBABA_VISUAL_MODEL.default }
        val dataUrl = "data:image/jpeg;base64,${Base64.getEncoder().encodeToString(image.jpeg)}"
        val prompt = ProductPrompts.visual(image)
        val raw = send(multimodalUrl(settings.get(Setting.ALIBABA_BASE_URL)), key, visualRequestBody(model, dataUrl, prompt), model, stream = true)
        val parsed = parseStream(mapper, raw)
        log.infof(
            "busca Alibaba por imagem: %s; %d fontes de %s",
            describeUsage(parsed.usage), parsed.hits.size, parsed.hits.mapNotNull { hostOf(it.url) }.distinct().joinToString(", ").ifEmpty { "nenhum site" },
        )
        return parsed.hits.take(limit)
    }

    private fun post(url: String, key: String, body: Map<String, Any>, model: String): JsonNode =
        mapper.readTree(send(url, key, body, model, stream = false))

    /** Devolve o corpo da resposta; no streaming, o texto SSE inteiro. Repete em limite de uso (429) e instabilidade (503). */
    private fun send(url: String, key: String, body: Map<String, Any>, model: String, stream: Boolean): String {
        val req = HttpRequest.newBuilder(URI(url))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer $key")
            .apply { if (stream) header("X-DashScope-SSE", "enable") }
            .timeout(Duration.ofSeconds(if (stream) 120 else 90))
            .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
            .build()
        var res = http.send(req, HttpResponse.BodyHandlers.ofString())
        var retries = 0
        while (res.statusCode() in RETRYABLE && retries < MAX_RETRIES) {
            log.warnf("%s -> %d, nova tentativa (%d/%d)", req.uri().host, res.statusCode(), retries + 1, MAX_RETRIES)
            Thread.sleep(retryWaitMillis)
            retries++
            res = http.send(req, HttpResponse.BodyHandlers.ofString())
        }
        if (res.statusCode() !in 200..299) {
            log.warnf("%s -> %d %s", req.uri().host, res.statusCode(), res.body().take(300))
            val why = DeepSeekClient.providerMessage(mapper, res.body())
            error("${req.uri().host} respondeu ${res.statusCode()}" + (why?.let { ": $it" } ?: "") + hint(res.statusCode(), why, model))
        }
        return res.body()
    }

    companion object {
        /**
         * Modelo multimodal (ex.: DeepSeek V4.1, Qwen 3.5 em diante) com busca só atende o endpoint multimodal, por
         * streaming; no endpoint de texto a DashScope responde "url error". A busca usa o de texto.
         */
        fun hint(status: Int, why: String?, model: String): String =
            if (status == 400 && why?.contains("url error", ignoreCase = true) == true) {
                " (o modelo $model provavelmente não atende a busca por texto: use um modelo de texto, como qwen-plus, em Configurações)"
            } else ""

        private val RETRYABLE = setOf(429, 503)
        private const val MAX_RETRIES = 2

        /** A API nativa mora no mesmo host da URL compatível (domínio antigo ou por workspace). */
        fun nativeUrl(compatibleBase: String): String {
            val uri = URI(compatibleBase.trim())
            return "${uri.scheme}://${uri.authority}/api/v1/services/aigc/text-generation/generation"
        }

        /** O endpoint multimodal mora no mesmo host do de texto. */
        fun multimodalUrl(compatibleBase: String): String {
            val uri = URI(compatibleBase.trim())
            return "${uri.scheme}://${uri.authority}/api/v1/services/aigc/multimodal-generation/generation"
        }

        fun visualRequestBody(model: String, imageDataUrl: String, prompt: String): Map<String, Any> = mapOf(
            "model" to model,
            "input" to mapOf(
                "messages" to listOf(mapOf("role" to "user", "content" to listOf(mapOf("image" to imageDataUrl), mapOf("text" to prompt)))),
            ),
            "parameters" to mapOf(
                "enable_search" to true,
                "search_options" to mapOf("search_strategy" to "turbo", "enable_source" to true),
                // cada pedaço do streaming traz só o que é novo
                "incremental_output" to true,
            ),
        )

        class Streamed(val hits: List<SearchHit>, val usage: JsonNode)

        /**
         * Lê o streaming SSE (`data:{json}` por pedaço). As fontes vêm em `output.search_info` de algum pedaço (a
         * documentação não diz qual), então junta as de todos, sem repetir. Nenhum pedaço com `search_info` é falha da
         * busca (o modelo respondeu sem pesquisar); o consumo vale o do último pedaço, que acumula.
         */
        fun parseStream(mapper: ObjectMapper, body: String): Streamed {
            val hits = LinkedHashMap<String, SearchHit>()
            var searched = false
            var usage: JsonNode = mapper.missingNode()
            for (line in body.lineSequence()) {
                if (!line.startsWith("data:")) continue
                val payload = line.removePrefix("data:").trim()
                if (payload.isEmpty() || payload == "[DONE]") continue
                val node = runCatching { mapper.readTree(payload) }.getOrNull() ?: continue
                if (node.path("code").asText("").isNotEmpty() && !node.has("output")) {
                    error("A API do Alibaba recusou a busca: ${node.path("message").asText(node.path("code").asText()).take(200)}")
                }
                node.path("usage").takeIf { !it.isMissingNode && !it.isNull }?.let { usage = it }
                val info = node.path("output").path("search_info")
                if (!info.isMissingNode && !info.isNull) {
                    searched = true
                    collect(info, hits)
                }
            }
            if (!searched) error(NOT_SEARCHED)
            return Streamed(hits.values.toList(), usage)
        }

        private const val NOT_SEARCHED = "O modelo não pesquisou na web (respondeu sem busca). Tente outro modelo de busca em Configurações."

        private fun collect(info: JsonNode, into: MutableMap<String, SearchHit>) {
            for (r in info.path("search_results")) {
                val url = r.path("url").asText("").takeIf { it.startsWith("http") } ?: continue
                into.putIfAbsent(url, SearchHit(title = r.path("title").asText(""), url = url))
            }
        }

        fun requestBody(model: String, prompt: String): Map<String, Any> = mapOf(
            "model" to model,
            "input" to mapOf("messages" to listOf(mapOf("role" to "user", "content" to prompt))),
            "parameters" to mapOf(
                "result_format" to "message",
                // vários modelos (Qwen 3.x) vêm com o pensamento ligado, e nele a busca na web só aceita streaming
                "enable_thinking" to false,
                "enable_search" to true,
                // `enable_source` é o que faz a resposta trazer os links. `agent` faz a busca com pensamento, que a DashScope
                // só aceita por streaming ("Non-streaming mode does not support Web Search in thinking mode"); `turbo` não.
                "search_options" to mapOf("search_strategy" to "turbo", "enable_source" to true),
            ),
        )

        /**
         * `search_info` ausente significa que o modelo respondeu sem pesquisar: é falha da busca, não "a loja não tem o
         * produto". Com `search_info` e a lista vazia, a busca rodou e não achou nada.
         */
        fun parseSources(root: JsonNode): List<SearchHit> {
            val info = root.path("output").path("search_info")
            if (info.isMissingNode || info.isNull) error(NOT_SEARCHED)
            return LinkedHashMap<String, SearchHit>().also { collect(info, it) }.values.toList()
        }

        /** Consumo da chamada (`usage` da API nativa) para o log. */
        fun describeUsage(usage: JsonNode): String {
            if (!usage.has("input_tokens") && !usage.has("output_tokens")) return "consumo de tokens não informado pelo provedor"
            val input = usage.path("input_tokens").asLong(0)
            val output = usage.path("output_tokens").asLong(0)
            val searches = usage.path("plugins").path("search").path("count").asLong(0)
            return "${input + output} tokens (entrada $input, saída $output)" + if (searches > 0) ", $searches ${if (searches == 1L) "busca" else "buscas"} na web" else ""
        }
    }
}
