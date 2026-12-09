package ai.videosearch.affiliate

import io.quarkus.narayana.jta.QuarkusTransaction
import io.quarkus.test.junit.QuarkusTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@QuarkusTest
class SeededStoresTest {
    private fun store(slug: String) = QuarkusTransaction.requiringNew().call {
        AffiliatePlatform.find("slug", slug).firstResult()
    }

    /** URLs reais devolvidas pelos buscadores: cada loja só aceita página de produto, nunca busca, lista, categoria ou blog. */
    @Test
    fun `cada loja aceita so link de produto e recusa paginas de busca`() {
        val casos = mapOf(
            "shopee-br" to Pair(
                listOf(
                    "https://shopee.com.br/Vaselina-S%C3%B3lida-100-Pomada-20G-UNIPHAR-i.578691436.17822782384",
                    "https://shopee.com.br/Vaselina-S%C3%B3lida-Pomada-30g-i.354483519.15615414190?xptdk=e2b31297",
                    "https://shopee.com.br/amp/Vaselina-S%C3%B3lida-Bisnaga-Multinature-25g-i.774791202.15790036062",
                    "https://shopee.com.br/product/578691436/17822782384",
                ),
                listOf(
                    "https://shopee.com.br/search?keyword=Vaselina+Pomada",
                    "https://shopee.com.br/list/Protetor%20Solar",
                    "https://shopee.com.br/blog/qual-o-melhor-protetor-solar-facial-e-como-escolher/",
                ),
            ),
            "mercado-livre" to Pair(
                listOf(
                    "https://produto.mercadolivre.com.br/MLB-3413569409-vaselina-solida-pomada-800-gramas-_JM",
                    "https://www.mercadolivre.com.br/vaselina-solida-pomada-500-gramas-rioquimica/p/MLB19753650",
                    "https://www.mercadolivre.com.br/vaselina-solida/up/MLBU3456789012",
                ),
                listOf(
                    "https://lista.mercadolivre.com.br/vaselina-pomada",
                    "https://lista.mercadolivre.com.br/filtro-solar-em-p%C3%B3",
                ),
            ),
            "amazon-br" to Pair(
                listOf(
                    "https://www.amazon.com.br/Vaselina-Solida-Farmac%C3%AAutica-Cheiro-Branca/dp/B0CYX9YZHN",
                    "https://www.amazon.com.br/dp/B07MD6HJT4",
                    "https://www.amazon.com.br/gp/product/B07MD6HJT4",
                ),
                listOf(
                    "https://www.amazon.com.br/vaselina-pasta/s?k=vaselina+pasta",
                    "https://www.amazon.com.br/b/?ie=UTF8&node=16754366011&ref_=sv_b_4",
                    "https://www.amazon.com.br/gp/bestsellers/beauty/16754701011",
                    "https://www.amazon.com.br/Protetores-Solares/b?ie=UTF8&node=16754470011",
                ),
            ),
            "magalu" to Pair(
                listOf(
                    "https://www.magazineluiza.com.br/vasenol-geleia-de-vaselina-100-pura-original-100g/p/hf177bh3fk/cp/vsln/",
                    "https://m.magazineluiza.com.br/vaselina-solida-usp-500g-silicamp/p/bbfdfk2890/cp/vsln/",
                    "https://www.magazineluiza.com.br/adcos-filtro-solar-protetor-labial-fps50-5g/p/ea51776kb0/pf/psla/?seller_id=belezacosmeticos",
                ),
                listOf(
                    "https://www.magazineluiza.com.br/busca/vaselina+pomada/",
                    "https://m.magazineluiza.com.br/busca/protetor+solar+facial+cor/",
                    "https://www.magazineluiza.com.br/vaselina/saude-e-cuidados-pessoais/s/cp/vsln/",
                    "https://www.magazineluiza.com.br/protetor-solar-facial/beleza-e-perfumaria/s/pf/psfc/",
                ),
            ),
            "awin-sephora" to Pair(
                listOf(
                    "https://www.sephora.com.br/pomada-de-fixacao-authentic-beauty-concept-9090564286-9090564286.html",
                    "https://www.sephora.com.br/pomada-de-sobrancelha-anastasia-dipbrow-pomade-7553-7553.html",
                ),
                listOf(
                    "https://www.sephora.com.br/cabelos/modelador/pomada/",
                    "https://www.sephora.com.br/skincare/protetores-solares/protetor-solar-facial/",
                    "https://blog.sephora.com.br/guia-de-tratamento-dos-labios/",
                ),
            ),
        )
        casos.forEach { (slug, urls) ->
            val loja = store(slug)!!
            urls.first.forEach { assertTrue(loja.isProductUrl(it), "$slug deveria aceitar $it") }
            urls.second.forEach { assertFalse(loja.isProductUrl(it), "$slug deveria recusar $it") }
        }
        // loja sem padrão cadastrado (ex.: criada na tela Lojas) continua aceitando qualquer link dela
        assertTrue(store("lomadee")!!.isProductUrl("https://www.lomadee.com/qualquer"))
    }

    @Test
    fun `shopee e mercado livre vem cadastradas e reconhecem seus links`() {
        val shopee = store("shopee-br")!!
        assertEquals("shopee.com.br", shopee.searchDomain)
        assertTrue(shopee.matches("https://shopee.com.br/Bolsa-i.1.2"))
        assertTrue(shopee.matches("https://shope.ee/abc"))
        assertFalse(shopee.matches("https://www.amazon.com.br/dp/B0X"))

        val ml = store("mercado-livre")!!
        assertEquals("mercadolivre.com.br", ml.searchDomain)
        assertTrue(ml.matches("https://www.mercadolivre.com.br/bolsa/p/MLB1"))
        assertTrue(ml.matches("https://produto.mercadolivre.com.br/MLB-123-bolsa-_JM"))
        assertTrue(ml.matches("https://meli.la/2abc"))
        assertFalse(ml.matches("https://www.shopee.com.br/x"))
        assertNotNull(ml.affiliateUrlTemplate)
        assertEquals("https://affiliate.shopee.com.br/", shopee.helpUrl)
        assertTrue(QuarkusTransaction.requiringNew().call { AffiliatePlatform.listAll().all { it.helpUrl?.startsWith("https://") == true } })
    }
}
