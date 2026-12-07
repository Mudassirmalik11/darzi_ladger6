package com.example.data.local.entities

import androidx.room.Entity
import androidx.room.Index

object DeferredBlockerType {
  const val PARENT_ENTITY = "PARENT_ENTITY"
  const val OUTBOX_ENTITY = "OUTBOX_ENTITY"
}

object DeferredBlockerReason {
  const val MISSING_PARENT = "MISSING_PARENT"
  const val ACTIVE_OUTBOX = "ACTIVE_OUTBOX"
}

@Entity(
  tableName = "sync_deferred_documents",
  primaryKeys = [
    "deviceId",
    "shopId",
    "childCollection",
    "childDocumentId",
    "blockerType",
    "blockerCollection",
    "blockerId",
  ],
  indices = [
    Index(value = ["deviceId", "shopId", "childCollection", "childDocumentId"]),
    Index(value = ["deviceId", "shopId", "blockerType", "blockerCollection", "blockerId"]),
    Index(value = ["deviceId", "shopId", "nextAttemptAt"]),
  ],
)
data class SyncDeferredDocumentEntity(
  val deviceId: String,
  val shopId: String,
  val childCollection: String,
  val childDocumentId: String,
  val blockerType: String,
  val blockerCollection: String,
  val blockerId: String,
  val reason: String,
  val remoteUpdatedAt: Long? = null,
  val firstSeenAt: Long,
  val lastAttemptAt: Long? = null,
  val nextAttemptAt: Long,
  val attemptCount: Int = 0,
  val lastError: String? = null,
)
