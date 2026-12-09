package ai.videosearch.support

import ai.videosearch.ai.AnalysisInput
import ai.videosearch.ai.AnalysisResult
import ai.videosearch.ai.DetectedProduct
import ai.videosearch.ai.ProductAnalyzer
import ai.videosearch.affiliate.AffiliatePlatform
import ai.videosearch.search.ProductSearch
import ai.videosearch.search.SearchHit
import ai.videosearch.search.StoreCatalog
import ai.videosearch.search.VisualQuery
import jakarta.annotation.Priority
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Alternative
import java.util.concurrent.CopyOnWriteArrayList

@Alternative @Priority(1) @ApplicationScoped
class FakeAnalyzer : ProductAnalyzer {
    val calls = CopyOnWriteArrayList<AnalysisInput>()
    /** Produtos devolvidos para cada lote (recebe o lote). */
    var respond: (AnalysisInput) -> List<DetectedProduct> = { emptyList() }
    var transcript = "[00:01] olha esse sérum da Principia"

    override fun analyze(input: AnalysisInput): AnalysisResult { calls += input; return AnalysisResult(respond(input)) }
    override fun transcribe(audio: ByteArray, mimeType: String) = transcript
}

/** API própria de uma loja (Shopee/Amazon): desligada por padrão, como sem as chaves. */
@Alternative @Priority(1) @ApplicationScoped
class FakeCatalog : StoreCatalog {
    var enabled = false
    /** Lojas que o fake cobre (a Shopee por padrão). */
    var slugs: Set<String> = setOf("shopee-br")
    val searchResults = CopyOnWriteArrayList<SearchHit>()
    /** URL do anúncio -> dados atuais; URL ausente = anúncio encerrado. */
    val live = java.util.concurrent.ConcurrentHashMap<String, SearchHit>()
    val searches = CopyOnWriteArrayList<String>()

    fun reset() { enabled = false; slugs = setOf("shopee-br"); searchResults.clear(); live.clear(); searches.clear() }

    override fun handles(platform: AffiliatePlatform) = enabled && platform.slug in slugs
    override fun search(query: String, limit: Int): List<SearchHit> { searches += query; return searchResults.take(limit) }
    override fun lookup(url: String): SearchHit? = live[url]
}

@Alternative @Priority(1) @ApplicationScoped
class FakeSearch : ProductSearch {
    /** consulta (parte do texto) -> resultado. */
    val results = mutableMapOf<String, SearchHit>()
    var visualResults: List<SearchHit> = emptyList()
    val visualCalls = CopyOnWriteArrayList<VisualQuery>()
    /** Quando definido, toda busca por domínio falha com este erro (ex.: provedor sem chave). */
    var failure: Exception? = null

    override fun searchInDomain(domain: String, query: String, limit: Int): List<SearchHit> =
        failure?.let { throw it } ?: results.entries.filter { query.contains(it.key, ignoreCase = true) && it.value.url.contains(domain) }.map { it.value }.take(limit)

    override fun visualSearch(image: VisualQuery, limit: Int): List<SearchHit> { visualCalls += image; return visualResults }
}
