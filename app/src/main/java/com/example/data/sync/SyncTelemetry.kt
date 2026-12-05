package com.example.data.sync

import android.content.Context
import android.os.Bundle
import com.google.firebase.analytics.FirebaseAnalytics

enum class SyncMode(val analyticsValue: String) {
  DELTA("delta"),
  FULL_RESET("full_reset"),
}

enum class LedgerEntityType(val analyticsValue: String) {
  CUSTOMER("customer"),
  MEASUREMENT("measurement"),
  ORDER("order"),
  PAYMENT("payment"),
}

enum class LedgerOperation(val analyticsValue: String) {
  CREATE("create"),
  UPDATE("update"),
  DELETE("delete"),
}

interface SyncTelemetryLogger {
  fun logFirestoreSyncBatch(
    syncMode: SyncMode,
    readsCount: Long,
    collection: String,
    userRole: String,
    deviceName: String,
  )

  fun logShopLedgerAction(
    entityType: LedgerEntityType,
    operation: LedgerOperation,
    userRole: String,
  ) {}

  companion object {
    const val EVENT_FIRESTORE_SYNC_BATCH = "firestore_sync_batch"
    const val PARAM_SYNC_MODE = "sync_mode"
    const val PARAM_READS_COUNT = "reads_count"
    const val PARAM_COLLECTION = "collection"
    const val PARAM_USER_ROLE = "user_role"
    const val PARAM_DEVICE_NAME = "device_name"
    const val COLLECTION_ALL = "all"

    const val EVENT_SHOP_LEDGER_ACTION = "shop_ledger_action"
    const val PARAM_ENTITY_TYPE = "entity_type"
    const val PARAM_OPERATION = "operation"

    val NO_OP: SyncTelemetryLogger = object : SyncTelemetryLogger {
      override fun logFirestoreSyncBatch(
        syncMode: SyncMode,
        readsCount: Long,
        collection: String,
        userRole: String,
        deviceName: String,
      ) = Unit
    }
  }
}

class FirebaseSyncTelemetryLogger(
  context: Context,
) : SyncTelemetryLogger {
  private val appContext = context.applicationContext
  private val firebaseAnalytics: FirebaseAnalytics? by lazy {
    runCatching { FirebaseAnalytics.getInstance(appContext) }.getOrNull()
  }

  override fun logFirestoreSyncBatch(
    syncMode: SyncMode,
    readsCount: Long,
    collection: String,
    userRole: String,
    deviceName: String,
  ) {
    if (readsCount <= 0L) return
    val analytics = firebaseAnalytics ?: return
    runCatching {
      val params = Bundle().apply {
        putString(SyncTelemetryLogger.PARAM_SYNC_MODE, syncMode.analyticsValue)
        putLong(SyncTelemetryLogger.PARAM_READS_COUNT, readsCount)
        putString(SyncTelemetryLogger.PARAM_COLLECTION, collection)
        putString(SyncTelemetryLogger.PARAM_USER_ROLE, userRole)
        putString(SyncTelemetryLogger.PARAM_DEVICE_NAME, deviceName.take(36))
      }
      analytics.logEvent(SyncTelemetryLogger.EVENT_FIRESTORE_SYNC_BATCH, params)
    }
  }

  override fun logShopLedgerAction(
    entityType: LedgerEntityType,
    operation: LedgerOperation,
    userRole: String,
  ) {
    val analytics = firebaseAnalytics ?: return
    runCatching {
      val params = Bundle().apply {
        putString(SyncTelemetryLogger.PARAM_ENTITY_TYPE, entityType.analyticsValue)
        putString(SyncTelemetryLogger.PARAM_OPERATION, operation.analyticsValue)
        putString(SyncTelemetryLogger.PARAM_USER_ROLE, userRole)
      }
      analytics.logEvent(SyncTelemetryLogger.EVENT_SHOP_LEDGER_ACTION, params)
    }
  }
}
