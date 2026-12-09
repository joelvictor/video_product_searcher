package ai.videosearch.search

import ai.videosearch.affiliate.AffiliatePlatform
import ai.videosearch.affiliate.StoreCredential
import ai.videosearch.settings.RuntimeSettings
import ai.videosearch.settings.Setting
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.quarkus.narayana.jta.QuarkusTransaction
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * Creators API da Amazon (a PA-API 5 foi desligada): busca e consulta de produtos com a oferta atual de cada um.
 * Autentica por OAuth 2.0 (Credential ID e Secret criados em Associates Central > Ferramentas > Creators API) e
 * usa a tag de afiliado da loja cadastrada em Lojas. Um anúncio só conta como à venda se tiver oferta ativa
 * (vencedora da buy box) em estoque; produto esgotado, indisponível ou sem oferta é descartado.
 * Referência: https://affiliate-program.amazon.com/creatorsapi/docs/
 */
@ApplicationScoped
class AmazonCreatorsApi : StoreCatalog {
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

    @Inject lateinit var mapper: ObjectMapper

    @Inject lateinit var settings: RuntimeSettings

    @ConfigProperty(name = "vps.amazon.token-url", defaultValue = DEFAULT_TOKEN_URL)
    lateinit var tokenUrl: String

    @ConfigProperty(name = "vps.amazon.api-url", defaultValue = DEFAULT_API_URL)
    lateinit var apiUrl: String

    /** Tag de afiliado (`amazon_tag`) salva nas credenciais da loja. */
    var partnerTag: () -> String? = {
        QuarkusTransaction.requiringNew().call {
            AffiliatePlatform.find("slug", SLUG).firstResult()
                ?.let { StoreCredential.findById(it.id) }
                ?.values?.get("amazon_tag")
        }
    }

    @Volatile private var token: Token? = null

    private class Token(val owner: String, val value: String, val expiresAt: Long)

    private fun credentials(): Pair<String, String>? {
        val id = settings.get(Setting.AMAZON_CREATORS_ID).trim()
        val secret = settings.get(Setting.AMAZON_CREATORS_SECRET).trim()
        return if (id.isNotEmpty() && secret.isNotEmpty()) id to secret else null
    }

    override fun handles(platform: AffiliatePlatform) =
        platform.slug == SLUG && credentials() != null && !partnerTag().isNullOrBlank()

    override fun search(query: String, limit: Int): List<SearchHit> {
        val body = mapOf(
            "keywords" to query,
            "itemCount" to limit.coerceIn(1, 10),
            "availability" to "Available",
        )
        return parseItems(call("searchItems", body) ?: return emptyList())
    }

    override fun lookup(url: String): SearchHit? {
        val asin = asinOf(url) ?: throw IllegalArgumentException("URL da Amazon sem ASIN: $url")
        val root = call("getItems", mapOf("itemIds" to listOf(asin), "itemIdType" to "ASIN")) ?: return null
        return parseItems(root).firstOrNull()
    }

    /** `null` quando a Amazon responde 404 (nenhum resultado ou item inexistente). */
    private fun call(operation: String, extra: Map<String, Any>): JsonNode? {
        val tag = partnerTag()?.trim().orEmpty().ifEmpty { error("Tag de afiliado da Amazon não cadastrada em Lojas") }
        val body = mapper.writeValueAsString(
            mapOf(
                "partnerTag" to tag,
                "marketplace" to MARKETPLACE,
                "languagesOfPreference" to listOf("pt_BR"),
                "resources" to RESOURCES,
            ) + extra,
        )
        val req = HttpRequest.newBuilder(URI("${apiUrl.trimEnd('/')}/catalog/v1/$operation"))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer ${accessToken()}")
            .header("x-marketplace", MARKETPLACE)
            .timeout(Duration.ofSeconds(20))
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        val res = http.send(req, HttpResponse.BodyHandlers.ofString())
        if (res.statusCode() == 404) return null
        if (res.statusCode() == 401) token = null
        if (res.statusCode() !in 200..299) error("API de afiliados da Amazon respondeu ${res.statusCode()}${reason(res.body())}")
        return mapper.readTree(res.body())
    }

    private fun reason(body: String): String = runCatching {
        val n = mapper.readTree(body)
        val text = n.path("reason").asText("").ifBlank { n.path("message").asText("") }.trim().take(200)
        if (text.isEmpty()) "" else ": $text"
    }.getOrDefault("")

    @Synchronized
    private fun accessToken(): String {
        val (id, secret) = credentials() ?: error("API de afiliados da Amazon sem Credential ID e Secret")
        token?.takeIf { it.owner == id && it.expiresAt > System.currentTimeMillis() }?.let { return it.value }
        val req = HttpRequest.newBuilder(URI(tokenUrl))
            .header("Content-Type", "application/json")
            .timeout(Duration.ofSeconds(15))
            .POST(
                HttpRequest.BodyPublishers.ofString(
                    mapper.writeValueAsString(mapOf("grant_type" to "client_credentials", "client_id" to id, "client_secret" to secret, "scope" to "creatorsapi::default")),
                ),
            )
            .build()
        val res = http.send(req, HttpResponse.BodyHandlers.ofString())
        val json = runCatching { mapper.readTree(res.body()) }.getOrNull()
        val value = json?.path("access_token")?.asText("").orEmpty()
        if (res.statusCode() !in 200..299 || value.isEmpty()) {
            val why = json?.path("error_description")?.asText("").orEmpty().ifBlank { json?.path("error")?.asText("").orEmpty() }.take(200)
            error("Amazon recusou o login da API (${res.statusCode()})${if (why.isEmpty()) "" else ": $why"}")
        }
        // renova com folga antes de vencer (o token dura 1 hora)
        val ttl = (json?.path("expires_in")?.asLong(3600) ?: 3600).coerceAtLeast(120)
        token = Token(id, value, System.currentTimeMillis() + (ttl - 60) * 1000)
        return value
    }

    companion object {
        const val SLUG = "amazon-br"
        const val MARKETPLACE = "www.amazon.com.br"
        const val DEFAULT_TOKEN_URL = "https://api.amazon.com/auth/o2/token"
        const val DEFAULT_API_URL = "https://creatorsapi.amazon"

        private val RESOURCES = listOf(
            "itemInfo.title",
            "images.primary.medium",
            "offersV2.listings.availability",
            "offersV2.listings.isBuyBoxWinner",
            "offersV2.listings.price",
            "offersV2.listings.condition",
        )

        /** A documentação da Amazon usa nomes diferentes para a lista de itens; vale qualquer um deles. */
        private val ITEM_CONTAINERS = listOf("searchResult", "itemResults", "itemsResult")
        private val IN_STOCK = setOf("IN_STOCK", "IN_STOCK_SCARCE")

        /** Itens à venda agora: oferta vencedora da buy box em estoque. O resto é descartado. */
        fun parseItems(root: JsonNode): List<SearchHit> {
            val items = ITEM_CONTAINERS.firstNotNullOfOrNull { root.path(it).path("items").takeIf { n -> n.isArray } }
                ?: root.path("items").takeIf { it.isArray }
                ?: return emptyList()
            return items.mapNotNull { item ->
                val asin = item.path("asin").asText("").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val offer = item.path("offersV2").path("listings").firstOrNull {
                    it.path("isBuyBoxWinner").asBoolean(false) && it.path("availability").path("type").asText("") in IN_STOCK
                } ?: return@mapNotNull null
                SearchHit(
                    title = item.path("itemInfo").path("title").path("displayValue").asText(""),
                    url = "https://www.amazon.com.br/dp/$asin",
                    imageUrl = item.path("images").path("primary").path("medium").path("url").asText("").takeIf { it.startsWith("http") },
                    price = ShopeeAffiliateApi.formatPrice(offer.path("price").path("money").path("amount").asText(null)),
                )
            }
        }

        private val asinRegex = Regex("""/(?:dp|gp/product)/([A-Z0-9]{10})""")

        fun asinOf(url: String): String? = asinRegex.find(url)?.groupValues?.get(1)
    }
}
