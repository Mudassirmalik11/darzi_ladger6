package com.example.data.local.entities

import androidx.room.Entity
import androidx.room.Index

object BootstrapProgressStatus {
  const val IN_PROGRESS = "IN_PROGRESS"
  const val CATCH_UP = "CATCH_UP"
  const val LEGACY_CREATED_AT_CATCH_UP = "LEGACY_CREATED_AT_CATCH_UP"
  const val RECONCILING = "RECONCILING"
  const val COMPLETED = "COMPLETED"
  const val FAILED = "FAILED"
}

@Entity(
  tableName = "sync_bootstrap_progress",
  primaryKeys = ["deviceId", "shopId", "collection"],
  indices = [
    Index(value = ["deviceId", "shopId", "status"]),
    Index(value = ["shopId"]),
  ],
)
data class SyncBootstrapProgressEntity(
  val deviceId: String,
  val shopId: String,
  val collection: String,
  val strategy: String,
  val status: String = BootstrapProgressStatus.IN_PROGRESS,
  val lastDocumentId: String? = null,
  val pageNumber: Int = 0,
  val bootstrapStartedAt: Long,
  val catchupWatermark: Long? = null,
  val resumeUpdatedAtMillis: Long? = null,
  val resumeTimestampSeconds: Long? = null,
  val resumeTimestampNanos: Int? = null,
  val minDeferredTimestamp: Long? = null,
  val hasUntimestampedDeferral: Boolean = false,
  val accumulatedMaxServerTimestamp: Long? = null,
  val maxTimestampBeforeDeferred: Long? = null,
  val sawAnyServerConfirmedDocuments: Boolean = false,
  val expectedUntimestampedCount: Long = 0L,
  val checkpointVersion: Long = 1L,
  val updatedAt: Long,
)
