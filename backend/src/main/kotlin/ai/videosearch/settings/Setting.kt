package ai.videosearch.settings

/**
 * Configurações que o painel pode alterar. Cada uma tem um valor padrão vindo do ambiente (`configName`, os `VPS_*`),
 * que o painel sobrescreve; remover a alteração do painel volta ao valor do ambiente.
 */
enum class Setting(val id: String, val configName: String, val secret: Boolean = false, val default: String = "", val choices: List<String>? = null) {
    AI_PROVIDER("ai.provider", "vps.ai.provider", default = "gemini", choices = listOf("gemini", "deepseek", "amd", "alibaba", "groq")),
    AI_GEMINI_KEY("ai.gemini.api-key", "vps.ai.gemini-api-key", secret = true),
    AI_GEMINI_MODEL("ai.gemini.model", "vps.ai.gemini-model", default = "gemini-2.5-flash"),
    AI_DEEPSEEK_KEY("ai.deepseek.api-key", "vps.ai.deepseek-api-key", secret = true),
    AI_DEEPSEEK_BASE_URL("ai.deepseek.base-url", "vps.ai.deepseek-base-url", default = "https://api.deepseek.com"),
    AI_DEEPSEEK_MODEL("ai.deepseek.model", "vps.ai.deepseek-model", default = "deepseek-flash"),
    /** AMD Token Lab (AMD AI Developer Program): DeepSeek-V4.1-Flash no formato OpenAI, chave `tl-`, grátis por 30 dias. */
    AI_AMD_KEY("ai.amd.api-key", "vps.ai.amd-api-key", secret = true),
    AI_AMD_BASE_URL("ai.amd.base-url", "vps.ai.amd-base-url", default = "https://api.tokenlab.amd.com/v1"),
    AI_AMD_MODEL("ai.amd.model", "vps.ai.amd-model", default = "DeepSeek-V4.1-Flash"),

    /** Alibaba Cloud Model Studio (DashScope, Qwen): uma chave e uma região servem à análise (modo OpenAI) e à busca (API nativa). */
    ALIBABA_KEY("alibaba.api-key", "vps.alibaba.api-key", secret = true),
    ALIBABA_BASE_URL("alibaba.base-url", "vps.alibaba.base-url", default = "https://dashscope-intl.aliyuncs.com/compatible-mode/v1"),
    AI_ALIBABA_MODEL("ai.alibaba.model", "vps.ai.alibaba-model", default = "qwen3-vl-plus"),
    SEARCH_ALIBABA_MODEL("search.alibaba.model", "vps.search.alibaba-model", default = "qwen-plus"),
    /** Modelo multimodal da busca por imagem (a busca por texto usa o de cima, que é de texto). */
    SEARCH_ALIBABA_VISUAL_MODEL("search.alibaba.visual-model", "vps.search.alibaba-visual-model", default = "qwen3.5-plus"),

    /** Groq (formato OpenAI): visão com o Qwen e busca na web com a ferramenta `browser_search` dos modelos gpt-oss. */
    GROQ_KEY("groq.api-key", "vps.groq.api-key", secret = true),
    GROQ_BASE_URL("groq.base-url", "vps.groq.base-url", default = "https://api.groq.com/openai/v1"),
    AI_GROQ_MODEL("ai.groq.model", "vps.ai.groq-model", default = "qwen/qwen3.8-27b"),
    SEARCH_GROQ_MODEL("search.groq.model", "vps.search.groq-model", default = "openai/gpt-oss-120b"),

    SEARCH_PROVIDER("search.provider", "vps.search.provider", default = "serpapi", choices = listOf("serpapi", "brave", "deepseek", "amd", "alibaba", "groq")),
    SEARCH_SERPAPI_KEY("search.serpapi.key", "vps.search.serpapi-key", secret = true),
    SEARCH_BRAVE_KEY("search.brave.key", "vps.search.brave-key", secret = true),
    SEARCH_DEEPSEEK_KEY("search.deepseek.api-key", "vps.search.deepseek-api-key", secret = true),
    SEARCH_DEEPSEEK_BASE_URL("search.deepseek.base-url", "vps.search.deepseek-base-url"),
    SEARCH_DEEPSEEK_MODEL("search.deepseek.model", "vps.search.deepseek-model"),

    /** API de afiliados da Shopee: com as duas, a Shopee é buscada nela e só entram anúncios ativos. */
    SHOPEE_APP_ID("shopee.app-id", "vps.shopee.app-id"),
    SHOPEE_APP_SECRET("shopee.app-secret", "vps.shopee.app-secret", secret = true),

    /** Creators API da Amazon: com as duas (e a tag em Lojas), a Amazon é buscada nela e só entra produto à venda. */
    AMAZON_CREATORS_ID("amazon.creators-id", "vps.amazon.creators-id"),
    AMAZON_CREATORS_SECRET("amazon.creators-secret", "vps.amazon.creators-secret", secret = true);

    val isUrl get() = id.endsWith("base-url")

    companion object {
        fun byId(id: String): Setting? = entries.firstOrNull { it.id == id }
    }
}
