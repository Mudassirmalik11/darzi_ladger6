package com.example.data.local.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import androidx.room.Upsert
import com.example.data.local.entities.DeviceConfigEntity
import com.example.data.local.entities.OrderNumberReservationEntity
import com.example.data.local.entities.PrinterConfigEntity
import com.example.data.local.entities.SyncConflictEntity
import com.example.data.local.entities.SyncMetadataEntity
import kotlinx.coroutines.flow.Flow

data class ShopPullCursors(
  val lastPulledCustomers: Long?,
  val lastPulledMeasurements: Long?,
  val lastPulledOrders: Long?,
  val lastPulledPayments: Long?,
  val lastPulledReservations: Long?,
)

@Dao
interface DeviceSyncDao {
  // Device Config
  @Query("SELECT * FROM device_config ORDER BY updatedAt DESC LIMIT 1")
  fun observeDeviceConfig(): Flow<DeviceConfigEntity?>

  @Query("SELECT * FROM device_config ORDER BY updatedAt DESC LIMIT 1")
  suspend fun getDeviceConfig(): DeviceConfigEntity?

  @Query("SELECT * FROM device_config WHERE userUid = :userUid ORDER BY updatedAt DESC LIMIT 1")
  suspend fun getDeviceConfigForUser(userUid: String): DeviceConfigEntity?

  @Query("SELECT * FROM device_config WHERE userUid = '' ORDER BY updatedAt DESC LIMIT 1")
  suspend fun getUnclaimedDeviceConfig(): DeviceConfigEntity?

  @Query("SELECT shopId FROM device_config WHERE shopId != '' AND shopId != 'default_shop' ORDER BY updatedAt DESC LIMIT 1")
  suspend fun getLatestRealShopId(): String?

  @Query("DELETE FROM device_config WHERE shopId != :shopId AND shopId != '' AND shopId != 'default_shop'")
  suspend fun deleteDeviceConfigsForOtherShops(shopId: String)

  @Query("DELETE FROM payments")
  suspend fun clearPayments()

  @Query("DELETE FROM orders")
  suspend fun clearOrders()

  @Query("DELETE FROM measurements")
  suspend fun clearMeasurements()

  @Query("DELETE FROM customers")
  suspend fun clearCustomers()

  @Query("DELETE FROM sync_outbox")
  suspend fun clearOutbox()

  @Query("DELETE FROM sync_conflicts")
  suspend fun clearConflicts()

  @Query("DELETE FROM order_sync_logs")
  suspend fun clearOrderSyncLogs()

  @Query("DELETE FROM order_number_reservations")
  suspend fun clearReservations()

  @Query("DELETE FROM shops")
  suspend fun clearShops()

  @Query("DELETE FROM sync_bootstrap_progress")
  suspend fun clearBootstrapProgress()

  @Query("DELETE FROM sync_deferred_documents")
  suspend fun clearDeferredDocuments()

  @Upsert
  suspend fun upsertDeviceConfig(config: DeviceConfigEntity)

  // Sync Metadata
  @Query("SELECT * FROM sync_metadata WHERE deviceId = :deviceId LIMIT 1")
  fun observeSyncMetadata(deviceId: String): Flow<SyncMetadataEntity?>

  @Query("SELECT * FROM sync_metadata WHERE deviceId = :deviceId LIMIT 1")
  suspend fun getSyncMetadata(deviceId: String): SyncMetadataEntity?

  @Query(
    """
    SELECT
      MAX(sm.lastPulledCustomers) AS lastPulledCustomers,
      MAX(sm.lastPulledMeasurements) AS lastPulledMeasurements,
      MAX(sm.lastPulledOrders) AS lastPulledOrders,
      MAX(sm.lastPulledPayments) AS lastPulledPayments,
      MAX(sm.lastPulledReservations) AS lastPulledReservations
    FROM sync_metadata sm
    INNER JOIN device_config dc ON sm.deviceId = dc.deviceId
    WHERE dc.shopId = :shopId
    """
  )
  suspend fun getShopPullCursors(shopId: String): ShopPullCursors?

  @Upsert
  suspend fun upsertSyncMetadata(metadata: SyncMetadataEntity)

  @Insert(onConflict = OnConflictStrategy.IGNORE)
  suspend fun insertSyncMetadataIfAbsent(metadata: SyncMetadataEntity): Long

  @Query(
    """
    UPDATE sync_metadata
    SET lastPulledCustomers = MAX(COALESCE(lastPulledCustomers, -1), :cursorMillis)
    WHERE deviceId = :deviceId
    """
  )
  suspend fun updateLastPulledCustomers(deviceId: String, cursorMillis: Long)

  @Query(
    """
    UPDATE sync_metadata
    SET lastPulledMeasurements = MAX(COALESCE(lastPulledMeasurements, -1), :cursorMillis)
    WHERE deviceId = :deviceId
    """
  )
  suspend fun updateLastPulledMeasurements(deviceId: String, cursorMillis: Long)

  @Query(
    """
    UPDATE sync_metadata
    SET lastPulledOrders = MAX(COALESCE(lastPulledOrders, -1), :cursorMillis)
    WHERE deviceId = :deviceId
    """
  )
  suspend fun updateLastPulledOrders(deviceId: String, cursorMillis: Long)

  @Query(
    """
    UPDATE sync_metadata
    SET lastPulledPayments = MAX(COALESCE(lastPulledPayments, -1), :cursorMillis)
    WHERE deviceId = :deviceId
    """
  )
  suspend fun updateLastPulledPayments(deviceId: String, cursorMillis: Long)

  @Query(
    """
    UPDATE sync_metadata
    SET lastPulledReservations = MAX(COALESCE(lastPulledReservations, -1), :cursorMillis)
    WHERE deviceId = :deviceId
    """
  )
  suspend fun updateLastPulledReservations(deviceId: String, cursorMillis: Long)

  @Query(
    """
    UPDATE sync_metadata
    SET totalReadsCount = totalReadsCount + :readsDelta
    WHERE deviceId = :deviceId
    """
  )
  suspend fun incrementTotalReadsCount(deviceId: String, readsDelta: Long)

  @Query(
    """
    UPDATE sync_metadata
    SET lastSyncReadsCount = :lastSyncReads,
        totalReadsCount = totalReadsCount + :readsDelta
    WHERE deviceId = :deviceId
    """
  )
  suspend fun recordManualSyncReads(deviceId: String, lastSyncReads: Int, readsDelta: Long)

  @Query(
    """
    UPDATE sync_metadata
    SET lastSyncReadsCount = :lastSyncReads,
        totalReadsCount = totalReadsCount + :readsDelta,
        lastSyncCustomersReads = :customersReads,
        lastSyncMeasurementsReads = :measurementsReads,
        lastSyncOrdersReads = :ordersReads,
        lastSyncPaymentsReads = :paymentsReads,
        lastSyncReservationsReads = :reservationsReads,
        lastSyncOutsideReads = :outsideReads,
        lastSyncStartedAt = :startedAt,
        lastSyncCompletedAt = :completedAt,
        lastSyncSucceeded = :succeeded,
        lastSyncMode = :syncMode,
        lastSyncListenersBefore = :listenersBefore,
        lastSyncListenersAfter = :listenersAfter,
        lastSyncDiagnosticsJson = :diagnosticsJson
    WHERE deviceId = :deviceId
    """
  )
  suspend fun recordManualSyncDiagnostics(
    deviceId: String,
    lastSyncReads: Int,
    readsDelta: Long,
    customersReads: Int?,
    measurementsReads: Int?,
    ordersReads: Int?,
    paymentsReads: Int?,
    reservationsReads: Int?,
    outsideReads: Int?,
    startedAt: Long,
    completedAt: Long,
    succeeded: Boolean,
    syncMode: String,
    listenersBefore: Int?,
    listenersAfter: Int?,
    diagnosticsJson: String?,
  )

  @Query(
    """
    UPDATE sync_metadata
    SET lastSyncListenersAfter = :listenersAfter,
        lastSyncDiagnosticsJson = COALESCE(:diagnosticsJson, lastSyncDiagnosticsJson)
    WHERE deviceId = :deviceId
    """
  )
  suspend fun updateLastSyncListenersAfter(
    deviceId: String,
    listenersAfter: Int,
    diagnosticsJson: String?,
  )

  @Query(
    """
    UPDATE sync_metadata
    SET syncStatus = :state,
        lastSyncAttemptAt = :attemptAt,
        lastSuccessfulSyncAt = COALESCE(:successAt, lastSuccessfulSyncAt),
        lastError = :error
    WHERE deviceId = :deviceId
    """
  )
  suspend fun updateSyncStateMetadata(
    deviceId: String,
    state: com.example.core.model.SyncState,
    attemptAt: Long,
    successAt: Long?,
    error: String?,
  )

  @Query(
    """
    UPDATE sync_metadata
    SET syncStatus = 'IDLE',
        lastSuccessfulSyncAt = NULL,
        lastSyncAttemptAt = NULL,
        lastError = NULL,
        lastPulledCustomers = NULL,
        lastPulledMeasurements = NULL,
        lastPulledOrders = NULL,
        lastPulledPayments = NULL,
        lastPulledReservations = NULL,
        lastSyncReadsCount = 0,
        lastSyncCustomersReads = NULL,
        lastSyncMeasurementsReads = NULL,
        lastSyncOrdersReads = NULL,
        lastSyncPaymentsReads = NULL,
        lastSyncReservationsReads = NULL,
        lastSyncOutsideReads = NULL,
        lastSyncStartedAt = NULL,
        lastSyncCompletedAt = NULL,
        lastSyncSucceeded = NULL,
        lastSyncMode = NULL,
        lastSyncListenersBefore = NULL,
        lastSyncListenersAfter = NULL,
        lastSyncDiagnosticsJson = NULL
    """
  )
  suspend fun clearAllPullCursors()

  // Order Number Reservations
  @Query(
    """
    SELECT * FROM order_number_reservations
    WHERE deviceId = :deviceId AND isExhausted = 0 AND nextAvailableNumber <= endNumber
    ORDER BY startNumber ASC
    LIMIT 1
    """
  )
  suspend fun getActiveReservation(deviceId: String): OrderNumberReservationEntity?

  @Query("SELECT * FROM order_number_reservations WHERE deviceId = :deviceId ORDER BY startNumber ASC")
  fun observeReservations(deviceId: String): Flow<List<OrderNumberReservationEntity>>

  @Upsert
  suspend fun upsertReservation(reservation: OrderNumberReservationEntity)

  @Update
  suspend fun updateReservation(reservation: OrderNumberReservationEntity)

  // Printer Config
  @Query("SELECT * FROM printer_config WHERE printerId = 'default' LIMIT 1")
  fun observeDefaultPrinter(): Flow<PrinterConfigEntity?>

  @Query("SELECT * FROM printer_config WHERE printerId = 'default' LIMIT 1")
  suspend fun getDefaultPrinter(): PrinterConfigEntity?

  @Upsert
  suspend fun upsertPrinterConfig(config: PrinterConfigEntity)

  // Sync Conflicts
  @Query("SELECT * FROM sync_conflicts WHERE resolved = 0 ORDER BY detectedAt DESC")
  fun observeUnresolvedConflicts(): Flow<List<SyncConflictEntity>>

  @Query("SELECT COUNT(*) FROM sync_conflicts WHERE resolved = 0")
  fun observeUnresolvedConflictCount(): Flow<Int>

  @Query("SELECT * FROM sync_conflicts WHERE conflictId = :conflictId LIMIT 1")
  suspend fun getConflictById(conflictId: String): SyncConflictEntity?

  @Upsert
  suspend fun upsertConflict(conflict: SyncConflictEntity)

  @Query("UPDATE sync_conflicts SET resolved = 1, resolvedAt = :resolvedAt WHERE conflictId = :conflictId")
  suspend fun markConflictResolved(conflictId: String, resolvedAt: Long)

  @Query("SELECT entityType || ':' || entityId FROM sync_conflicts WHERE resolved = 0")
  suspend fun getUnresolvedConflictEntityKeys(): List<String>

  @Query("SELECT * FROM order_number_reservations WHERE reservationId = :reservationId LIMIT 1")
  suspend fun getReservationById(reservationId: String): OrderNumberReservationEntity?

  @Query("SELECT * FROM order_number_reservations WHERE deviceId = :deviceId AND isExhausted = 0 ORDER BY startNumber ASC")
  suspend fun getActiveReservationsForDevice(deviceId: String): List<OrderNumberReservationEntity>
}
