package ai.videosearch.search

import ai.videosearch.ai.DeepSeekClient
import com.fasterxml.jackson.databind.JsonNode
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Typed
import jakarta.inject.Inject
import org.jboss.logging.Logger

/**
 * Busca na web pela Groq: a ferramenta embutida `browser_search`, dos modelos `openai/gpt-oss-*` (o `groq/compound`,
 * que também buscava, foi desativado). Os modelos de busca são só de texto: a busca por imagem não existe aqui e o item
 * cai na busca por texto. A documentação da Groq não mostra o formato das fontes na resposta, então este cliente lê as
 * formas conhecidas (`executed_tools[].search_results.results[]` e `annotations`) e, sem nenhuma ferramenta executada,
 * falha com um aviso em vez de dizer que a loja não tem o produto. Só valem fontes devolvidas pela busca, nunca URLs
 * escritas pelo modelo; o filtro por loja é pelo host.
 * Referência: https://console.groq.com/docs/tool-use/built-in-tools/browser-search
 */
@ApplicationScoped
@Typed(GroqProductSearch::class)
class GroqProductSearch : ProductSearch {
    private val log = Logger.getLogger(GroqProductSearch::class.java)

    @Inject lateinit var client: DeepSeekClient

    override fun searchInDomain(domain: String, query: String, limit: Int): List<SearchHit> {
        val endpoint = client.groqSearch
        if (endpoint.apiKey.isBlank()) throw SearchNotConfiguredException("Chave da Groq não configurada")
        val prompt = "Pesquise na loja online $domain (site:$domain) a página de compra deste produto: $query. " +
            "Quero páginas de produto do Brasil nesse domínio, não artigos ou resenhas."
        val body = mapOf(
            "tools" to listOf(mapOf("type" to "browser_search")),
            // sem isso o modelo pode responder de cabeça, sem pesquisar
            "tool_choice" to "required",
            "reasoning_effort" to "low",
            "messages" to listOf(mapOf("role" to "user", "content" to prompt)),
        )
        val root = client.chat(endpoint, body)
        log.infof("busca Groq em %s: %s", domain, DeepSeekProductSearch.describeUsage(root))
        return parseSources(root).filter { hostMatchesDomain(hostOf(it.url), domain) }.take(limit)
    }

    /** Os modelos com busca da Groq não recebem imagem. */
    override fun visualSearch(image: VisualQuery, limit: Int): List<SearchHit> = emptyList()

    companion object {
        /**
         * Fontes de `message.executed_tools[].search_results.results[]` e das citações `message.annotations`. Sem
         * ferramenta executada nem citação, o modelo ignorou a busca: é falha, não ausência do produto.
         */
        fun parseSources(root: JsonNode): List<SearchHit> {
            val message = root.path("choices").path(0).path("message")
            val tools = message.path("executed_tools")
            val annotations = message.path("annotations")
            if (tools.size() == 0 && annotations.size() == 0) {
                error("O modelo não pesquisou na web (respondeu sem executar a busca). Use outro modelo ou provedor de busca em Configurações.")
            }
            val hits = LinkedHashMap<String, SearchHit>()
            for (t in tools) {
                for (r in t.path("search_results").path("results")) {
                    val url = r.path("url").asText("").takeIf { it.startsWith("http") } ?: continue
                    hits.putIfAbsent(url, SearchHit(title = r.path("title").asText(""), url = url))
                }
            }
            for (a in annotations) {
                val c = if (a.has("url_citation")) a.path("url_citation") else a
                val url = c.path("url").asText("").takeIf { it.startsWith("http") } ?: continue
                hits.putIfAbsent(url, SearchHit(title = c.path("title").asText(url), url = url))
            }
            return hits.values.toList()
        }
    }
}
