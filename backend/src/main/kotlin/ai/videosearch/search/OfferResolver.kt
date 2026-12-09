package ai.videosearch.search

import ai.videosearch.affiliate.AffiliatePlatform
import ai.videosearch.affiliate.StoreCredential
import ai.videosearch.links.AffiliateLinkService
import ai.videosearch.links.GeneratedLink
import ai.videosearch.links.LinkException
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.quarkus.narayana.jta.QuarkusTransaction
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Any
import jakarta.enterprise.inject.Instance
import jakarta.inject.Inject
import org.jboss.logging.Logger
import java.util.UUID
import java.util.concurrent.Executors

@JsonIgnoreProperties(ignoreUnknown = true)
data class Offer(
    val platformId: String = "",
    val platformName: String = "",
    val title: String = "",
    val url: String = "",
    val imageUrl: String? = null,
    val price: String? = null,
)

class Resolution(val primary: Offer?, val alternatives: List<Offer>, val link: GeneratedLink?, val note: String? = null)

/**
 * Primeiro a imagem, depois o texto:
 * - Imagem (`resolveVisual`, a primeira tentativa de todo item): busca reversa pelo recorte e fica com os resultados
 *   das lojas habilitadas; sem resultado, tenta a descrição em texto.
 * - Texto (`resolve`): procura o produto em cada loja habilitada (em ordem de prioridade), em paralelo, e gera o link
 *   afiliado da melhor oferta.
 */
@ApplicationScoped
class OfferResolver {
    private val log = Logger.getLogger(OfferResolver::class.java)

    @Inject lateinit var search: ProductSearch
    @Inject lateinit var links: AffiliateLinkService
    /** APIs próprias das lojas (Shopee, Amazon): cada uma diz se cuida da loja, conforme as chaves cadastradas. */
    @Inject @Any lateinit var catalogs: Instance<StoreCatalog>

    private fun enabledPlatforms(): List<AffiliatePlatform> = QuarkusTransaction.requiringNew().call {
        StoreCredential.enabled().mapNotNull { c -> AffiliatePlatform.findById(c.platformId)?.takeIf { it.isActive } }
    }

    fun resolve(query: String): Resolution {
        val platforms = enabledPlatforms().filter { !it.searchDomain.isNullOrBlank() }
        if (platforms.isEmpty()) return Resolution(null, emptyList(), null, NO_STORES)

        val results = Executors.newVirtualThreadPerTaskExecutor().use { pool ->
            platforms.map { p ->
                p to pool.submit<Result<List<SearchHit>>> {
                    runCatching {
                        // loja com API própria: a busca é nela, que só traz anúncios ativos
                        val own = catalogFor(p)
                        val hits = if (own != null) own.search(query, FETCH_PER_STORE)
                        else search.searchInDomain(p.searchDomain!!, query, FETCH_PER_STORE)
                        // busca/lista/categoria vêm misturadas aos produtos: pede mais e fica só com páginas de produto
                        hits.filter { p.isProductUrl(it.url) }.take(2)
                    }.onFailure { log.warnf("busca em %s falhou: %s", p.slug, it.message) }
                }
            }.map { (p, f) -> p to f.get() }
        }
        // se nenhuma loja conseguiu buscar, o problema é a busca (chave, cota, rede), não a falta do produto
        if (results.all { it.second.isFailure }) {
            return Resolution(null, emptyList(), null, "$SEARCH_FAILED: ${results.first().second.exceptionOrNull()?.message}")
        }
        val offers = results.flatMap { (p, r) -> r.getOrDefault(emptyList()).map { hit -> offerOf(p, hit) } }
        return withLink(offers, offers.drop(1))
    }

    fun resolveVisual(image: VisualQuery, fallbackQuery: String): Resolution {
        val platforms = enabledPlatforms()
        if (platforms.isEmpty()) return Resolution(null, emptyList(), null, NO_STORES)
        // um prompt só: imagem, descrição da IA e lojas habilitadas, para o modelo pesquisar e conferir na própria chamada
        val query = VisualQuery(image.imageUrl, image.jpeg, fallbackQuery, platforms.mapNotNull { it.searchDomain?.takeIf(String::isNotBlank) })
        val hits = runCatching { search.visualSearch(query, 20) }
            .onFailure { log.warnf("busca visual falhou: %s", it.message) }
            .getOrDefault(emptyList())
        val offers = platforms.flatMap { p ->
            val inStore = hits.filter { runCatching { p.matches(it.url) && p.isProductUrl(it.url) }.getOrDefault(false) }
            stillForSale(p, inStore.take(MAX_VISUAL_PER_STORE)).map { offerOf(p, it) }
        }
        log.infof(
            "busca por imagem: %d resultados, %d em lojas habilitadas%s",
            hits.size, offers.size, if (offers.isEmpty() && hits.isNotEmpty()) " (descartados: ${hits.take(5).joinToString(" ") { it.url.take(120) }})" else "",
        )
        if (offers.isEmpty()) {
            // sem busca por imagem (ou sem resultado nas lojas) só resta o texto: a oferta é parecida, não confirmada pela foto
            val byText = resolve(fallbackQuery)
            return if (byText.primary != null) Resolution(byText.primary, byText.alternatives, byText.link, TEXT_ONLY_NOTE) else byText
        }
        return withLink(offers, offers.drop(1).take(4))
    }

    /** Gera (ou troca para) o link afiliado de uma oferta já encontrada. */
    fun linkFor(offer: Offer): GeneratedLink? {
        val platform = QuarkusTransaction.requiringNew().call { AffiliatePlatform.findById(UUID.fromString(offer.platformId)) } ?: return null
        return try {
            links.fromPlatformUrl(platform, offer.url)
        } catch (e: LinkException) {
            log.warnf("link não gerado: %s", e.message)
            null
        }
    }

    private fun withLink(offers: List<Offer>, alternatives: List<Offer>): Resolution {
        val primary = offers.firstOrNull() ?: return Resolution(null, emptyList(), null, "Nenhuma loja habilitada tem esse produto.")
        val link = linkFor(primary) ?: return Resolution(null, offers, null, "Oferta encontrada, mas faltam credenciais da loja.")
        return Resolution(primary, alternatives, link)
    }

    /**
     * A busca por imagem acha páginas indexadas, inclusive anúncios já encerrados. Na loja com API própria, cada um é
     * conferido: o encerrado sai e o ativo ganha preço e foto atuais. Se a consulta falhar, o anúncio fica (sem conferir).
     */
    private fun stillForSale(p: AffiliatePlatform, hits: List<SearchHit>): List<SearchHit> {
        val own = catalogFor(p)
        if (hits.isEmpty() || own == null) return hits
        return Executors.newVirtualThreadPerTaskExecutor().use { pool ->
            hits.map { hit -> pool.submit<SearchHit?> { checkOne(p, own, hit) } }.mapNotNull { it.get() }
        }
    }

    private fun checkOne(p: AffiliatePlatform, own: StoreCatalog, hit: SearchHit): SearchHit? = runCatching { own.lookup(hit.url) }.fold(
        onSuccess = { live ->
            if (live == null) log.infof("anúncio fora de venda descartado em %s: %s", p.slug, hit.url)
            live?.let { hit.copy(title = it.title.ifBlank { hit.title }, imageUrl = it.imageUrl ?: hit.imageUrl, price = it.price ?: hit.price) }
        },
        onFailure = {
            log.warnf("não deu para conferir o anúncio em %s (%s): %s", p.slug, it.message, hit.url)
            hit
        },
    )

    private fun catalogFor(p: AffiliatePlatform): StoreCatalog? = catalogs.firstOrNull { it.handles(p) }

    private fun offerOf(p: AffiliatePlatform, hit: SearchHit) =
        Offer(p.id.toString(), p.displayName, hit.title, hit.url, hit.imageUrl, hit.price)

    companion object {
        /** Quantos resultados pedir ao buscador por loja antes de descartar o que não é página de produto. */
        const val FETCH_PER_STORE = 10

        /** Resultados da busca por imagem por loja que entram (e são conferidos) como oferta. */
        const val MAX_VISUAL_PER_STORE = 5
        /** Início do aviso quando nenhuma loja conseguiu buscar (chave, cota, rede): é falha, não "sem oferta". */
    const val SEARCH_FAILED = "A busca nas lojas falhou"

    const val TEXT_ONLY_NOTE = "Achado só pelo texto, sem comparar com a imagem do vídeo: confira se é o mesmo produto antes de usar o link."
        const val NO_STORES = "Nenhuma loja habilitada. Configure as lojas e credenciais em Lojas."
    }
}
