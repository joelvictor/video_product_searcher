package ai.videosearch.settings

import io.quarkus.narayana.jta.QuarkusTransaction
import io.quarkus.test.junit.QuarkusTest
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.path.json.JsonPath
import jakarta.inject.Inject
import org.hamcrest.Matchers.containsString
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@QuarkusTest
class SettingsResourceTest {
    @Inject lateinit var settings: RuntimeSettings

    private fun api() = given().header("Authorization", "Bearer senha-de-teste").contentType(ContentType.JSON)

    private fun view(): Map<String, Map<String, Any?>> =
        JsonPath(api().get("/api/settings").then().statusCode(200).extract().asString())
            .getList<Map<String, Any?>>("settings").associateBy { it["id"] as String }

    @AfterEach
    fun clean() {
        QuarkusTransaction.requiringNew().run { AppSetting.deleteAll() }
        settings.update(emptyMap())
    }

    /** Servidor do provedor: responde [status]/[body] a qualquer GET e guarda (caminho, Authorization). */
    private fun <T> withProvider(status: Int, body: String, block: (base: String, seen: List<Pair<String, String?>>) -> T): T {
        val seen = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String?>>()
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            seen += ex.requestURI.path to ex.requestHeaders.getFirst("Authorization")
            val out = body.toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(status, out.size.toLong())
            ex.responseBody.use { it.write(out) }
        }
        server.start()
        try {
            return block("http://127.0.0.1:${server.address.port}", seen)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `lista os modelos pela API do provedor, em ordem, sem repetir e sem expor a chave`() =
        withProvider(200, """{"object":"list","data":[{"id":"qwen-plus"},{"id":"qwen-max"},{"id":"qwen-plus"},{"id":""}]}""") { base, seen ->
            api().body("""{"values":{"alibaba.base-url":"$base/compatible-mode/v1","alibaba.api-key":"sk-ali-abcd1234"}}""").put("/api/settings").then().statusCode(200)
            val res = api().get("/api/settings/models/alibaba").then().statusCode(200).extract().asString()
            assertEquals(listOf("qwen-max", "qwen-plus"), JsonPath(res).getList<String>("models"))
            assertFalse(res.contains("sk-ali-abcd1234"))
            assertEquals(listOf("/compatible-mode/v1/models" to "Bearer sk-ali-abcd1234"), seen)
        }

    @Test
    fun `erro do provedor ao listar modelos volta como 502 com o motivo dele`() =
        withProvider(401, """{"error":{"message":"Incorrect API key provided."}}""") { base, _ ->
            api().body("""{"values":{"ai.amd.base-url":"$base/v1","ai.amd.api-key":"tl-chave"}}""").put("/api/settings").then().statusCode(200)
            api().get("/api/settings/models/amd").then().statusCode(502)
                .body("error", containsString("401")).body("error", containsString("Incorrect API key provided."))
        }

    @Test
    fun `listar modelos exige provedor conhecido, chave salva e a senha do painel`() {
        given().get("/api/settings/models/alibaba").then().statusCode(401)
        api().get("/api/settings/models/outro").then().statusCode(400)
        api().get("/api/settings/models/alibaba").then().statusCode(400).body("error", containsString("chave"))
    }

    @Test
    fun `interpreta a lista de modelos no formato da OpenAI`() {
        val mapper = com.fasterxml.jackson.databind.ObjectMapper()
        assertEquals(listOf("a", "b"), ProviderModels.parse(mapper, """{"data":[{"id":"b"},{"id":"a"},{"id":"a"}]}"""))
        assertEquals(emptyList<String>(), ProviderModels.parse(mapper, """{"data":[]}"""))
        assertEquals(emptyList<String>(), ProviderModels.parse(mapper, "<html>"))
    }

    @Test
    fun `exige a senha do painel`() {
        given().get("/api/settings").then().statusCode(401)
        given().contentType(ContentType.JSON).body("""{"values":{}}""").put("/api/settings").then().statusCode(401)
    }

    @Test
    fun `salva provedor e chave, usa na hora e nunca devolve a chave`() {
        val secret = "AIzaSyDUMMY-1234567890-abcd"
        api().body("""{"values":{"ai.provider":"deepseek","ai.deepseek.api-key":"$secret","ai.deepseek.base-url":"https://openrouter.ai/api/v1"}}""")
            .put("/api/settings").then().statusCode(200).body(org.hamcrest.Matchers.not(containsString(secret)))

        val v = view()
        assertEquals("deepseek", v.getValue("ai.provider")["value"])
        assertEquals("PANEL", v.getValue("ai.provider")["source"])
        assertEquals(true, v.getValue("ai.deepseek.api-key")["configured"])
        assertEquals(null, v.getValue("ai.deepseek.api-key")["value"])
        assertEquals("••••abcd", v.getValue("ai.deepseek.api-key")["hint"])
        assertEquals("https://openrouter.ai/api/v1", v.getValue("ai.deepseek.base-url")["value"])

        // vale já na próxima chamada, e /api/config reflete a escolha
        assertEquals(secret, settings.get(Setting.AI_DEEPSEEK_KEY))
        api().get("/api/config").then().statusCode(200)
            .body("aiProvider", org.hamcrest.Matchers.equalTo("deepseek"))
            .body("aiConfigured", org.hamcrest.Matchers.equalTo(true))
    }

    @Test
    fun `a chave fica cifrada no banco`() {
        api().body("""{"values":{"search.serpapi.key":"serp-chave-longa-9999"}}""").put("/api/settings").then().statusCode(200)
        val stored = QuarkusTransaction.requiringNew().call { AppSetting.findById("search.serpapi.key")!!.value }
        assertFalse(stored.contains("serp-chave"))
        assertTrue(stored.startsWith(SecretBox.PREFIX))
    }

    @Test
    fun `null remove a alteracao e volta ao ambiente`() {
        api().body("""{"values":{"search.provider":"brave"}}""").put("/api/settings").then().statusCode(200)
        assertEquals("brave", settings.get(Setting.SEARCH_PROVIDER))
        api().body("""{"values":{"search.provider":null}}""").put("/api/settings").then().statusCode(200)
        assertEquals("serpapi", settings.get(Setting.SEARCH_PROVIDER))
        assertTrue(view().getValue("search.provider")["source"] != "PANEL")
    }

    @Test
    fun `campo ausente fica como esta`() {
        api().body("""{"values":{"ai.gemini.model":"gemini-x","search.brave.key":"brave-chave-longa-1111"}}""").put("/api/settings").then().statusCode(200)
        api().body("""{"values":{"ai.gemini.model":"gemini-y"}}""").put("/api/settings").then().statusCode(200)
        assertEquals("gemini-y", settings.get(Setting.AI_GEMINI_MODEL))
        assertEquals("brave-chave-longa-1111", settings.get(Setting.SEARCH_BRAVE_KEY))
    }

    @Test
    fun `recusa valores invalidos`() {
        api().body("""{"values":{"ai.provider":"openai"}}""").put("/api/settings").then().statusCode(400)
        api().body("""{"values":{"ai.deepseek.base-url":"file:///etc/passwd"}}""").put("/api/settings").then().statusCode(400)
        api().body("""{"values":{"ai.deepseek.base-url":"https://user:pw@x.com"}}""").put("/api/settings").then().statusCode(400)
        api().body("""{"values":{"ai.gemini.api-key":"com espaço"}}""").put("/api/settings").then().statusCode(400)
        api().body("""{"values":{"nao.existe":"x"}}""").put("/api/settings").then().statusCode(400)
        assertEquals("gemini", settings.get(Setting.AI_PROVIDER))
    }
}
