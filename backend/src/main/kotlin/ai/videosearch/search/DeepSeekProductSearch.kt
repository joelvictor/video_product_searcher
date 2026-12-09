package ai.videosearch.search

import ai.videosearch.ai.DeepSeekClient
import com.fasterxml.jackson.databind.JsonNode
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Typed
import jakarta.inject.Inject
import org.jboss.logging.Logger
import java.util.Base64

/**
 * Busca pela ferramenta de servidor `deepseek_web_search` do DeepSeek (texto e imagem; a API não cobra por busca, só tokens).
 * A ferramenta não aceita filtro de domínio: a loja vai no pedido e os resultados são filtrados aqui pelo host,
 * do mesmo jeito que nos outros provedores. Só usamos as fontes que a ferramenta devolve, nunca URLs escritas pelo modelo.
 * A ferramenta existe na API do DeepSeek; um provedor que sirva só o modelo não faz a busca e volta sem fontes.
 * Por isso a busca tem endpoint próprio (`VPS_SEARCH_DEEPSEEK_*`), separado do da análise.
 * Referência: https://api-docs.deepseek.com/guides/web_tools
 */
@ApplicationScoped
@Typed(DeepSeekProductSearch::class)
class DeepSeekProductSearch : ProductSearch {
    private val log = Logger.getLogger(DeepSeekProductSearch::class.java)

    @Inject lateinit var client: DeepSeekClient

    @Volatile private var warned = false

    private fun endpoint() = client.search.also {
        if (!warned && !it.isOfficial) {
            warned = true
            log.warnf("busca DeepSeek em %s: o provedor precisa oferecer a ferramenta deepseek_web_search, senão a busca volta vazia", it.url.host)
        }
    }

    override fun searchInDomain(domain: String, query: String, limit: Int): List<SearchHit> {
        val endpoint = endpoint()
        if (!endpoint.configured) throw SearchNotConfiguredException("Busca DeepSeek sem chave ou endpoint configurado")
        val prompt = "Pesquise na loja online $domain (site:$domain) a página de compra deste produto: $query. " +
            "Quero páginas de produto do Brasil nesse domínio, não artigos ou resenhas."
        val root = client.chat(endpoint, requestBody(listOf(mapOf("type" to "text", "text" to prompt)), endpoint.isAmd))
        log.infof("busca DeepSeek em %s: %s", domain, describeUsage(root))
        ensureSearched(root)
        return parseSources(root).filter { hostMatchesDomain(hostOf(it.url), domain) }.take(limit)
    }

    override fun visualSearch(image: VisualQuery, limit: Int): List<SearchHit> {
        val endpoint = endpoint()
        if (!endpoint.configured) return emptyList()
        val content = listOf(
            mapOf("type" to "text", "text" to ProductPrompts.visual(image)),
            mapOf("type" to "image_url", "image_url" to mapOf("url" to "data:image/jpeg;base64,${Base64.getEncoder().encodeToString(image.jpeg)}")),
        )
        val root = client.chat(endpoint, requestBody(content, endpoint.isAmd))
        log.infof("busca DeepSeek por imagem: %s", describeUsage(root))
        ensureSearched(root)
        return parseSources(root).take(limit)
    }

    companion object {
        /** `thinking` desligado só onde o campo existe: a AMD o recusa (e já responde sem pensar por padrão). */
        fun requestBody(content: List<Map<String, Any>>, amd: Boolean): Map<String, Any> =
            (if (amd) emptyMap() else mapOf("thinking" to mapOf("type" to "disabled"))) + mapOf(
                "tools" to listOf(mapOf("type" to "deepseek_web_search")),
                "messages" to listOf(mapOf("role" to "user", "content" to content)),
            )

        /**
         * Sem chamada da ferramenta e sem citação, o provedor ignorou a busca e respondeu de cabeça. Isso é falha da
         * busca (e o aviso mostra), não "a loja não tem o produto". Busca que rodou e não achou nada é resultado vazio.
         */
        fun ensureSearched(root: JsonNode) {
            val message = root.path("choices").path(0).path("message")
            if (message.path("server_tool_calls").size() == 0 && message.path("annotations").size() == 0) {
                error("O provedor não executou a busca na web (sem a ferramenta deepseek_web_search). Use outro provedor de busca em Configurações.")
            }
        }

        /** Consumo da chamada, do campo `usage` da resposta (formato OpenAI), para o log. */
        fun describeUsage(root: JsonNode): String {
            val usage = root.path("usage")
            if (!usage.has("prompt_tokens") && !usage.has("completion_tokens") && !usage.has("total_tokens")) {
                return "consumo de tokens não informado pelo provedor"
            }
            val input = usage.path("prompt_tokens").asLong(0)
            val output = usage.path("completion_tokens").asLong(0)
            val total = usage.path("total_tokens").asLong(input + output)
            return "$total tokens (entrada $input, saída $output)"
        }

        /**
         * Junta as fontes de `message.server_tool_calls[].sources` e as citações `message.annotations` (url_citation),
         * sem repetir URL. `image_url` (busca por imagem) vira a miniatura e o preço vem do snippet quando houver.
         */
        fun parseSources(root: JsonNode): List<SearchHit> {
            val message = root.path("choices").path(0).path("message")
            val hits = LinkedHashMap<String, SearchHit>()
            for (call in message.path("server_tool_calls")) {
                for (s in call.path("sources")) {
                    val url = s.path("url").asText(null)?.takeIf { it.startsWith("http") } ?: continue
                    hits.putIfAbsent(
                        url,
                        SearchHit(
                            title = s.path("title").asText("").ifBlank { s.path("site_name").asText("") },
                            url = url,
                            imageUrl = s.path("image_url").asText(null)?.takeIf { it.startsWith("http") },
                            price = findPrice(s.path("snippet").asText(null)),
                        ),
                    )
                }
            }
            for (a in message.path("annotations")) {
                val c = if (a.has("url_citation")) a.path("url_citation") else a
                val url = c.path("url").asText(null)?.takeIf { it.startsWith("http") } ?: continue
                hits.putIfAbsent(url, SearchHit(title = c.path("title").asText(url), url = url))
            }
            return hits.values.toList()
        }
    }
}
