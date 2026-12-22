package tv.j1r0x.app.data.repository

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import tv.j1r0x.app.data.api.*
import tv.j1r0x.app.domain.model.MediaItem
import tv.j1r0x.app.domain.model.SourceOption
import tv.j1r0x.app.utils.*

fun interface SourceReader {
    suspend fun read(): List<SourceConfiguration>
}

class MediaRepository(private val store: SourceReader, private val api: MediaApi = UniversalApi) {
    private suspend fun combined(type: String, page: Int, query: String?) = coroutineScope {
        val active = store.read().filter { it.enabled }
        val sources = active.filter { it.role == ApiRole.CATALOG }
        check(sources.isNotEmpty()) { "Откройте Настройки → API и источники и подключите медиатеку" }
        val results = sources.map { source ->
            async {
                try { Result.success(enrich(api.page(source,type,page,query),source,active)) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { Result.failure(e) }
            }
        }.awaitAll()
        val pages = results.mapNotNull { it.getOrNull() }
        if (pages.isEmpty()) {
            results.firstNotNullOfOrNull { it.exceptionOrNull() as? AccessDenied }?.let { throw it }
        }
        check(pages.isNotEmpty()) { "Проверьте подключение в настройках источников" }
        pages.flatten().distinctBy { it.id to it.type }
    }

    suspend fun catalog(type: String, page: Int = 1) = combined(type,page,null)
    suspend fun search(value: String, page: Int = 1) = combined("",page,value)

    private suspend fun owner(key: String) = store.read().firstOrNull {
        it.role == ApiRole.CATALOG && it.enabled && key.startsWith("api:${it.id}:")
    } ?: error("Источник недоступен. Проверьте настройки медиатеки")

    private suspend fun enrich(
        items: List<MediaItem>, catalog: SourceConfiguration, active: List<SourceConfiguration>
    ): List<MediaItem> {
        var result = items
        for (service in active.filter { it.catalogId == catalog.id &&
            it.role in setOf(ApiRole.IMAGES, ApiRole.METADATA) }) {
            val fields = mutableMapOf<Pair<String,String>,JsonObject>()
            for ((type,group) in items.groupBy { it.type }) {
                for (batch in group.chunked(40)) {
                    val ids = batch.joinToString(",") { it.id.substringAfterLast(':') }
                    try {
                        val response = api.get(service,service.role.feature,mapOf("type" to type,"ids" to ids))
                        val rows = response["items"]!!.jsonArray
                        require(rows.size <= batch.size)
                        for (row in rows) fields[type to row.jsonObject.text("id")] = row.jsonObject
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { continue } // Optional fields must not block the catalog.
                }
            }
            result = result.map { item ->
                val data = fields[item.type to item.id.substringAfterLast(':')] ?: return@map item
                if (service.role == ApiRole.IMAGES) item.copy(
                    poster = imageUrl(data.text("poster")), backdrop = imageUrl(data.text("backdrop"))
                ) else item.copy(
                    overview = data.text("overview","description").ifBlank { item.overview },
                    rating = data.text("rating","vote_average").take(4).ifBlank { item.rating }
                )
            }
        }
        return result
    }

    suspend fun details(type: String, id: String): MediaItem {
        val catalog = owner(id)
        return enrich(listOf(api.details(catalog,type,id)),catalog,store.read().filter { it.enabled }).single()
    }

    private suspend fun playback(key: String): SourceConfiguration {
        val catalog = owner(key)
        return store.read().singleOrNull {
            it.enabled && it.role == ApiRole.PLAYBACK && it.catalogId == catalog.id
        } ?: error("Подключите API воспроизведения для этого каталога")
    }

    suspend fun sources(input: MediaItem): Pair<MediaItem,List<SourceOption>> {
        val source = playback(input.id)
        return input to listOf(SourceOption(source.id,source.name))
    }

    suspend fun source(item: MediaItem, sourceId: String): JsonObject {
        val source = playback(item.id)
        require(source.id == sourceId)
        val result = api.get(source,"playback/${item.type}/${item.id.substringAfterLast(':')}")
        require(streamUrls(result).all { it.startsWith("https://") })
        return result
    }

    suspend fun resolve(sourceId: String, data: JsonObject): JsonObject {
        val rows = store.read()
        val source = rows.first { it.enabled && it.role == ApiRole.PLAYBACK && it.id == sourceId }
        require(rows.any { it.enabled && it.role == ApiRole.CATALOG && it.id == source.catalogId })
        val ticket = data.text("id")
        require(ticket.matches(Regex("[A-Za-z0-9_-]{1,100}")))
        return api.get(source,"streams/$ticket").also {
            require(streamUrls(it).all { url -> url.startsWith("https://") })
        }
    }
}
