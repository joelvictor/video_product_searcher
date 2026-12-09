package ai.videosearch.search

import ai.videosearch.settings.RuntimeSettings
import ai.videosearch.settings.Setting
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject

/** A busca usada pelo app: escolhe SerpAPI, Brave, DeepSeek, AMD, Alibaba ou Groq a cada chamada, conforme Configurações (ou `VPS_SEARCH_PROVIDER`). */
@ApplicationScoped
class ConfiguredSearch : ProductSearch {
    @Inject lateinit var settings: RuntimeSettings
    @Inject lateinit var serpapi: SerpApiProductSearch
    @Inject lateinit var brave: BraveProductSearch
    @Inject lateinit var deepseek: DeepSeekProductSearch
    @Inject lateinit var alibaba: AlibabaProductSearch
    @Inject lateinit var groq: GroqProductSearch

    private fun current(): ProductSearch = select(settings.get(Setting.SEARCH_PROVIDER), serpapi, brave, deepseek, alibaba, groq)

    override fun searchInDomain(domain: String, query: String, limit: Int) = current().searchInDomain(domain, query, limit)
    override fun visualSearch(image: VisualQuery, limit: Int) = current().visualSearch(image, limit)

    companion object {
        fun select(provider: String, serpapi: ProductSearch, brave: ProductSearch, deepseek: ProductSearch, alibaba: ProductSearch, groq: ProductSearch): ProductSearch =
            when (provider.trim().lowercase()) {
                "serpapi" -> serpapi
                "brave" -> brave
                // a AMD recebe o mesmo pedido de busca do DeepSeek: muda só o endpoint (ver DeepSeekClient.search)
                "deepseek", "amd" -> deepseek
                "alibaba" -> alibaba
                "groq" -> groq
                else -> throw IllegalArgumentException("Provedor de busca inválido: '$provider' (use serpapi, brave, deepseek, amd, alibaba ou groq)")
            }
    }
}
