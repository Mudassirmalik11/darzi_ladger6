package com.example.data.local.daos

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import com.example.data.local.entities.SyncBootstrapProgressEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface SyncBootstrapDao {
  @Query(
    """
    SELECT * FROM sync_bootstrap_progress
    WHERE deviceId = :deviceId AND shopId = :shopId AND collection = :collection
    LIMIT 1
    """
  )
  suspend fun getProgress(
    deviceId: String,
    shopId: String,
    collection: String,
  ): SyncBootstrapProgressEntity?

  @Query(
    """
    SELECT * FROM sync_bootstrap_progress
    WHERE deviceId = :deviceId AND shopId = :shopId
    ORDER BY updatedAt ASC
    """
  )
  suspend fun getAllForDeviceShop(
    deviceId: String,
    shopId: String,
  ): List<SyncBootstrapProgressEntity>

  @Query(
    """
    SELECT * FROM sync_bootstrap_progress
    WHERE deviceId = :deviceId AND shopId = :shopId
    ORDER BY collection ASC
    """
  )
  fun observeProgressForDeviceShop(
    deviceId: String,
    shopId: String,
  ): Flow<List<SyncBootstrapProgressEntity>>

  @Upsert
  suspend fun upsert(progress: SyncBootstrapProgressEntity)

  @Query(
    """
    DELETE FROM sync_bootstrap_progress
    WHERE deviceId = :deviceId AND shopId = :shopId AND collection = :collection
    """
  )
  suspend fun deleteForCollection(
    deviceId: String,
    shopId: String,
    collection: String,
  )

  @Query("DELETE FROM sync_bootstrap_progress WHERE shopId = :shopId")
  suspend fun deleteForShop(shopId: String)

  @Query("DELETE FROM sync_bootstrap_progress")
  suspend fun deleteAll()
}
