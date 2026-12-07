package com.example.data.sync

import android.util.Log
import androidx.room.withTransaction
import com.example.core.model.SyncEntityType
import com.example.data.local.database.DarziDatabase
import com.example.data.local.entities.CustomerEntity
import com.example.data.local.entities.DeferredBlockerReason
import com.example.data.local.entities.DeferredBlockerType
import com.example.data.local.entities.MeasurementEntity
import com.example.data.local.entities.OrderEntity
import com.example.data.local.entities.OrderNumberReservationEntity
import com.example.data.local.entities.OrderSyncLogEntity
import com.example.data.local.entities.OrderSyncLogOperation
import com.example.data.local.entities.OrderSyncLogStatus
import com.example.data.local.entities.PaymentEntity
import com.example.data.local.entities.SyncBootstrapProgressEntity
import com.example.data.local.entities.SyncDeferredDocumentEntity
import com.example.data.local.entities.SyncMetadataEntity
import java.util.UUID

internal data class MissingParentFetchResult<T>(
  val fetched: List<T> = emptyList(),
  val confirmedMissingIds: Set<String> = emptySet(),
  val isAuthoritative: Boolean = false,
)

internal data class DeferredBlockerDraft(
  val blockerType: String,
  val blockerCollection: String,
  val blockerId: String,
  val reason: String,
)

internal data class DeferredChildDraft(
  val childCollection: String,
  val childDocumentId: String,
  val remoteUpdatedAt: Long?,
  val blockers: List<DeferredBlockerDraft>,
)

internal data class RemoteApplyBatchOutcome(
  val appliedIds: Set<String> = emptySet(),
  val deferredIds: Set<String> = emptySet(),
  val skippedOrphanIds: Set<String> = emptySet(),
)

internal class SyncRemoteApplier(
  private val database: DarziDatabase,
) {
  private val customerDao = database.customerDao()
  private val measurementDao = database.measurementDao()
  private val orderDao = database.orderDao()
  private val paymentDao = database.paymentDao()
  private val deviceSyncDao = database.deviceSyncDao()
  private val outboxDao = database.syncOutboxDao()
  private val orderSyncLogDao = database.orderSyncLogDao()
  private val syncBootstrapDao = database.syncBootstrapDao()
  private val syncDeferredDao = database.syncDeferredDao()

  // Optional test-only hook invoked inside the Room transaction before cursor commit
  internal var beforeCursorPersistTestHook: (() -> Unit)? = null

  suspend fun applyRemoteCustomers(
    remoteList: List<CustomerEntity>,
    deviceId: String? = null,
    serverUpdatedAtById: Map<String, Long> = emptyMap(),
    confirmEmptyCursor: Boolean = false,
    onCursorDecision: ((Map<String, Long>, Set<String>) -> Long?)? = null,
    shopId: String? = null,
    persistDurableDeferrals: Boolean = false,
    bootstrapCheckpointBuilder: ((Long?, Set<String>) -> SyncBootstrapProgressEntity?)? = null,
    onBatchOutcome: ((RemoteApplyBatchOutcome) -> Unit)? = null,
  ): Int {
    if (remoteList.isEmpty()) {
      if (deviceId != null && (confirmEmptyCursor || onCursorDecision != null || bootstrapCheckpointBuilder != null)) {
        database.withTransaction {
          beforeCursorPersistTestHook?.invoke()
          val nextCursor = if (onCursorDecision != null) {
            onCursorDecision(serverUpdatedAtById, emptySet())
          } else if (confirmEmptyCursor) {
            0L
          } else {
            null
          }
          if (nextCursor != null) {
            persistPullCursor(deviceId, SyncCollection.CUSTOMERS, nextCursor)
          }
          bootstrapCheckpointBuilder?.invoke(nextCursor, emptySet())?.let { checkpoint ->
            syncBootstrapDao.upsert(checkpoint)
          }
        }
      }
      onBatchOutcome?.invoke(RemoteApplyBatchOutcome())
      return 0
    }
    var applied = 0
    var outcome = RemoteApplyBatchOutcome()
    database.withTransaction {
      val now = System.currentTimeMillis()
      val existingById = fetchCustomersByIds(remoteList.map { it.customerId })
      val activeKeys = fetchActiveBlockingKeys()
      val toUpsert = ArrayList<CustomerEntity>(remoteList.size)
      val heldIds = HashSet<String>()
      val deferredDrafts = LinkedHashMap<String, DeferredChildDraft>()
      val appliedIds = HashSet<String>()
      for (remote in remoteList) {
        val local = existingById[remote.customerId]
        val isNewerRemote = local == null || remote.version > local.version || remote.updatedAt > local.updatedAt
        if ("${SyncEntityType.CUSTOMER.name}:${remote.customerId}" in activeKeys) {
          if (isNewerRemote) {
            heldIds.add(remote.customerId)
            deferredDrafts[remote.customerId] = DeferredChildDraft(
              childCollection = SyncCollection.CUSTOMERS.firestoreName,
              childDocumentId = remote.customerId,
              remoteUpdatedAt = serverUpdatedAtById[remote.customerId] ?: remote.updatedAt,
              blockers = listOf(
                DeferredBlockerDraft(
                  blockerType = DeferredBlockerType.OUTBOX_ENTITY,
                  blockerCollection = SyncCollection.CUSTOMERS.firestoreName,
                  blockerId = remote.customerId,
                  reason = DeferredBlockerReason.ACTIVE_OUTBOX,
                ),
              ),
            )
          }
          continue
        }
        if (isNewerRemote) {
          toUpsert.add(remote)
          appliedIds.add(remote.customerId)
        }
      }
      if (toUpsert.isNotEmpty()) {
        customerDao.insertAll(toUpsert)
        applied = toUpsert.size
      }
      val canAdvancePastDeferred = if (persistDurableDeferrals && deviceId != null && !shopId.isNullOrBlank()) {
        reconcileDeferredDocumentsLocked(
          deviceId = deviceId,
          shopId = shopId,
          childCollection = SyncCollection.CUSTOMERS.firestoreName,
          inspectedChildIds = remoteList.map { it.customerId }.distinct(),
          deferredDrafts = deferredDrafts,
          nowMillis = now,
        )
        true
      } else {
        false
      }
      beforeCursorPersistTestHook?.invoke()
      val nextCursor = if (deviceId != null) {
        val resolvedCursor = if (onCursorDecision != null) {
          onCursorDecision(serverUpdatedAtById, heldIds)
        } else {
          DeltaSyncPlanner.computeSafeNextCursor(
            serverTsById = serverUpdatedAtById,
            heldOrDeferredIds = heldIds,
            isEmptyServerConfirmed = false,
            hasServerConfirmedDocs = confirmEmptyCursor,
            allowAdvancePastDurablyDeferred = canAdvancePastDeferred,
          )
        }
        if (resolvedCursor != null) {
          persistPullCursor(deviceId, SyncCollection.CUSTOMERS, resolvedCursor)
        }
        resolvedCursor
      } else {
        null
      }
      bootstrapCheckpointBuilder?.invoke(nextCursor, heldIds)?.let { checkpoint ->
        syncBootstrapDao.upsert(checkpoint)
      }
      outcome = RemoteApplyBatchOutcome(
        appliedIds = appliedIds,
        deferredIds = heldIds,
      )
    }
    onBatchOutcome?.invoke(outcome)
    return applied
  }

  suspend fun applyRemoteMeasurements(
    remoteList: List<MeasurementEntity>,
    fetchMissingCustomers: (suspend (List<String>) -> MissingParentFetchResult<CustomerEntity>)? = null,
    deviceId: String? = null,
    serverUpdatedAtById: Map<String, Long> = emptyMap(),
    confirmEmptyCursor: Boolean = false,
    onCursorDecision: ((Map<String, Long>, Set<String>) -> Long?)? = null,
    shopId: String? = null,
    persistDurableDeferrals: Boolean = false,
    bootstrapCheckpointBuilder: ((Long?, Set<String>) -> SyncBootstrapProgressEntity?)? = null,
    onBatchOutcome: ((RemoteApplyBatchOutcome) -> Unit)? = null,
  ): Int {
    if (remoteList.isEmpty()) {
      if (deviceId != null && (confirmEmptyCursor || onCursorDecision != null || bootstrapCheckpointBuilder != null)) {
        database.withTransaction {
          beforeCursorPersistTestHook?.invoke()
          val nextCursor = if (onCursorDecision != null) {
            onCursorDecision(serverUpdatedAtById, emptySet())
          } else if (confirmEmptyCursor) {
            0L
          } else {
            null
          }
          if (nextCursor != null) {
            persistPullCursor(deviceId, SyncCollection.MEASUREMENTS, nextCursor)
          }
          bootstrapCheckpointBuilder?.invoke(nextCursor, emptySet())?.let { checkpoint ->
            syncBootstrapDao.upsert(checkpoint)
          }
        }
      }
      onBatchOutcome?.invoke(RemoteApplyBatchOutcome())
      return 0
    }
    var confirmedMissingCustomerIds: Set<String> = emptySet()
    if (fetchMissingCustomers != null) {
      val neededCustomerIds = remoteList.map { it.customerId }.distinct()
      val existingCustomerIds = fetchExistingCustomerIds(neededCustomerIds)
      val missingCustomerIds = neededCustomerIds.filter { it !in existingCustomerIds }
      if (missingCustomerIds.isNotEmpty()) {
        val result = fetchMissingCustomers(missingCustomerIds)
        if (result.fetched.isNotEmpty()) {
          applyRemoteCustomers(result.fetched)
        }
        if (result.isAuthoritative) {
          confirmedMissingCustomerIds = result.confirmedMissingIds
        }
      }
    }

    var applied = 0
    var outcome = RemoteApplyBatchOutcome()
    database.withTransaction {
      val now = System.currentTimeMillis()
      val neededCustomerIds = remoteList.map { it.customerId }.distinct()
      val existingCustomerIds = fetchExistingCustomerIds(neededCustomerIds)
      val existingById = fetchMeasurementsByIds(remoteList.map { it.measurementId })
      val activeKeys = fetchActiveBlockingKeys()
      val candidates = ArrayList<MeasurementEntity>(remoteList.size)
      val heldOrDeferredIds = HashSet<String>()
      val skippedOrphanIds = HashSet<String>()
      val deferredDrafts = LinkedHashMap<String, DeferredChildDraft>()

      for (remote in remoteList) {
        val hasActiveOutbox = "${SyncEntityType.MEASUREMENT.name}:${remote.measurementId}" in activeKeys
        if (remote.customerId !in existingCustomerIds) {
          if (remote.customerId !in confirmedMissingCustomerIds) {
            heldOrDeferredIds.add(remote.measurementId)
            val blockers = buildList {
              add(
                DeferredBlockerDraft(
                  blockerType = DeferredBlockerType.PARENT_ENTITY,
                  blockerCollection = SyncCollection.CUSTOMERS.firestoreName,
                  blockerId = remote.customerId,
                  reason = DeferredBlockerReason.MISSING_PARENT,
                ),
              )
              if (hasActiveOutbox) {
                add(
                  DeferredBlockerDraft(
                    blockerType = DeferredBlockerType.OUTBOX_ENTITY,
                    blockerCollection = SyncCollection.MEASUREMENTS.firestoreName,
                    blockerId = remote.measurementId,
                    reason = DeferredBlockerReason.ACTIVE_OUTBOX,
                  ),
                )
              }
            }
            deferredDrafts[remote.measurementId] = DeferredChildDraft(
              childCollection = SyncCollection.MEASUREMENTS.firestoreName,
              childDocumentId = remote.measurementId,
              remoteUpdatedAt = serverUpdatedAtById[remote.measurementId] ?: remote.updatedAt,
              blockers = blockers,
            )
          } else {
            skippedOrphanIds.add(remote.measurementId)
            runCatching {
              Log.w(
                "SyncRemoteApplier",
                "Skipping orphan measurement ${remote.measurementId}: customer ${remote.customerId} confirmed missing on server",
              )
            }
          }
          continue
        }
        val local = existingById[remote.measurementId]
        val isNewerRemote = local == null || remote.version > local.version || remote.updatedAt > local.updatedAt
        if (hasActiveOutbox) {
          if (isNewerRemote) {
            heldOrDeferredIds.add(remote.measurementId)
            deferredDrafts[remote.measurementId] = DeferredChildDraft(
              childCollection = SyncCollection.MEASUREMENTS.firestoreName,
              childDocumentId = remote.measurementId,
              remoteUpdatedAt = serverUpdatedAtById[remote.measurementId] ?: remote.updatedAt,
              blockers = listOf(
                DeferredBlockerDraft(
                  blockerType = DeferredBlockerType.OUTBOX_ENTITY,
                  blockerCollection = SyncCollection.MEASUREMENTS.firestoreName,
                  blockerId = remote.measurementId,
                  reason = DeferredBlockerReason.ACTIVE_OUTBOX,
                ),
              ),
            )
          }
          continue
        }
        if (isNewerRemote) {
          candidates.add(remote)
        }
      }

      val appliedIds = HashSet<String>()
      if (candidates.isNotEmpty()) {
        val winningCurrentByCustomer = HashMap<String, MeasurementEntity>()
        for (candidate in candidates) {
          if (!candidate.isCurrent) continue
          val currentWinner = winningCurrentByCustomer[candidate.customerId]
          if (currentWinner == null || isNewerCurrentMeasurement(candidate, currentWinner)) {
            winningCurrentByCustomer[candidate.customerId] = candidate
          }
        }

        val toUpsert = candidates.map { candidate ->
          val winner = winningCurrentByCustomer[candidate.customerId]
          if (candidate.isCurrent && winner != null && winner.measurementId != candidate.measurementId) {
            candidate.copy(isCurrent = false)
          } else {
            candidate
          }
        }

        if (winningCurrentByCustomer.isNotEmpty()) {
          val maxUpdatedAt = winningCurrentByCustomer.values.maxOf { it.updatedAt }
          winningCurrentByCustomer.keys.toList().chunked(SQLITE_IN_CHUNK_SIZE).forEach { chunk ->
            measurementDao.clearCurrentFlagForCustomers(chunk, maxUpdatedAt)
          }
        }

        measurementDao.insertAll(toUpsert)
        applied = toUpsert.size
        toUpsert.forEach { appliedIds.add(it.measurementId) }
      }

      val canAdvancePastDeferred = if (persistDurableDeferrals && deviceId != null && !shopId.isNullOrBlank()) {
        reconcileDeferredDocumentsLocked(
          deviceId = deviceId,
          shopId = shopId,
          childCollection = SyncCollection.MEASUREMENTS.firestoreName,
          inspectedChildIds = remoteList.map { it.measurementId }.distinct(),
          deferredDrafts = deferredDrafts,
          nowMillis = now,
        )
        true
      } else {
        false
      }

      beforeCursorPersistTestHook?.invoke()
      val nextCursor = if (deviceId != null) {
        val resolvedCursor = if (onCursorDecision != null) {
          onCursorDecision(serverUpdatedAtById, heldOrDeferredIds)
        } else {
          DeltaSyncPlanner.computeSafeNextCursor(
            serverTsById = serverUpdatedAtById,
            heldOrDeferredIds = heldOrDeferredIds,
            isEmptyServerConfirmed = false,
            hasServerConfirmedDocs = confirmEmptyCursor,
            allowAdvancePastDurablyDeferred = canAdvancePastDeferred,
          )
        }
        if (resolvedCursor != null) {
          persistPullCursor(deviceId, SyncCollection.MEASUREMENTS, resolvedCursor)
        }
        resolvedCursor
      } else {
        null
      }
      bootstrapCheckpointBuilder?.invoke(nextCursor, heldOrDeferredIds)?.let { checkpoint ->
        syncBootstrapDao.upsert(checkpoint)
      }
      outcome = RemoteApplyBatchOutcome(
        appliedIds = appliedIds,
        deferredIds = heldOrDeferredIds,
        skippedOrphanIds = skippedOrphanIds,
      )
    }
    onBatchOutcome?.invoke(outcome)
    return applied
  }

  suspend fun applyRemoteOrders(
    remoteList: List<OrderEntity>,
    fetchMissingCustomers: (suspend (List<String>) -> MissingParentFetchResult<CustomerEntity>)? = null,
    deviceId: String? = null,
    serverUpdatedAtById: Map<String, Long> = emptyMap(),
    confirmEmptyCursor: Boolean = false,
    onCursorDecision: ((Map<String, Long>, Set<String>) -> Long?)? = null,
    shopId: String? = null,
    persistDurableDeferrals: Boolean = false,
    bootstrapCheckpointBuilder: ((Long?, Set<String>) -> SyncBootstrapProgressEntity?)? = null,
    onBatchOutcome: ((RemoteApplyBatchOutcome) -> Unit)? = null,
  ): Int {
    val result = applyRemoteOrdersInternal(
      remoteList = remoteList,
      fetchMissingCustomers = fetchMissingCustomers,
      deviceId = deviceId,
      serverUpdatedAtById = serverUpdatedAtById,
      confirmEmptyCursor = confirmEmptyCursor,
      onCursorDecision = onCursorDecision,
      shopId = shopId,
      persistDurableDeferrals = persistDurableDeferrals,
      bootstrapCheckpointBuilder = bootstrapCheckpointBuilder,
    )
    onBatchOutcome?.invoke(result.outcome)
    return result.appliedCount
  }

  private data class InternalOrderApplyResult(
    val appliedCount: Int,
    val skippedOrphanOrderIds: Set<String>,
    val outcome: RemoteApplyBatchOutcome,
  )

  private suspend fun applyRemoteOrdersInternal(
    remoteList: List<OrderEntity>,
    fetchMissingCustomers: (suspend (List<String>) -> MissingParentFetchResult<CustomerEntity>)? = null,
    deviceId: String? = null,
    serverUpdatedAtById: Map<String, Long> = emptyMap(),
    confirmEmptyCursor: Boolean = false,
    onCursorDecision: ((Map<String, Long>, Set<String>) -> Long?)? = null,
    shopId: String? = null,
    persistDurableDeferrals: Boolean = false,
    bootstrapCheckpointBuilder: ((Long?, Set<String>) -> SyncBootstrapProgressEntity?)? = null,
  ): InternalOrderApplyResult {
    if (remoteList.isEmpty()) {
      if (deviceId != null && (confirmEmptyCursor || onCursorDecision != null || bootstrapCheckpointBuilder != null)) {
        database.withTransaction {
          beforeCursorPersistTestHook?.invoke()
          val nextCursor = if (onCursorDecision != null) {
            onCursorDecision(serverUpdatedAtById, emptySet())
          } else if (confirmEmptyCursor) {
            0L
          } else {
            null
          }
          if (nextCursor != null) {
            persistPullCursor(deviceId, SyncCollection.ORDERS, nextCursor)
          }
          bootstrapCheckpointBuilder?.invoke(nextCursor, emptySet())?.let { checkpoint ->
            syncBootstrapDao.upsert(checkpoint)
          }
        }
      }
      return InternalOrderApplyResult(0, emptySet(), RemoteApplyBatchOutcome())
    }
    var confirmedMissingCustomerIds: Set<String> = emptySet()
    if (fetchMissingCustomers != null) {
      val neededCustomerIds = remoteList.map { it.customerId }.distinct()
      val existingCustomerIds = fetchExistingCustomerIds(neededCustomerIds)
      val missingCustomerIds = neededCustomerIds.filter { it !in existingCustomerIds }
      if (missingCustomerIds.isNotEmpty()) {
        val result = fetchMissingCustomers(missingCustomerIds)
        if (result.fetched.isNotEmpty()) {
          applyRemoteCustomers(result.fetched)
        }
        if (result.isAuthoritative) {
          confirmedMissingCustomerIds = result.confirmedMissingIds
        }
      }
    }

    var applied = 0
    val skippedOrphanOrderIds = HashSet<String>()
    var outcome = RemoteApplyBatchOutcome()
    database.withTransaction {
      val existingCustomerIds = fetchExistingCustomerIds(remoteList.map { it.customerId })
      val existingById = fetchOrdersByIds(remoteList.map { it.orderId })
      val activeKeys = fetchActiveBlockingKeys()
      val toUpsert = ArrayList<OrderEntity>(remoteList.size)
      val logsToInsert = ArrayList<OrderSyncLogEntity>()
      val heldOrDeferredIds = HashSet<String>()
      val deferredDrafts = LinkedHashMap<String, DeferredChildDraft>()
      val appliedIds = HashSet<String>()
      val now = System.currentTimeMillis()
      for (remote in remoteList) {
        val hasActiveOutbox = "${SyncEntityType.ORDER.name}:${remote.orderId}" in activeKeys
        if (remote.customerId !in existingCustomerIds) {
          if (remote.customerId in confirmedMissingCustomerIds) {
            skippedOrphanOrderIds.add(remote.orderId)
            runCatching {
              Log.w(
                "OrderSyncLog",
                "[SKIPPED_ORPHAN][REMOTE_SYNC] order=${remote.orderNumber ?: remote.orderId} missing customer=${remote.customerId} confirmed absent on server",
              )
            }
          } else {
            heldOrDeferredIds.add(remote.orderId)
            val blockers = buildList {
              add(
                DeferredBlockerDraft(
                  blockerType = DeferredBlockerType.PARENT_ENTITY,
                  blockerCollection = SyncCollection.CUSTOMERS.firestoreName,
                  blockerId = remote.customerId,
                  reason = DeferredBlockerReason.MISSING_PARENT,
                ),
              )
              if (hasActiveOutbox) {
                add(
                  DeferredBlockerDraft(
                    blockerType = DeferredBlockerType.OUTBOX_ENTITY,
                    blockerCollection = SyncCollection.ORDERS.firestoreName,
                    blockerId = remote.orderId,
                    reason = DeferredBlockerReason.ACTIVE_OUTBOX,
                  ),
                )
              }
            }
            deferredDrafts[remote.orderId] = DeferredChildDraft(
              childCollection = SyncCollection.ORDERS.firestoreName,
              childDocumentId = remote.orderId,
              remoteUpdatedAt = serverUpdatedAtById[remote.orderId] ?: remote.updatedAt,
              blockers = blockers,
            )
            logsToInsert.add(
              OrderSyncLogEntity(
                logId = UUID.randomUUID().toString(),
                orderId = remote.orderId,
                orderNumber = remote.orderNumber,
                operation = OrderSyncLogOperation.REMOTE_SYNC,
                status = OrderSyncLogStatus.SKIPPED,
                summary = "Deferred cloud v${remote.version}: customer ${remote.customerId} not synced locally yet",
                deviceId = remote.lastModifiedByDevice,
                orderVersion = remote.version,
                timestamp = now,
              ),
            )
            runCatching {
              Log.w("OrderSyncLog", "[SKIPPED][REMOTE_SYNC] order=${remote.orderNumber ?: remote.orderId} missing customer=${remote.customerId}")
            }
          }
          continue
        }
        val local = existingById[remote.orderId]
        val isNewerRemote = local == null || remote.version > local.version || remote.updatedAt > local.updatedAt
        if (hasActiveOutbox) {
          if (isNewerRemote) {
            heldOrDeferredIds.add(remote.orderId)
            deferredDrafts[remote.orderId] = DeferredChildDraft(
              childCollection = SyncCollection.ORDERS.firestoreName,
              childDocumentId = remote.orderId,
              remoteUpdatedAt = serverUpdatedAtById[remote.orderId] ?: remote.updatedAt,
              blockers = listOf(
                DeferredBlockerDraft(
                  blockerType = DeferredBlockerType.OUTBOX_ENTITY,
                  blockerCollection = SyncCollection.ORDERS.firestoreName,
                  blockerId = remote.orderId,
                  reason = DeferredBlockerReason.ACTIVE_OUTBOX,
                ),
              ),
            )
            logsToInsert.add(
              OrderSyncLogEntity(
                logId = UUID.randomUUID().toString(),
                orderId = remote.orderId,
                orderNumber = remote.orderNumber ?: local?.orderNumber,
                operation = OrderSyncLogOperation.REMOTE_SYNC,
                status = OrderSyncLogStatus.SKIPPED,
                summary = "Held cloud v${remote.version} (${remote.orderStatus.name}/${remote.paymentStatus.name}, deleted=${remote.isDeleted}) while local outbox change is active",
                deviceId = remote.lastModifiedByDevice,
                orderVersion = remote.version,
                timestamp = now,
              ),
            )
            runCatching {
              Log.w("OrderSyncLog", "[SKIPPED][REMOTE_SYNC] order=${remote.orderNumber ?: remote.orderId} held by active outbox")
            }
          }
          continue
        }
        if (isNewerRemote) {
          toUpsert.add(remote)
          appliedIds.add(remote.orderId)
          val summary = describeRemoteOrderChange(local, remote)
          logsToInsert.add(
            OrderSyncLogEntity(
              logId = UUID.randomUUID().toString(),
              orderId = remote.orderId,
              orderNumber = remote.orderNumber,
              operation = OrderSyncLogOperation.REMOTE_SYNC,
              status = OrderSyncLogStatus.REMOTE_APPLIED,
              summary = summary,
              deviceId = remote.lastModifiedByDevice,
              orderVersion = remote.version,
              timestamp = now,
            ),
          )
          runCatching {
            Log.i("OrderSyncLog", "[REMOTE_APPLIED] order=${remote.orderNumber ?: remote.orderId} v${remote.version}: $summary")
          }
        }
      }
      if (toUpsert.isNotEmpty()) {
        orderDao.insertAll(toUpsert)
        applied = toUpsert.size
      }
      if (logsToInsert.isNotEmpty()) {
        orderSyncLogDao.insertAll(logsToInsert)
        orderSyncLogDao.pruneExcessLogs()
      }
      val canAdvancePastDeferred = if (persistDurableDeferrals && deviceId != null && !shopId.isNullOrBlank()) {
        reconcileDeferredDocumentsLocked(
          deviceId = deviceId,
          shopId = shopId,
          childCollection = SyncCollection.ORDERS.firestoreName,
          inspectedChildIds = remoteList.map { it.orderId }.distinct(),
          deferredDrafts = deferredDrafts,
          nowMillis = now,
        )
        true
      } else {
        false
      }
      beforeCursorPersistTestHook?.invoke()
      val nextCursor = if (deviceId != null) {
        val resolvedCursor = if (onCursorDecision != null) {
          onCursorDecision(serverUpdatedAtById, heldOrDeferredIds)
        } else {
          DeltaSyncPlanner.computeSafeNextCursor(
            serverTsById = serverUpdatedAtById,
            heldOrDeferredIds = heldOrDeferredIds,
            isEmptyServerConfirmed = false,
            hasServerConfirmedDocs = confirmEmptyCursor,
            allowAdvancePastDurablyDeferred = canAdvancePastDeferred,
          )
        }
        if (resolvedCursor != null) {
          persistPullCursor(deviceId, SyncCollection.ORDERS, resolvedCursor)
        }
        resolvedCursor
      } else {
        null
      }
      bootstrapCheckpointBuilder?.invoke(nextCursor, heldOrDeferredIds)?.let { checkpoint ->
        syncBootstrapDao.upsert(checkpoint)
      }
      outcome = RemoteApplyBatchOutcome(
        appliedIds = appliedIds,
        deferredIds = heldOrDeferredIds,
        skippedOrphanIds = skippedOrphanOrderIds,
      )
    }
    return InternalOrderApplyResult(applied, skippedOrphanOrderIds, outcome)
  }

  private fun describeRemoteOrderChange(local: OrderEntity?, remote: OrderEntity): String {
    if (local == null) {
      return if (remote.isDeleted) {
        "Applied deleted cloud order (#${remote.orderNumber ?: "pending"})"
      } else {
        "Applied new cloud order (${remote.orderStatus.name}, ${remote.paymentStatus.name})"
      }
    }
    val changes = ArrayList<String>(4)
    if (remote.isDeleted && !local.isDeleted) {
      changes.add("deleted remotely")
    } else if (!remote.isDeleted && local.isDeleted) {
      changes.add("restored")
    }
    if (remote.paymentStatus != local.paymentStatus || remote.paidAmountPkr != local.paidAmountPkr) {
      changes.add("payment ${local.paymentStatus.name} -> ${remote.paymentStatus.name} (Rs. ${remote.paidAmountPkr}/${remote.totalAmountPkr})")
    }
    if (remote.orderStatus != local.orderStatus) {
      changes.add("status ${local.orderStatus.name} -> ${remote.orderStatus.name}")
    }
    if (remote.orderNumber != local.orderNumber && remote.orderNumber != null) {
      changes.add("order #${remote.orderNumber}")
    }
    val detail = if (changes.isEmpty()) "v${local.version} -> v${remote.version}" else changes.joinToString(", ")
    return "Applied cloud update: $detail"
  }

  suspend fun applyRemotePayments(
    remoteList: List<PaymentEntity>,
    fetchMissingOrders: (suspend (List<String>) -> MissingParentFetchResult<OrderEntity>)? = null,
    fetchMissingCustomers: (suspend (List<String>) -> MissingParentFetchResult<CustomerEntity>)? = null,
    deviceId: String? = null,
    serverUpdatedAtById: Map<String, Long> = emptyMap(),
    confirmEmptyCursor: Boolean = false,
    onCursorDecision: ((Map<String, Long>, Set<String>) -> Long?)? = null,
    shopId: String? = null,
    persistDurableDeferrals: Boolean = false,
    bootstrapCheckpointBuilder: ((Long?, Set<String>) -> SyncBootstrapProgressEntity?)? = null,
    onBatchOutcome: ((RemoteApplyBatchOutcome) -> Unit)? = null,
  ): Int {
    if (remoteList.isEmpty()) {
      if (deviceId != null && (confirmEmptyCursor || onCursorDecision != null || bootstrapCheckpointBuilder != null)) {
        database.withTransaction {
          beforeCursorPersistTestHook?.invoke()
          val nextCursor = if (onCursorDecision != null) {
            onCursorDecision(serverUpdatedAtById, emptySet())
          } else if (confirmEmptyCursor) {
            0L
          } else {
            null
          }
          if (nextCursor != null) {
            persistPullCursor(deviceId, SyncCollection.PAYMENTS, nextCursor)
          }
          bootstrapCheckpointBuilder?.invoke(nextCursor, emptySet())?.let { checkpoint ->
            syncBootstrapDao.upsert(checkpoint)
          }
        }
      }
      onBatchOutcome?.invoke(RemoteApplyBatchOutcome())
      return 0
    }
    val confirmedUnresolvableOrderIds = HashSet<String>()
    if (fetchMissingOrders != null) {
      val neededOrderIds = remoteList.map { it.orderId }.distinct()
      val existingOrderIds = fetchExistingOrderIds(neededOrderIds)
      val missingOrderIds = neededOrderIds.filter { it !in existingOrderIds }
      if (missingOrderIds.isNotEmpty()) {
        val fetchResult = fetchMissingOrders(missingOrderIds)
        if (fetchResult.isAuthoritative) {
          confirmedUnresolvableOrderIds.addAll(fetchResult.confirmedMissingIds)
        }
        if (fetchResult.fetched.isNotEmpty()) {
          // Do not pass deviceId for pull cursor so the orders pull cursor doesn't jump ahead of sequential bootstrap/delta pulls,
          // while still persisting durable deferrals for any fetched order blocked by missing customer or active outbox.
          val orderApplyResult = if (persistDurableDeferrals && deviceId != null && !shopId.isNullOrBlank()) {
            applyRemoteOrdersInternal(
              remoteList = fetchResult.fetched,
              fetchMissingCustomers = fetchMissingCustomers,
              deviceId = deviceId,
              onCursorDecision = { _, _ -> null },
              shopId = shopId,
              persistDurableDeferrals = true,
            )
          } else {
            applyRemoteOrdersInternal(
              remoteList = fetchResult.fetched,
              fetchMissingCustomers = fetchMissingCustomers,
            )
          }
          confirmedUnresolvableOrderIds.addAll(orderApplyResult.skippedOrphanOrderIds)
        }
      }
    }

    var applied = 0
    var outcome = RemoteApplyBatchOutcome()
    database.withTransaction {
      val now = System.currentTimeMillis()
      val existingOrderIds = fetchExistingOrderIds(remoteList.map { it.orderId })
      val existingPaymentIds = fetchExistingPaymentIds(remoteList.map { it.paymentId })
      val activeKeys = fetchActiveBlockingKeys()
      val toInsert = ArrayList<PaymentEntity>(remoteList.size)
      val deferredIds = HashSet<String>()
      val skippedOrphanIds = HashSet<String>()
      val deferredDrafts = LinkedHashMap<String, DeferredChildDraft>()
      val appliedIds = HashSet<String>()
      for (remote in remoteList) {
        val hasActiveOutbox = "${SyncEntityType.PAYMENT.name}:${remote.paymentId}" in activeKeys
        if (remote.orderId !in existingOrderIds) {
          if (remote.orderId !in confirmedUnresolvableOrderIds) {
            deferredIds.add(remote.paymentId)
            val blockers = buildList {
              add(
                DeferredBlockerDraft(
                  blockerType = DeferredBlockerType.PARENT_ENTITY,
                  blockerCollection = SyncCollection.ORDERS.firestoreName,
                  blockerId = remote.orderId,
                  reason = DeferredBlockerReason.MISSING_PARENT,
                ),
              )
              if (hasActiveOutbox) {
                add(
                  DeferredBlockerDraft(
                    blockerType = DeferredBlockerType.OUTBOX_ENTITY,
                    blockerCollection = SyncCollection.PAYMENTS.firestoreName,
                    blockerId = remote.paymentId,
                    reason = DeferredBlockerReason.ACTIVE_OUTBOX,
                  ),
                )
              }
            }
            deferredDrafts[remote.paymentId] = DeferredChildDraft(
              childCollection = SyncCollection.PAYMENTS.firestoreName,
              childDocumentId = remote.paymentId,
              remoteUpdatedAt = serverUpdatedAtById[remote.paymentId] ?: remote.createdAt,
              blockers = blockers,
            )
          } else {
            skippedOrphanIds.add(remote.paymentId)
            runCatching {
              Log.w(
                "SyncRemoteApplier",
                "Skipping orphan payment ${remote.paymentId}: parent order ${remote.orderId} unresolvable on server",
              )
            }
          }
          continue
        }
        if (remote.paymentId !in existingPaymentIds) {
          if (hasActiveOutbox) {
            deferredIds.add(remote.paymentId)
            deferredDrafts[remote.paymentId] = DeferredChildDraft(
              childCollection = SyncCollection.PAYMENTS.firestoreName,
              childDocumentId = remote.paymentId,
              remoteUpdatedAt = serverUpdatedAtById[remote.paymentId] ?: remote.createdAt,
              blockers = listOf(
                DeferredBlockerDraft(
                  blockerType = DeferredBlockerType.OUTBOX_ENTITY,
                  blockerCollection = SyncCollection.PAYMENTS.firestoreName,
                  blockerId = remote.paymentId,
                  reason = DeferredBlockerReason.ACTIVE_OUTBOX,
                ),
              ),
            )
            continue
          }
          toInsert.add(remote)
          appliedIds.add(remote.paymentId)
        }
      }
      if (toInsert.isNotEmpty()) {
        paymentDao.insertAll(toInsert)
        applied = toInsert.size
      }
      val canAdvancePastDeferred = if (persistDurableDeferrals && deviceId != null && !shopId.isNullOrBlank()) {
        reconcileDeferredDocumentsLocked(
          deviceId = deviceId,
          shopId = shopId,
          childCollection = SyncCollection.PAYMENTS.firestoreName,
          inspectedChildIds = remoteList.map { it.paymentId }.distinct(),
          deferredDrafts = deferredDrafts,
          nowMillis = now,
        )
        true
      } else {
        false
      }
      beforeCursorPersistTestHook?.invoke()
      val nextCursor = if (deviceId != null) {
        val resolvedCursor = if (onCursorDecision != null) {
          onCursorDecision(serverUpdatedAtById, deferredIds)
        } else {
          DeltaSyncPlanner.computeSafeNextCursor(
            serverTsById = serverUpdatedAtById,
            heldOrDeferredIds = deferredIds,
            isEmptyServerConfirmed = false,
            hasServerConfirmedDocs = confirmEmptyCursor,
            allowAdvancePastDurablyDeferred = canAdvancePastDeferred,
          )
        }
        if (resolvedCursor != null) {
          persistPullCursor(deviceId, SyncCollection.PAYMENTS, resolvedCursor)
        }
        resolvedCursor
      } else {
        null
      }
      bootstrapCheckpointBuilder?.invoke(nextCursor, deferredIds)?.let { checkpoint ->
        syncBootstrapDao.upsert(checkpoint)
      }
      outcome = RemoteApplyBatchOutcome(
        appliedIds = appliedIds,
        deferredIds = deferredIds,
        skippedOrphanIds = skippedOrphanIds,
      )
    }
    onBatchOutcome?.invoke(outcome)
    return applied
  }

  suspend fun applyRemoteReservations(
    remoteList: List<OrderNumberReservationEntity>,
    deviceId: String? = null,
    serverUpdatedAtById: Map<String, Long> = emptyMap(),
    confirmEmptyCursor: Boolean = false,
    onCursorDecision: ((Map<String, Long>, Set<String>) -> Long?)? = null,
    bootstrapCheckpointBuilder: ((Long?, Set<String>) -> SyncBootstrapProgressEntity?)? = null,
  ): Int {
    if (remoteList.isEmpty() && serverUpdatedAtById.isEmpty()) {
      if (deviceId != null && (confirmEmptyCursor || onCursorDecision != null || bootstrapCheckpointBuilder != null)) {
        database.withTransaction {
          beforeCursorPersistTestHook?.invoke()
          val nextCursor = if (onCursorDecision != null) {
            onCursorDecision(serverUpdatedAtById, emptySet())
          } else if (confirmEmptyCursor) {
            0L
          } else {
            null
          }
          if (nextCursor != null) {
            persistPullCursor(deviceId, SyncCollection.RESERVATIONS, nextCursor)
          }
          bootstrapCheckpointBuilder?.invoke(nextCursor, emptySet())?.let { checkpoint ->
            syncBootstrapDao.upsert(checkpoint)
          }
        }
      }
      return 0
    }
    var applied = 0
    database.withTransaction {
      for (remote in remoteList) {
        if (deviceSyncDao.getReservationById(remote.reservationId) == null) {
          deviceSyncDao.upsertReservation(remote)
          applied += 1
        }
      }
      beforeCursorPersistTestHook?.invoke()
      val nextCursor = if (deviceId != null) {
        val resolvedCursor = if (onCursorDecision != null) {
          onCursorDecision(serverUpdatedAtById, emptySet())
        } else {
          DeltaSyncPlanner.computeSafeNextCursor(
            serverTsById = serverUpdatedAtById,
            heldOrDeferredIds = emptySet(),
            isEmptyServerConfirmed = confirmEmptyCursor,
            hasServerConfirmedDocs = confirmEmptyCursor,
          )
        }
        if (resolvedCursor != null) {
          persistPullCursor(deviceId, SyncCollection.RESERVATIONS, resolvedCursor)
        }
        resolvedCursor
      } else {
        null
      }
      bootstrapCheckpointBuilder?.invoke(nextCursor, emptySet())?.let { checkpoint ->
        syncBootstrapDao.upsert(checkpoint)
      }
    }
    return applied
  }

  private suspend fun fetchActiveBlockingKeys(): Set<String> {
    val active = outboxDao.getActiveEntityKeys()
    val conflicts = deviceSyncDao.getUnresolvedConflictEntityKeys()
    if (conflicts.isEmpty()) return active.toHashSet()
    return HashSet<String>(active.size + conflicts.size).apply {
      addAll(active)
      addAll(conflicts)
    }
  }

  private suspend fun reconcileDeferredDocumentsLocked(
    deviceId: String,
    shopId: String,
    childCollection: String,
    inspectedChildIds: List<String>,
    deferredDrafts: Map<String, DeferredChildDraft>,
    nowMillis: Long,
  ) {
    if (inspectedChildIds.isEmpty()) return

    val existingByKey = HashMap<String, SyncDeferredDocumentEntity>()
    inspectedChildIds.chunked(SQLITE_IN_CHUNK_SIZE).forEach { chunk ->
      syncDeferredDao.getByChildIds(deviceId, shopId, childCollection, chunk).forEach { row ->
        val key = "${row.childDocumentId}|${row.blockerType}|${row.blockerCollection}|${row.blockerId}"
        existingByKey[key] = row
      }
    }

    // Clear all existing blocker rows for inspected children (both resolved ones and any replaced blocker sets),
    // then re-insert active deferred rows preserving firstSeenAt and backoff attempt state.
    inspectedChildIds.chunked(SQLITE_IN_CHUNK_SIZE).forEach { chunk ->
      syncDeferredDao.deleteForChildren(deviceId, shopId, childCollection, chunk)
    }

    if (deferredDrafts.isEmpty()) return

    val rowsToUpsert = ArrayList<SyncDeferredDocumentEntity>(deferredDrafts.size * 2)
    for (draft in deferredDrafts.values) {
      for (blocker in draft.blockers) {
        val key = "${draft.childDocumentId}|${blocker.blockerType}|${blocker.blockerCollection}|${blocker.blockerId}"
        val prev = existingByKey[key]
        rowsToUpsert.add(
          SyncDeferredDocumentEntity(
            deviceId = deviceId,
            shopId = shopId,
            childCollection = childCollection,
            childDocumentId = draft.childDocumentId,
            blockerType = blocker.blockerType,
            blockerCollection = blocker.blockerCollection,
            blockerId = blocker.blockerId,
            reason = blocker.reason,
            remoteUpdatedAt = draft.remoteUpdatedAt ?: prev?.remoteUpdatedAt,
            firstSeenAt = prev?.firstSeenAt ?: nowMillis,
            lastAttemptAt = prev?.lastAttemptAt,
            nextAttemptAt = prev?.nextAttemptAt ?: nowMillis,
            attemptCount = prev?.attemptCount ?: 0,
            lastError = prev?.lastError,
          ),
        )
      }
    }
    if (rowsToUpsert.isNotEmpty()) {
      rowsToUpsert.chunked(SQLITE_IN_CHUNK_SIZE).forEach { chunk ->
        syncDeferredDao.upsertAll(chunk)
      }
    }
  }

  private suspend fun fetchCustomersByIds(ids: List<String>): Map<String, CustomerEntity> {
    val distinct = ids.distinct()
    if (distinct.isEmpty()) return emptyMap()
    val result = HashMap<String, CustomerEntity>(distinct.size)
    distinct.chunked(SQLITE_IN_CHUNK_SIZE).forEach { chunk ->
      customerDao.getByIds(chunk).forEach { entity ->
        result[entity.customerId] = entity
      }
    }
    return result
  }

  private suspend fun fetchExistingCustomerIds(ids: List<String>): Set<String> {
    val distinct = ids.distinct()
    if (distinct.isEmpty()) return emptySet()
    val result = HashSet<String>(distinct.size)
    distinct.chunked(SQLITE_IN_CHUNK_SIZE).forEach { chunk ->
      result.addAll(customerDao.getExistingIds(chunk))
    }
    return result
  }

  private suspend fun fetchMeasurementsByIds(ids: List<String>): Map<String, MeasurementEntity> {
    val distinct = ids.distinct()
    if (distinct.isEmpty()) return emptyMap()
    val result = HashMap<String, MeasurementEntity>(distinct.size)
    distinct.chunked(SQLITE_IN_CHUNK_SIZE).forEach { chunk ->
      measurementDao.getByIds(chunk).forEach { entity ->
        result[entity.measurementId] = entity
      }
    }
    return result
  }

  private suspend fun fetchOrdersByIds(ids: List<String>): Map<String, OrderEntity> {
    val distinct = ids.distinct()
    if (distinct.isEmpty()) return emptyMap()
    val result = HashMap<String, OrderEntity>(distinct.size)
    distinct.chunked(SQLITE_IN_CHUNK_SIZE).forEach { chunk ->
      orderDao.getByIds(chunk).forEach { entity ->
        result[entity.orderId] = entity
      }
    }
    return result
  }

  private suspend fun fetchExistingOrderIds(ids: List<String>): Set<String> {
    val distinct = ids.distinct()
    if (distinct.isEmpty()) return emptySet()
    val result = HashSet<String>(distinct.size)
    distinct.chunked(SQLITE_IN_CHUNK_SIZE).forEach { chunk ->
      result.addAll(orderDao.getExistingIds(chunk))
    }
    return result
  }

  private suspend fun fetchExistingPaymentIds(ids: List<String>): Set<String> {
    val distinct = ids.distinct()
    if (distinct.isEmpty()) return emptySet()
    val result = HashSet<String>(distinct.size)
    distinct.chunked(SQLITE_IN_CHUNK_SIZE).forEach { chunk ->
      result.addAll(paymentDao.getExistingIds(chunk))
    }
    return result
  }

  private suspend fun persistPullCursor(
    deviceId: String,
    collection: SyncCollection,
    cursorMillis: Long,
  ) {
    deviceSyncDao.insertSyncMetadataIfAbsent(SyncMetadataEntity(deviceId = deviceId))
    when (collection) {
      SyncCollection.CUSTOMERS -> deviceSyncDao.updateLastPulledCustomers(deviceId, cursorMillis)
      SyncCollection.MEASUREMENTS -> deviceSyncDao.updateLastPulledMeasurements(deviceId, cursorMillis)
      SyncCollection.ORDERS -> deviceSyncDao.updateLastPulledOrders(deviceId, cursorMillis)
      SyncCollection.PAYMENTS -> deviceSyncDao.updateLastPulledPayments(deviceId, cursorMillis)
      SyncCollection.RESERVATIONS -> deviceSyncDao.updateLastPulledReservations(deviceId, cursorMillis)
    }
  }

  private fun isNewerCurrentMeasurement(
    candidate: MeasurementEntity,
    currentWinner: MeasurementEntity,
  ): Boolean {
    if (candidate.updatedAt != currentWinner.updatedAt) {
      return candidate.updatedAt > currentWinner.updatedAt
    }
    if (candidate.createdAt != currentWinner.createdAt) {
      return candidate.createdAt > currentWinner.createdAt
    }
    if (candidate.version != currentWinner.version) {
      return candidate.version > currentWinner.version
    }
    return candidate.measurementId > currentWinner.measurementId
  }

  private companion object {
    const val SQLITE_IN_CHUNK_SIZE = 400
  }
}
