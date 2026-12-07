package com.example.data.local.daos

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import com.example.data.local.entities.SyncDeferredDocumentEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface SyncDeferredDao {
  @Query(
    """
    SELECT * FROM sync_deferred_documents
    WHERE deviceId = :deviceId AND shopId = :shopId
    ORDER BY nextAttemptAt ASC, firstSeenAt ASC
    """
  )
  suspend fun getAllForDeviceShop(
    deviceId: String,
    shopId: String,
  ): List<SyncDeferredDocumentEntity>

  @Query(
    """
    SELECT * FROM sync_deferred_documents
    WHERE deviceId = :deviceId
      AND shopId = :shopId
      AND childCollection = :childCollection
      AND childDocumentId IN (:childDocumentIds)
    """
  )
  suspend fun getByChildIds(
    deviceId: String,
    shopId: String,
    childCollection: String,
    childDocumentIds: List<String>,
  ): List<SyncDeferredDocumentEntity>

  @Query(
    """
    SELECT * FROM sync_deferred_documents
    WHERE deviceId = :deviceId
      AND shopId = :shopId
      AND blockerType = :blockerType
      AND blockerCollection = :blockerCollection
      AND blockerId IN (:blockerIds)
    ORDER BY nextAttemptAt ASC, firstSeenAt ASC
    """
  )
  suspend fun getByBlockers(
    deviceId: String,
    shopId: String,
    blockerType: String,
    blockerCollection: String,
    blockerIds: List<String>,
  ): List<SyncDeferredDocumentEntity>

  @Query(
    """
    SELECT COUNT(DISTINCT childCollection || ':' || childDocumentId)
    FROM sync_deferred_documents
    WHERE deviceId = :deviceId AND shopId = :shopId
    """
  )
  fun observeDistinctDeferredCount(
    deviceId: String,
    shopId: String,
  ): Flow<Int>

  @Query(
    """
    SELECT MIN(nextAttemptAt)
    FROM sync_deferred_documents
    WHERE deviceId = :deviceId AND shopId = :shopId
    """
  )
  fun observeNextRetryAt(
    deviceId: String,
    shopId: String,
  ): Flow<Long?>

  @Upsert
  suspend fun upsertAll(entries: List<SyncDeferredDocumentEntity>)

  @Query(
    """
    DELETE FROM sync_deferred_documents
    WHERE deviceId = :deviceId
      AND shopId = :shopId
      AND childCollection = :childCollection
      AND childDocumentId = :childDocumentId
    """
  )
  suspend fun deleteForChild(
    deviceId: String,
    shopId: String,
    childCollection: String,
    childDocumentId: String,
  )

  @Query(
    """
    DELETE FROM sync_deferred_documents
    WHERE deviceId = :deviceId
      AND shopId = :shopId
      AND childCollection = :childCollection
      AND childDocumentId IN (:childDocumentIds)
    """
  )
  suspend fun deleteForChildren(
    deviceId: String,
    shopId: String,
    childCollection: String,
    childDocumentIds: List<String>,
  )

  @Query(
    """
    DELETE FROM sync_deferred_documents
    WHERE deviceId = :deviceId
      AND shopId = :shopId
      AND childCollection = :childCollection
      AND childDocumentId = :childDocumentId
      AND blockerType = :blockerType
      AND blockerCollection = :blockerCollection
      AND blockerId = :blockerId
    """
  )
  suspend fun deleteSpecificBlocker(
    deviceId: String,
    shopId: String,
    childCollection: String,
    childDocumentId: String,
    blockerType: String,
    blockerCollection: String,
    blockerId: String,
  )

  @Query("DELETE FROM sync_deferred_documents WHERE shopId = :shopId")
  suspend fun deleteForShop(shopId: String)

  @Query("DELETE FROM sync_deferred_documents")
  suspend fun deleteAll()
}
