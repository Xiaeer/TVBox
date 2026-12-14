package com.xiaeer.tvbox.data

import androidx.room.withTransaction
import com.xiaeer.tvbox.data.dao.SearchPreference
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import com.xiaeer.tvbox.data.model.*
import com.xiaeer.tvbox.network.SourceSession
import com.xiaeer.tvbox.parser.LegacyRuleMigrator
import com.xiaeer.tvbox.parser.ParsedCategory
import com.xiaeer.tvbox.parser.ParsedEpisode
import com.xiaeer.tvbox.parser.ResolvedPlayStream
import com.xiaeer.tvbox.parser.ParsedMediaItem
import com.xiaeer.tvbox.parser.ParserResult
import com.xiaeer.tvbox.parser.RuleValidationResult
import com.xiaeer.tvbox.parser.SourceParserFactory
import com.xiaeer.tvbox.parser.SourceRule
import com.xiaeer.tvbox.util.LogUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 媒体源仓库 - 处理源规则解析和数据获取
 *
 * 使用 SourceParserFactory 统一执行 v2 JSON 规则。
 */
class MediaSourceRepository(
    private val db: AppDatabase?,
    private val parserFactory: SourceParserFactory
) {
    private val sourceMutex = Mutex()
    private val sessions = ConcurrentHashMap<String, SourceSession>()
    @Volatile private var migrationComplete = false

    suspend fun ensureRulesMigrated() = withContext(Dispatchers.IO) {
        if (migrationComplete) return@withContext
        sourceMutex.withLock {
            if (migrationComplete) return@withLock
            val database = db ?: return@withLock
            database.sourceDao().getAllSync().forEach { source ->
                val raw = source.ruleJson ?: return@forEach
                val parsed = parserFactory.parseRule(raw)
                if (parsed != null) {
                    if (source.enabled) cacheRule(source.id, parsed)
                    return@forEach
                }
                val migrated = LegacyRuleMigrator.migrate(raw)
                if (migrated.rule != null) {
                    val encoded = parserFactory.encodeRule(migrated.rule)
                    database.sourceDao().insert(
                        source.copy(
                            url = migrated.rule.baseUrl,
                            ruleJson = encoded,
                            type = "api"
                        )
                    )
                    if (source.enabled) cacheRule(source.id, migrated.rule)
                } else {
                    LogUtil.w("Invalid rule disabled during migration")
                    val invalidType = if (migrated.error?.startsWith("旧 HTML") == true) {
                        "legacy_html"
                    } else {
                        "invalid_v2"
                    }
                    revoke(source.id)
                    database.sourceDao().insert(source.copy(enabled = false, type = invalidType))
                }
            }
            migrationComplete = true
        }
    }

    private fun cacheRule(sourceId: String, rule: SourceRule) {
        sessions.put(sourceId, SourceSession(rule))?.revoke()
    }

    private fun revoke(sourceId: String) {
        sessions.remove(sourceId)?.revoke()
    }

    internal fun activeSession(sourceId: String): SourceSession? = sessions[sourceId]

    private suspend fun resolveSession(source: Source): SourceSession? {
        if (!source.enabled) return null
        if (db == null) {
            val rule = source.ruleJson?.let(parserFactory::parseRule) ?: return null
            return SourceSession(rule)
        }
        ensureRulesMigrated()
        // 生产环境仅使用从数据库启用记录建立的会话，不回退到页面持有的旧规则。
        return sourceMutex.withLock { sessions[source.id] }
    }

    private suspend fun <T> withRule(source: Source, unavailable: T, block: suspend (SourceRule) -> T): T {
        val session = resolveSession(source) ?: return unavailable
        return try {
            session.run(block)
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            if (session.active) throw e
            unavailable
        }
    }

    /**
     * 解析规则 JSON 字符串为 SourceRule
     */
    fun parseRule(ruleJson: String): SourceRule? {
        return parserFactory.parseRule(ruleJson)
    }

    fun validateRule(ruleJson: String): RuleValidationResult = parserFactory.validateRule(ruleJson)

    fun encodeRule(rule: SourceRule): String = parserFactory.encodeRule(rule)

    suspend fun getRule(source: Source): SourceRule? = withContext(Dispatchers.IO) {
        resolveSession(source)?.rule
    }

    /**
     * 获取分类列表
     */
    suspend fun fetchCategories(source: Source): List<ParsedCategory> = withContext(Dispatchers.IO) {
        try {
            withRule(source, emptyList()) { rule -> parserFactory.fetchCategories(rule) }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            LogUtil.e("fetchCategories failed", e)
            emptyList()
        }
    }

    private fun ParserResult.forSource(source: Source): ParserResult =
        copy(items = items.map { it.copy(sourceId = source.id) })

    /**
     * 获取首页列表
     */
    suspend fun fetchHomeList(source: Source, typeId1: String = "1"): ParserResult = withContext(Dispatchers.IO) {
        try {
            withRule(source, ParserResult(emptyList())) { rule ->
                parserFactory.fetchHomeList(rule, typeId1).forSource(source)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            LogUtil.e("fetchHomeList failed", e)
            ParserResult(emptyList())
        }
    }

    /**
     * 获取分类列表（分页）
     */
    suspend fun fetchCategoryList(
        source: Source,
        categoryId: String,
        page: Int,
        filters: Map<String, String> = emptyMap()
    ): ParserResult = withContext(Dispatchers.IO) {
        try {
            withRule(source, ParserResult(emptyList())) { rule ->
                parserFactory.fetchCategoryList(rule, categoryId, page, filters).forSource(source)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            LogUtil.e("fetchCategoryList failed", e)
            ParserResult(emptyList())
        }
    }

    /**
     * 获取详情
     */
    suspend fun fetchDetail(source: Source, vodId: String): ParsedMediaItem? = withContext(Dispatchers.IO) {
        try {
            withRule(source, null) { rule -> parserFactory.fetchDetail(rule, vodId) }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            LogUtil.e("fetchDetail failed", e)
            null
        }
    }

    suspend fun resolvePlayStream(
        source: Source,
        vodId: String,
        episode: ParsedEpisode
    ): ResolvedPlayStream? = withContext(Dispatchers.IO) {
        withRule(source, null) { rule -> parserFactory.resolvePlayStream(rule, vodId, episode) }
    }

    /**
     * 搜索
     */
    suspend fun search(source: Source, keyword: String, page: Int = 1): ParserResult = withContext(Dispatchers.IO) {
        try {
            withRule(source, ParserResult(emptyList())) { rule ->
                parserFactory.search(rule, keyword, page).forSource(source)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            LogUtil.e("search failed", e)
            ParserResult(emptyList())
        }
    }

    /**
     * 添加源
     */
    suspend fun addSource(name: String, ruleJson: String) = withContext(Dispatchers.IO) {
        val database = db ?: return@withContext
        val rule = parserFactory.requireImportableRule(ruleJson)
        val source = Source(
            id = newId("source"),
            name = name.ifBlank { rule.name },
            url = rule.baseUrl,
            ruleJson = ruleJson
        )
        changeSources {
            database.sourceDao().insert(source)
            cacheRule(source.id, rule)
        }
    }

    /** 确保数据库写入和会话切换成对完成，不受设置页退出影响。 */
    private suspend fun changeSources(change: suspend () -> Unit) {
        ensureRulesMigrated()
        sourceMutex.withLock {
            withContext(NonCancellable) { change() }
        }
    }

    /** 自用包只同步名称和地址均匹配的规则，保留手动禁用状态和关联的播放记录。 */
    suspend fun syncPersonalSource(ruleJson: String) = withContext(Dispatchers.IO) {
        val dao = db?.sourceDao() ?: return@withContext
        val rule = parserFactory.requireImportableRule(ruleJson)
        changeSources {
            val existing = dao.getAllSync().firstOrNull { it.name == rule.name && it.url == rule.baseUrl }
            val updated = existing?.copy(
                ruleJson = ruleJson,
                type = "api",
                enabled = existing.enabled || existing.type in setOf("legacy_html", "invalid_v2")
            ) ?: Source(newId("source"), rule.name, rule.baseUrl, ruleJson)
            if (updated != existing) {
                dao.insert(updated)
                if (updated.enabled) cacheRule(updated.id, rule) else revoke(updated.id)
            }
        }
    }

    suspend fun deleteSource(id: String) = withContext(Dispatchers.IO) {
        val database = db ?: return@withContext
        changeSources {
            database.withTransaction {
                database.mediaVariantDao().markSourceInvalid(id, System.currentTimeMillis())
                database.sourceDao().deleteById(id)
            }
            revoke(id)
        }
    }

    suspend fun setSourceEnabled(id: String, enabled: Boolean) = withContext(Dispatchers.IO) {
        val dao = db?.sourceDao() ?: return@withContext
        changeSources {
            val source = dao.getById(id) ?: return@changeSources
            if (source.enabled == enabled) return@changeSources
            if (enabled) {
                val rule = source.ruleJson?.let(parserFactory::parseRule)
                requireNotNull(rule) { "该来源规则无效，无法启用" }
                dao.setEnabled(id, true)
                cacheRule(id, rule)
            } else {
                dao.setEnabled(id, false)
                revoke(id)
            }
        }
    }

    data class RegisteredMedia(
        val contentId: String,
        val variantId: String
    )

    suspend fun findSearchPreferences(titles: Set<String>): Map<String, SearchPreference> {
        val dao = db?.mediaContentDao() ?: return emptyMap()
        return titles.chunked(500).flatMap { dao.searchPreferences(it) }
            .associateBy { "${it.normalizedTitle}|${it.year}|${it.mediaType}" }
    }

    suspend fun registerMediaVariant(
        source: Source,
        item: ParsedMediaItem,
        preferredContentId: String? = null
    ): RegisteredMedia? = withContext(Dispatchers.IO) {
        val database = db ?: return@withContext null
        val normalizedTitle = normalizeTitle(item.title)
        val normalizedYear = normalizeYear(item.year)
        val normalizedType = normalizeMediaType(item.mediaType ?: item.categories.firstOrNull())
        val now = System.currentTimeMillis()

        database.withTransaction {
            if (!database.sourceDao().isEnabled(source.id)) return@withTransaction null
            val existingVariant = database.mediaVariantDao().find(source.id, item.id)
            val existingContent = existingVariant?.let {
                database.mediaContentDao().getById(it.contentId)
            }
            val preferredContent = preferredContentId?.let {
                database.mediaContentDao().getById(it)
            }
            val mergeCandidate = if (
                normalizedTitle.isNotBlank() && normalizedYear != null && normalizedType != null
            ) {
                database.mediaContentDao().findMergeCandidate(
                    normalizedTitle,
                    normalizedYear,
                    normalizedType
                )
            } else {
                null
            }

            val target = preferredContent ?: mergeCandidate ?: existingContent
            val contentId = target?.id ?: newId("content")

            if (existingContent != null && existingContent.id != contentId) {
                mergeContent(database, existingContent, contentId, now)
            }
            if (mergeCandidate != null && mergeCandidate.id != contentId) {
                mergeContent(database, mergeCandidate, contentId, now)
            }

            val current = database.mediaContentDao().getById(contentId)
            database.mediaContentDao().upsert(
                MediaContent(
                    id = contentId,
                    normalizedTitle = normalizedTitle,
                    title = item.title,
                    year = normalizedYear ?: current?.year,
                    mediaType = normalizedType ?: current?.mediaType,
                    cover = item.cover ?: current?.cover,
                    coverSourceId = if (item.cover != null) source.id else current?.coverSourceId,
                    favoriteAt = current?.favoriteAt,
                    createdAt = current?.createdAt ?: now,
                    updatedAt = now,
                    lastPlayedAt = current?.lastPlayedAt
                )
            )

            val variantId = existingVariant?.id ?: newId("variant")
            database.mediaVariantDao().upsert(
                MediaVariant(
                    id = variantId,
                    contentId = contentId,
                    sourceId = source.id,
                    sourceName = source.name,
                    mediaId = item.id,
                    lastSuccessAt = now,
                    invalid = false,
                    updatedAt = now
                )
            )
            RegisteredMedia(contentId, variantId)
        }
    }

    // 只让不可变的进度快照随写入任务存活。快速退出再进入时，读取须等待最后一笔写入。
    private val progressScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var pendingProgress: Job? = null

    @Synchronized
    fun saveProgress(progress: PlaybackProgress): Job {
        val previous = pendingProgress
        return progressScope.launch {
            try {
                withTimeoutOrNull(5_000L) {
                    previous?.join()
                    writeProgress(progress)
                } ?: LogUtil.w("Playback progress save timed out")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogUtil.e("Error saving playback position", e)
            }
        }.also { pendingProgress = it }
    }

    suspend fun latestProgress(variantId: String): PlaybackProgress? {
        pendingProgress?.join()
        return db?.playbackProgressDao()?.getLatestForVariant(variantId)
    }

    suspend fun updatePlaybackProgress(
        contentId: String,
        variantId: String,
        episodeId: String,
        episodeIndex: Int,
        episodeTitle: String?,
        playGroupId: String?,
        position: Long,
        duration: Long
    ) {
        writeProgress(
            PlaybackProgress(
                variantId, episodeId, contentId, episodeIndex, episodeTitle,
                position, duration, System.currentTimeMillis(), playGroupId
            )
        )
    }

    private suspend fun writeProgress(progress: PlaybackProgress) {
        val database = db ?: return
        database.withTransaction {
            database.playbackProgressDao().upsert(progress)
            database.mediaContentDao().setLastPlayed(progress.contentId, progress.lastPlayed)
        }
    }

    suspend fun setFavorite(contentId: String, favorite: Boolean) {
        withContext(Dispatchers.IO) {
            val database = db ?: return@withContext
            val now = System.currentTimeMillis()
            database.mediaContentDao().setFavorite(contentId, if (favorite) now else null, now)
        }
    }

    suspend fun deleteAggregatedContent(contentId: String) {
        withContext(Dispatchers.IO) {
            db?.mediaContentDao()?.delete(contentId)
        }
    }

    suspend fun deleteVariant(variantId: String) = withContext(Dispatchers.IO) {
        db?.mediaVariantDao()?.delete(variantId)
    }

    suspend fun getAggregatedContent(contentId: String): AggregatedMedia? =
        withContext(Dispatchers.IO) { db?.mediaContentDao()?.getAggregated(contentId) }

    suspend fun markVariantInvalid(variantId: String) = withContext(Dispatchers.IO) {
        db?.mediaVariantDao()?.markInvalid(variantId, System.currentTimeMillis())
    }

    suspend fun reresolveVariant(variantId: String): MediaVariant? = withContext(Dispatchers.IO) {
        val database = db ?: return@withContext null
        val variant = database.mediaVariantDao().getById(variantId) ?: return@withContext null
        val sourceId = variant.sourceId ?: return@withContext null
        val source = database.sourceDao().getById(sourceId) ?: run {
            database.mediaVariantDao().markInvalid(variantId, System.currentTimeMillis())
            return@withContext null
        }
        if (!source.enabled) return@withContext null
        val content = database.mediaContentDao().getById(variant.contentId) ?: return@withContext null
        val result = search(source, content.title, 1)
        val detail = findMatchingDetail(source, content, result.items) ?: run {
            database.mediaVariantDao().markInvalid(variantId, System.currentTimeMillis())
            return@withContext null
        }
        database.withTransaction {
            if (!database.sourceDao().isEnabled(sourceId)) return@withTransaction null
            database.mediaVariantDao().markResolved(variantId, detail.id, System.currentTimeMillis())
            database.mediaVariantDao().getById(variantId)
        }
    }

    suspend fun findMoreVariants(contentId: String): List<MediaVariant> = withContext(Dispatchers.IO) {
        val database = db ?: return@withContext emptyList()
        val content = database.mediaContentDao().getById(contentId) ?: return@withContext emptyList()
        if (content.year.isNullOrBlank() || content.mediaType.isNullOrBlank()) {
            return@withContext emptyList()
        }
        val knownSourceIds = database.mediaVariantDao().getByContent(contentId)
            .mapNotNull(MediaVariant::sourceId)
            .toSet()
        val semaphore = Semaphore(3)
        val sources = database.sourceDao().getAllSync()
            .filter { it.enabled && it.searchable && it.id !in knownSourceIds }
        coroutineScope {
            sources.map { source ->
                async {
                    withTimeoutOrNull(15_000L) {
                        semaphore.withPermit {
                            val items = search(source, content.title, 1).items
                            val detail = findMatchingDetail(source, content, items) ?: return@withPermit null
                            val registered = registerMediaVariant(source, detail, contentId) ?: return@withPermit null
                            database.mediaVariantDao().getById(registered.variantId)
                        }
                    }
                }
            }.awaitAll().filterNotNull()
        }
    }

    private suspend fun mergeContent(
        database: AppDatabase,
        from: MediaContent,
        targetContentId: String,
        now: Long
    ) {
        val target = database.mediaContentDao().getById(targetContentId) ?: return
        database.mediaContentDao().upsert(
            target.copy(
                favoriteAt = listOfNotNull(target.favoriteAt, from.favoriteAt).maxOrNull(),
                lastPlayedAt = listOfNotNull(target.lastPlayedAt, from.lastPlayedAt).maxOrNull(),
                cover = target.cover ?: from.cover,
                coverSourceId = if (target.cover != null) target.coverSourceId else from.coverSourceId,
                updatedAt = now
            )
        )
        database.mediaVariantDao().moveToContent(from.id, targetContentId, now)
        database.playbackProgressDao().moveToContent(from.id, targetContentId)
        database.mediaContentDao().delete(from.id)
    }

    private suspend fun findMatchingDetail(
        source: Source,
        content: MediaContent,
        items: List<ParsedMediaItem>
    ): ParsedMediaItem? {
        if (content.year.isNullOrBlank() || content.mediaType.isNullOrBlank()) return null
        for (item in items) {
            if (normalizeTitle(item.title) != content.normalizedTitle) continue
            if (normalizeYear(item.year)?.let { it != content.year } == true) continue
            val itemType = normalizeMediaType(item.mediaType ?: item.categories.firstOrNull())
            if (itemType != null && itemType != content.mediaType) continue
            val detail = fetchDetail(source, item.id) ?: continue
            if (matchesContent(content, detail)) return detail
        }
        return null
    }

    private fun matchesContent(content: MediaContent, item: ParsedMediaItem): Boolean {
        val year = normalizeYear(item.year) ?: return false
        val type = normalizeMediaType(item.mediaType ?: item.categories.firstOrNull()) ?: return false
        return normalizeTitle(item.title) == content.normalizedTitle &&
            year == content.year && type == content.mediaType
    }

    private fun normalizeTitle(value: String): String = MediaIdentity.normalizeTitle(value)

    private fun normalizeYear(value: String?): String? = MediaIdentity.normalizeYear(value)

    private fun normalizeMediaType(value: String?): String? {
        return MediaIdentity.normalizeType(value)
    }

    private fun newId(prefix: String): String = "$prefix:${UUID.randomUUID()}"
}
