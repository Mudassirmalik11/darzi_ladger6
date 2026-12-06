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

  private fun Timestamp.toCeilingMillis(): Long {
    val baseMillis = seconds * 1_000L + (nanoseconds / 1_000_000L)
    return if (nanoseconds % 1_000_000 != 0) baseMillis + 1L else baseMillis
  }

  fun extractServerUpdatedAtMillis(
    doc: DocumentSnapshot,
    isPayment: Boolean,
  ): Long? {
    if (doc.metadata.hasPendingWrites()) return null
    val updated = doc.getTimestamp("updatedAt")?.toCeilingMillis()
    if (updated != null) return updated
    if (isPayment) {
      return doc.getTimestamp("createdAt")?.toCeilingMillis()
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

  fun computeSafeNextCursor(
    serverTsById: Map<String, Long>,
    heldOrDeferredIds: Set<String>,
    isEmptyServerConfirmed: Boolean,
    hasServerConfirmedDocs: Boolean = false,
  ): Long? {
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
}
