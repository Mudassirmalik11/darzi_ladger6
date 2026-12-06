package com.example.data.local.entities

import androidx.room.Entity
import androidx.room.PrimaryKey
import com.example.core.model.SyncState

@Entity(tableName = "sync_metadata")
data class SyncMetadataEntity(
  @PrimaryKey val deviceId: String,
  val lastSuccessfulSyncAt: Long? = null,
  val lastSyncAttemptAt: Long? = null,
  val syncStatus: SyncState = SyncState.IDLE,
  val lastError: String? = null,
  val lastPulledCustomers: Long? = null,
  val lastPulledMeasurements: Long? = null,
  val lastPulledOrders: Long? = null,
  val lastPulledPayments: Long? = null,
  val lastPulledReservations: Long? = null,
  val lastSyncReadsCount: Int = 0,
  val totalReadsCount: Long = 0L,
  val lastSyncCustomersReads: Int? = null,
  val lastSyncMeasurementsReads: Int? = null,
  val lastSyncOrdersReads: Int? = null,
  val lastSyncPaymentsReads: Int? = null,
  val lastSyncReservationsReads: Int? = null,
  val lastSyncOutsideReads: Int? = null,
  val lastSyncStartedAt: Long? = null,
  val lastSyncCompletedAt: Long? = null,
  val lastSyncSucceeded: Boolean? = null,
  val lastSyncMode: String? = null,
  val lastSyncListenersBefore: Int? = null,
  val lastSyncListenersAfter: Int? = null,
  val lastSyncDiagnosticsJson: String? = null,
)
