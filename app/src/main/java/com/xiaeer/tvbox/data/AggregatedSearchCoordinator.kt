package com.xiaeer.tvbox.data

import com.xiaeer.tvbox.data.model.Source
import com.xiaeer.tvbox.parser.ParsedMediaItem
import com.xiaeer.tvbox.parser.ParserResult
import com.xiaeer.tvbox.data.dao.SearchPreference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable

@Serializable
data class SearchVariantPayload(
    val sourceId: String,
    val sourceName: String,
    val mediaId: String,
    val mediaType: String? = null,
    val priority: Int = 0
)

data class AggregatedSearchItem(
    val key: String,
    val title: String,
    val cover: String?,
    val year: String?,
    val mediaType: String?,
    val remarks: String?,
    val variants: List<SearchVariantPayload>,
    val contentId: String? = null,
    val preferredSourceId: String? = null,
    val preferredMediaId: String? = null,
    val coverSourceId: String? = null
) {
    fun preferredVariant(): SearchVariantPayload = variants.firstOrNull {
        it.sourceId == preferredSourceId && it.mediaId == preferredMediaId
    } ?: variants.maxByOrNull(SearchVariantPayload::priority) ?: variants.first()

    fun displayItem(): ParsedMediaItem = ParsedMediaItem(
        id = key,
        title = title,
        cover = cover,
        sourceId = coverSourceId,
        year = year,
        mediaType = mediaType,
        remarks = listOfNotNull(year, mediaTypeLabel(mediaType), "${variants.size}个来源")
            .distinct().joinToString(" · ")
    )

    private fun mediaTypeLabel(type: String?): String? = when (type) {
        "movie" -> "电影"
        "series" -> "剧集"
        "variety" -> "综艺"
        "anime" -> "动漫"
        "short_drama" -> "短剧"
        else -> type
    }
}

data class SearchSourcePage(
    val sourceId: String,
    val page: Int,
    val pageCount: Int,
    val reachedEnd: Boolean,
    val error: String?
)

data class AggregatedSearchBatch(
    val items: List<AggregatedSearchItem>,
    val pages: List<SearchSourcePage>,
    val failedSources: Int
)

class AggregatedSearchCoordinator(private val repository: MediaSourceRepository) {
    private data class Candidate(val source: Source, val item: ParsedMediaItem)
    private data class SourceResult(
        val index: Int,
        val page: SearchSourcePage,
        val candidates: List<Candidate>
    )

    suspend fun search(
        keyword: String,
        requests: List<Pair<Source, Int>>,
        onPartial: suspend (List<AggregatedSearchItem>) -> Unit = {}
    ): AggregatedSearchBatch {
        val semaphore = Semaphore(3)
        val results = arrayOfNulls<List<Candidate>>(requests.size)
        val pages = mutableListOf<SearchSourcePage>()
        val known = mutableMapOf<String, SearchPreference>()
        val checkedTitles = mutableSetOf<String>()
        val normalizedKeyword = MediaIdentity.normalizeTitle(keyword)
        var waitingForDetails = false

        suspend fun aggregate(candidates: List<Candidate>) = withContext(Dispatchers.Default) {
            val newTitles = candidates.mapNotNullTo(mutableSetOf()) { candidate ->
                if (needsDetail(candidate)) null
                else MediaIdentity.normalizeTitle(candidate.item.title).takeIf(checkedTitles::add)
            }
            if (newTitles.isNotEmpty()) known.putAll(repository.findSearchPreferences(newTitles))
            groupItems(candidates, normalizedKeyword, known)
        }

        // 请求并行，结果串行交付。排队时间也计入每个来源的截止时间。
        channelFlow {
            requests.forEachIndexed { index, (source, page) ->
                launch(Dispatchers.IO) {
                    val result = withTimeoutOrNull(15_000L) {
                        semaphore.withPermit { repository.search(source, keyword, page) }
                    } ?: ParserResult(emptyList(), errorMessage = "搜索超时")
                    val pageInfo = SearchSourcePage(
                        sourceId = source.id,
                        page = page,
                        pageCount = result.pageCount,
                        reachedEnd = result.items.isEmpty() || (result.pageCount > 0 && page >= result.pageCount),
                        error = result.errorMessage
                    )
                    send(SourceResult(index, pageInfo, result.items.map { Candidate(source, it) }))
                }
            }
        }.collect { result ->
            pages += result.page
            results[result.index] = result.candidates
            if (result.candidates.isNotEmpty()) {
                waitingForDetails = waitingForDetails || withContext(Dispatchers.Default) {
                    result.candidates.any(::needsDetail)
                }
                if (pages.size < requests.size || waitingForDetails) onPartial(aggregate(result.candidates))
            }
        }

        val items = withContext(Dispatchers.Default) {
            // 无论哪个来源先返回，补全名额和最终排序均按原来源顺序分配。
            val raw = results.filterNotNull().flatten()
            val enriched = enrich(raw)
            aggregate(enriched)
        }
        return AggregatedSearchBatch(items, pages, pages.count { it.error != null })
    }

    private fun needsDetail(candidate: Candidate): Boolean =
        MediaIdentity.normalizeYear(candidate.item.year) == null ||
            MediaIdentity.normalizeType(candidate.item.mediaType) == null

    private suspend fun enrich(raw: List<Candidate>): List<Candidate> = coroutineScope {
        val semaphore = Semaphore(2)
        val details = raw.asSequence().filter(::needsDetail).take(12).map { candidate ->
            async {
                // 各任务独立超时，已经成功的补全结果不会被慢请求一起丢弃。
                val detail = withTimeoutOrNull(8_000L) {
                    semaphore.withPermit {
                        withTimeoutOrNull(6_000L) {
                            repository.fetchDetail(candidate.source, candidate.item.id)
                        }
                    }
                }
                val item = candidate.item
                val enriched = detail?.copy(
                    id = item.id,
                    cover = detail.cover ?: item.cover,
                    year = detail.year ?: item.year,
                    mediaType = detail.mediaType ?: item.mediaType,
                    remarks = detail.remarks ?: item.remarks,
                    sourceId = candidate.source.id
                )
                (candidate.source.id to item.id) to enriched
            }
        }.toList().awaitAll().toMap()
        raw.map { candidate ->
            val detail = details[candidate.source.id to candidate.item.id]
            if (detail != null) candidate.copy(item = detail) else candidate
        }
    }

    private fun groupItems(
        candidates: List<Candidate>,
        normalizedKeyword: String,
        preferences: Map<String, SearchPreference>
    ): List<AggregatedSearchItem> {
        val grouped = candidates.groupBy { SearchAggregation.identityKey(it.item, it.source.id) }
        return grouped.map { (key, group) ->
            val first = group.first()
            val year = MediaIdentity.normalizeYear(first.item.year)
            val type = MediaIdentity.normalizeType(first.item.mediaType)
            val known = if (year != null && type != null) preferences[key] else null
            val coverOwner = group.firstOrNull { !it.item.cover.isNullOrBlank() }
            AggregatedSearchItem(
                key = key,
                title = first.item.title,
                cover = coverOwner?.item?.cover,
                coverSourceId = coverOwner?.source?.id,
                year = year,
                mediaType = type,
                remarks = first.item.remarks,
                variants = group.map { candidate ->
                    SearchVariantPayload(
                        sourceId = candidate.source.id,
                        sourceName = candidate.source.name,
                        mediaId = candidate.item.id,
                        mediaType = MediaIdentity.normalizeType(candidate.item.mediaType),
                        priority = candidate.source.priority
                    )
                }.distinctBy { it.sourceId to it.mediaId },
                contentId = known?.contentId,
                preferredSourceId = known?.sourceId,
                preferredMediaId = known?.mediaId
            )
        }.sortedWith(
            compareByDescending<AggregatedSearchItem> { MediaIdentity.normalizeTitle(it.title) == normalizedKeyword }
                .thenByDescending { it.variants.size }
        )
    }
}

object SearchAggregation {
    fun merge(
        previous: Map<String, AggregatedSearchItem>,
        incoming: List<AggregatedSearchItem>
    ): Map<String, AggregatedSearchItem> {
        val merged = LinkedHashMap(previous)
        incoming.forEach { item ->
            val current = merged[item.key]
            merged[item.key] = if (current == null) item else current.copy(
                cover = current.cover ?: item.cover,
                coverSourceId = if (current.cover != null) current.coverSourceId else item.coverSourceId,
                variants = (current.variants + item.variants).distinctBy { it.sourceId to it.mediaId },
                contentId = current.contentId ?: item.contentId,
                preferredSourceId = current.preferredSourceId ?: item.preferredSourceId,
                preferredMediaId = current.preferredMediaId ?: item.preferredMediaId
            )
        }
        return merged
    }

    fun identityKey(item: ParsedMediaItem, sourceId: String): String {
        val title = MediaIdentity.normalizeTitle(item.title)
        val year = MediaIdentity.normalizeYear(item.year)
        val type = MediaIdentity.normalizeType(item.mediaType)
        return if (title.isNotBlank() && year != null && type != null) {
            "$title|$year|$type"
        } else {
            "variant|$sourceId|${item.id}"
        }
    }
}
