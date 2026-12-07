package com.example.data.sync

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.core.model.DamanStyle
import com.example.core.model.DeviceRegistrationStatus
import com.example.core.model.MeasurementSnapshot
import com.example.core.model.NeckStyle
import com.example.core.model.OrderStatus
import com.example.core.model.PaymentMethod
import com.example.core.model.PaymentStatus
import com.example.core.model.PocketStyle
import com.example.core.model.ShopUserRole
import com.example.core.model.SilaiStyle
import com.example.core.model.SleeveStyle
import com.example.core.model.SnapshotJson
import com.example.core.model.StyleSnapshot
import com.example.core.model.SyncEntityType
import com.example.core.model.SyncOperation
import com.example.core.model.SyncStatus
import com.example.data.local.database.DarziDatabase
import com.example.data.local.entities.BootstrapProgressStatus
import com.example.data.local.entities.CustomerEntity
import com.example.data.local.entities.DeferredBlockerReason
import com.example.data.local.entities.DeferredBlockerType
import com.example.data.local.entities.MeasurementEntity
import com.example.data.local.entities.OrderEntity
import com.example.data.local.entities.PaymentEntity
import com.example.data.local.entities.SyncBootstrapProgressEntity
import com.example.data.local.entities.SyncConflictEntity
import com.example.data.local.entities.SyncDeferredDocumentEntity
import com.example.data.local.entities.SyncOutboxEntity
import com.example.data.local.repository.DeviceSyncRepository
import com.example.data.local.repository.ShopRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DurableBootstrapAndDeferredSyncTest {

  private lateinit var context: Context
  private lateinit var db: DarziDatabase
  private lateinit var shopRepo: ShopRepository
  private lateinit var deviceSyncRepo: DeviceSyncRepository
  private lateinit var remoteApplier: SyncRemoteApplier
  private lateinit var shopId: String
  private lateinit var deviceId: String

  private val sampleSnapshotJson = SnapshotJson.encodeMeasurement(
    MeasurementSnapshot(
      kameezLambai = 41.0,
      tera = 18.0,
      bazu = 24.0,
      chati = 42.0,
      kamar = 38.0,
      gheraDaman = 42.0,
      galaCollar = 16.0,
      cuff = 9.0,
      shalwarLambai = 39.0,
      paincha = 7.5,
      gheraAsan = 16.0,
    ),
  )
  private val sampleStyleJson = SnapshotJson.encodeStyle(
    StyleSnapshot(
      neckStyle = NeckStyle.BAN,
      damanStyle = DamanStyle.GOL,
      pocketStyle = PocketStyle.FRONT,
      sleeveStyle = SleeveStyle.PLAIN,
      silaiStyle = SilaiStyle.SINGLE,
    ),
  )

  @Before
  fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    db = Room.inMemoryDatabaseBuilder(context, DarziDatabase::class.java)
      .allowMainThreadQueries()
      .build()
    shopRepo = ShopRepository(db)
    deviceSyncRepo = DeviceSyncRepository(db)
    remoteApplier = SyncRemoteApplier(db)
    runBlocking {
      shopRepo.ensureDefaultShop()
      val device = deviceSyncRepo.ensureLocalDeviceConfigForUser(
        userUid = "owner_1",
        shopId = "shop_1",
        userRole = ShopUserRole.OWNER,
      )
      deviceSyncRepo.updateDeviceAuthorization(
        deviceId = device.deviceId,
        shopId = "shop_1",
        deviceName = "Owner Phone",
        deviceRole = "PHONE",
        status = DeviceRegistrationStatus.AUTHORIZED,
        userUid = "owner_1",
        userRole = ShopUserRole.OWNER.name,
      )
      deviceId = device.deviceId
      shopId = ShopRepository.DEFAULT_SHOP_ID
    }
  }

  @After
  fun tearDown() {
    remoteApplier.beforeCursorPersistTestHook = null
    db.close()
  }

  private fun customer(id: String, updatedAt: Long = 10_000L) = CustomerEntity(
    customerId = id,
    shopId = shopId,
    name = "Customer $id",
    phone = "0300-1111111",
    normalizedPhone = "03001111111",
    notes = "",
    createdAt = updatedAt,
    updatedAt = updatedAt,
    version = 1L,
    lastModifiedByDevice = "remote_dev",
  )

  private fun measurement(id: String, customerId: String, updatedAt: Long) = MeasurementEntity(
    measurementId = id,
    customerId = customerId,
    label = "Standard",
    isCurrent = true,
    kameezLambai = 40.0,
    tera = 18.0,
    bazu = 24.0,
    chati = 41.0,
    kamar = 38.0,
    gheraDaman = 42.0,
    galaCollar = 16.0,
    cuff = 9.0,
    shalwarLambai = 39.0,
    paincha = 7.5,
    gheraAsan = 16.0,
    neckStyle = NeckStyle.BAN,
    damanStyle = DamanStyle.GOL,
    pocketStyles = setOf(PocketStyle.FRONT),
    sleeveStyle = SleeveStyle.PLAIN,
    silaiStyles = setOf(SilaiStyle.SINGLE),
    createdAt = updatedAt,
    updatedAt = updatedAt,
    version = 1L,
    lastModifiedByDevice = "remote_dev",
  )

  private fun order(id: String, customerId: String, updatedAt: Long) = OrderEntity(
    orderId = id,
    shopId = shopId,
    customerId = customerId,
    orderNumber = 1001,
    suitCount = 1,
    deliveryDate = updatedAt + 86_400_000L,
    totalAmountPkr = 3000L,
    paidAmountPkr = 500L,
    remainingAmountPkr = 2500L,
    orderStatus = OrderStatus.PENDING,
    paymentStatus = PaymentStatus.PARTIAL,
    measurementSnapshotJson = sampleSnapshotJson,
    styleSnapshotJson = sampleStyleJson,
    createdAt = updatedAt,
    updatedAt = updatedAt,
    version = 1L,
    lastModifiedByDevice = "remote_dev",
  )

  private fun payment(id: String, orderId: String, createdAt: Long) = PaymentEntity(
    paymentId = id,
    orderId = orderId,
    amountPkr = 500L,
    paymentMethod = PaymentMethod.CASH,
    note = "Advance",
    createdAt = createdAt,
    deviceId = "remote_dev",
  )

  @Test
  fun `durable deferral advances cursor only when deferred row commits in same transaction`() = runBlocking {
    remoteApplier.applyRemoteCustomers(listOf(customer("c_ok", 10_000L)))

    val mOk = measurement("m_ok", "c_ok", 10_000L)
    val mMissing = measurement("m_missing", "c_absent", 20_000L)
    val mLater = measurement("m_later", "c_ok", 30_000L)
    val serverMap = mapOf(
      "m_ok" to 10_000L,
      "m_missing" to 20_000L,
      "m_later" to 30_000L,
    )

    var outcome = RemoteApplyBatchOutcome()
    val applied = remoteApplier.applyRemoteMeasurements(
      remoteList = listOf(mOk, mMissing, mLater),
      fetchMissingCustomers = { MissingParentFetchResult(isAuthoritative = false) },
      deviceId = deviceId,
      serverUpdatedAtById = serverMap,
      confirmEmptyCursor = true,
      shopId = "shop_1",
      persistDurableDeferrals = true,
      onBatchOutcome = { outcome = it },
    )

    assertEquals(2, applied)
    assertEquals(setOf("m_ok", "m_later"), outcome.appliedIds)
    assertEquals(setOf("m_missing"), outcome.deferredIds)

    // Cursor safely advances to 30_000L because m_missing was persisted atomically in sync_deferred_documents
    assertEquals(30_000L, db.deviceSyncDao().getSyncMetadata(deviceId)?.lastPulledMeasurements)
    val deferredRows = db.syncDeferredDao().getByChildIds(deviceId, "shop_1", "measurements", listOf("m_missing"))
    assertEquals(1, deferredRows.size)
    assertEquals(DeferredBlockerType.PARENT_ENTITY, deferredRows.first().blockerType)
    assertEquals("customers", deferredRows.first().blockerCollection)
    assertEquals("c_absent", deferredRows.first().blockerId)
    assertEquals(DeferredBlockerReason.MISSING_PARENT, deferredRows.first().reason)
    assertEquals(1, db.syncDeferredDao().observeDistinctDeferredCount(deviceId, "shop_1").first())

    // Legacy safety fallback (persistDurableDeferrals = false) MUST still pin strictly before the deferred item (40_000L)
    val mMissing2 = measurement("m_missing_2", "c_absent_2", 40_000L)
    val mAfter = measurement("m_after", "c_ok", 50_000L)
    remoteApplier.applyRemoteMeasurements(
      remoteList = listOf(mMissing2, mAfter),
      fetchMissingCustomers = { MissingParentFetchResult(isAuthoritative = false) },
      deviceId = deviceId,
      serverUpdatedAtById = mapOf("m_missing_2" to 40_000L, "m_after" to 50_000L),
      confirmEmptyCursor = false,
      persistDurableDeferrals = false,
    )
    assertEquals(39_999L, db.deviceSyncDao().getSyncMetadata(deviceId)?.lastPulledMeasurements)
  }

  @Test
  fun `transaction crash hook rolls back entities, durable deferrals, bootstrap checkpoint, and pull cursor atomically`() = runBlocking {
    remoteApplier.applyRemoteCustomers(listOf(customer("c_ok", 10_000L)))

    val checkpoint = SyncBootstrapProgressEntity(
      deviceId = deviceId,
      shopId = "shop_1",
      collection = "measurements",
      strategy = "ORDERED_UPDATED_AT",
      status = BootstrapProgressStatus.IN_PROGRESS,
      resumeUpdatedAtMillis = 30_000L,
      lastDocumentId = "m_later",
      pageNumber = 1,
      bootstrapStartedAt = 9_000L,
      updatedAt = 31_000L,
    )

    remoteApplier.beforeCursorPersistTestHook = {
      throw IllegalStateException("Simulated crash before commit")
    }

    val crashThrown = runCatching {
      remoteApplier.applyRemoteMeasurements(
        remoteList = listOf(
          measurement("m_ok", "c_ok", 10_000L),
          measurement("m_missing", "c_absent", 20_000L),
        ),
        fetchMissingCustomers = { MissingParentFetchResult(isAuthoritative = false) },
        deviceId = deviceId,
        serverUpdatedAtById = mapOf("m_ok" to 10_000L, "m_missing" to 20_000L),
        confirmEmptyCursor = true,
        shopId = "shop_1",
        persistDurableDeferrals = true,
        bootstrapCheckpointBuilder = { _, _ -> checkpoint },
      )
    }.isFailure

    assertTrue(crashThrown)
    assertNull(db.measurementDao().getById("m_ok"))
    assertTrue(db.syncDeferredDao().getAllForDeviceShop(deviceId, "shop_1").isEmpty())
    assertNull(db.syncBootstrapDao().getProgress(deviceId, "shop_1", "measurements"))
    assertNull(db.deviceSyncDao().getSyncMetadata(deviceId)?.lastPulledMeasurements)
  }

  @Test
  fun `multi-blocker order waits for both missing customer and active outbox or unresolved conflict before clearing`() = runBlocking {
    val activeOutbox = SyncOutboxEntity(
      eventId = "evt_ord_1",
      entityType = SyncEntityType.ORDER,
      entityId = "ord_1",
      operation = SyncOperation.UPDATE,
      payloadJson = "{}",
      createdAt = 10_000L,
      syncStatus = SyncStatus.PENDING,
    )
    db.syncOutboxDao().enqueue(activeOutbox)

    remoteApplier.applyRemoteOrders(
      remoteList = listOf(order("ord_1", "c_missing", 20_000L)),
      fetchMissingCustomers = { MissingParentFetchResult(isAuthoritative = false) },
      deviceId = deviceId,
      serverUpdatedAtById = mapOf("ord_1" to 20_000L),
      confirmEmptyCursor = true,
      shopId = "shop_1",
      persistDurableDeferrals = true,
    )

    val bothBlockers = db.syncDeferredDao().getByChildIds(deviceId, "shop_1", "orders", listOf("ord_1"))
    assertEquals(2, bothBlockers.size)
    assertEquals(
      setOf(DeferredBlockerType.PARENT_ENTITY, DeferredBlockerType.OUTBOX_ENTITY),
      bothBlockers.map { it.blockerType }.toSet(),
    )

    remoteApplier.applyRemoteCustomers(listOf(customer("c_missing", 25_000L)))
    val planAfterParent = DeferredRetryPlanner.evaluateEligibility(
      rows = bothBlockers,
      localCustomerIds = setOf("c_missing"),
      localOrderIds = emptySet(),
      activeOutboxKeys = db.syncOutboxDao().getActiveEntityKeys().toSet(),
      unresolvedConflictKeys = db.deviceSyncDao().getUnresolvedConflictEntityKeys().toSet(),
      nowMillis = 30_000L,
      trigger = DeferredRetryTrigger.PARENT_ARRIVED,
      filter = DeferredTargetFilter(blockerCollection = "customers", blockerIds = setOf("c_missing")),
    )
    assertTrue(planAfterParent.readyChildIdsByCollection.isEmpty())
    assertEquals(1, planAfterParent.resolvedBlockerRows.size)
    db.syncDeferredDao().deleteSpecificBlocker(
      deviceId = deviceId,
      shopId = "shop_1",
      childCollection = "orders",
      childDocumentId = "ord_1",
      blockerType = DeferredBlockerType.PARENT_ENTITY,
      blockerCollection = "customers",
      blockerId = "c_missing",
    )

    db.syncOutboxDao().updateStatus("evt_ord_1", SyncStatus.CONFLICT, "Conflict")
    db.deviceSyncDao().upsertConflict(
      SyncConflictEntity(
        conflictId = "conf_ord_1",
        entityType = SyncEntityType.ORDER,
        entityId = "ord_1",
        localPayloadJson = "{}",
        remotePayloadJson = "{}",
        localVersion = 2L,
        remoteVersion = 2L,
        detectedAt = 31_000L,
      ),
    )
    val remainingRows = db.syncDeferredDao().getByChildIds(deviceId, "shop_1", "orders", listOf("ord_1"))
    assertEquals(1, remainingRows.size)
    val planWithConflict = DeferredRetryPlanner.evaluateEligibility(
      rows = remainingRows,
      localCustomerIds = setOf("c_missing"),
      localOrderIds = emptySet(),
      activeOutboxKeys = db.syncOutboxDao().getActiveEntityKeys().toSet(),
      unresolvedConflictKeys = db.deviceSyncDao().getUnresolvedConflictEntityKeys().toSet(),
      nowMillis = 32_000L,
      trigger = DeferredRetryTrigger.MANUAL_SYNC,
    )
    assertTrue(planWithConflict.readyChildIdsByCollection.isEmpty())

    db.deviceSyncDao().markConflictResolved("conf_ord_1", 33_000L)
    db.syncOutboxDao().updateStatus("evt_ord_1", SyncStatus.SYNCED, null)
    val planReady = DeferredRetryPlanner.evaluateEligibility(
      rows = remainingRows,
      localCustomerIds = setOf("c_missing"),
      localOrderIds = emptySet(),
      activeOutboxKeys = db.syncOutboxDao().getActiveEntityKeys().toSet(),
      unresolvedConflictKeys = db.deviceSyncDao().getUnresolvedConflictEntityKeys().toSet(),
      nowMillis = 34_000L,
      trigger = DeferredRetryTrigger.CONFLICT_RESOLVED,
      filter = DeferredTargetFilter(outboxEntityType = SyncEntityType.ORDER, outboxEntityId = "ord_1"),
    )
    assertEquals(listOf("ord_1"), planReady.readyChildIdsByCollection["orders"])

    remoteApplier.applyRemoteOrders(
      remoteList = listOf(order("ord_1", "c_missing", 20_000L)),
      deviceId = deviceId,
      serverUpdatedAtById = mapOf("ord_1" to 20_000L),
      onCursorDecision = { _, _ -> null },
      shopId = "shop_1",
      persistDurableDeferrals = true,
    )
    assertNotNull(db.orderDao().getById("ord_1"))
    assertTrue(db.syncDeferredDao().getAllForDeviceShop(deviceId, "shop_1").isEmpty())
  }

  @Test
  fun `applyRemotePayments fetches missing parent order with durable customer deferral without mutating orders pull cursor`() = runBlocking {
    val fetchedMissingOrder = order("ord_trans", "c_missing_cust", 45_000L)
    val p1 = payment("pay_1", "ord_trans", 50_000L)

    remoteApplier.applyRemotePayments(
      remoteList = listOf(p1),
      fetchMissingOrders = { MissingParentFetchResult(fetched = listOf(fetchedMissingOrder), isAuthoritative = false) },
      fetchMissingCustomers = { MissingParentFetchResult(isAuthoritative = false) },
      deviceId = deviceId,
      serverUpdatedAtById = mapOf("pay_1" to 50_000L),
      confirmEmptyCursor = true,
      shopId = "shop_1",
      persistDurableDeferrals = true,
    )

    val allDeferred = db.syncDeferredDao().getAllForDeviceShop(deviceId, "shop_1")
    assertEquals(2, allDeferred.size)
    assertTrue(allDeferred.any { it.childCollection == "orders" && it.childDocumentId == "ord_trans" && it.blockerId == "c_missing_cust" })
    assertTrue(allDeferred.any { it.childCollection == "payments" && it.childDocumentId == "pay_1" && it.blockerId == "ord_trans" })

    // Payments pull cursor advances safely, while ORDERS pull cursor MUST remain null (not skipped ahead!)
    val meta = db.deviceSyncDao().getSyncMetadata(deviceId)!!
    assertEquals(50_000L, meta.lastPulledPayments)
    assertNull(meta.lastPulledOrders)
  }

  @Test
  fun `authoritative missing parent skips orphan without creating deferred row`() = runBlocking {
    var outcome = RemoteApplyBatchOutcome()
    val mOrphan = measurement("m_orphan", "c_deleted", 20_000L)
    remoteApplier.applyRemoteMeasurements(
      remoteList = listOf(mOrphan),
      fetchMissingCustomers = { missingIds ->
        MissingParentFetchResult(confirmedMissingIds = missingIds.toSet(), isAuthoritative = true)
      },
      deviceId = deviceId,
      serverUpdatedAtById = mapOf("m_orphan" to 20_000L),
      confirmEmptyCursor = true,
      shopId = "shop_1",
      persistDurableDeferrals = true,
      onBatchOutcome = { outcome = it },
    )

    assertTrue(outcome.deferredIds.isEmpty())
    assertEquals(setOf("m_orphan"), outcome.skippedOrphanIds)
    assertTrue(db.syncDeferredDao().getAllForDeviceShop(deviceId, "shop_1").isEmpty())
    assertEquals(20_000L, db.deviceSyncDao().getSyncMetadata(deviceId)?.lastPulledMeasurements)
  }

  @Test
  fun `bootstrap checkpoint dao supports ordered, docId, catchup resume, and completion transitions`() = runBlocking {
    val dao = db.syncBootstrapDao()
    val orderedPage1 = SyncBootstrapProgressEntity(
      deviceId = deviceId,
      shopId = "shop_1",
      collection = "customers",
      strategy = BootstrapScanStrategy.ORDERED_UPDATED_AT.name,
      status = BootstrapProgressStatus.IN_PROGRESS,
      resumeUpdatedAtMillis = 15_000L,
      lastDocumentId = "c_400",
      pageNumber = 1,
      bootstrapStartedAt = 10_000L,
      updatedAt = 15_500L,
    )
    dao.upsert(orderedPage1)

    val resumedOrdered = dao.getProgress(deviceId, "shop_1", "customers")!!
    assertEquals(BootstrapProgressStatus.IN_PROGRESS, resumedOrdered.status)
    assertEquals(15_000L, resumedOrdered.resumeUpdatedAtMillis)
    assertEquals("c_400", resumedOrdered.lastDocumentId)

    val docIdCatchup = SyncBootstrapProgressEntity(
      deviceId = deviceId,
      shopId = "shop_1",
      collection = "measurements",
      strategy = BootstrapScanStrategy.PAGINATED_DOCUMENT_ID.name,
      status = BootstrapProgressStatus.CATCH_UP,
      lastDocumentId = "m_3200",
      pageNumber = 8,
      bootstrapStartedAt = 100_000L,
      catchupWatermark = 90_000L,
      resumeUpdatedAtMillis = 95_000L,
      updatedAt = 105_000L,
    )
    dao.upsert(docIdCatchup)

    val resumedCatchup = dao.getProgress(deviceId, "shop_1", "measurements")!!
    assertEquals(BootstrapProgressStatus.CATCH_UP, resumedCatchup.status)
    assertEquals(90_000L, resumedCatchup.catchupWatermark)
    assertEquals(95_000L, resumedCatchup.resumeUpdatedAtMillis)

    dao.upsert(
      resumedCatchup.copy(
        status = BootstrapProgressStatus.COMPLETED,
        resumeUpdatedAtMillis = 110_000L,
        updatedAt = 110_500L,
      ),
    )
    val completed = dao.getProgress(deviceId, "shop_1", "measurements")!!
    assertEquals(BootstrapProgressStatus.COMPLETED, completed.status)
    assertEquals(110_000L, completed.resumeUpdatedAtMillis)

    val observed = dao.observeProgressForDeviceShop(deviceId, "shop_1").first()
    assertEquals(2, observed.size)
  }

  @Test
  fun `reconcile preserves firstSeenAt and backoff attemptCount while clearing resolved child rows`() = runBlocking {
    val existing = SyncDeferredDocumentEntity(
      deviceId = deviceId,
      shopId = "shop_1",
      childCollection = "measurements",
      childDocumentId = "m_retry",
      blockerType = DeferredBlockerType.PARENT_ENTITY,
      blockerCollection = "customers",
      blockerId = "c_missing",
      reason = DeferredBlockerReason.MISSING_PARENT,
      remoteUpdatedAt = 50_000L,
      firstSeenAt = 1_234L,
      lastAttemptAt = 5_000L,
      nextAttemptAt = 20_000L,
      attemptCount = 3,
      lastError = "Network timeout",
    )
    db.syncDeferredDao().upsertAll(listOf(existing))

    remoteApplier.applyRemoteMeasurements(
      remoteList = listOf(measurement("m_retry", "c_missing", 50_000L)),
      fetchMissingCustomers = { MissingParentFetchResult(isAuthoritative = false) },
      deviceId = deviceId,
      serverUpdatedAtById = mapOf("m_retry" to 50_000L),
      onCursorDecision = { _, _ -> null },
      shopId = "shop_1",
      persistDurableDeferrals = true,
    )
    val preserved = db.syncDeferredDao().getByChildIds(deviceId, "shop_1", "measurements", listOf("m_retry")).single()
    assertEquals(1_234L, preserved.firstSeenAt)
    assertEquals(3, preserved.attemptCount)
    assertEquals(20_000L, preserved.nextAttemptAt)
    assertEquals("Network timeout", preserved.lastError)

    val byBlocker = db.syncDeferredDao().getByBlockers(
      deviceId = deviceId,
      shopId = "shop_1",
      blockerType = DeferredBlockerType.PARENT_ENTITY,
      blockerCollection = "customers",
      blockerIds = listOf("c_missing"),
    )
    assertEquals(listOf("m_retry"), byBlocker.map { it.childDocumentId })
    assertFalse(db.syncDeferredDao().observeNextRetryAt(deviceId, "shop_1").first() == null)

    remoteApplier.applyRemoteCustomers(listOf(customer("c_missing", 60_000L)))
    remoteApplier.applyRemoteMeasurements(
      remoteList = listOf(measurement("m_retry", "c_missing", 50_000L)),
      deviceId = deviceId,
      serverUpdatedAtById = mapOf("m_retry" to 50_000L),
      onCursorDecision = { _, _ -> null },
      shopId = "shop_1",
      persistDurableDeferrals = true,
    )
    assertTrue(db.syncDeferredDao().getAllForDeviceShop(deviceId, "shop_1").isEmpty())
    assertNull(db.syncDeferredDao().observeNextRetryAt(deviceId, "shop_1").first())
  }
}
