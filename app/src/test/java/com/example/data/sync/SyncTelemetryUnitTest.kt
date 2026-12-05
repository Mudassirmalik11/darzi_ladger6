package com.example.data.sync

import org.junit.Assert.assertEquals
import org.junit.Test

class SyncTelemetryUnitTest {

  @Test
  fun `telemetry constants and collection names match analytics contract`() {
    assertEquals("firestore_sync_batch", SyncTelemetryLogger.EVENT_FIRESTORE_SYNC_BATCH)
    assertEquals("sync_mode", SyncTelemetryLogger.PARAM_SYNC_MODE)
    assertEquals("reads_count", SyncTelemetryLogger.PARAM_READS_COUNT)
    assertEquals("collection", SyncTelemetryLogger.PARAM_COLLECTION)
    assertEquals("user_role", SyncTelemetryLogger.PARAM_USER_ROLE)
    assertEquals("device_name", SyncTelemetryLogger.PARAM_DEVICE_NAME)
    assertEquals("all", SyncTelemetryLogger.COLLECTION_ALL)

    assertEquals("shop_ledger_action", SyncTelemetryLogger.EVENT_SHOP_LEDGER_ACTION)
    assertEquals("entity_type", SyncTelemetryLogger.PARAM_ENTITY_TYPE)
    assertEquals("operation", SyncTelemetryLogger.PARAM_OPERATION)

    assertEquals("delta", SyncMode.DELTA.analyticsValue)
    assertEquals("full_reset", SyncMode.FULL_RESET.analyticsValue)

    assertEquals("customer", LedgerEntityType.CUSTOMER.analyticsValue)
    assertEquals("measurement", LedgerEntityType.MEASUREMENT.analyticsValue)
    assertEquals("order", LedgerEntityType.ORDER.analyticsValue)
    assertEquals("payment", LedgerEntityType.PAYMENT.analyticsValue)

    assertEquals("create", LedgerOperation.CREATE.analyticsValue)
    assertEquals("update", LedgerOperation.UPDATE.analyticsValue)
    assertEquals("delete", LedgerOperation.DELETE.analyticsValue)

    assertEquals("customers", SyncCollection.CUSTOMERS.telemetryName)
    assertEquals("measurements", SyncCollection.MEASUREMENTS.telemetryName)
    assertEquals("orders", SyncCollection.ORDERS.telemetryName)
    assertEquals("payments", SyncCollection.PAYMENTS.telemetryName)
    assertEquals("reservations", SyncCollection.RESERVATIONS.telemetryName)
  }
}
