package ai.videosearch.settings

import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.Response
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * Lista de modelos que o provedor oferece (`GET {base}/models`, formato da OpenAI), para o painel mostrar o que
 * escolher. O endereço e a chave vêm das configurações salvas, nunca da requisição: a chave não sai do servidor.
 */
@ApplicationScoped
class ProviderModels {
    @Inject lateinit var settings: RuntimeSettings

    @Inject lateinit var mapper: ObjectMapper

    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

    private class Target(val label: String, val base: Setting, val key: Setting)

    fun list(target: String): List<String> {
        val t = TARGETS[target.lowercase()] ?: throw IllegalArgumentException("Provedor desconhecido: $target")
        val key = settings.get(t.key).trim()
        if (key.isEmpty()) throw IllegalArgumentException("Salve a chave de ${t.label} antes de buscar os modelos.")
        val url = settings.get(t.base).trim().trimEnd('/') + "/models"
        val res = try {
            http.send(
                HttpRequest.newBuilder(URI(url)).header("Authorization", "Bearer $key").timeout(Duration.ofSeconds(20)).GET().build(),
                HttpResponse.BodyHandlers.ofString(),
            )
        } catch (e: Exception) {
            throw failure("${t.label} não respondeu: ${e.message ?: e.javaClass.simpleName}")
        }
        if (res.statusCode() !in 200..299) {
            val why = ai.videosearch.ai.DeepSeekClient.providerMessage(mapper, res.body())
            throw failure("${t.label} respondeu ${res.statusCode()}" + (why?.let { ": $it" } ?: ""))
        }
        return parse(mapper, res.body())
    }

    private fun failure(message: String) = WebApplicationException(
        Response.status(502).entity(mapOf("error" to message)).type("application/json").build(),
    )

    companion object {
        private val TARGETS = mapOf(
            "alibaba" to Target("Alibaba Cloud", Setting.ALIBABA_BASE_URL, Setting.ALIBABA_KEY),
            "groq" to Target("Groq", Setting.GROQ_BASE_URL, Setting.GROQ_KEY),
            "amd" to Target("AMD", Setting.AI_AMD_BASE_URL, Setting.AI_AMD_KEY),
            "deepseek" to Target("o provedor DeepSeek", Setting.AI_DEEPSEEK_BASE_URL, Setting.AI_DEEPSEEK_KEY),
        )

        /** `data[].id` do formato da OpenAI, sem repetir e em ordem alfabética. Corpo inválido vira lista vazia. */
        fun parse(mapper: ObjectMapper, body: String): List<String> = runCatching {
            mapper.readTree(body).path("data").mapNotNull { it.path("id").asText("").trim().takeIf { id -> id.isNotEmpty() } }.distinct().sorted()
        }.getOrDefault(emptyList())
    }
}
