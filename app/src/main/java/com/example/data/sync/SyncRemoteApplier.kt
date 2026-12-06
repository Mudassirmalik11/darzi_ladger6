package com.example.data.sync

import android.util.Log
import androidx.room.withTransaction
import com.example.core.model.SyncEntityType
import com.example.data.local.database.DarziDatabase
import com.example.data.local.entities.CustomerEntity
import com.example.data.local.entities.MeasurementEntity
import com.example.data.local.entities.OrderEntity
import com.example.data.local.entities.OrderNumberReservationEntity
import com.example.data.local.entities.OrderSyncLogEntity
import com.example.data.local.entities.OrderSyncLogOperation
import com.example.data.local.entities.OrderSyncLogStatus
import com.example.data.local.entities.PaymentEntity
import com.example.data.local.entities.SyncMetadataEntity
import java.util.UUID

internal data class MissingParentFetchResult<T>(
  val fetched: List<T> = emptyList(),
  val confirmedMissingIds: Set<String> = emptySet(),
  val isAuthoritative: Boolean = false,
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

  // Optional test-only hook invoked inside the Room transaction before cursor commit
  internal var beforeCursorPersistTestHook: (() -> Unit)? = null

  suspend fun applyRemoteCustomers(
    remoteList: List<CustomerEntity>,
    deviceId: String? = null,
    serverUpdatedAtById: Map<String, Long> = emptyMap(),
    confirmEmptyCursor: Boolean = false,
    onCursorDecision: ((Map<String, Long>, Set<String>) -> Long?)? = null,
  ): Int {
    if (remoteList.isEmpty()) {
      if (deviceId != null && (confirmEmptyCursor || onCursorDecision != null)) {
        database.withTransaction {
          beforeCursorPersistTestHook?.invoke()
          val nextCursor = if (onCursorDecision != null) {
            onCursorDecision(serverUpdatedAtById, emptySet())
          } else {
            0L
          }
          if (nextCursor != null) {
            persistPullCursor(deviceId, SyncCollection.CUSTOMERS, nextCursor)
          }
        }
      }
      return 0
    }
    var applied = 0
    database.withTransaction {
      val existingById = fetchCustomersByIds(remoteList.map { it.customerId })
      val activeKeys = outboxDao.getActiveEntityKeys().toHashSet()
      val toUpsert = ArrayList<CustomerEntity>(remoteList.size)
      val heldIds = HashSet<String>()
      for (remote in remoteList) {
        val local = existingById[remote.customerId]
        val isNewerRemote = local == null || remote.version > local.version || remote.updatedAt > local.updatedAt
        if ("${SyncEntityType.CUSTOMER.name}:${remote.customerId}" in activeKeys) {
          if (isNewerRemote) heldIds.add(remote.customerId)
          continue
        }
        if (isNewerRemote) {
          toUpsert.add(remote)
        }
      }
      if (toUpsert.isNotEmpty()) {
        customerDao.insertAll(toUpsert)
        applied = toUpsert.size
      }
      beforeCursorPersistTestHook?.invoke()
      if (deviceId != null) {
        val nextCursor = if (onCursorDecision != null) {
          onCursorDecision(serverUpdatedAtById, heldIds)
        } else {
          DeltaSyncPlanner.computeSafeNextCursor(
            serverTsById = serverUpdatedAtById,
            heldOrDeferredIds = heldIds,
            isEmptyServerConfirmed = false,
            hasServerConfirmedDocs = confirmEmptyCursor,
          )
        }
        if (nextCursor != null) {
          persistPullCursor(deviceId, SyncCollection.CUSTOMERS, nextCursor)
        }
      }
    }
    return applied
  }

  suspend fun applyRemoteMeasurements(
    remoteList: List<MeasurementEntity>,
    fetchMissingCustomers: (suspend (List<String>) -> MissingParentFetchResult<CustomerEntity>)? = null,
    deviceId: String? = null,
    serverUpdatedAtById: Map<String, Long> = emptyMap(),
    confirmEmptyCursor: Boolean = false,
    onCursorDecision: ((Map<String, Long>, Set<String>) -> Long?)? = null,
  ): Int {
    if (remoteList.isEmpty()) {
      if (deviceId != null && (confirmEmptyCursor || onCursorDecision != null)) {
        database.withTransaction {
          beforeCursorPersistTestHook?.invoke()
          val nextCursor = if (onCursorDecision != null) {
            onCursorDecision(serverUpdatedAtById, emptySet())
          } else {
            0L
          }
          if (nextCursor != null) {
            persistPullCursor(deviceId, SyncCollection.MEASUREMENTS, nextCursor)
          }
        }
      }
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
    database.withTransaction {
      val neededCustomerIds = remoteList.map { it.customerId }.distinct()
      val existingCustomerIds = fetchExistingCustomerIds(neededCustomerIds)
      val existingById = fetchMeasurementsByIds(remoteList.map { it.measurementId })
      val activeKeys = outboxDao.getActiveEntityKeys().toHashSet()
      val candidates = ArrayList<MeasurementEntity>(remoteList.size)
      val heldOrDeferredIds = HashSet<String>()

      for (remote in remoteList) {
        if (remote.customerId !in existingCustomerIds) {
          if (remote.customerId !in confirmedMissingCustomerIds) {
            heldOrDeferredIds.add(remote.measurementId)
          } else {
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
        if ("${SyncEntityType.MEASUREMENT.name}:${remote.measurementId}" in activeKeys) {
          if (isNewerRemote) heldOrDeferredIds.add(remote.measurementId)
          continue
        }
        if (isNewerRemote) {
          candidates.add(remote)
        }
      }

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
      }

      beforeCursorPersistTestHook?.invoke()
      if (deviceId != null) {
        val nextCursor = if (onCursorDecision != null) {
          onCursorDecision(serverUpdatedAtById, heldOrDeferredIds)
        } else {
          DeltaSyncPlanner.computeSafeNextCursor(
            serverTsById = serverUpdatedAtById,
            heldOrDeferredIds = heldOrDeferredIds,
            isEmptyServerConfirmed = false,
            hasServerConfirmedDocs = confirmEmptyCursor,
          )
        }
        if (nextCursor != null) {
          persistPullCursor(deviceId, SyncCollection.MEASUREMENTS, nextCursor)
        }
      }
    }
    return applied
  }

  suspend fun applyRemoteOrders(
    remoteList: List<OrderEntity>,
    fetchMissingCustomers: (suspend (List<String>) -> MissingParentFetchResult<CustomerEntity>)? = null,
    deviceId: String? = null,
    serverUpdatedAtById: Map<String, Long> = emptyMap(),
    confirmEmptyCursor: Boolean = false,
    onCursorDecision: ((Map<String, Long>, Set<String>) -> Long?)? = null,
  ): Int = applyRemoteOrdersInternal(
    remoteList = remoteList,
    fetchMissingCustomers = fetchMissingCustomers,
    deviceId = deviceId,
    serverUpdatedAtById = serverUpdatedAtById,
    confirmEmptyCursor = confirmEmptyCursor,
    onCursorDecision = onCursorDecision,
  ).first

  private suspend fun applyRemoteOrdersInternal(
    remoteList: List<OrderEntity>,
    fetchMissingCustomers: (suspend (List<String>) -> MissingParentFetchResult<CustomerEntity>)? = null,
    deviceId: String? = null,
    serverUpdatedAtById: Map<String, Long> = emptyMap(),
    confirmEmptyCursor: Boolean = false,
    onCursorDecision: ((Map<String, Long>, Set<String>) -> Long?)? = null,
  ): Pair<Int, Set<String>> {
    if (remoteList.isEmpty()) {
      if (deviceId != null && (confirmEmptyCursor || onCursorDecision != null)) {
        database.withTransaction {
          beforeCursorPersistTestHook?.invoke()
          val nextCursor = if (onCursorDecision != null) {
            onCursorDecision(serverUpdatedAtById, emptySet())
          } else {
            0L
          }
          if (nextCursor != null) {
            persistPullCursor(deviceId, SyncCollection.ORDERS, nextCursor)
          }
        }
      }
      return 0 to emptySet()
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
    database.withTransaction {
      val existingCustomerIds = fetchExistingCustomerIds(remoteList.map { it.customerId })
      val existingById = fetchOrdersByIds(remoteList.map { it.orderId })
      val activeKeys = outboxDao.getActiveEntityKeys().toHashSet()
      val toUpsert = ArrayList<OrderEntity>(remoteList.size)
      val logsToInsert = ArrayList<OrderSyncLogEntity>()
      val heldOrDeferredIds = HashSet<String>()
      val now = System.currentTimeMillis()
      for (remote in remoteList) {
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
        if ("${SyncEntityType.ORDER.name}:${remote.orderId}" in activeKeys) {
          if (isNewerRemote) {
            heldOrDeferredIds.add(remote.orderId)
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
      beforeCursorPersistTestHook?.invoke()
      if (deviceId != null) {
        val nextCursor = if (onCursorDecision != null) {
          onCursorDecision(serverUpdatedAtById, heldOrDeferredIds)
        } else {
          DeltaSyncPlanner.computeSafeNextCursor(
            serverTsById = serverUpdatedAtById,
            heldOrDeferredIds = heldOrDeferredIds,
            isEmptyServerConfirmed = false,
            hasServerConfirmedDocs = confirmEmptyCursor,
          )
        }
        if (nextCursor != null) {
          persistPullCursor(deviceId, SyncCollection.ORDERS, nextCursor)
        }
      }
    }
    return applied to skippedOrphanOrderIds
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
  ): Int {
    if (remoteList.isEmpty()) {
      if (deviceId != null && (confirmEmptyCursor || onCursorDecision != null)) {
        database.withTransaction {
          beforeCursorPersistTestHook?.invoke()
          val nextCursor = if (onCursorDecision != null) {
            onCursorDecision(serverUpdatedAtById, emptySet())
          } else {
            0L
          }
          if (nextCursor != null) {
            persistPullCursor(deviceId, SyncCollection.PAYMENTS, nextCursor)
          }
        }
      }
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
          val (_, orphanOrderIds) = applyRemoteOrdersInternal(fetchResult.fetched, fetchMissingCustomers)
          confirmedUnresolvableOrderIds.addAll(orphanOrderIds)
        }
      }
    }

    var applied = 0
    database.withTransaction {
      val existingOrderIds = fetchExistingOrderIds(remoteList.map { it.orderId })
      val existingPaymentIds = fetchExistingPaymentIds(remoteList.map { it.paymentId })
      val toInsert = ArrayList<PaymentEntity>(remoteList.size)
      val deferredIds = HashSet<String>()
      for (remote in remoteList) {
        if (remote.orderId !in existingOrderIds) {
          if (remote.orderId !in confirmedUnresolvableOrderIds) {
            deferredIds.add(remote.paymentId)
          } else {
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
          toInsert.add(remote)
        }
      }
      if (toInsert.isNotEmpty()) {
        paymentDao.insertAll(toInsert)
        applied = toInsert.size
      }
      beforeCursorPersistTestHook?.invoke()
      if (deviceId != null) {
        val nextCursor = if (onCursorDecision != null) {
          onCursorDecision(serverUpdatedAtById, deferredIds)
        } else {
          DeltaSyncPlanner.computeSafeNextCursor(
            serverTsById = serverUpdatedAtById,
            heldOrDeferredIds = deferredIds,
            isEmptyServerConfirmed = false,
            hasServerConfirmedDocs = confirmEmptyCursor,
          )
        }
        if (nextCursor != null) {
          persistPullCursor(deviceId, SyncCollection.PAYMENTS, nextCursor)
        }
      }
    }
    return applied
  }

  suspend fun applyRemoteReservations(
    remoteList: List<OrderNumberReservationEntity>,
    deviceId: String? = null,
    serverUpdatedAtById: Map<String, Long> = emptyMap(),
    confirmEmptyCursor: Boolean = false,
    onCursorDecision: ((Map<String, Long>, Set<String>) -> Long?)? = null,
  ): Int {
    if (remoteList.isEmpty() && serverUpdatedAtById.isEmpty()) {
      if (deviceId != null && (confirmEmptyCursor || onCursorDecision != null)) {
        database.withTransaction {
          beforeCursorPersistTestHook?.invoke()
          val nextCursor = if (onCursorDecision != null) {
            onCursorDecision(serverUpdatedAtById, emptySet())
          } else {
            0L
          }
          if (nextCursor != null) {
            persistPullCursor(deviceId, SyncCollection.RESERVATIONS, nextCursor)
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
      if (deviceId != null) {
        val nextCursor = if (onCursorDecision != null) {
          onCursorDecision(serverUpdatedAtById, emptySet())
        } else {
          DeltaSyncPlanner.computeSafeNextCursor(
            serverTsById = serverUpdatedAtById,
            heldOrDeferredIds = emptySet(),
            isEmptyServerConfirmed = confirmEmptyCursor,
            hasServerConfirmedDocs = confirmEmptyCursor,
          )
        }
        if (nextCursor != null) {
          persistPullCursor(deviceId, SyncCollection.RESERVATIONS, nextCursor)
        }
      }
    }
    return applied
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
