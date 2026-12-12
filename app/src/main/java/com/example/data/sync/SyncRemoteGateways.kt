package com.example.data.sync

import com.example.data.local.entities.CustomerEntity
import com.example.data.local.entities.MeasurementEntity
import com.example.data.local.entities.OrderEntity
import com.example.data.local.entities.OrderNumberReservationEntity
import com.example.data.local.entities.PaymentEntity
import com.example.data.remote.CustomerDoc
import com.example.data.remote.MeasurementDoc
import com.example.data.remote.OrderDoc
import com.example.data.remote.OrderReservationDoc
import com.example.data.remote.PaymentDoc
import com.example.data.sync.SyncMappers.toLocalEntity
import com.google.firebase.Timestamp
import com.google.firebase.firestore.AggregateSource
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldPath
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query
import java.util.Date
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeout

internal sealed interface RemoteSyncRecord {
  val id: String
  val serverUpdatedAtMillis: Long?
  val hasServerUpdatedAtField: Boolean

  data class Customer(
    override val id: String,
    override val serverUpdatedAtMillis: Long?,
    override val hasServerUpdatedAtField: Boolean,
    val entity: CustomerEntity,
  ) : RemoteSyncRecord

  data class Measurement(
    override val id: String,
    override val serverUpdatedAtMillis: Long?,
    override val hasServerUpdatedAtField: Boolean,
    val entity: MeasurementEntity,
  ) : RemoteSyncRecord

  data class Order(
    override val id: String,
    override val serverUpdatedAtMillis: Long?,
    override val hasServerUpdatedAtField: Boolean,
    val entity: OrderEntity,
  ) : RemoteSyncRecord

  data class Payment(
    override val id: String,
    override val serverUpdatedAtMillis: Long?,
    override val hasServerUpdatedAtField: Boolean,
    val entity: PaymentEntity,
  ) : RemoteSyncRecord

  data class Reservation(
    override val id: String,
    override val serverUpdatedAtMillis: Long?,
    override val hasServerUpdatedAtField: Boolean,
    val entity: OrderNumberReservationEntity,
    val deviceId: String,
  ) : RemoteSyncRecord
}

internal data class TargetedFetchBatchResult(
  val records: List<RemoteSyncRecord> = emptyList(),
  val returnedIds: Set<String> = records.mapTo(HashSet()) { it.id },
  val rawDocumentCount: Int = records.size,
  val isFromCache: Boolean = false,
)

internal interface DeferredDocumentFetcher {
  suspend fun fetchByDocumentIds(
    remoteShopId: String,
    localShopId: String,
    collection: SyncCollection,
    documentIds: List<String>,
  ): TargetedFetchBatchResult
}

internal class FirestoreDeferredDocumentFetcher(
  private val db: FirebaseFirestore,
) : DeferredDocumentFetcher {
  override suspend fun fetchByDocumentIds(
    remoteShopId: String,
    localShopId: String,
    collection: SyncCollection,
    documentIds: List<String>,
  ): TargetedFetchBatchResult {
    if (documentIds.isEmpty()) return TargetedFetchBatchResult()
    val snap = db.collection("shops")
      .document(remoteShopId)
      .collection(collection.firestoreName)
      .whereIn(FieldPath.documentId(), documentIds)
      .get()
      .await()
    val docs = snap.documents
    val records = docs.mapNotNull { doc ->
      doc.toRemoteSyncRecord(collection = collection, localShopId = localShopId)
    }
    return TargetedFetchBatchResult(
      records = records,
      returnedIds = docs.mapTo(HashSet()) { it.id },
      rawDocumentCount = docs.size,
      isFromCache = snap.metadata.isFromCache,
    )
  }
}

internal sealed interface BootstrapPageCursor {
  data class FirestoreSnapshot(
    val snapshot: DocumentSnapshot,
    val lastDocumentId: String = snapshot.id,
    val resumeUpdatedAtMillis: Long? = null,
    val resumeTimestampSeconds: Long? = null,
    val resumeTimestampNanos: Int? = null,
  ) : BootstrapPageCursor

  data class KeyCursor(
    val lastDocumentId: String? = null,
    val resumeUpdatedAtMillis: Long? = null,
    val resumeTimestampSeconds: Long? = null,
    val resumeTimestampNanos: Int? = null,
  ) : BootstrapPageCursor
}

internal fun BootstrapPageCursor.toKeyCursor(): BootstrapPageCursor.KeyCursor = when (this) {
  is BootstrapPageCursor.FirestoreSnapshot -> BootstrapPageCursor.KeyCursor(
    lastDocumentId = lastDocumentId,
    resumeUpdatedAtMillis = resumeUpdatedAtMillis,
    resumeTimestampSeconds = resumeTimestampSeconds,
    resumeTimestampNanos = resumeTimestampNanos,
  )
  is BootstrapPageCursor.KeyCursor -> this
}

internal fun BootstrapPageCursor.KeyCursor.toFirestoreTimestampOrNull(): Timestamp? = when {
  resumeTimestampSeconds != null && resumeTimestampNanos != null ->
    Timestamp(resumeTimestampSeconds, resumeTimestampNanos)
  resumeUpdatedAtMillis != null ->
    Timestamp(Date(resumeUpdatedAtMillis))
  else -> null
}

internal data class LatestTimestampFetchResult(
  val serverUpdatedAtMillis: Long? = null,
  val rawDocumentCount: Int = 0,
  val isFromCache: Boolean = false,
)

internal data class BootstrapRemotePage(
  val records: List<RemoteSyncRecord> = emptyList(),
  val rawDocumentCount: Int = records.size,
  val isFromCache: Boolean = false,
  val nextCursor: BootstrapPageCursor? = null,
)

internal interface BootstrapRemoteGateway {
  suspend fun countAll(
    shopId: String,
    collection: SyncCollection,
  ): Long

  suspend fun countWithUpdatedAt(
    shopId: String,
    collection: SyncCollection,
  ): Long

  suspend fun fetchLatestUpdatedAtMillis(
    shopId: String,
    localShopId: String,
    collection: SyncCollection,
  ): LatestTimestampFetchResult

  suspend fun fetchOrderedUpdatedAtPage(
    shopId: String,
    localShopId: String,
    collection: SyncCollection,
    afterCursor: BootstrapPageCursor?,
    resumeUpdatedAtMillis: Long?,
    pageSize: Long,
  ): BootstrapRemotePage

  suspend fun fetchDocumentIdPage(
    shopId: String,
    localShopId: String,
    collection: SyncCollection,
    afterCursor: BootstrapPageCursor?,
    afterDocumentId: String?,
    pageSize: Long,
  ): BootstrapRemotePage

  suspend fun fetchCatchupPage(
    shopId: String,
    localShopId: String,
    collection: SyncCollection,
    fieldName: String,
    sinceMillis: Long,
    afterCursor: BootstrapPageCursor?,
    pageSize: Long,
  ): BootstrapRemotePage
}

internal class FirestoreBootstrapRemoteGateway(
  private val db: FirebaseFirestore,
) : BootstrapRemoteGateway {

  private fun collectionRef(shopId: String, collection: SyncCollection) =
    db.collection("shops").document(shopId).collection(collection.firestoreName)

  override suspend fun countAll(
    shopId: String,
    collection: SyncCollection,
  ): Long = withTimeout(SyncEngine.PULL_TIMEOUT_MS) {
    collectionRef(shopId, collection)
      .count()
      .get(AggregateSource.SERVER)
      .await()
      .count
  }

  override suspend fun countWithUpdatedAt(
    shopId: String,
    collection: SyncCollection,
  ): Long = withTimeout(SyncEngine.PULL_TIMEOUT_MS) {
    collectionRef(shopId, collection)
      .orderBy("updatedAt", Query.Direction.ASCENDING)
      .count()
      .get(AggregateSource.SERVER)
      .await()
      .count
  }

  override suspend fun fetchLatestUpdatedAtMillis(
    shopId: String,
    localShopId: String,
    collection: SyncCollection,
  ): LatestTimestampFetchResult {
    val topSnap = withTimeout(SyncEngine.PULL_TIMEOUT_MS) {
      collectionRef(shopId, collection)
        .orderBy("updatedAt", Query.Direction.DESCENDING)
        .limit(1)
        .get()
        .await()
    }
    val topTs = topSnap.documents.firstOrNull()?.let { doc ->
      DeltaSyncPlanner.extractServerUpdatedAtMillis(
        doc,
        isPayment = (collection == SyncCollection.PAYMENTS),
      )
    }
    return LatestTimestampFetchResult(
      serverUpdatedAtMillis = topTs,
      rawDocumentCount = topSnap.documents.size,
      isFromCache = topSnap.metadata.isFromCache,
    )
  }

  override suspend fun fetchOrderedUpdatedAtPage(
    shopId: String,
    localShopId: String,
    collection: SyncCollection,
    afterCursor: BootstrapPageCursor?,
    resumeUpdatedAtMillis: Long?,
    pageSize: Long,
  ): BootstrapRemotePage {
    val ref = collectionRef(shopId, collection)
    val snapshotCursor = (afterCursor as? BootstrapPageCursor.FirestoreSnapshot)?.snapshot
    val query = when {
      snapshotCursor != null ->
        ref.orderBy("updatedAt", Query.Direction.ASCENDING)
          .orderBy(FieldPath.documentId(), Query.Direction.ASCENDING)
          .startAfter(snapshotCursor)
          .limit(pageSize)
      resumeUpdatedAtMillis != null ->
        ref.whereGreaterThan("updatedAt", Timestamp(Date(resumeUpdatedAtMillis)))
          .orderBy("updatedAt", Query.Direction.ASCENDING)
          .orderBy(FieldPath.documentId(), Query.Direction.ASCENDING)
          .limit(pageSize)
      else ->
        ref.orderBy("updatedAt", Query.Direction.ASCENDING)
          .orderBy(FieldPath.documentId(), Query.Direction.ASCENDING)
          .limit(pageSize)
    }
    val snap = withTimeout(SyncEngine.PULL_TIMEOUT_MS) { query.get().await() }
    val docs = snap.documents
    val lastDoc = docs.lastOrNull()
    val lastTs = lastDoc?.getTimestamp("updatedAt")
    return BootstrapRemotePage(
      records = docs.mapNotNull { it.toRemoteSyncRecord(collection, localShopId) },
      rawDocumentCount = docs.size,
      isFromCache = snap.metadata.isFromCache,
      nextCursor = lastDoc?.let {
        BootstrapPageCursor.FirestoreSnapshot(
          snapshot = it,
          lastDocumentId = it.id,
          resumeUpdatedAtMillis = lastTs?.let { ts -> DeltaSyncPlanner.timestampToCeilingMillis(ts) },
          resumeTimestampSeconds = lastTs?.seconds,
          resumeTimestampNanos = lastTs?.nanoseconds,
        )
      },
    )
  }

  override suspend fun fetchDocumentIdPage(
    shopId: String,
    localShopId: String,
    collection: SyncCollection,
    afterCursor: BootstrapPageCursor?,
    afterDocumentId: String?,
    pageSize: Long,
  ): BootstrapRemotePage {
    val baseDocQuery = collectionRef(shopId, collection)
      .orderBy(FieldPath.documentId(), Query.Direction.ASCENDING)
    val snapshotCursor = (afterCursor as? BootstrapPageCursor.FirestoreSnapshot)?.snapshot
    val keyDocId = (afterCursor as? BootstrapPageCursor.KeyCursor)?.lastDocumentId
    val effectiveAfterId = keyDocId ?: afterDocumentId
    val query = when {
      snapshotCursor != null -> baseDocQuery.startAfter(snapshotCursor).limit(pageSize)
      !effectiveAfterId.isNullOrBlank() -> baseDocQuery.startAfter(effectiveAfterId).limit(pageSize)
      else -> baseDocQuery.limit(pageSize)
    }
    val snap = withTimeout(SyncEngine.PULL_TIMEOUT_MS) { query.get().await() }
    val docs = snap.documents
    return BootstrapRemotePage(
      records = docs.mapNotNull { it.toRemoteSyncRecord(collection, localShopId) },
      rawDocumentCount = docs.size,
      isFromCache = snap.metadata.isFromCache,
      nextCursor = docs.lastOrNull()?.let {
        BootstrapPageCursor.FirestoreSnapshot(
          snapshot = it,
          lastDocumentId = it.id,
        )
      },
    )
  }

  override suspend fun fetchCatchupPage(
    shopId: String,
    localShopId: String,
    collection: SyncCollection,
    fieldName: String,
    sinceMillis: Long,
    afterCursor: BootstrapPageCursor?,
    pageSize: Long,
  ): BootstrapRemotePage {
    // Composite ordering (fieldName ASC, __name__ ASC) keeps tie-breaking deterministic and
    // is covered by Firestore's automatic single-field ascending index on `fieldName`.
    val catchupBase = collectionRef(shopId, collection)
      .whereGreaterThan(fieldName, Timestamp(Date(sinceMillis)))
      .orderBy(fieldName, Query.Direction.ASCENDING)
      .orderBy(FieldPath.documentId(), Query.Direction.ASCENDING)
    val query = when (afterCursor) {
      is BootstrapPageCursor.FirestoreSnapshot ->
        catchupBase.startAfter(afterCursor.snapshot).limit(pageSize)
      is BootstrapPageCursor.KeyCursor -> {
        val resumeTs = afterCursor.toFirestoreTimestampOrNull()
        val resumeDocId = afterCursor.lastDocumentId
        when {
          resumeTs != null && !resumeDocId.isNullOrBlank() ->
            catchupBase.startAfter(resumeTs, resumeDocId).limit(pageSize)
          resumeTs != null ->
            catchupBase.startAfter(resumeTs).limit(pageSize)
          else ->
            catchupBase.limit(pageSize)
        }
      }
      null -> catchupBase.limit(pageSize)
    }
    val snap = withTimeout(SyncEngine.PULL_TIMEOUT_MS) { query.get().await() }
    val docs = snap.documents
    val lastDoc = docs.lastOrNull()
    val lastFieldTs = lastDoc?.getTimestamp(fieldName)
    return BootstrapRemotePage(
      records = docs.mapNotNull { it.toRemoteSyncRecord(collection, localShopId) },
      rawDocumentCount = docs.size,
      isFromCache = snap.metadata.isFromCache,
      nextCursor = lastDoc?.let {
        BootstrapPageCursor.FirestoreSnapshot(
          snapshot = it,
          lastDocumentId = it.id,
          resumeUpdatedAtMillis = lastFieldTs?.let { ts -> DeltaSyncPlanner.timestampToCeilingMillis(ts) },
          resumeTimestampSeconds = lastFieldTs?.seconds,
          resumeTimestampNanos = lastFieldTs?.nanoseconds,
        )
      },
    )
  }
}

internal fun DocumentSnapshot.toRemoteSyncRecord(
  collection: SyncCollection,
  localShopId: String,
): RemoteSyncRecord? {
  val isPayment = collection == SyncCollection.PAYMENTS
  val serverUpdatedAtMillis = DeltaSyncPlanner.extractServerUpdatedAtMillis(this, isPayment = isPayment)
  val hasServerUpdatedAt = !metadata.hasPendingWrites() && getTimestamp("updatedAt") != null
  return when (collection) {
    SyncCollection.CUSTOMERS -> {
      val entity = toObject(CustomerDoc::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
        ?.toLocalEntity(localShopId)
        ?: return null
      RemoteSyncRecord.Customer(
        id = id,
        serverUpdatedAtMillis = serverUpdatedAtMillis,
        hasServerUpdatedAtField = hasServerUpdatedAt,
        entity = entity,
      )
    }
    SyncCollection.MEASUREMENTS -> {
      val entity = toObject(MeasurementDoc::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
        ?.toLocalEntity()
        ?: return null
      RemoteSyncRecord.Measurement(
        id = id,
        serverUpdatedAtMillis = serverUpdatedAtMillis,
        hasServerUpdatedAtField = hasServerUpdatedAt,
        entity = entity,
      )
    }
    SyncCollection.ORDERS -> {
      val entity = toObject(OrderDoc::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
        ?.toLocalEntity(localShopId)
        ?: return null
      RemoteSyncRecord.Order(
        id = id,
        serverUpdatedAtMillis = serverUpdatedAtMillis,
        hasServerUpdatedAtField = hasServerUpdatedAt,
        entity = entity,
      )
    }
    SyncCollection.PAYMENTS -> {
      val entity = toObject(PaymentDoc::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
        ?.toLocalEntity()
        ?: return null
      RemoteSyncRecord.Payment(
        id = id,
        serverUpdatedAtMillis = serverUpdatedAtMillis,
        hasServerUpdatedAtField = hasServerUpdatedAt,
        entity = entity,
      )
    }
    SyncCollection.RESERVATIONS -> {
      val docObj = toObject(OrderReservationDoc::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
        ?: return null
      RemoteSyncRecord.Reservation(
        id = id,
        serverUpdatedAtMillis = serverUpdatedAtMillis,
        hasServerUpdatedAtField = hasServerUpdatedAt,
        entity = docObj.toLocalEntity(),
        deviceId = docObj.deviceId,
      )
    }
  }
}
