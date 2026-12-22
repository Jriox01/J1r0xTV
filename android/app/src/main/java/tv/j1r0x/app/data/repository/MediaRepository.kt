package tv.j1r0x.app.data.repository

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import tv.j1r0x.app.data.api.*
import tv.j1r0x.app.domain.model.MediaItem
import tv.j1r0x.app.domain.model.SourceOption
import tv.j1r0x.app.utils.*

class MediaRepository(val store: SourceStore) {
    private suspend fun combined(type: String, page: Int, query: String?) = coroutineScope {
        val sources = store.read().filter { it.enabled }
        check(sources.isNotEmpty()) { "Откройте Настройки → Источники контента и подключите медиатеку" }
        val results = sources.map { source ->
            async {
                try { UniversalApi.page(source,type,page,query) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { null }
            }
        }.awaitAll().filterNotNull()
        check(results.isNotEmpty()) { "Проверьте подключение в настройках источников" }
        results.flatten().distinctBy { it.id to it.type }
    }

    suspend fun catalog(type: String, page: Int = 1) = combined(type,page,null)
    suspend fun search(value: String, page: Int = 1) = combined("",page,value)

    private suspend fun owner(key: String) = store.read().firstOrNull {
        it.enabled && key.startsWith("api:${it.id}:")
    } ?: error("Источник недоступен. Проверьте настройки медиатеки")

    suspend fun details(type: String, id: String) = UniversalApi.details(owner(id),type,id)

    suspend fun sources(input: MediaItem): Pair<MediaItem,List<SourceOption>> {
        val source = owner(input.id)
        return input to listOf(SourceOption(source.id,source.name))
    }

    suspend fun source(item: MediaItem, sourceId: String): JsonObject {
        val source = owner(item.id)
        require(source.id == sourceId)
        val result = UniversalApi.get(source,"playback/${item.type}/${item.id.substringAfterLast(':')}")
        require(streamUrls(result).all { it.startsWith("https://") })
        return result
    }

    suspend fun resolve(sourceId: String, data: JsonObject): JsonObject {
        val source = store.read().first { it.enabled && it.id == sourceId }
        val ticket = data.text("id")
        require(ticket.matches(Regex("[A-Za-z0-9_-]{1,100}")))
        return UniversalApi.get(source,"streams/$ticket").also {
            require(streamUrls(it).all { url -> url.startsWith("https://") })
        }
    }
}
