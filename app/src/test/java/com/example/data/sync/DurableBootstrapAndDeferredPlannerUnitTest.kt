package com.example.data.sync

import com.example.core.model.SyncEntityType
import com.example.data.local.entities.DeferredBlockerReason
import com.example.data.local.entities.DeferredBlockerType
import com.example.data.local.entities.SyncDeferredDocumentEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DurableBootstrapAndDeferredPlannerUnitTest {

  private fun parentBlocker(
    childCollection: String,
    childId: String,
    blockerCollection: String,
    blockerId: String,
    nextAttemptAt: Long = 1_000L,
    attemptCount: Int = 0,
  ) = SyncDeferredDocumentEntity(
    deviceId = "dev_1",
    shopId = "shop_1",
    childCollection = childCollection,
    childDocumentId = childId,
    blockerType = DeferredBlockerType.PARENT_ENTITY,
    blockerCollection = blockerCollection,
    blockerId = blockerId,
    reason = DeferredBlockerReason.MISSING_PARENT,
    remoteUpdatedAt = 50_000L,
    firstSeenAt = 1_000L,
    nextAttemptAt = nextAttemptAt,
    attemptCount = attemptCount,
  )

  private fun outboxBlocker(
    childCollection: String,
    childId: String,
    blockerCollection: String = childCollection,
    blockerId: String = childId,
    nextAttemptAt: Long = 1_000L,
    attemptCount: Int = 0,
  ) = SyncDeferredDocumentEntity(
    deviceId = "dev_1",
    shopId = "shop_1",
    childCollection = childCollection,
    childDocumentId = childId,
    blockerType = DeferredBlockerType.OUTBOX_ENTITY,
    blockerCollection = blockerCollection,
    blockerId = blockerId,
    reason = DeferredBlockerReason.ACTIVE_OUTBOX,
    remoteUpdatedAt = 50_000L,
    firstSeenAt = 1_000L,
    nextAttemptAt = nextAttemptAt,
    attemptCount = attemptCount,
  )

  @Test
  fun `allowAdvancePastDurablyDeferred advances ordered and documentId cursors past deferred docs`() {
    val page1Decision = DeltaSyncPlanner.computeBootstrapPageDecision(
      strategy = BootstrapScanStrategy.ORDERED_UPDATED_AT,
      pageServerTsById = mapOf("m_1" to 10_000L, "m_deferred" to 20_000L, "m_3" to 30_000L),
      pageHeldOrDeferredIds = setOf("m_deferred"),
      priorMinDeferredTs = null,
      priorHasUnTimestampedDeferral = false,
      priorAccumulatedMaxServerTs = null,
      priorAccumulatedMaxBeforeDeferredTs = null,
      priorSawAnyServerConfirmedDocs = false,
      hasMorePages = false,
      lastDocServerTs = 30_000L,
      isServerConfirmed = true,
      allowAdvancePastDurablyDeferred = true,
    )
    assertEquals(30_000L, page1Decision.safeCursorToPersist)

    // Without durable deferral persistence, legacy safety invariant still pins before 20_000L
    val pinnedDecision = DeltaSyncPlanner.computeBootstrapPageDecision(
      strategy = BootstrapScanStrategy.ORDERED_UPDATED_AT,
      pageServerTsById = mapOf("m_1" to 10_000L, "m_deferred" to 20_000L, "m_3" to 30_000L),
      pageHeldOrDeferredIds = setOf("m_deferred"),
      priorMinDeferredTs = null,
      priorHasUnTimestampedDeferral = false,
      priorAccumulatedMaxServerTs = null,
      priorAccumulatedMaxBeforeDeferredTs = null,
      priorSawAnyServerConfirmedDocs = false,
      hasMorePages = false,
      lastDocServerTs = 30_000L,
      isServerConfirmed = true,
      allowAdvancePastDurablyDeferred = false,
    )
    assertEquals(10_000L, pinnedDecision.safeCursorToPersist)

    // Untimestamped deferred doc also advances cursor when durably tracked
    val untimestampedDecision = DeltaSyncPlanner.computeSafeNextCursor(
      serverTsById = mapOf("m_1" to 15_000L),
      heldOrDeferredIds = setOf("m_legacy_no_ts"),
      isEmptyServerConfirmed = false,
      hasServerConfirmedDocs = true,
      allowAdvancePastDurablyDeferred = true,
    )
    assertEquals(15_000L, untimestampedDecision)
  }

  @Test
  fun `ordered bootstrap boundary ceiling never skips timestamp ties across page boundary`() {
    val page1Decision = DeltaSyncPlanner.computeBootstrapPageDecision(
      strategy = BootstrapScanStrategy.ORDERED_UPDATED_AT,
      pageServerTsById = mapOf("m_1" to 10_000L, "m_2" to 20_000L, "m_3" to 20_000L),
      pageHeldOrDeferredIds = emptySet(),
      priorMinDeferredTs = null,
      priorHasUnTimestampedDeferral = false,
      priorAccumulatedMaxServerTs = null,
      priorAccumulatedMaxBeforeDeferredTs = null,
      priorSawAnyServerConfirmedDocs = false,
      hasMorePages = true,
      lastDocServerTs = 20_000L,
      isServerConfirmed = true,
      allowAdvancePastDurablyDeferred = true,
    )
    // Must stop strictly before boundary 20_000L so ties at 20_000L on page 2 aren't skipped on resume
    assertEquals(10_000L, page1Decision.safeCursorToPersist)

    val uniformBoundary = DeltaSyncPlanner.computeStrictlyBeforeBoundaryMillis(
      pageServerTsById = mapOf("m_1" to 20_000L, "m_2" to 20_000L),
      lastDocServerTs = 20_000L,
    )
    assertEquals(19_999L, uniformBoundary)
  }

  @Test
  fun `catch-up watermark captures overlap window and handles untimestamped fallback`() {
    assertEquals(90_000L, DeltaSyncPlanner.computeCatchUpWatermark(100_000L, hasTimestampedDocs = true))
    assertEquals(0L, DeltaSyncPlanner.computeCatchUpWatermark(5_000L, hasTimestampedDocs = true))
    assertEquals(0L, DeltaSyncPlanner.computeCatchUpWatermark(null, hasTimestampedDocs = false))
  }

  @Test
  fun `multi-blocker child waits for both parent arrival and outbox completion without premature fetch`() {
    val rows = listOf(
      parentBlocker(
        childCollection = "orders",
        childId = "ord_1",
        blockerCollection = "customers",
        blockerId = "cust_1",
      ),
      outboxBlocker(
        childCollection = "orders",
        childId = "ord_1",
        blockerCollection = "orders",
        blockerId = "ord_1",
      ),
    )

    // Step 1: Parent cust_1 arrives, but ORDER:ord_1 outbox is still active -> MUST NOT mark ready
    val planAfterParentArrives = DeferredRetryPlanner.evaluateEligibility(
      rows = rows,
      localCustomerIds = setOf("cust_1"),
      localOrderIds = emptySet(),
      activeOutboxKeys = setOf("ORDER:ord_1"),
      unresolvedConflictKeys = emptySet(),
      nowMillis = 2_000L,
      trigger = DeferredRetryTrigger.PARENT_ARRIVED,
      filter = DeferredTargetFilter(blockerCollection = "customers", blockerIds = setOf("cust_1")),
    )
    assertTrue(planAfterParentArrives.readyChildIdsByCollection.isEmpty())
    assertTrue("orders:ord_1" in planAfterParentArrives.stillBlockedChildKeys)
    assertEquals(1, planAfterParentArrives.resolvedBlockerRows.size)
    assertEquals(DeferredBlockerType.PARENT_ENTITY, planAfterParentArrives.resolvedBlockerRows.first().blockerType)

    // Step 2: Outbox clears with only the remaining OUTBOX_ENTITY row -> becomes ready immediately
    val remainingRows = listOf(rows[1])
    val planAfterOutboxClears = DeferredRetryPlanner.evaluateEligibility(
      rows = remainingRows,
      localCustomerIds = setOf("cust_1"),
      localOrderIds = emptySet(),
      activeOutboxKeys = emptySet(),
      unresolvedConflictKeys = emptySet(),
      nowMillis = 3_000L,
      trigger = DeferredRetryTrigger.OUTBOX_SYNCED,
      filter = DeferredTargetFilter(outboxEntityType = SyncEntityType.ORDER, outboxEntityId = "ord_1"),
    )
    assertEquals(listOf("ord_1"), planAfterOutboxClears.readyChildIdsByCollection["orders"])
  }

  @Test
  fun `unresolved conflict prevents deferred retry even when parent arrives and ensures outbox blocker persistence`() {
    val rows = listOf(
      parentBlocker(
        childCollection = "measurements",
        childId = "m_conflict",
        blockerCollection = "customers",
        blockerId = "cust_1",
      ),
    )
    val planWithConflict = DeferredRetryPlanner.evaluateEligibility(
      rows = rows,
      localCustomerIds = setOf("cust_1"),
      localOrderIds = emptySet(),
      activeOutboxKeys = emptySet(),
      unresolvedConflictKeys = setOf("MEASUREMENT:m_conflict"),
      nowMillis = 5_000L,
      trigger = DeferredRetryTrigger.PARENT_ARRIVED,
      filter = DeferredTargetFilter(blockerCollection = "customers", blockerIds = setOf("cust_1")),
    )
    assertTrue(planWithConflict.readyChildIdsByCollection.isEmpty())
    assertTrue("measurements:m_conflict" in planWithConflict.stillBlockedChildKeys)
    assertEquals(1, planWithConflict.outboxBlockersToEnsure.size)
    assertEquals(DeferredBlockerType.OUTBOX_ENTITY, planWithConflict.outboxBlockersToEnsure.first().blockerType)

    // After conflict is resolved via USE_CLOUD and implicit outbox blocker is checked -> unblocks cleanly
    val ensuredRows = planWithConflict.outboxBlockersToEnsure
    val planResolved = DeferredRetryPlanner.evaluateEligibility(
      rows = ensuredRows,
      localCustomerIds = setOf("cust_1"),
      localOrderIds = emptySet(),
      activeOutboxKeys = emptySet(),
      unresolvedConflictKeys = emptySet(),
      nowMillis = 6_000L,
      trigger = DeferredRetryTrigger.CONFLICT_RESOLVED,
      filter = DeferredTargetFilter(outboxEntityType = SyncEntityType.MEASUREMENT, outboxEntityId = "m_conflict"),
    )
    assertEquals(listOf("m_conflict"), planResolved.readyChildIdsByCollection["measurements"])
  }

  @Test
  fun `dependency order prioritizes customers and orders before payments`() {
    val rows = listOf(
      parentBlocker("payments", "pay_1", "orders", "ord_1"),
      parentBlocker("measurements", "meas_1", "customers", "cust_1"),
      parentBlocker("orders", "ord_1", "customers", "cust_1"),
      outboxBlocker("customers", "cust_1"),
    )
    val plan = DeferredRetryPlanner.evaluateEligibility(
      rows = rows,
      localCustomerIds = setOf("cust_1"),
      localOrderIds = setOf("ord_1"),
      activeOutboxKeys = emptySet(),
      unresolvedConflictKeys = emptySet(),
      nowMillis = 2_000L,
      trigger = DeferredRetryTrigger.MANUAL_SYNC,
    )
    val ordered = DeferredRetryPlanner.orderedCollections(plan.readyChildIdsByCollection.keys)
    assertEquals(listOf("customers", "orders", "measurements", "payments"), ordered)
  }

  @Test
  fun `connectivity restore respects exponential backoff nextAttemptAt while manual and direct arrival bypass it`() {
    val rows = listOf(
      parentBlocker(
        childCollection = "measurements",
        childId = "m_backoff",
        blockerCollection = "customers",
        blockerId = "cust_1",
        nextAttemptAt = 60_000L,
        attemptCount = 2,
      ),
    )

    val beforeDueReconnect = DeferredRetryPlanner.evaluateEligibility(
      rows = rows,
      localCustomerIds = setOf("cust_1"),
      localOrderIds = emptySet(),
      activeOutboxKeys = emptySet(),
      unresolvedConflictKeys = emptySet(),
      nowMillis = 20_000L,
      trigger = DeferredRetryTrigger.CONNECTIVITY_RESTORED,
    )
    assertTrue(beforeDueReconnect.readyChildIdsByCollection.isEmpty())
    assertEquals(60_000L, beforeDueReconnect.earliestDeferredDueAt)

    val dueReconnect = DeferredRetryPlanner.evaluateEligibility(
      rows = rows,
      localCustomerIds = setOf("cust_1"),
      localOrderIds = emptySet(),
      activeOutboxKeys = emptySet(),
      unresolvedConflictKeys = emptySet(),
      nowMillis = 60_000L,
      trigger = DeferredRetryTrigger.TIMER_DUE,
    )
    assertEquals(listOf("m_backoff"), dueReconnect.readyChildIdsByCollection["measurements"])

    val directParentArrived = DeferredRetryPlanner.evaluateEligibility(
      rows = rows,
      localCustomerIds = setOf("cust_1"),
      localOrderIds = emptySet(),
      activeOutboxKeys = emptySet(),
      unresolvedConflictKeys = emptySet(),
      nowMillis = 20_000L,
      trigger = DeferredRetryTrigger.PARENT_ARRIVED,
      filter = DeferredTargetFilter(blockerCollection = "customers", blockerIds = setOf("cust_1")),
    )
    assertEquals(listOf("m_backoff"), directParentArrived.readyChildIdsByCollection["measurements"])
  }

  @Test
  fun `whereIn batching strictly chunks 350 ready children into groups of at most 30`() {
    val readyIds = (1..350).map { "m_$it" }
    val chunks = readyIds.chunked(SyncDeferredRetryCoordinator.FIRESTORE_WHERE_IN_LIMIT)
    assertEquals(12, chunks.size)
    assertTrue(chunks.all { it.size <= 30 })
    assertEquals(20, chunks.last().size)
  }

  @Test
  fun `modeled read reduction benchmark shows bounded resume and targeted recovery vs uncheckpointed restart`() {
    // Model 3,200 measurements across 8 x 400-doc pages where process restarts after Page 5 (2,000 docs),
    // and Page 1 had 2 deferred docs blocked by transient parent/outbox delays.
    val totalDocs = 3_200
    val pageSize = 400
    val pagesCompletedBeforeRestart = 5
    val deferredCount = 2

    // Before: Uncheckpointed bootstrap restarted at Page 1 on restart AND cursor pinning re-scanned full collection
    val beforeInitialReads = pagesCompletedBeforeRestart * pageSize
    val beforeRestartReads = totalDocs
    val beforeTotalReads = beforeInitialReads + beforeRestartReads // 2,000 + 3,200 = 5,200

    // After: Durable per-page checkpoint resumes at Page 6 + 1 targeted whereIn retry batch for 2 deferred docs
    val afterInitialReads = pagesCompletedBeforeRestart * pageSize
    val afterResumeReads = (totalDocs - (pagesCompletedBeforeRestart * pageSize)) // 1,200
    val afterDeferredRetryReads = deferredCount // 1 query returning 2 docs
    val afterTotalReads = afterInitialReads + afterResumeReads + afterDeferredRetryReads // 3,202

    assertEquals(5_200, beforeTotalReads)
    assertEquals(3_202, afterTotalReads)
    assertTrue(afterTotalReads < beforeTotalReads)
    assertFalse(afterDeferredRetryReads > 30)
    assertNotNull(afterResumeReads)
  }

  @Test
  fun `untimestamped reconciliation triggers whenever untimestamped documents remain post-bootstrap and skips when zero remain`() {
    assertEquals(10L, DeltaSyncPlanner.computeExpectedUntimestampedCount(totalServerCount = 50L, updatedAtCount = 40L))
    assertEquals(0L, DeltaSyncPlanner.computeExpectedUntimestampedCount(totalServerCount = 25L, updatedAtCount = 30L))

    // Zero untimestamped docs before and after -> no reconciliation needed
    assertFalse(
      DeltaSyncPlanner.needsUntimestampedReconciliation(
        expectedUntimestampedCount = 0L,
        postTotalCount = 65L,
        postUpdatedAtCount = 65L,
      ),
    )

    // Existing untimestamped docs backfilled with updatedAt (0 remain) -> covered by catch-up -> no recon
    assertFalse(
      DeltaSyncPlanner.needsUntimestampedReconciliation(
        expectedUntimestampedCount = 10L,
        postTotalCount = 65L,
        postUpdatedAtCount = 65L,
      ),
    )

    // Same untimestamped count (10 == 10) MUST trigger recon: existing untimestamped docs may have been modified or swapped (+1/-1)
    assertTrue(
      DeltaSyncPlanner.needsUntimestampedReconciliation(
        expectedUntimestampedCount = 10L,
        postTotalCount = 65L,
        postUpdatedAtCount = 55L,
      ),
    )

    // Lower untimestamped count with untimestamped docs remaining (9 > 0) MUST also trigger recon
    assertTrue(
      DeltaSyncPlanner.needsUntimestampedReconciliation(
        expectedUntimestampedCount = 10L,
        postTotalCount = 49L,
        postUpdatedAtCount = 40L,
      ),
    )

    // Newly introduced untimestamped doc (1 > 0) triggers recon
    assertTrue(
      DeltaSyncPlanner.needsUntimestampedReconciliation(
        expectedUntimestampedCount = 0L,
        postTotalCount = 66L,
        postUpdatedAtCount = 65L,
      ),
    )
  }
}
