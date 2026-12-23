package tv.j1r0x.app.data.api

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import tv.j1r0x.app.utils.*
import java.util.UUID
import java.util.concurrent.TimeUnit

class AccessDenied(message: String) : IllegalStateException(message)

enum class ApiRole(val label: String, val feature: String) {
    CATALOG("Каталог", "catalog"),
    PLAYBACK("Воспроизведение", "playback"),
    IMAGES("Постеры и фоны", "images"),
    METADATA("Метаданные", "metadata")
}

enum class Auth { NONE, BEARER, KEY, BASIC }

data class SourceConfiguration(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val base: String = "",
    val auth: Auth = Auth.NONE,
    val login: String = "",
    val secret: String = "",
    val enabled: Boolean = true,
    val role: ApiRole = ApiRole.CATALOG,
    val catalogId: String = ""
) {
    override fun toString() = "Source($id)"

    fun request(path: String, params: Map<String,String> = emptyMap()): Request {
        val url = base.toHttpUrlOrNull()
        require(url != null && url.isHttps && url.username.isEmpty() && url.password.isEmpty()
            && url.query == null && url.fragment == null && base.startsWith("https://")
            && '\\' !in base && '@' !in base) { "Нужен HTTPS URL без логина, параметров и фрагмента" }
        require(name.isNotBlank() && name.length <= 80) { "Укажите название" }
        require(auth == Auth.NONE || secret.isNotBlank() && (auth == Auth.BASIC || secret.all { it in ' '..'~' })) { "Проверьте ключ или пароль" }
        val target = url.newBuilder().addPathSegments(path)
        params.forEach { (k,v) -> target.addQueryParameter(k,v) }
        val builder = Request.Builder().url(target.build())
        when (auth) {
            Auth.NONE -> Unit
            Auth.KEY -> builder.header("X-API-Key", secret)
            Auth.BEARER -> builder.header("Authorization", "Bearer $secret")
            Auth.BASIC -> {
                require(login.isNotBlank() && ':' !in login) { "Проверьте логин" }
                builder.header("Authorization", Credentials.basic(login, secret, Charsets.UTF_8))
            }
        }
        return builder.build()
    }
}

object UniversalApi : MediaApi()

open class MediaApi(builder: OkHttpClient.Builder = OkHttpClient.Builder()) {
    private val client = builder.followRedirects(false).followSslRedirects(false)
        .callTimeout(12, TimeUnit.SECONDS).build()
    private val slots = Semaphore(3)
    private val LIMIT = 1048576L
    private val validId = Regex("[A-Za-z0-9_-]{1,100}")

    fun decode(status: Int, body: String): JsonObject {
        if (status == 401 || status == 403) throw AccessDenied("Доступ отклонён. Проверьте права и срок действия ключа")
        check(status == 200) { "Ошибка HTTP $status" }
        return runCatching { Json.parseToJsonElement(body).jsonObject }
            .getOrNull() ?: error("Некорректный JSON")
    }

    suspend fun get(source: SourceConfiguration, path: String, params: Map<String,String> = emptyMap()) =
        slots.withPermit {
            val request = source.request(path, params)
            withContext(Dispatchers.IO) {
                try {
                    client.newCall(request).execute().use { response ->
                        if (response.code != 200) decode(response.code, "")
                        val stream = response.body!!.source()
                        check(!stream.request(LIMIT + 1)) { "Ответ больше 1 МиБ" }
                        decode(response.code, stream.readUtf8())
                    }
                } catch (_: java.io.IOException) { error("Сервер недоступен или ошибка TLS") }
            }
        }

    fun capabilities(info: JsonObject, role: ApiRole = ApiRole.CATALOG): String {
        val features = (info["features"] as? JsonArray)?.map { it.jsonPrimitive.content }.orEmpty()
        check(info["api"] == JsonPrimitive("j1rox/1") &&
            features.contains(role.feature) && (role != ApiRole.CATALOG || features.containsAll(listOf("search","details")))) { "Несовместимый API" }
        return "Сервер доступен, доступ разрешён • ${role.label}"
    }

    suspend fun verify(source: SourceConfiguration): String {
        val status = capabilities(get(source,"info"),source.role)
        if (source.role == ApiRole.CATALOG) page(source,"movie",1,null)
        return status
    }

    fun item(source: SourceConfiguration, raw: JsonObject): tv.j1r0x.app.domain.model.MediaItem {
        val id = raw.text("id")
        require(validId.matches(id) && raw.text("media_type") in listOf("movie","tv")
            && raw.text("title").isNotBlank()) { "Ошибка карточки" }
        return parseMedia(JsonObject(raw + ("id" to JsonPrimitive("api:${source.id}:$id"))))
    }

    suspend fun page(source: SourceConfiguration, type: String, page: Int, query: String?) =
        get(source, if (query == null) "catalog" else "search",
            mapOf("page" to page.toString()) + if (query == null) ("type" to type) else ("q" to query))
            .let { root -> parsePage(source,type,query,root) }

    fun parsePage(source: SourceConfiguration, type: String, query: String?, root: JsonObject): List<tv.j1r0x.app.domain.model.MediaItem> {
                val items = root["items"] as? JsonArray ?: error("Нет массива items")
                require(items.size <= 100)
                return items.map { item(source,it.jsonObject).also { m -> require(query != null || m.type == type) } }
            }

    suspend fun details(source: SourceConfiguration, type: String, key: String): tv.j1r0x.app.domain.model.MediaItem {
        val id = key.substringAfterLast(':')
        require(validId.matches(id) && type in listOf("movie","tv"))
        return item(source,get(source,"details/$type/$id")).also {
            require(it.id == key && it.type == type)
        }
    }
}
