package com.example.data.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeltaSyncDiagnosticsUnitTest {

  @Test
  fun `null cursor plans full query and null sinceMillis while valid cursor plans delta query`() {
    assertEquals(SyncQueryType.FULL, DeltaSyncPlanner.resolveQueryType(null))
    assertNull(DeltaSyncPlanner.computeQuerySinceMillis(null))

    assertEquals(SyncQueryType.DELTA, DeltaSyncPlanner.resolveQueryType(0L))
    assertEquals(0L, DeltaSyncPlanner.computeQuerySinceMillis(0L))

    assertEquals(SyncQueryType.DELTA, DeltaSyncPlanner.resolveQueryType(100_000L))
    assertEquals(90_000L, DeltaSyncPlanner.computeQuerySinceMillis(100_000L))
    assertEquals(100_000L, DeltaSyncPlanner.computeQuerySinceMillis(100_000L, overlapMs = 0L))
  }

  @Test
  fun `empty collection cursor initializes to 0L only when server confirmed`() {
    val serverEmptyCursor = DeltaSyncPlanner.computeSafeNextCursor(
      serverTsById = emptyMap(),
      heldOrDeferredIds = emptySet(),
      isEmptyServerConfirmed = true,
      hasServerConfirmedDocs = false,
    )
    assertEquals(0L, serverEmptyCursor)

    val cacheEmptyCursor = DeltaSyncPlanner.computeSafeNextCursor(
      serverTsById = emptyMap(),
      heldOrDeferredIds = emptySet(),
      isEmptyServerConfirmed = false,
      hasServerConfirmedDocs = false,
    )
    assertNull(cacheEmptyCursor)
  }

  @Test
  fun `missing updatedAt timestamps on server-confirmed docs advance cursor to 0L safely without skipping future writes`() {
    // Legacy documents present on server without updatedAt field, nothing held/deferred:
    val legacyConfirmedCursor = DeltaSyncPlanner.computeSafeNextCursor(
      serverTsById = emptyMap(),
      heldOrDeferredIds = emptySet(),
      isEmptyServerConfirmed = false,
      hasServerConfirmedDocs = true,
    )
    assertEquals(0L, legacyConfirmedCursor)

    // Subsequent delta query since 0L filters updatedAt > 0, so future writes with real timestamps are captured!
    assertEquals(SyncQueryType.DELTA, DeltaSyncPlanner.resolveQueryType(legacyConfirmedCursor))
    assertEquals(0L, DeltaSyncPlanner.computeQuerySinceMillis(legacyConfirmedCursor))

    // If a doc is deferred/held or snapshot came from offline cache, do NOT advance blindly
    assertNull(
      DeltaSyncPlanner.computeSafeNextCursor(
        serverTsById = emptyMap(),
        heldOrDeferredIds = setOf("legacy_cust_1"),
        isEmptyServerConfirmed = false,
        hasServerConfirmedDocs = true,
      ),
    )
    assertNull(
      DeltaSyncPlanner.computeSafeNextCursor(
        serverTsById = emptyMap(),
        heldOrDeferredIds = emptySet(),
        isEmptyServerConfirmed = false,
        hasServerConfirmedDocs = false,
      ),
    )
  }

  @Test
  fun `cursor advancement handles shared timestamps and held records monotonically`() {
    val sharedTsCursor = DeltaSyncPlanner.computeSafeNextCursor(
      serverTsById = mapOf("c1" to 40_000L, "c2" to 40_000L, "c3" to 35_000L),
      heldOrDeferredIds = emptySet(),
      isEmptyServerConfirmed = false,
      hasServerConfirmedDocs = true,
    )
    assertEquals(40_000L, sharedTsCursor)

    val heldMiddleCursor = DeltaSyncPlanner.computeSafeNextCursor(
      serverTsById = mapOf("c1" to 10_000L, "c2" to 20_000L, "c3" to 30_000L),
      heldOrDeferredIds = setOf("c2"),
      isEmptyServerConfirmed = false,
      hasServerConfirmedDocs = true,
    )
    assertEquals(10_000L, heldMiddleCursor)

    val heldFirstCursor = DeltaSyncPlanner.computeSafeNextCursor(
      serverTsById = mapOf("c2" to 20_000L, "c3" to 30_000L),
      heldOrDeferredIds = setOf("c2"),
      isEmptyServerConfirmed = false,
      hasServerConfirmedDocs = true,
    )
    assertEquals(19_999L, heldFirstCursor)
  }

  @Test
  fun `SyncRunTracker reconciles collection reads and outside reads with zero discrepancy`() {
    val tracker = SyncRunTracker(
      syncMode = SyncMode.FULL_RESET,
      startedAtMillis = 1_000_000L,
      listenersBefore = 5,
    )

    // Populated collections: customers (1,808 docs) + measurements (4,995 docs), plus 5 related customer lookups and 1 shop tx read
    tracker.recordCollection(
      CollectionSyncDiagnostic(
        collectionName = SyncCollection.CUSTOMERS.firestoreName,
        cursorBeforeMillis = null,
        queryType = SyncQueryType.FULL,
        docsReturned = 1_808,
        serverDocsReturned = 1_808,
        cacheDocsReturned = 0,
        docsAppliedLocally = 1_808,
        relatedLookupReads = 0,
        durationMs = 420L,
        cursorAfterMillis = 1_760_000_000_000L,
        cursorAdvanced = true,
      ),
    )
    tracker.recordCollection(
      CollectionSyncDiagnostic(
        collectionName = SyncCollection.MEASUREMENTS.firestoreName,
        cursorBeforeMillis = null,
        queryType = SyncQueryType.FULL,
        docsReturned = 4_995,
        serverDocsReturned = 4_995,
        cacheDocsReturned = 0,
        docsAppliedLocally = 4_995,
        relatedLookupReads = 5,
        durationMs = 890L,
        cursorAfterMillis = 1_760_000_000_000L,
        cursorAdvanced = true,
      ),
    )
    tracker.recordCollection(
      CollectionSyncDiagnostic(
        collectionName = SyncCollection.ORDERS.firestoreName,
        cursorBeforeMillis = null,
        queryType = SyncQueryType.FULL,
        docsReturned = 0,
        serverDocsReturned = 0,
        cacheDocsReturned = 0,
        docsAppliedLocally = 0,
        relatedLookupReads = 0,
        durationMs = 95L,
        cursorAfterMillis = 0L,
        cursorAdvanced = true,
      ),
    )
    tracker.recordOutsideRead(SyncOutsideReadSources.RELATED_PARENT_LOOKUPS, 5)
    tracker.recordOutsideRead(SyncOutsideReadSources.RESERVATION_SHOP_TX, 1)
    tracker.recordOutsideRead(SyncOutsideReadSources.OUTBOX_CONFLICT_CHECKS, 2)
    tracker.recordOutsideRead(SyncOutsideReadSources.RESERVATION_PRECHECK_QUERY, 1)
    // Non-positive reads must be ignored cleanly
    tracker.recordOutsideRead(SyncOutsideReadSources.RESERVATION_SHOP_TX, 0)
    tracker.recordOutsideRead(SyncOutsideReadSources.RESERVATION_SHOP_TX, -3)

    val report = tracker.buildReport(
      completedAtMillis = 1_002_500L,
      succeeded = true,
      errorMessage = null,
      listenersAfter = 5,
    )

    assertEquals("full_reset", report.syncMode)
    assertEquals(5, report.listenersBefore)
    assertEquals(5, report.listenersAfter)
    assertEquals(6_803, report.collectionAttributedReads)
    assertEquals(9, report.outsideReads)
    assertEquals(6_812, report.totalRecordedReads)
    assertEquals(report.collectionAttributedReads + report.outsideReads, report.totalRecordedReads)
    assertEquals(5, report.outsideReadsDetail[SyncOutsideReadSources.RELATED_PARENT_LOOKUPS])
    assertEquals(1, report.outsideReadsDetail[SyncOutsideReadSources.RESERVATION_SHOP_TX])
    assertEquals(2, report.outsideReadsDetail[SyncOutsideReadSources.OUTBOX_CONFLICT_CHECKS])
    assertEquals(1, report.outsideReadsDetail[SyncOutsideReadSources.RESERVATION_PRECHECK_QUERY])

    val encoded = SyncDiagnosticsCodec.encode(report)
    val decoded = SyncDiagnosticsCodec.decodeOrNull(encoded)
    assertNotNull(decoded)
    assertEquals(report, decoded)
    assertNull(SyncDiagnosticsCodec.decodeOrNull(null))
    assertNull(SyncDiagnosticsCodec.decodeOrNull("{invalid json"))
  }

  @Test
  fun `SyncReadStats accumulates collection and outside reads accurately`() {
    val initial = SyncReadStats()
    assertNull(initial.lastSyncCompletedAt)
    assertNull(initial.lastSyncMode)
    assertEquals(0L, initial.sessionReads)

    val updated = initial
      .incrementedFor(SyncCollection.CUSTOMERS, 3)
      .incrementedFor(SyncCollection.MEASUREMENTS, 10)
      .incrementedFor(SyncCollection.ORDERS, 0)
      .incrementedOutsideReads(2)
      .copy(
        lastSyncReads = 15,
        lastSyncOutsideReads = 2,
        lastSyncCompletedAt = 500_000L,
        lastSyncMode = SyncMode.DELTA,
        activeListenerCount = 5,
        activeListenerCollections = SyncCollection.entries.toSet(),
      )

    assertEquals(15L, updated.sessionReads)
    assertEquals(3L, updated.customersReads)
    assertEquals(10L, updated.measurementsReads)
    assertEquals(0L, updated.ordersReads)
    assertEquals(2, updated.lastSyncOutsideReads)
    assertEquals(15, updated.lastSyncReads)
    assertEquals(500_000L, updated.lastSyncCompletedAt)
    assertEquals(SyncMode.DELTA, updated.lastSyncMode)
    assertEquals(5, updated.activeListenerCount)
    assertTrue(updated.activeListenerCollections.containsAll(SyncCollection.entries))
    assertFalse(updated.activeListenerCollections.isEmpty())
  }

  @Test
  fun `isOfflineSyncError identifies Firestore offline and UNAVAILABLE failures without masking permission errors`() {
    assertTrue(isOfflineSyncError("[UNAVAILABLE] Failed to get document because the client is offline."))
    assertTrue(isOfflineSyncError("Device is offline. Changes stay queued safely."))
    assertTrue(isOfflineSyncError("Internet connection required to reserve order numbers."))

    assertFalse(isOfflineSyncError(null))
    assertFalse(isOfflineSyncError(""))
    assertFalse(isOfflineSyncError("[PERMISSION_DENIED] Missing permissions on order payment update"))
  }

  @Test
  fun `shouldRefreshDeviceLastSeen throttles cold-start writes within 12 hour window`() {
    val now = 1_765_000_000_000L
    val twelveHours = com.example.data.remote.ShopCloudRepository.DEVICE_LAST_SEEN_REFRESH_INTERVAL_MS

    assertTrue(com.example.data.remote.ShopCloudRepository.shouldRefreshDeviceLastSeen(null, now))
    assertTrue(com.example.data.remote.ShopCloudRepository.shouldRefreshDeviceLastSeen(now - twelveHours, now))
    assertTrue(com.example.data.remote.ShopCloudRepository.shouldRefreshDeviceLastSeen(now - twelveHours - 1_000L, now))

    assertFalse(com.example.data.remote.ShopCloudRepository.shouldRefreshDeviceLastSeen(now - 60_000L, now))
    assertFalse(com.example.data.remote.ShopCloudRepository.shouldRefreshDeviceLastSeen(now - twelveHours + 1L, now))
  }

  @Test
  fun `computeSafeNextCursor advances past server-confirmed orphans while still holding transient deferred items`() {
    // When server-confirmed orphans are skipped instead of added to heldOrDeferredIds, cursor reaches max timestamp
    val cursorWithoutOrphans = DeltaSyncPlanner.computeSafeNextCursor(
      serverTsById = mapOf("m1" to 10_000L, "m_orphan" to 20_000L, "m3" to 30_000L),
      heldOrDeferredIds = emptySet(),
      isEmptyServerConfirmed = false,
      hasServerConfirmedDocs = true,
    )
    assertEquals(30_000L, cursorWithoutOrphans)

    // Genuine transient deferral (e.g., offline cache or active outbox conflict) still pins safely before m_deferred
    val cursorWithTransientDeferral = DeltaSyncPlanner.computeSafeNextCursor(
      serverTsById = mapOf("m1" to 10_000L, "m_deferred" to 20_000L, "m3" to 30_000L),
      heldOrDeferredIds = setOf("m_deferred"),
      isEmptyServerConfirmed = false,
      hasServerConfirmedDocs = true,
    )
    assertEquals(10_000L, cursorWithTransientDeferral)
  }
}
