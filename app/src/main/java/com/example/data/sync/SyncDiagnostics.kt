package com.example.data.sync

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
enum class SyncQueryType {
  FULL,
  DELTA,
  SKIPPED,
  UNKNOWN,
}

@Serializable
data class CollectionSyncDiagnostic(
  val collectionName: String,
  val cursorBeforeMillis: Long? = null,
  val queryType: SyncQueryType = SyncQueryType.UNKNOWN,
  val docsReturned: Int? = null,
  val serverDocsReturned: Int? = null,
  val cacheDocsReturned: Int? = null,
  val docsAppliedLocally: Int? = null,
  val relatedLookupReads: Int? = null,
  val durationMs: Long? = null,
  val cursorAfterMillis: Long? = null,
  val cursorAdvanced: Boolean? = null,
  val error: String? = null,
)

@Serializable
data class ManualSyncDiagnosticsReport(
  val syncMode: String,
  val startedAtMillis: Long,
  val completedAtMillis: Long,
  val succeeded: Boolean,
  val errorMessage: String? = null,
  val listenersBefore: Int? = null,
  val listenersAfter: Int? = null,
  val collectionAttributedReads: Int,
  val outsideReads: Int,
  val totalRecordedReads: Int,
  val outsideReadsDetail: Map<String, Int> = emptyMap(),
  val collections: List<CollectionSyncDiagnostic> = emptyList(),
)

object SyncOutsideReadSources {
  const val RESERVATION_PRECHECK_QUERY = "reservation_precheck_query"
  const val RESERVATION_SHOP_TX = "reservation_shop_tx"
  const val OUTBOX_CONFLICT_CHECKS = "outbox_conflict_checks"
  const val RELATED_PARENT_LOOKUPS = "related_parent_lookups"
  const val DEFERRED_RETRY_LOOKUPS = "deferred_retry_lookups"
}

class SyncRunTracker(
  val syncMode: SyncMode,
  val startedAtMillis: Long = System.currentTimeMillis(),
  val listenersBefore: Int = 0,
) {
  private val lock = Any()
  private val outsideBySource = LinkedHashMap<String, Int>()
  private val collections = LinkedHashMap<String, CollectionSyncDiagnostic>()

  fun recordOutsideRead(source: String, count: Int) {
    if (count <= 0) return
    synchronized(lock) {
      outsideBySource[source] = (outsideBySource[source] ?: 0) + count
    }
  }

  fun recordCollection(diagnostic: CollectionSyncDiagnostic) {
    synchronized(lock) {
      collections[diagnostic.collectionName] = diagnostic
    }
  }

  fun outsideReadsTotal(): Int = synchronized(lock) { outsideBySource.values.sum() }

  fun buildReport(
    completedAtMillis: Long,
    succeeded: Boolean,
    errorMessage: String?,
    listenersAfter: Int,
  ): ManualSyncDiagnosticsReport = synchronized(lock) {
    val orderedCollections = collections.values.toList()
    val collectionReads = orderedCollections.sumOf { it.serverDocsReturned ?: 0 }
    val outsideTotal = outsideBySource.values.sum()
    return ManualSyncDiagnosticsReport(
      syncMode = syncMode.analyticsValue,
      startedAtMillis = startedAtMillis,
      completedAtMillis = completedAtMillis,
      succeeded = succeeded,
      errorMessage = errorMessage,
      listenersBefore = listenersBefore,
      listenersAfter = listenersAfter,
      collectionAttributedReads = collectionReads,
      outsideReads = outsideTotal,
      totalRecordedReads = collectionReads + outsideTotal,
      outsideReadsDetail = outsideBySource.toMap(),
      collections = orderedCollections,
    )
  }
}

object SyncDiagnosticsCodec {
  private val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
  }

  fun encode(report: ManualSyncDiagnosticsReport): String = json.encodeToString(report)

  fun decodeOrNull(raw: String?): ManualSyncDiagnosticsReport? {
    if (raw.isNullOrBlank()) return null
    return runCatching { json.decodeFromString<ManualSyncDiagnosticsReport>(raw) }.getOrNull()
  }
}
