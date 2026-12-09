package ai.videosearch.search

import ai.videosearch.affiliate.AffiliatePlatform
import ai.videosearch.settings.RuntimeSettings
import ai.videosearch.settings.Setting
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.time.Duration
import java.time.Instant
import java.util.Locale

/**
 * Loja com API própria, que sabe o que está à venda agora. O buscador da web só conhece páginas já indexadas,
 * inclusive anúncios que a loja encerrou; a API da loja responde só com anúncios ativos.
 */
interface StoreCatalog {
    /** A API cobre esta loja e está configurada? */
    fun handles(platform: AffiliatePlatform): Boolean

    /** Busca na loja. Só devolve anúncios ativos. */
    fun search(query: String, limit: Int): List<SearchHit>

    /** Dados atuais do anúncio, ou `null` se ele não está mais à venda. Lança exceção se não deu para consultar. */
    fun lookup(url: String): SearchHit?
}

/**
 * API de afiliados da Shopee (GraphQL, `productOfferV2`). Só devolve anúncios ativos e que estão no programa de
 * afiliados, ou seja, os que dão comissão. App ID e senha vêm do painel de afiliados (Open API).
 * Cada pedido é assinado: `Authorization: SHA256 Credential={appId}, Timestamp={ts}, Signature={sha256(appId+ts+corpo+senha)}`.
 */
@ApplicationScoped
class ShopeeAffiliateApi : StoreCatalog {
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

    @Inject lateinit var mapper: ObjectMapper

    @Inject lateinit var settings: RuntimeSettings

    @ConfigProperty(name = "vps.shopee.api-url", defaultValue = DEFAULT_URL)
    lateinit var apiUrl: String

    private fun credentials(): Pair<String, String>? {
        val id = settings.get(Setting.SHOPEE_APP_ID).trim()
        val secret = settings.get(Setting.SHOPEE_APP_SECRET).trim()
        return if (id.isNotEmpty() && secret.isNotEmpty()) id to secret else null
    }

    override fun handles(platform: AffiliatePlatform) = platform.slug == SLUG && credentials() != null

    override fun search(query: String, limit: Int): List<SearchHit> =
        parseNodes(call("{productOfferV2(keyword: ${mapper.writeValueAsString(query)}, limit: ${limit.coerceIn(1, 50)}, page: 1){nodes{$FIELDS}}}"))

    override fun lookup(url: String): SearchHit? {
        val (shopId, itemId) = idsOf(url) ?: throw IllegalArgumentException("URL da Shopee sem loja e item: $url")
        return parseNodes(call("{productOfferV2(shopId: $shopId, itemId: $itemId, limit: 1){nodes{$FIELDS}}}")).firstOrNull()
    }

    private fun call(query: String): JsonNode {
        val (id, secret) = credentials() ?: error("API de afiliados da Shopee sem App ID e senha")
        val body = mapper.writeValueAsString(mapOf("query" to query))
        val ts = Instant.now().epochSecond.toString()
        val req = HttpRequest.newBuilder(URI(apiUrl))
            .header("Content-Type", "application/json")
            .header("Authorization", "SHA256 Credential=$id, Timestamp=$ts, Signature=${signature(id, ts, body, secret)}")
            .timeout(Duration.ofSeconds(20))
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        val res = http.send(req, HttpResponse.BodyHandlers.ofString())
        val root = runCatching { mapper.readTree(res.body()) }.getOrNull()
        val error = root?.path("errors")?.takeIf { it.isArray && it.size() > 0 }?.get(0)
        if (error != null) {
            val reason = error.path("extensions").path("message").asText("").ifBlank { error.path("message").asText("") }
            error("API de afiliados da Shopee recusou: ${reason.take(200)}")
        }
        if (res.statusCode() !in 200..299 || root == null) error("API de afiliados da Shopee respondeu ${res.statusCode()}")
        return root.path("data").path("productOfferV2")
    }

    companion object {
        const val SLUG = "shopee-br"
        const val DEFAULT_URL = "https://open-api.affiliate.shopee.com.br/graphql"
        private const val FIELDS = "itemId shopId productName priceMin imageUrl productLink offerLink"

        fun signature(appId: String, timestamp: String, payload: String, secret: String): String =
            MessageDigest.getInstance("SHA-256").digest("$appId$timestamp$payload$secret".toByteArray())
                .joinToString("") { "%02x".format(it) }

        fun parseNodes(result: JsonNode): List<SearchHit> = result.path("nodes").mapNotNull { n ->
            val shopId = n.path("shopId").asText("")
            val itemId = n.path("itemId").asText("")
            val url = n.path("productLink").asText("").takeIf { it.startsWith("http") }
                ?: if (shopId.isNotEmpty() && itemId.isNotEmpty()) "https://shopee.com.br/product/$shopId/$itemId" else return@mapNotNull null
            SearchHit(
                title = n.path("productName").asText(""),
                url = url,
                imageUrl = n.path("imageUrl").asText("").takeIf { it.startsWith("http") },
                price = formatPrice(n.path("priceMin").asText(null)),
            )
        }

        private val brl = DecimalFormat("#,##0.00", DecimalFormatSymbols(Locale.forLanguageTag("pt-BR")))

        /** "1299" ou "29.9" (como a API manda) para "R$ 1.299,00" e "R$ 29,90". */
        fun formatPrice(raw: String?): String? =
            raw?.trim()?.toBigDecimalOrNull()?.let { "R$ " + synchronized(brl) { brl.format(it) } }

        private val idPatterns = listOf(Regex("""-i\.(\d+)\.(\d+)"""), Regex("""/product/(\d+)/(\d+)"""))

        /** (loja, item) de uma URL de anúncio da Shopee. */
        fun idsOf(url: String): Pair<Long, Long>? = idPatterns.firstNotNullOfOrNull { it.find(url) }
            ?.let { m -> m.groupValues[1].toLongOrNull()?.let { s -> m.groupValues[2].toLongOrNull()?.let { s to it } } }
    }
}
