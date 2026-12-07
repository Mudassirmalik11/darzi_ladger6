package com.example.data.sync

import android.util.Log
import androidx.room.withTransaction
import com.example.core.model.SyncEntityType
import com.example.data.local.database.DarziDatabase
import com.example.data.local.entities.CustomerEntity
import com.example.data.local.entities.DeferredBlockerReason
import com.example.data.local.entities.DeferredBlockerType
import com.example.data.local.entities.OrderEntity
import com.example.data.local.entities.SyncDeferredDocumentEntity
import com.example.data.remote.CustomerDoc
import com.example.data.remote.MeasurementDoc
import com.example.data.remote.OrderDoc
import com.example.data.remote.PaymentDoc
import com.example.data.sync.SyncMappers.toLocalEntity
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldPath
import com.google.firebase.firestore.FirebaseFirestore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeout

internal enum class DeferredRetryTrigger {
  STARTUP_OR_RESUME,
  CONNECTIVITY_RESTORED,
  PARENT_ARRIVED,
  OUTBOX_SYNCED,
  CONFLICT_RESOLVED,
  TIMER_DUE,
  MANUAL_SYNC,
}

internal data class DeferredTargetFilter(
  val blockerCollection: String? = null,
  val blockerIds: Set<String> = emptySet(),
  val outboxEntityType: SyncEntityType? = null,
  val outboxEntityId: String? = null,
)

internal data class DeferredEligibilityPlan(
  val readyChildIdsByCollection: Map<String, List<String>> = emptyMap(),
  val resolvedBlockerRows: List<SyncDeferredDocumentEntity> = emptyList(),
  val outboxBlockersToEnsure: List<SyncDeferredDocumentEntity> = emptyList(),
  val stillBlockedChildKeys: Set<String> = emptySet(),
  val earliestDeferredDueAt: Long? = null,
)

internal object DeferredRetryPlanner {
  private val DEPENDENCY_ORDER = listOf(
    SyncCollection.CUSTOMERS.firestoreName,
    SyncCollection.ORDERS.firestoreName,
    SyncCollection.MEASUREMENTS.firestoreName,
    SyncCollection.PAYMENTS.firestoreName,
  )

  fun collectionForEntityType(entityType: SyncEntityType): String? = when (entityType) {
    SyncEntityType.CUSTOMER -> SyncCollection.CUSTOMERS.firestoreName
    SyncEntityType.MEASUREMENT -> SyncCollection.MEASUREMENTS.firestoreName
    SyncEntityType.ORDER -> SyncCollection.ORDERS.firestoreName
    SyncEntityType.PAYMENT -> SyncCollection.PAYMENTS.firestoreName
    else -> null
  }

  fun entityTypePrefixForCollection(collectionName: String): String? = when (collectionName) {
    SyncCollection.CUSTOMERS.firestoreName -> SyncEntityType.CUSTOMER.name
    SyncCollection.MEASUREMENTS.firestoreName -> SyncEntityType.MEASUREMENT.name
    SyncCollection.ORDERS.firestoreName -> SyncEntityType.ORDER.name
    SyncCollection.PAYMENTS.firestoreName -> SyncEntityType.PAYMENT.name
    else -> null
  }

  fun orderedCollections(collections: Iterable<String>): List<String> {
    val set = collections.toSet()
    val ordered = ArrayList<String>(set.size)
    DEPENDENCY_ORDER.forEach { if (it in set) ordered.add(it) }
    set.filter { it !in DEPENDENCY_ORDER }.forEach { ordered.add(it) }
    return ordered
  }

  fun evaluateEligibility(
    rows: List<SyncDeferredDocumentEntity>,
    localCustomerIds: Set<String>,
    localOrderIds: Set<String>,
    activeOutboxKeys: Set<String>,
    unresolvedConflictKeys: Set<String>,
    nowMillis: Long,
    trigger: DeferredRetryTrigger,
    filter: DeferredTargetFilter? = null,
  ): DeferredEligibilityPlan {
    if (rows.isEmpty()) return DeferredEligibilityPlan()

    val resolvedBlockers = ArrayList<SyncDeferredDocumentEntity>()
    val outboxBlockersToEnsure = ArrayList<SyncDeferredDocumentEntity>()
    val stillBlockedKeys = HashSet<String>()
    val grouped = rows.groupBy { it.childCollection to it.childDocumentId }
    val readyByCollection = LinkedHashMap<String, MutableList<String>>()
    var earliestDue: Long? = null

    for ((childKeyPair, childRows) in grouped) {
      val (childCollection, childId) = childKeyPair
      val childCompositeKey = "$childCollection:$childId"
      val childEntityPrefix = entityTypePrefixForCollection(childCollection)
      val childEntityKey = childEntityPrefix?.let { "$it:$childId" }

      val childHasOwnActiveOutboxOrConflict = childEntityKey != null &&
        (childEntityKey in activeOutboxKeys || childEntityKey in unresolvedConflictKeys)

      var allBlockersSatisfied = !childHasOwnActiveOutboxOrConflict
      var matchedDirectTrigger = false
      var maxNextAttemptForChild = 0L
      val childResolvedBlockers = ArrayList<SyncDeferredDocumentEntity>()

      for (row in childRows) {
        if (row.nextAttemptAt > maxNextAttemptForChild) {
          maxNextAttemptForChild = row.nextAttemptAt
        }
        val satisfied = when (row.blockerType) {
          DeferredBlockerType.PARENT_ENTITY -> when (row.blockerCollection) {
            SyncCollection.CUSTOMERS.firestoreName -> row.blockerId in localCustomerIds
            SyncCollection.ORDERS.firestoreName -> row.blockerId in localOrderIds
            else -> false
          }
          DeferredBlockerType.OUTBOX_ENTITY -> {
            val prefix = entityTypePrefixForCollection(row.blockerCollection)
            val blockerEntityKey = prefix?.let { "$it:${row.blockerId}" }
            blockerEntityKey != null &&
              blockerEntityKey !in activeOutboxKeys &&
              blockerEntityKey !in unresolvedConflictKeys
          }
          else -> false
        }

        if (satisfied) {
          childResolvedBlockers.add(row)
          if (filter != null) {
            if (filter.blockerCollection != null &&
              row.blockerType == DeferredBlockerType.PARENT_ENTITY &&
              row.blockerCollection == filter.blockerCollection &&
              row.blockerId in filter.blockerIds
            ) {
              matchedDirectTrigger = true
            }
            if (filter.outboxEntityType != null &&
              filter.outboxEntityId != null &&
              row.blockerType == DeferredBlockerType.OUTBOX_ENTITY &&
              collectionForEntityType(filter.outboxEntityType) == row.blockerCollection &&
              row.blockerId == filter.outboxEntityId
            ) {
              matchedDirectTrigger = true
            }
          }
        } else {
          allBlockersSatisfied = false
        }
      }

      resolvedBlockers.addAll(childResolvedBlockers)

      if (!allBlockersSatisfied) {
        stillBlockedKeys.add(childCompositeKey)
        if (childHasOwnActiveOutboxOrConflict) {
          val hasExplicitOutboxRow = childRows.any {
            it.blockerType == DeferredBlockerType.OUTBOX_ENTITY &&
              it.blockerCollection == childCollection &&
              it.blockerId == childId
          }
          if (!hasExplicitOutboxRow) {
            val template = childRows.first()
            outboxBlockersToEnsure.add(
              SyncDeferredDocumentEntity(
                deviceId = template.deviceId,
                shopId = template.shopId,
                childCollection = childCollection,
                childDocumentId = childId,
                blockerType = DeferredBlockerType.OUTBOX_ENTITY,
                blockerCollection = childCollection,
                blockerId = childId,
                reason = DeferredBlockerReason.ACTIVE_OUTBOX,
                remoteUpdatedAt = template.remoteUpdatedAt,
                firstSeenAt = template.firstSeenAt,
                lastAttemptAt = template.lastAttemptAt,
                nextAttemptAt = nowMillis,
                attemptCount = template.attemptCount,
                lastError = template.lastError,
              ),
            )
          }
        }
        continue
      }

      val bypassBackoff = when (trigger) {
        DeferredRetryTrigger.MANUAL_SYNC -> true
        DeferredRetryTrigger.PARENT_ARRIVED,
        DeferredRetryTrigger.OUTBOX_SYNCED,
        DeferredRetryTrigger.CONFLICT_RESOLVED -> matchedDirectTrigger || filter == null
        DeferredRetryTrigger.STARTUP_OR_RESUME,
        DeferredRetryTrigger.CONNECTIVITY_RESTORED,
        DeferredRetryTrigger.TIMER_DUE -> false
      }

      if (bypassBackoff || maxNextAttemptForChild <= nowMillis) {
        readyByCollection.getOrPut(childCollection) { ArrayList() }.add(childId)
      } else {
        earliestDue = if (earliestDue == null) maxNextAttemptForChild else minOf(earliestDue, maxNextAttemptForChild)
      }
    }

    return DeferredEligibilityPlan(
      readyChildIdsByCollection = readyByCollection.mapValues { it.value.distinct() },
      resolvedBlockerRows = resolvedBlockers,
      outboxBlockersToEnsure = outboxBlockersToEnsure,
      stillBlockedChildKeys = stillBlockedKeys,
      earliestDeferredDueAt = earliestDue,
    )
  }
}

internal data class DeferredRetryOutcome(
  val retriedCollections: Int = 0,
  val appliedCount: Int = 0,
  val readsCount: Int = 0,
  val remainingDeferredCount: Int = 0,
)

internal class SyncDeferredRetryCoordinator(
  private val database: DarziDatabase,
  private val db: FirebaseFirestore,
  private val remoteApplier: SyncRemoteApplier,
  private val fetchMissingCustomers: suspend (
    remoteShopId: String,
    localShopId: String,
    deviceId: String,
    customerIds: List<String>,
    onServerReads: ((Int) -> Unit)?,
  ) -> MissingParentFetchResult<CustomerEntity>,
  private val fetchMissingOrders: suspend (
    remoteShopId: String,
    localShopId: String,
    deviceId: String,
    orderIds: List<String>,
    onServerReads: ((Int) -> Unit)?,
  ) -> MissingParentFetchResult<OrderEntity>,
  private val isOnline: () -> Boolean,
  private val recordOutsideReads: suspend (deviceId: String?, source: String, count: Int, tracker: SyncRunTracker?) -> Unit,
  private val logTelemetry: suspend (readsCount: Long, collection: String) -> Unit,
) {
  private val customerDao = database.customerDao()
  private val orderDao = database.orderDao()
  private val outboxDao = database.syncOutboxDao()
  private val deviceSyncDao = database.deviceSyncDao()
  private val syncDeferredDao = database.syncDeferredDao()

  private val retryMutex = Mutex()
  @Volatile
  private var lastRecoveryAttemptAt: Long = 0L

  fun observeNextRetryAt(deviceId: String, shopId: String): Flow<Long?> =
    syncDeferredDao.observeNextRetryAt(deviceId, shopId)

  suspend fun onParentsApplied(
    remoteShopId: String,
    localShopId: String,
    deviceId: String,
    parentCollection: SyncCollection,
    parentIds: Set<String>,
  ): DeferredRetryOutcome {
    if (parentIds.isEmpty()) return DeferredRetryOutcome()
    return retryEligible(
      remoteShopId = remoteShopId,
      localShopId = localShopId,
      deviceId = deviceId,
      trigger = DeferredRetryTrigger.PARENT_ARRIVED,
      filter = DeferredTargetFilter(
        blockerCollection = parentCollection.firestoreName,
        blockerIds = parentIds,
      ),
    )
  }

  suspend fun onOutboxSynced(
    remoteShopId: String,
    localShopId: String,
    deviceId: String,
    entityType: SyncEntityType,
    entityId: String,
    fromConflictResolution: Boolean = false,
  ): DeferredRetryOutcome {
    return retryEligible(
      remoteShopId = remoteShopId,
      localShopId = localShopId,
      deviceId = deviceId,
      trigger = if (fromConflictResolution) {
        DeferredRetryTrigger.CONFLICT_RESOLVED
      } else {
        DeferredRetryTrigger.OUTBOX_SYNCED
      },
      filter = DeferredTargetFilter(
        outboxEntityType = entityType,
        outboxEntityId = entityId,
      ),
    )
  }

  suspend fun retryEligible(
    remoteShopId: String,
    localShopId: String,
    deviceId: String,
    trigger: DeferredRetryTrigger,
    filter: DeferredTargetFilter? = null,
    tracker: SyncRunTracker? = null,
  ): DeferredRetryOutcome {
    if (!isOnline() || deviceId.isBlank() || remoteShopId.isBlank()) {
      return DeferredRetryOutcome()
    }
    return retryMutex.withLock {
      val now = System.currentTimeMillis()
      if (trigger == DeferredRetryTrigger.CONNECTIVITY_RESTORED &&
        now - lastRecoveryAttemptAt < CONNECTIVITY_RECOVERY_COOLDOWN_MS
      ) {
        return@withLock DeferredRetryOutcome()
      }
      if (trigger == DeferredRetryTrigger.CONNECTIVITY_RESTORED || trigger == DeferredRetryTrigger.STARTUP_OR_RESUME) {
        lastRecoveryAttemptAt = now
      }

      var totalApplied = 0
      var totalReads = 0
      var touchedCollections = 0
      var currentFilter = filter
      var currentTrigger = trigger

      // Cascade loop: if retrying ORDERS resolves & inserts orders, immediately unlock dependent PAYMENTS.
      var passes = 0
      while (passes < MAX_CASCADE_PASSES && isOnline()) {
        passes += 1
        val allDeferred = syncDeferredDao.getAllForDeviceShop(deviceId, remoteShopId)
        if (allDeferred.isEmpty()) break

        val customerBlockerIds = allDeferred
          .asSequence()
          .filter {
            it.blockerType == DeferredBlockerType.PARENT_ENTITY &&
              it.blockerCollection == SyncCollection.CUSTOMERS.firestoreName
          }
          .map { it.blockerId }
          .distinct()
          .toList()
        val orderBlockerIds = allDeferred
          .asSequence()
          .filter {
            it.blockerType == DeferredBlockerType.PARENT_ENTITY &&
              it.blockerCollection == SyncCollection.ORDERS.firestoreName
          }
          .map { it.blockerId }
          .distinct()
          .toList()

        val localCustomerIds = fetchExistingCustomerIds(customerBlockerIds)
        val localOrderIds = fetchExistingOrderIds(orderBlockerIds)
        val activeOutboxKeys = outboxDao.getActiveEntityKeys().toHashSet()
        val unresolvedConflictKeys = deviceSyncDao.getUnresolvedConflictEntityKeys().toHashSet()

        val plan = DeferredRetryPlanner.evaluateEligibility(
          rows = allDeferred,
          localCustomerIds = localCustomerIds,
          localOrderIds = localOrderIds,
          activeOutboxKeys = activeOutboxKeys,
          unresolvedConflictKeys = unresolvedConflictKeys,
          nowMillis = System.currentTimeMillis(),
          trigger = currentTrigger,
          filter = currentFilter,
        )

        // Prune satisfied individual blockers whose sibling blockers remain unresolved,
        // ensuring any implicit outbox/conflict blocker row is durably inserted first in the same tx.
        val resolvedToPrune = plan.resolvedBlockerRows.filter {
          "${it.childCollection}:${it.childDocumentId}" in plan.stillBlockedChildKeys
        }
        if (resolvedToPrune.isNotEmpty() || plan.outboxBlockersToEnsure.isNotEmpty()) {
          database.withTransaction {
            if (plan.outboxBlockersToEnsure.isNotEmpty()) {
              syncDeferredDao.upsertAll(plan.outboxBlockersToEnsure)
            }
            resolvedToPrune.forEach { row ->
              syncDeferredDao.deleteSpecificBlocker(
                deviceId = row.deviceId,
                shopId = row.shopId,
                childCollection = row.childCollection,
                childDocumentId = row.childDocumentId,
                blockerType = row.blockerType,
                blockerCollection = row.blockerCollection,
                blockerId = row.blockerId,
              )
            }
          }
        }

        if (plan.readyChildIdsByCollection.isEmpty()) break

        val appliedOrdersInPass = HashSet<String>()
        val appliedCustomersInPass = HashSet<String>()

        for (collectionName in DeferredRetryPlanner.orderedCollections(plan.readyChildIdsByCollection.keys)) {
          if (!isOnline()) break
          val ids = plan.readyChildIdsByCollection[collectionName].orEmpty()
          if (ids.isEmpty()) continue
          touchedCollections += 1

          val stepResult = fetchAndApplyTargetedIds(
            remoteShopId = remoteShopId,
            localShopId = localShopId,
            deviceId = deviceId,
            collectionName = collectionName,
            childIds = ids,
            allRowsForShop = allDeferred,
            tracker = tracker,
          )
          totalApplied += stepResult.appliedCount
          totalReads += stepResult.readsCount
          if (collectionName == SyncCollection.CUSTOMERS.firestoreName) {
            appliedCustomersInPass.addAll(stepResult.appliedIds)
          } else if (collectionName == SyncCollection.ORDERS.firestoreName) {
            appliedOrdersInPass.addAll(stepResult.appliedIds)
          }
        }

        if (appliedOrdersInPass.isNotEmpty()) {
          currentTrigger = DeferredRetryTrigger.PARENT_ARRIVED
          currentFilter = DeferredTargetFilter(
            blockerCollection = SyncCollection.ORDERS.firestoreName,
            blockerIds = appliedOrdersInPass,
          )
        } else if (appliedCustomersInPass.isNotEmpty()) {
          currentTrigger = DeferredRetryTrigger.PARENT_ARRIVED
          currentFilter = DeferredTargetFilter(
            blockerCollection = SyncCollection.CUSTOMERS.firestoreName,
            blockerIds = appliedCustomersInPass,
          )
        } else {
          break
        }
      }

      val remaining = syncDeferredDao.getAllForDeviceShop(deviceId, remoteShopId)
        .asSequence()
        .map { "${it.childCollection}:${it.childDocumentId}" }
        .distinct()
        .count()

      DeferredRetryOutcome(
        retriedCollections = touchedCollections,
        appliedCount = totalApplied,
        readsCount = totalReads,
        remainingDeferredCount = remaining,
      )
    }
  }

  private data class TargetedCollectionStepResult(
    val appliedCount: Int = 0,
    val readsCount: Int = 0,
    val appliedIds: Set<String> = emptySet(),
  )

  private suspend fun fetchAndApplyTargetedIds(
    remoteShopId: String,
    localShopId: String,
    deviceId: String,
    collectionName: String,
    childIds: List<String>,
    allRowsForShop: List<SyncDeferredDocumentEntity>,
    tracker: SyncRunTracker?,
  ): TargetedCollectionStepResult {
    val collection = SyncCollection.entries.firstOrNull { it.firestoreName == collectionName }
      ?: return TargetedCollectionStepResult()
    val collectionRef = db.collection("shops").document(remoteShopId).collection(collection.firestoreName)

    var totalApplied = 0
    var totalReads = 0
    val appliedIds = HashSet<String>()
    val failedOrCacheChunkIds = HashSet<String>()
    val confirmedDeletedRemoteIds = HashSet<String>()
    val stillDeferredAfterApply = HashSet<String>()
    var latestError: String? = null

    for (chunk in childIds.distinct().chunked(FIRESTORE_WHERE_IN_LIMIT)) {
      if (!isOnline()) break
      val snapResult = runCatching {
        withTimeout(TARGETED_FETCH_TIMEOUT_MS) {
          collectionRef.whereIn(FieldPath.documentId(), chunk).get().await()
        }
      }
      val snap = snapResult.getOrElse { error ->
        if (error is CancellationException) throw error
        latestError = error.localizedMessage ?: "Deferred retry fetch failed"
        failedOrCacheChunkIds.addAll(chunk)
        null
      } ?: continue

      if (snap.metadata.isFromCache) {
        // Keep durable deferrals when response came only from Firestore local cache.
        failedOrCacheChunkIds.addAll(chunk)
        latestError = "Offline cache snapshot during deferred retry"
        continue
      }

      val readCount = snap.documents.size.coerceAtLeast(1)
      totalReads += readCount
      recordOutsideReads(deviceId, SyncOutsideReadSources.DEFERRED_RETRY_LOOKUPS, readCount, tracker)
      logTelemetry(readCount.toLong(), collection.telemetryName)

      val returnedIds = snap.documents.map { it.id }.toHashSet()
      chunk.filterTo(confirmedDeletedRemoteIds) { it !in returnedIds }

      if (snap.documents.isNotEmpty()) {
        val outcomeHolder = AtomicReferenceOutcome()
        val applied = applyTargetedDocuments(
          remoteShopId = remoteShopId,
          localShopId = localShopId,
          deviceId = deviceId,
          collection = collection,
          docs = snap.documents,
          tracker = tracker,
          onOutcome = { outcomeHolder.set(it) },
        )
        totalApplied += applied
        appliedIds.addAll(outcomeHolder.get().appliedIds)
        stillDeferredAfterApply.addAll(outcomeHolder.get().deferredIds)
      }
    }

    if (confirmedDeletedRemoteIds.isNotEmpty()) {
      confirmedDeletedRemoteIds.chunked(SQLITE_IN_CHUNK_SIZE).forEach { chunk ->
        syncDeferredDao.deleteForChildren(deviceId, remoteShopId, collectionName, chunk)
      }
    }

    val idsNeedingBackoff = failedOrCacheChunkIds + stillDeferredAfterApply
    if (idsNeedingBackoff.isNotEmpty()) {
      bumpBackoffForChildren(
        deviceId = deviceId,
        shopId = remoteShopId,
        collectionName = collectionName,
        childIds = idsNeedingBackoff,
        priorRows = allRowsForShop,
        errorMessage = latestError,
      )
    }

    return TargetedCollectionStepResult(
      appliedCount = totalApplied,
      readsCount = totalReads,
      appliedIds = appliedIds,
    )
  }

  private class AtomicReferenceOutcome {
    @Volatile
    private var value: RemoteApplyBatchOutcome = RemoteApplyBatchOutcome()
    fun set(v: RemoteApplyBatchOutcome) {
      value = v
    }
    fun get(): RemoteApplyBatchOutcome = value
  }

  private suspend fun applyTargetedDocuments(
    remoteShopId: String,
    localShopId: String,
    deviceId: String,
    collection: SyncCollection,
    docs: List<DocumentSnapshot>,
    tracker: SyncRunTracker?,
    onOutcome: (RemoteApplyBatchOutcome) -> Unit,
  ): Int {
    val isPayment = collection == SyncCollection.PAYMENTS
    val serverMap = DeltaSyncPlanner.buildServerTimestampMap(docs, isPayment = isPayment)
    val noOpCursorDecision: (Map<String, Long>, Set<String>) -> Long? = { _, _ -> null }
    val onParentReads: (Int) -> Unit = { count ->
      // Keep parent lookups during deferred retry attributed to DEFERRED_RETRY_LOOKUPS / RELATED_PARENT_LOOKUPS
      tracker?.recordOutsideRead(SyncOutsideReadSources.RELATED_PARENT_LOOKUPS, count)
    }

    return when (collection) {
      SyncCollection.CUSTOMERS -> {
        val entities = docs.mapNotNull { doc ->
          doc.toObject(CustomerDoc::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
            ?.toLocalEntity(localShopId)
        }
        remoteApplier.applyRemoteCustomers(
          remoteList = entities,
          deviceId = deviceId,
          serverUpdatedAtById = serverMap,
          confirmEmptyCursor = false,
          onCursorDecision = noOpCursorDecision,
          shopId = remoteShopId,
          persistDurableDeferrals = true,
          onBatchOutcome = onOutcome,
        )
      }
      SyncCollection.MEASUREMENTS -> {
        val entities = docs.mapNotNull { doc ->
          doc.toObject(MeasurementDoc::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
            ?.toLocalEntity()
        }
        remoteApplier.applyRemoteMeasurements(
          remoteList = entities,
          fetchMissingCustomers = { missingIds ->
            fetchMissingCustomers(remoteShopId, localShopId, deviceId, missingIds, onParentReads)
          },
          deviceId = deviceId,
          serverUpdatedAtById = serverMap,
          confirmEmptyCursor = false,
          onCursorDecision = noOpCursorDecision,
          shopId = remoteShopId,
          persistDurableDeferrals = true,
          onBatchOutcome = onOutcome,
        )
      }
      SyncCollection.ORDERS -> {
        val entities = docs.mapNotNull { doc ->
          doc.toObject(OrderDoc::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
            ?.toLocalEntity(localShopId)
        }
        remoteApplier.applyRemoteOrders(
          remoteList = entities,
          fetchMissingCustomers = { missingIds ->
            fetchMissingCustomers(remoteShopId, localShopId, deviceId, missingIds, onParentReads)
          },
          deviceId = deviceId,
          serverUpdatedAtById = serverMap,
          confirmEmptyCursor = false,
          onCursorDecision = noOpCursorDecision,
          shopId = remoteShopId,
          persistDurableDeferrals = true,
          onBatchOutcome = onOutcome,
        )
      }
      SyncCollection.PAYMENTS -> {
        val entities = docs.mapNotNull { doc ->
          doc.toObject(PaymentDoc::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
            ?.toLocalEntity()
        }
        remoteApplier.applyRemotePayments(
          remoteList = entities,
          fetchMissingOrders = { missingOrderIds ->
            fetchMissingOrders(remoteShopId, localShopId, deviceId, missingOrderIds, onParentReads)
          },
          fetchMissingCustomers = { missingCustIds ->
            fetchMissingCustomers(remoteShopId, localShopId, deviceId, missingCustIds, onParentReads)
          },
          deviceId = deviceId,
          serverUpdatedAtById = serverMap,
          confirmEmptyCursor = false,
          onCursorDecision = noOpCursorDecision,
          shopId = remoteShopId,
          persistDurableDeferrals = true,
          onBatchOutcome = onOutcome,
        )
      }
      SyncCollection.RESERVATIONS -> 0
    }
  }

  private suspend fun bumpBackoffForChildren(
    deviceId: String,
    shopId: String,
    collectionName: String,
    childIds: Set<String>,
    priorRows: List<SyncDeferredDocumentEntity>,
    errorMessage: String?,
  ) {
    val now = System.currentTimeMillis()
    val currentRows = ArrayList<SyncDeferredDocumentEntity>()
    childIds.toList().chunked(SQLITE_IN_CHUNK_SIZE).forEach { chunk ->
      currentRows.addAll(syncDeferredDao.getByChildIds(deviceId, shopId, collectionName, chunk))
    }
    if (currentRows.isEmpty()) return

    val prevAttemptsByChild = priorRows
      .filter { it.childCollection == collectionName && it.childDocumentId in childIds }
      .groupBy { it.childDocumentId }
      .mapValues { (_, rows) -> rows.maxOfOrNull { it.attemptCount } ?: 0 }

    val updated = currentRows.map { row ->
      val nextAttempt = maxOf(row.attemptCount, prevAttemptsByChild[row.childDocumentId] ?: 0) + 1
      val backoffMs = ConflictResolver.computeBackoffMillis((nextAttempt - 1).coerceAtLeast(0))
      row.copy(
        attemptCount = nextAttempt,
        lastAttemptAt = now,
        nextAttemptAt = now + backoffMs,
        lastError = errorMessage ?: row.lastError,
      )
    }
    runCatching {
      updated.chunked(SQLITE_IN_CHUNK_SIZE).forEach { chunk ->
        syncDeferredDao.upsertAll(chunk)
      }
    }.onFailure { err ->
      Log.w("SyncDeferredRetry", "Failed to update backoff state: ${err.message}")
    }
  }

  private suspend fun fetchExistingCustomerIds(ids: List<String>): Set<String> {
    if (ids.isEmpty()) return emptySet()
    val result = HashSet<String>(ids.size)
    ids.chunked(SQLITE_IN_CHUNK_SIZE).forEach { chunk ->
      result.addAll(customerDao.getExistingIds(chunk))
    }
    return result
  }

  private suspend fun fetchExistingOrderIds(ids: List<String>): Set<String> {
    if (ids.isEmpty()) return emptySet()
    val result = HashSet<String>(ids.size)
    ids.chunked(SQLITE_IN_CHUNK_SIZE).forEach { chunk ->
      result.addAll(orderDao.getExistingIds(chunk))
    }
    return result
  }

  companion object {
    const val FIRESTORE_WHERE_IN_LIMIT = 30
    const val TARGETED_FETCH_TIMEOUT_MS = 15_000L
    const val CONNECTIVITY_RECOVERY_COOLDOWN_MS = 10_000L
    const val MAX_CASCADE_PASSES = 3
    const val SQLITE_IN_CHUNK_SIZE = 400
  }
}
