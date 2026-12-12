package com.example.data.sync

import com.example.data.local.entities.SyncMetadataEntity
import com.google.firebase.Timestamp
import com.google.firebase.firestore.CollectionReference
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.Query
import java.util.Date

enum class SyncCollection(
  val firestoreName: String,
  val telemetryName: String = firestoreName,
) {
  CUSTOMERS("customers"),
  MEASUREMENTS("measurements"),
  ORDERS("orders"),
  PAYMENTS("payments"),
  RESERVATIONS(firestoreName = "order_reservations", telemetryName = "reservations"),
}

data class SyncReadStats(
  val sessionReads: Long = 0L,
  val lastSyncReads: Int = 0,
  val lastSyncOutsideReads: Int = 0,
  val lastSyncPulledDocs: Int = 0,
  val lastSyncCompletedAt: Long? = null,
  val lastSyncMode: SyncMode? = null,
  val customersReads: Long = 0L,
  val measurementsReads: Long = 0L,
  val ordersReads: Long = 0L,
  val paymentsReads: Long = 0L,
  val reservationsReads: Long = 0L,
  val activeListenerCount: Int = 0,
  val activeListenerCollections: Set<SyncCollection> = emptySet(),
) {
  fun incrementedFor(
    collection: SyncCollection,
    readsDelta: Int,
  ): SyncReadStats {
    if (readsDelta <= 0) return this
    val delta = readsDelta.toLong()
    return copy(
      sessionReads = sessionReads + delta,
      customersReads = customersReads + if (collection == SyncCollection.CUSTOMERS) delta else 0L,
      measurementsReads = measurementsReads + if (collection == SyncCollection.MEASUREMENTS) delta else 0L,
      ordersReads = ordersReads + if (collection == SyncCollection.ORDERS) delta else 0L,
      paymentsReads = paymentsReads + if (collection == SyncCollection.PAYMENTS) delta else 0L,
      reservationsReads = reservationsReads + if (collection == SyncCollection.RESERVATIONS) delta else 0L,
    )
  }

  fun incrementedOutsideReads(readsDelta: Int): SyncReadStats {
    if (readsDelta <= 0) return this
    return copy(sessionReads = sessionReads + readsDelta.toLong())
  }
}

enum class BootstrapScanStrategy {
  EMPTY_COLLECTION,
  ORDERED_UPDATED_AT,
  PAGINATED_DOCUMENT_ID,
}

data class RemoteApplyOutcome(
  val appliedCount: Int = 0,
  val minDeferredTimestampMillis: Long? = null,
  val hasUnTimestampedDeferral: Boolean = false,
)

data class BootstrapPageDecision(
  val safeCursorToPersist: Long? = null,
  val nextMinDeferredTs: Long? = null,
  val hasUnTimestampedDeferral: Boolean = false,
  val nextAccumulatedMaxServerTs: Long? = null,
  val nextAccumulatedMaxBeforeDeferredTs: Long? = null,
  val sawAnyServerConfirmedDocs: Boolean = false,
)

object DeltaSyncPlanner {
  const val DELTA_OVERLAP_MS = 10_000L

  fun SyncMetadataEntity?.cursorFor(collection: SyncCollection): Long? {
    if (this == null) return null
    return when (collection) {
      SyncCollection.CUSTOMERS -> lastPulledCustomers
      SyncCollection.MEASUREMENTS -> lastPulledMeasurements
      SyncCollection.ORDERS -> lastPulledOrders
      SyncCollection.PAYMENTS -> lastPulledPayments
      SyncCollection.RESERVATIONS -> lastPulledReservations
    }
  }

  fun resolveQueryType(lastPulledMillis: Long?): SyncQueryType =
    if (lastPulledMillis == null) SyncQueryType.FULL else SyncQueryType.DELTA

  fun computeQuerySinceMillis(
    lastPulledMillis: Long?,
    overlapMs: Long = DELTA_OVERLAP_MS,
  ): Long? {
    if (lastPulledMillis == null) return null
    return (lastPulledMillis - overlapMs).coerceAtLeast(0L)
  }

  fun buildDeltaQuery(
    collectionRef: CollectionReference,
    lastPulledMillis: Long?,
    overlapMs: Long = 0L,
  ): Query {
    val sinceMillis = computeQuerySinceMillis(lastPulledMillis, overlapMs) ?: return collectionRef
    return collectionRef.whereGreaterThan("updatedAt", Timestamp(Date(sinceMillis)))
  }

  fun selectBootstrapScanStrategy(
    totalServerCount: Long,
    updatedAtCount: Long,
  ): BootstrapScanStrategy = when {
    totalServerCount <= 0L -> BootstrapScanStrategy.EMPTY_COLLECTION
    updatedAtCount >= totalServerCount -> BootstrapScanStrategy.ORDERED_UPDATED_AT
    else -> BootstrapScanStrategy.PAGINATED_DOCUMENT_ID
  }

  fun estimateCountQueryReads(matchedDocs: Long): Int {
    if (matchedDocs <= 0L) return 1
    return ((matchedDocs + 999L) / 1_000L).toInt().coerceAtLeast(1)
  }

  internal fun timestampToCeilingMillis(timestamp: Timestamp): Long {
    val baseMillis = timestamp.seconds * 1_000L + (timestamp.nanoseconds / 1_000_000L)
    return if (timestamp.nanoseconds % 1_000_000 != 0) baseMillis + 1L else baseMillis
  }

  fun extractServerUpdatedAtMillis(
    doc: DocumentSnapshot,
    isPayment: Boolean,
  ): Long? {
    if (doc.metadata.hasPendingWrites()) return null
    val updated = doc.getTimestamp("updatedAt")?.let(::timestampToCeilingMillis)
    if (updated != null) return updated
    if (isPayment) {
      return doc.getTimestamp("createdAt")?.let(::timestampToCeilingMillis)
    }
    return null
  }

  fun buildServerTimestampMap(
    docs: List<DocumentSnapshot>,
    isPayment: Boolean,
  ): Map<String, Long> {
    if (docs.isEmpty()) return emptyMap()
    val map = HashMap<String, Long>(docs.size)
    for (doc in docs) {
      val serverMillis = extractServerUpdatedAtMillis(doc, isPayment) ?: continue
      map[doc.id] = serverMillis
    }
    return map
  }

  fun computeCatchUpWatermark(
    maxServerTsBeforeBootstrap: Long?,
    hasTimestampedDocs: Boolean,
    overlapMs: Long = DELTA_OVERLAP_MS,
  ): Long {
    if (!hasTimestampedDocs || maxServerTsBeforeBootstrap == null) return 0L
    return (maxServerTsBeforeBootstrap - overlapMs).coerceAtLeast(0L)
  }

  fun computeExpectedUntimestampedCount(
    totalServerCount: Long,
    updatedAtCount: Long,
  ): Long = (totalServerCount - updatedAtCount).coerceAtLeast(0L)

  fun needsUntimestampedReconciliation(
    @Suppress("UNUSED_PARAMETER") expectedUntimestampedCount: Long,
    postTotalCount: Long,
    postUpdatedAtCount: Long,
  ): Boolean {
    val postUntimestampedCount = (postTotalCount - postUpdatedAtCount).coerceAtLeast(0L)
    return postUntimestampedCount > 0L
  }

  fun computeStrictlyBeforeBoundaryMillis(
    pageServerTsById: Map<String, Long>,
    lastDocServerTs: Long?,
  ): Long? {
    if (lastDocServerTs == null) return null
    val strictlyBefore = pageServerTsById.values
      .asSequence()
      .filter { it < lastDocServerTs }
      .maxOrNull()
    return strictlyBefore ?: (lastDocServerTs - 1L).coerceAtLeast(0L)
  }

  fun computeSafeNextCursor(
    serverTsById: Map<String, Long>,
    heldOrDeferredIds: Set<String>,
    isEmptyServerConfirmed: Boolean,
    hasServerConfirmedDocs: Boolean = false,
    allowAdvancePastDurablyDeferred: Boolean = false,
  ): Long? {
    if (allowAdvancePastDurablyDeferred) {
      if (serverTsById.isEmpty()) {
        return when {
          isEmptyServerConfirmed -> 0L
          hasServerConfirmedDocs -> 0L
          else -> null
        }
      }
      return serverTsById.values.maxOrNull()
    }
    val hasUnTimestampedDeferral = heldOrDeferredIds.any { it !in serverTsById }
    if (hasUnTimestampedDeferral) {
      return null
    }
    if (serverTsById.isEmpty()) {
      return when {
        isEmptyServerConfirmed -> 0L
        hasServerConfirmedDocs && heldOrDeferredIds.isEmpty() -> 0L
        else -> null
      }
    }
    val minHeldTs = heldOrDeferredIds.mapNotNull { serverTsById[it] }.minOrNull()
    if (minHeldTs != null) {
      val maxBeforeHeld = serverTsById
        .asSequence()
        .filter { (id, ts) -> id !in heldOrDeferredIds && ts < minHeldTs }
        .maxOfOrNull { it.value }
      return maxBeforeHeld ?: (minHeldTs - 1L).coerceAtLeast(0L)
    }
    return serverTsById.values.maxOrNull()
  }

  fun computeBootstrapPageDecision(
    strategy: BootstrapScanStrategy,
    pageServerTsById: Map<String, Long>,
    pageHeldOrDeferredIds: Set<String>,
    priorMinDeferredTs: Long?,
    priorHasUnTimestampedDeferral: Boolean,
    priorAccumulatedMaxServerTs: Long?,
    priorAccumulatedMaxBeforeDeferredTs: Long?,
    priorSawAnyServerConfirmedDocs: Boolean,
    hasMorePages: Boolean,
    lastDocServerTs: Long?,
    isServerConfirmed: Boolean,
    allowAdvancePastDurablyDeferred: Boolean = false,
  ): BootstrapPageDecision {
    val pageMinDeferredTs = pageHeldOrDeferredIds.mapNotNull { pageServerTsById[it] }.minOrNull()
    val pageHasUnTimestampedDeferral = pageHeldOrDeferredIds.any { it !in pageServerTsById }
    val combinedHasUnTimestampedDeferral = if (allowAdvancePastDurablyDeferred) {
      false
    } else {
      priorHasUnTimestampedDeferral || pageHasUnTimestampedDeferral
    }
    val combinedMinDeferredTs = if (allowAdvancePastDurablyDeferred) {
      null
    } else {
      listOfNotNull(priorMinDeferredTs, pageMinDeferredTs).minOrNull()
    }
    val sawDocs = priorSawAnyServerConfirmedDocs || (isServerConfirmed && (pageServerTsById.isNotEmpty() || pageHeldOrDeferredIds.isNotEmpty()))

    val pageMaxServerTs = pageServerTsById.values.maxOrNull()
    val combinedMaxServerTs = listOfNotNull(priorAccumulatedMaxServerTs, pageMaxServerTs).maxOrNull()
    val combinedMaxBeforeDeferredTs = if (combinedMinDeferredTs != null) {
      val candidateValues = sequenceOf(priorAccumulatedMaxBeforeDeferredTs) +
        pageServerTsById.asSequence()
          .filter { (id, ts) -> id !in pageHeldOrDeferredIds && ts < combinedMinDeferredTs }
          .map { it.value }
      candidateValues.filterNotNull().maxOrNull()
    } else {
      combinedMaxServerTs
    }

    if (!isServerConfirmed || combinedHasUnTimestampedDeferral) {
      return BootstrapPageDecision(
        safeCursorToPersist = null,
        nextMinDeferredTs = combinedMinDeferredTs,
        hasUnTimestampedDeferral = combinedHasUnTimestampedDeferral,
        nextAccumulatedMaxServerTs = combinedMaxServerTs,
        nextAccumulatedMaxBeforeDeferredTs = combinedMaxBeforeDeferredTs,
        sawAnyServerConfirmedDocs = sawDocs,
      )
    }

    if (strategy == BootstrapScanStrategy.PAGINATED_DOCUMENT_ID) {
      // Document ID scan visits docs out of updatedAt order; only commit cursor once all pages complete.
      val finalCursor = if (hasMorePages) {
        null
      } else {
        when {
          combinedMinDeferredTs != null ->
            combinedMaxBeforeDeferredTs ?: (combinedMinDeferredTs - 1L).coerceAtLeast(0L)
          combinedMaxServerTs != null -> combinedMaxServerTs
          sawDocs -> 0L
          else -> 0L
        }
      }
      return BootstrapPageDecision(
        safeCursorToPersist = finalCursor,
        nextMinDeferredTs = combinedMinDeferredTs,
        hasUnTimestampedDeferral = false,
        nextAccumulatedMaxServerTs = combinedMaxServerTs,
        nextAccumulatedMaxBeforeDeferredTs = combinedMaxBeforeDeferredTs,
        sawAnyServerConfirmedDocs = sawDocs,
      )
    }

    // ORDERED_UPDATED_AT: safe per-page checkpoints are bounded both by earlier/current deferred docs
    // and, when more pages follow, strictly below lastDocServerTs so boundary ties aren't skipped on crash.
    if (pageServerTsById.isEmpty() && !hasMorePages) {
      val finalCursor = when {
        combinedMinDeferredTs != null ->
          combinedMaxBeforeDeferredTs ?: (combinedMinDeferredTs - 1L).coerceAtLeast(0L)
        combinedMaxServerTs != null -> combinedMaxServerTs
        else -> 0L
      }
      return BootstrapPageDecision(
        safeCursorToPersist = finalCursor,
        nextMinDeferredTs = combinedMinDeferredTs,
        hasUnTimestampedDeferral = false,
        nextAccumulatedMaxServerTs = combinedMaxServerTs,
        nextAccumulatedMaxBeforeDeferredTs = combinedMaxBeforeDeferredTs,
        sawAnyServerConfirmedDocs = sawDocs,
      )
    }

    val rawPageCursor = computeSafeNextCursor(
      serverTsById = pageServerTsById,
      heldOrDeferredIds = pageHeldOrDeferredIds,
      isEmptyServerConfirmed = false,
      hasServerConfirmedDocs = isServerConfirmed && !hasMorePages,
      allowAdvancePastDurablyDeferred = allowAdvancePastDurablyDeferred,
    )
    val deferredCeiling = combinedMinDeferredTs?.let { minTs ->
      combinedMaxBeforeDeferredTs ?: (minTs - 1L).coerceAtLeast(0L)
    }
    val boundaryCeiling = if (hasMorePages && lastDocServerTs != null) {
      computeStrictlyBeforeBoundaryMillis(pageServerTsById, lastDocServerTs)
    } else {
      null
    }

    val effectiveCeiling = listOfNotNull(deferredCeiling, boundaryCeiling).minOrNull()
    val clampedCursor = when {
      rawPageCursor == null -> null
      effectiveCeiling == null -> rawPageCursor
      !allowAdvancePastDurablyDeferred && priorMinDeferredTs != null -> {
        // An earlier page already saw a transiently deferred doc and committed the safe cursor before it.
        // Do not advance past that ceiling while the earlier deferral remains unresolved.
        effectiveCeiling
      }
      else -> minOf(rawPageCursor, effectiveCeiling)
    }

    return BootstrapPageDecision(
      safeCursorToPersist = clampedCursor,
      nextMinDeferredTs = combinedMinDeferredTs,
      hasUnTimestampedDeferral = false,
      nextAccumulatedMaxServerTs = combinedMaxServerTs,
      nextAccumulatedMaxBeforeDeferredTs = combinedMaxBeforeDeferredTs,
      sawAnyServerConfirmedDocs = sawDocs,
    )
  }
}
