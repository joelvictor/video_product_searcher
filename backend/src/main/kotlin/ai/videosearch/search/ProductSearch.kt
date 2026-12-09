package ai.videosearch.search

/** O host precisa ser o domínio da loja ou um subdomínio dele (`fake-loja.com.br` não vale para `loja.com.br`). */
fun hostMatchesDomain(host: String?, domain: String): Boolean {
    val d = domain.removePrefix("www.").lowercase()
    val h = host.orEmpty().lowercase()
    return h == d || h.endsWith(".$d")
}

fun hostOf(url: String): String? = runCatching { java.net.URI(url).host }.getOrNull()

private val priceRegex = Regex("""R\$\s?\d{1,3}(?:\.\d{3})*(?:,\d{2})?""")

/** Primeiro preço em reais que aparecer num trecho de texto (ex.: snippet de busca). */
fun findPrice(text: String?): String? = text?.let { priceRegex.find(it)?.value?.let { v -> "R$ " + v.removePrefix("R$").trimStart() } }

data class SearchHit(
    val title: String,
    val url: String,
    val imageUrl: String? = null,
    val price: String? = null,
)

/** O provedor escolhido não tem chave: a busca não pode rodar (e não deve parecer que a loja não tem o produto). */
class SearchNotConfiguredException(message: String) : IllegalStateException("$message. Ajuste o provedor de busca em Configurações.")

/**
 * Imagem do produto para a busca visual: URL pública assinada (SerpAPI/Lens) e os bytes (modelos com visão).
 * `hint` é a descrição que a IA de análise deu ao produto e `storeDomains` são as lojas habilitadas: os modelos com
 * busca na web recebem os dois no mesmo prompt da imagem ([ProductPrompts.visual]).
 */
class VisualQuery(val imageUrl: String, val jpeg: ByteArray, val hint: String = "", val storeDomains: List<String> = emptyList())

/** Prompt único (imagem + descrição + lojas) para os modelos que pesquisam e conferem os anúncios na própria chamada. */
object ProductPrompts {
    fun visual(q: VisualQuery): String = buildString {
        append("Encontre à venda no Brasil o produto desta imagem.\n")
        if (q.hint.isNotBlank()) append("Descrição do produto: ${q.hint.trim()}.\n")
        append("1. Identifique o produto pela imagem (marca, modelo, material, tamanho) e use o nome real que achar nos anúncios.\n")
        if (q.storeDomains.isNotEmpty()) {
            append("2. Procure nestas lojas, uma a uma (site:domínio), tentando mais de uma busca se a primeira não achar: ${q.storeDomains.joinToString(", ")}.\n")
        } else {
            append("2. Procure nas lojas online brasileiras, tentando mais de uma busca se a primeira não achar.\n")
        }
        append("3. Abra os anúncios e fique só com páginas de um produto específico, que estejam disponíveis para compra agora (nada esgotado, indisponível ou encerrado) e que sejam o mesmo produto da imagem ou muito parecidos.\n")
        append("4. Não use páginas de busca, categoria, lista, artigo ou resenha, nem sites que não vendem ao consumidor.\n")
        append("Diga em que loja está cada produto, com o link direto e o preço.")
    }
}

/** Busca de produtos nas lojas parceiras (Rota A: texto por domínio; Rota B: imagem). */
interface ProductSearch {
    /** Equivale a `site:{domain} {query}`, restrito à loja. */
    fun searchInDomain(domain: String, query: String, limit: Int = 3): List<SearchHit>

    /** Busca reversa por imagem. Pode devolver resultados de qualquer site; quem chama filtra pelas lojas. */
    fun visualSearch(image: VisualQuery, limit: Int = 10): List<SearchHit>
}
