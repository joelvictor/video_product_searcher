package ai.videosearch.ai

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import ai.videosearch.settings.RuntimeSettings
import ai.videosearch.settings.Setting
import org.jboss.logging.Logger
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * Um endpoint `/chat/completions` no formato da OpenAI: a API oficial do DeepSeek ou qualquer provedor que sirva
 * o modelo pela mesma interface (OpenRouter, Together, Fireworks, Groq, Azure, vLLM, Ollama...).
 * [baseUrl] é tudo o que vem antes de `/chat/completions`.
 */
data class ChatEndpoint(val baseUrl: String, val model: String, val apiKey: String) {
    val url: URI get() = URI("${baseUrl.trim().trimEnd('/')}/chat/completions")

    /** Com chave, ou sem chave num servidor próprio (vLLM, Ollama) que não a exige. Os serviços na nuvem sempre exigem. */
    val configured get() = apiKey.isNotBlank() || !(isOfficial || isAmd || isAlibaba || isGroq)

    val isOfficial get() = sameHost(baseUrl, DEEPSEEK_BASE_URL)

    /** AMD (Token Lab ou Token Factory): não aceita o campo `thinking` e não documenta busca na web. */
    val isAmd get() = sameHost(baseUrl, AMD_BASE_URL) || sameHost(baseUrl, AMD_TOKEN_FACTORY_URL)

    /** Alibaba Cloud Model Studio (DashScope): endereços `*.aliyuncs.com`, modo compatível com a OpenAI. */
    val isAlibaba get() = runCatching { URI(baseUrl.trim()).host.orEmpty().lowercase().let { it == "aliyuncs.com" || it.endsWith(".aliyuncs.com") } }.getOrDefault(false)

    /** Groq (`api.groq.com`), no formato da OpenAI. */
    val isGroq get() = runCatching { URI(baseUrl.trim()).host.orEmpty().lowercase() == "api.groq.com" }.getOrDefault(false)

    override fun toString() = "ChatEndpoint($url, $model)" // nunca imprime a chave

    companion object {
        const val DEEPSEEK_BASE_URL = "https://api.deepseek.com"
        /** AMD Token Lab (chaves `tl-`, AMD AI Developer Program): o padrão do provedor "amd". */
        const val AMD_BASE_URL = "https://api.tokenlab.amd.com/v1"

        /** AMD Radeon Cloud Token Factory (chaves `rc-`, só no site da AMD China): outro serviço, também aceito. */
        const val AMD_TOKEN_FACTORY_URL = "https://developer.amd.com.cn/radeon/api/v1"

        fun sameHost(a: String, b: String): Boolean =
            runCatching { URI(a.trim()).host.equals(URI(b.trim()).host, ignoreCase = true) }.getOrDefault(false)

        /**
         * A busca pode usar outro provedor que a análise. Os campos vazios herdam da análise, mas a chave só é
         * herdada quando a busca vai para o mesmo host: a chave de um provedor nunca é enviada a outro.
         */
        fun forSearch(analysis: ChatEndpoint, baseUrl: String?, model: String?, apiKey: String?): ChatEndpoint {
            val base = baseUrl?.takeIf { it.isNotBlank() } ?: analysis.baseUrl
            val key = apiKey?.takeIf { it.isNotBlank() } ?: if (sameHost(base, analysis.baseUrl)) analysis.apiKey else ""
            return ChatEndpoint(base, model?.takeIf { it.isNotBlank() } ?: analysis.model, key)
        }
    }
}

/** Chamada a `/chat/completions`, compartilhada pela análise de quadros e pela busca na web. */
@ApplicationScoped
class DeepSeekClient {
    private val log = Logger.getLogger(DeepSeekClient::class.java)
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

    @Inject lateinit var mapper: ObjectMapper

    @Inject lateinit var settings: RuntimeSettings

    /** Endpoint configurado em `ai.deepseek.*`. A busca herda daqui, mesmo quando a análise usa a AMD. */
    private val deepseek get() = ChatEndpoint(
        settings.get(Setting.AI_DEEPSEEK_BASE_URL), settings.get(Setting.AI_DEEPSEEK_MODEL), settings.get(Setting.AI_DEEPSEEK_KEY),
    )

    /** Endpoint da análise de quadros: o do provedor escolhido (DeepSeek, AMD Token Lab ou Alibaba Cloud). */
    val analysis get() = when (settings.get(Setting.AI_PROVIDER).trim().lowercase()) {
        "amd" -> amd
        "alibaba" -> ChatEndpoint(settings.get(Setting.ALIBABA_BASE_URL), settings.get(Setting.AI_ALIBABA_MODEL), settings.get(Setting.ALIBABA_KEY))
        "groq" -> ChatEndpoint(settings.get(Setting.GROQ_BASE_URL), settings.get(Setting.AI_GROQ_MODEL), settings.get(Setting.GROQ_KEY))
        else -> deepseek
    }

    /** Groq com busca na web: o modelo gpt-oss (`search.groq.model`), com a mesma chave e endereço da Groq. */
    val groqSearch get() = ChatEndpoint(settings.get(Setting.GROQ_BASE_URL), settings.get(Setting.SEARCH_GROQ_MODEL), settings.get(Setting.GROQ_KEY))

    /** AMD Token Lab (`ai.amd.*`): serve a análise e, se escolhida, a busca. */
    private val amd get() = ChatEndpoint(settings.get(Setting.AI_AMD_BASE_URL), settings.get(Setting.AI_AMD_MODEL), settings.get(Setting.AI_AMD_KEY))

    /**
     * Endpoint da busca na web. Com a busca em "amd", o da AMD (a chave dela só vai para o host dela). Nos outros casos
     * herda do DeepSeek o que não for definido, nunca da AMD: a chave de um provedor não vai para outro host.
     */
    val search get() =
        if (settings.get(Setting.SEARCH_PROVIDER).trim().equals("amd", ignoreCase = true)) amd
        else ChatEndpoint.forSearch(
        deepseek, settings.get(Setting.SEARCH_DEEPSEEK_BASE_URL), settings.get(Setting.SEARCH_DEEPSEEK_MODEL), settings.get(Setting.SEARCH_DEEPSEEK_KEY),
    )

    fun chat(endpoint: ChatEndpoint, body: Map<String, Any>, timeout: Duration = Duration.ofSeconds(120)): JsonNode {
        check(endpoint.configured) { "IA não configurada: informe a chave do DeepSeek em Configurações." }
        val req = HttpRequest.newBuilder(endpoint.url)
            .header("Content-Type", "application/json")
            .apply { if (endpoint.apiKey.isNotBlank()) header("Authorization", "Bearer ${endpoint.apiKey}") }
            .timeout(timeout)
            .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(mapOf("model" to endpoint.model) + body))).build()
        var res = http.send(req, HttpResponse.BodyHandlers.ofString())
        // limite de uso (429) e instabilidade (502/503) passam: espera o que o provedor pediu e tenta de novo
        var retries = 0
        while (res.statusCode() in RETRYABLE && retries < MAX_RETRIES) {
            val wait = retryAfterSeconds(res.headers().firstValue("Retry-After").orElse(null))
            log.warnf("%s -> %d, nova tentativa em %ds (%d/%d)", endpoint.url.host, res.statusCode(), wait, retries + 1, MAX_RETRIES)
            Thread.sleep(wait * 1000L)
            retries++
            res = http.send(req, HttpResponse.BodyHandlers.ofString())
        }
        if (res.statusCode() !in 200..299) {
            log.warnf("%s -> %d %s", endpoint.url.host, res.statusCode(), res.body().take(300))
            error("${endpoint.url.host} respondeu ${res.statusCode()}" + (providerMessage(mapper, res.body())?.let { ": $it" } ?: ""))
        }
        return mapper.readTree(res.body())
    }

    companion object {
        private val RETRYABLE = setOf(429, 502, 503)
        private const val MAX_RETRIES = 2

        /** Segundos do `Retry-After` (só o formato numérico), entre 0 e 30; sem o cabeçalho, 5. */
        fun retryAfterSeconds(header: String?): Long = header?.trim()?.toLongOrNull()?.coerceIn(0, 30) ?: 5

        /** Motivo que o provedor deu para recusar (`error.message`), curto, para aparecer no aviso da busca e não só no log. */
        fun providerMessage(mapper: ObjectMapper, body: String): String? = runCatching {
            val root = mapper.readTree(body)
            // formato OpenAI (`error`), ou o da plataforma da AMD (`detail`, texto ou com `error`/`message` dentro)
            val detail = root.path("detail")
            listOf(root.path("error"), detail.path("error"), detail, root.path("message"))
                .firstNotNullOfOrNull { n ->
                    val text = when {
                        n.isObject -> n.path("message").asText("")
                        n.isTextual -> n.asText("")
                        else -> ""
                    }.trim()
                    text.takeIf { it.isNotEmpty() }
                }?.take(200)
        }.getOrNull()
    }
}
