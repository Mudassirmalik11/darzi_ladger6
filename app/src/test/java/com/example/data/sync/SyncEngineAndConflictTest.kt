package com.example.data.sync

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.MainActivity
import com.example.app.TailorApp
import com.example.core.model.DamanStyle
import com.example.core.model.DeviceRegistrationStatus
import com.example.core.model.MeasurementSnapshot
import com.example.core.model.NeckStyle
import com.example.core.model.OrderStatus
import com.example.core.model.PaymentMethod
import com.example.core.model.PocketStyle
import com.example.core.model.SilaiStyle
import com.example.core.model.SleeveStyle
import com.example.core.model.StyleSnapshot
import com.example.core.model.SyncEntityType
import com.example.core.model.SyncOperation
import com.example.core.model.SyncStatus
import com.example.data.local.database.DarziDatabase
import com.example.data.local.entities.CustomerEntity
import com.example.data.local.entities.MeasurementEntity
import com.example.data.local.entities.SyncOutboxEntity
import com.example.data.local.repository.CustomerRepository
import com.example.data.local.repository.DeviceSyncRepository
import com.example.data.local.repository.OrderRepository
import com.example.data.local.repository.ShopRepository
import com.example.testing.AuthorizedShopTestRule
import com.example.testing.FakeAuthSessionProvider
import com.example.testing.FakeConnectivityMonitor
import com.example.data.remote.AuthUser
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.firestore.FirebaseFirestore
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SyncEngineAndConflictTest {

  private data class RecordedSyncBatch(
    val syncMode: SyncMode,
    val readsCount: Long,
    val collection: String,
    val userRole: String,
    val deviceName: String,
  )

  private data class RecordedShopAction(
    val entityType: LedgerEntityType,
    val operation: LedgerOperation,
    val userRole: String,
  )

  private lateinit var context: Context
  private lateinit var db: DarziDatabase
  private lateinit var shopRepo: ShopRepository
  private lateinit var customerRepo: CustomerRepository
  private lateinit var orderRepo: OrderRepository
  private lateinit var deviceSyncRepo: DeviceSyncRepository
  private lateinit var connectivity: FakeConnectivityMonitor
  private lateinit var authProvider: FakeAuthSessionProvider
  private lateinit var syncEngine: SyncEngine
  private val recordedTelemetry = mutableListOf<RecordedSyncBatch>()
  private val recordedShopActions = mutableListOf<RecordedShopAction>()

  private val testTelemetryLogger = object : SyncTelemetryLogger {
    override fun logFirestoreSyncBatch(
      syncMode: SyncMode,
      readsCount: Long,
      collection: String,
      userRole: String,
      deviceName: String,
    ) {
      recordedTelemetry.add(RecordedSyncBatch(syncMode, readsCount, collection, userRole, deviceName))
    }

    override fun logShopLedgerAction(
      entityType: LedgerEntityType,
      operation: LedgerOperation,
      userRole: String,
    ) {
      recordedShopActions.add(RecordedShopAction(entityType, operation, userRole))
    }
  }

  @Before
  fun setUp() {
    recordedTelemetry.clear()
    recordedShopActions.clear()
    context = ApplicationProvider.getApplicationContext()
    if (FirebaseApp.getApps(context).isEmpty()) {
      FirebaseApp.initializeApp(
        context,
        FirebaseOptions.Builder()
          .setProjectId("demo-no-project")
          .setApplicationId("1:1234567890:android:test")
          .setApiKey("test-api-key")
          .build(),
      )
    }
    db = Room.inMemoryDatabaseBuilder(context, DarziDatabase::class.java)
      .allowMainThreadQueries()
      .build()
    shopRepo = ShopRepository(db)
    customerRepo = CustomerRepository(db, shopRepo, testTelemetryLogger)
    orderRepo = OrderRepository(db, shopRepo, testTelemetryLogger)
    deviceSyncRepo = DeviceSyncRepository(db)
    connectivity = FakeConnectivityMonitor(initialOnline = false)
    authProvider = FakeAuthSessionProvider(AuthUser("shop_uid", "Owner", "owner@darzi.pk"))
    syncEngine = SyncEngine(
      database = db,
      db = FirebaseFirestore.getInstance(),
      authSessionProvider = authProvider,
      connectivityMonitor = connectivity,
      deviceSyncRepository = deviceSyncRepo,
      shopRepository = shopRepo,
      orderRepository = orderRepo,
      telemetryLogger = testTelemetryLogger,
    )
  }

  @After
  fun tearDown() {
    syncEngine.stopRealtimeSync()
    db.close()
  }

  @Test
  fun `exponential backoff scales cleanly and caps at 15 minutes`() {
    assertEquals(5_000L, ConflictResolver.computeBackoffMillis(0))
    assertEquals(15_000L, ConflictResolver.computeBackoffMillis(1))
    assertEquals(45_000L, ConflictResolver.computeBackoffMillis(2))
    assertEquals(135_000L, ConflictResolver.computeBackoffMillis(3))
    assertEquals(405_000L, ConflictResolver.computeBackoffMillis(4))
    assertEquals(900_000L, ConflictResolver.computeBackoffMillis(5))
    assertEquals(900_000L, ConflictResolver.computeBackoffMillis(10))
  }

  @Test
  fun `concurrent multi-device edit detection triggers only on differing device with newer base`() {
    // Same device retrying or sequential update -> no conflict
    assertFalse(
      ConflictResolver.hasConcurrentUpdateConflict(
        localVersion = 3L,
        localDeviceId = "phone-1",
        remoteVersion = 3L,
        remoteDeviceId = "phone-1",
      ),
    )

    // Tablet edited from v1 -> v2 cleanly while cloud still on v1 -> no conflict
    assertFalse(
      ConflictResolver.hasConcurrentUpdateConflict(
        localVersion = 2L,
        localDeviceId = "tablet-1",
        remoteVersion = 1L,
        remoteDeviceId = "phone-1",
      ),
    )

    // Tablet edited from v1 -> v2 offline, while phone already pushed v2 -> conflict!
    assertTrue(
      ConflictResolver.hasConcurrentUpdateConflict(
        localVersion = 2L,
        localDeviceId = "tablet-1",
        remoteVersion = 2L,
        remoteDeviceId = "phone-1",
      ),
    )
  }

  @Test
  fun `SyncMappers omit DocumentId field and maintain Firestore rule parity including cuff zero`() = runBlocking {
    val customer = customerRepo.createCustomer(
      name = "Imran Siddiqui",
      rawPhone = "0300-1122334",
      notes = "Regular fit",
      deviceId = "phone-1",
    ).getOrThrow()

    val customerMap = SyncMappers.customerToCreateMap("shop_uid", customer)
    assertFalse(customerMap.containsKey("id"))
    assertEquals("shop_uid", customerMap["ownerUid"])
    assertEquals(false, customerMap["deleted"])

    val meas = customerRepo.saveMeasurement(
      customerId = customer.customerId,
      snapshot = MeasurementSnapshot(
        kameezLambai = 40.0,
        tera = 18.0,
        bazu = 24.0,
        chati = 41.0,
        kamar = 37.0,
        gheraDaman = 42.0,
        galaCollar = 16.0,
        cuff = 0.0,
        shalwarLambai = 39.0,
        paincha = 7.5,
        gheraAsan = 15.5,
      ),
      neckStyle = NeckStyle.COLLAR_NOK_PATTI,
      damanStyle = DamanStyle.GOL,
      pocketStyles = setOf(PocketStyle.TWO_SIDE),
      sleeveStyle = SleeveStyle.PLAIN,
      silaiStyles = setOf(SilaiStyle.SINGLE, SilaiStyle.KAMANDO_DHAGA),
      deviceId = "phone-1",
    ).getOrThrow()

    val measMap = SyncMappers.measurementToCreateMap("shop_uid", meas)
    assertFalse(measMap.containsKey("id"))
    assertEquals(0.0, measMap["cuff"])
    assertEquals(true, measMap["currentFlag"])
    assertEquals("COLLAR_NOK_PATTI", measMap["neckStyle"])
    assertEquals("SINGLE,KAMANDO_DHAGA", measMap["silaiStyle"])

    val order = orderRepo.createOrder(
      customerId = customer.customerId,
      suitCount = 1,
      deliveryDateMillis = 123_456_789L,
      totalAmountPkr = 4500L,
      initialAdvancePkr = 1500L,
      initialPaymentMethod = PaymentMethod.CASH,
      measurementSnapshot = meas.toMeasurementSnapshot(),
      styleSnapshot = meas.toStyleSnapshot(),
      deviceId = "phone-1",
    ).getOrThrow()

    val orderCreateMap = SyncMappers.orderToCreateMap("shop_uid", order)
    assertFalse(orderCreateMap.containsKey("id"))
    assertFalse(orderCreateMap.containsKey("orderNumber")) // null orderNumber omitted cleanly
    assertEquals(1500L, orderCreateMap["paidAmountPkr"])
    assertEquals(3000L, orderCreateMap["remainingAmountPkr"])
    val orderStyleMap = orderCreateMap["styleSnapshot"] as Map<*, *>
    assertEquals("COLLAR_NOK_PATTI", orderStyleMap["neckStyle"])
    assertEquals("SINGLE,KAMANDO_DHAGA", orderStyleMap["silaiStyle"])

    val detailUpdateMap = SyncMappers.orderDetailsUpdateMap(
      entity = order.copy(orderNumber = 1005, orderStatus = OrderStatus.READY),
      includeOrderNumber = true,
    )
    assertEquals(1005L, detailUpdateMap["orderNumber"])
    assertEquals("READY", detailUpdateMap["orderStatus"])
    assertFalse(detailUpdateMap.containsKey("paidAmountPkr"))

    val payment = db.paymentDao().getPaymentsForOrder(order.orderId).single()
    val paymentMap = SyncMappers.paymentToCreateMap("shop_uid", payment)
    assertFalse(paymentMap.containsKey("id"))
    assertTrue(paymentMap.containsKey("createdAt"))
    assertTrue(paymentMap.containsKey("updatedAt"))
  }

  @Test
  fun `resolveConflict KEEP_LOCAL bumps version and re-queues outbox, USE_CLOUD applies remote cleanly`(): Unit = runBlocking {
    val device = deviceSyncRepo.ensureLocalDeviceConfig()
    deviceSyncRepo.updateDeviceAuthorization(
      deviceId = device.deviceId,
      shopId = "shop_uid",
      deviceName = "Counter Tablet",
      deviceRole = "TABLET",
      status = DeviceRegistrationStatus.AUTHORIZED,
      registeredAtMillis = 1000L,
    )

    // Case 1: KEEP_LOCAL
    val cust1 = customerRepo.createCustomer("Local Name", "0300-4445566", deviceId = device.deviceId).getOrThrow()
    val updatedLocal = customerRepo.updateCustomer(
      customerId = cust1.customerId,
      name = "Updated Local Name",
      rawPhone = "0300-4445566",
      notes = "Keep local note",
      deviceId = device.deviceId,
    ).getOrThrow()
    val remoteVersion = updatedLocal.copy(
      name = "Cloud Name",
      version = 3L,
      lastModifiedByDevice = "other-device",
    )
    val conflict1 = ConflictResolver.createCustomerConflict(updatedLocal, remoteVersion)
    db.deviceSyncDao().upsertConflict(conflict1)

    val outboxEvents1 = db.syncOutboxDao().getAllEvents().filter { it.entityId == cust1.customerId }
    db.syncOutboxDao().markConflict(outboxEvents1.last().eventId, "Concurrent edit")

    syncEngine.resolveConflict(conflict1.conflictId, ConflictResolutionChoice.KEEP_LOCAL).getOrThrow()

    val savedAfterKeepLocal = db.customerDao().getById(cust1.customerId)!!
    assertEquals("Updated Local Name", savedAfterKeepLocal.name)
    assertEquals(4L, savedAfterKeepLocal.version) // max(2, 3) + 1
    assertTrue(db.deviceSyncDao().getConflictById(conflict1.conflictId)?.resolved == true)
    val resetEvent = db.syncOutboxDao().getAllEvents().first { it.eventId == outboxEvents1.last().eventId }
    assertEquals(SyncStatus.PENDING, resetEvent.syncStatus)

    // Case 2: USE_CLOUD
    val cust2 = customerRepo.createCustomer("Phone Draft", "0321-9988771", deviceId = device.deviceId).getOrThrow()
    val remoteWins = cust2.copy(
      name = "Cloud Authoritative Name",
      notes = "Edited on Phone",
      version = 5L,
      lastModifiedByDevice = "other-phone",
    )
    val conflict2 = ConflictResolver.createCustomerConflict(cust2, remoteWins)
    db.deviceSyncDao().upsertConflict(conflict2)
    val outbox2 = db.syncOutboxDao().getAllEvents().last { it.entityId == cust2.customerId }
    db.syncOutboxDao().markConflict(outbox2.eventId, "Concurrent edit")

    syncEngine.resolveConflict(conflict2.conflictId, ConflictResolutionChoice.USE_CLOUD).getOrThrow()

    val savedAfterCloud = db.customerDao().getById(cust2.customerId)!!
    assertEquals("Cloud Authoritative Name", savedAfterCloud.name)
    assertEquals(5L, savedAfterCloud.version)
    val syncedEvent = db.syncOutboxDao().getAllEvents().first { it.eventId == outbox2.eventId }
    assertEquals(SyncStatus.SYNCED, syncedEvent.syncStatus)
    assertTrue(db.deviceSyncDao().observeUnresolvedConflicts().first().isEmpty())
  }

  @Test
  fun `outbox recovers wedged IN_PROGRESS rows and sorts parent dependencies before LIMIT`() = runBlocking {
    val baseTime = 1_000_000L
    // Enqueue measurement & payment with OLDER createdAt than shop & customer to verify SQL priority overrides createdAt
    db.syncOutboxDao().enqueueAll(
      listOf(
        com.example.data.local.entities.SyncOutboxEntity(
          eventId = "ev_meas",
          entityType = SyncEntityType.MEASUREMENT,
          entityId = "m1",
          operation = com.example.core.model.SyncOperation.CREATE,
          payloadJson = "{}",
          syncStatus = SyncStatus.IN_PROGRESS,
          createdAt = baseTime,
        ),
        com.example.data.local.entities.SyncOutboxEntity(
          eventId = "ev_cust",
          entityType = SyncEntityType.CUSTOMER,
          entityId = "c1",
          operation = com.example.core.model.SyncOperation.CREATE,
          payloadJson = "{}",
          syncStatus = SyncStatus.FAILED,
          nextRetryAt = baseTime + 60_000L,
          createdAt = baseTime + 10L,
        ),
        com.example.data.local.entities.SyncOutboxEntity(
          eventId = "ev_shop",
          entityType = SyncEntityType.SHOP,
          entityId = "s1",
          operation = com.example.core.model.SyncOperation.UPDATE,
          payloadJson = "{}",
          syncStatus = SyncStatus.IN_PROGRESS,
          createdAt = baseTime + 20L,
        ),
      ),
    )

    db.syncOutboxDao().resetStaleInProgress()
    db.syncOutboxDao().resetFailedForImmediateRetry(baseTime)

    val ordered = db.syncOutboxDao().getReadyEvents(nowMillis = baseTime, limit = 2)
    assertEquals(listOf(SyncEntityType.SHOP, SyncEntityType.CUSTOMER), ordered.map { it.entityType })

    db.syncOutboxDao().markInProgressBatch(listOf("ev_shop", "ev_cust"))
    assertEquals(3, db.syncOutboxDao().observePendingCount().first())
    db.syncOutboxDao().markSyncedBatch(listOf("ev_shop", "ev_cust"))
    assertEquals(1, db.syncOutboxDao().observePendingCount().first())
    assertEquals(SyncEntityType.MEASUREMENT, db.syncOutboxDao().getReadyEvents(baseTime, 10).single().entityType)
  }

  @Test
  fun `outbox coalescing, retry schedule, and unresolved parent create queries behave accurately`() = runBlocking {
    val base = 2_000_000L
    db.syncOutboxDao().enqueueAll(
      listOf(
        com.example.data.local.entities.SyncOutboxEntity(
          eventId = "o1_create",
          entityType = SyncEntityType.ORDER,
          entityId = "order-1",
          operation = com.example.core.model.SyncOperation.CREATE,
          payloadJson = "{}",
          syncStatus = SyncStatus.FAILED,
          nextRetryAt = base + 5_000L,
          createdAt = base,
        ),
        com.example.data.local.entities.SyncOutboxEntity(
          eventId = "o1_update",
          entityType = SyncEntityType.ORDER,
          entityId = "order-1",
          operation = com.example.core.model.SyncOperation.UPDATE,
          payloadJson = "{}",
          syncStatus = SyncStatus.PENDING,
          createdAt = base + 100L,
        ),
        com.example.data.local.entities.SyncOutboxEntity(
          eventId = "c1_create",
          entityType = SyncEntityType.CUSTOMER,
          entityId = "cust-1",
          operation = com.example.core.model.SyncOperation.CREATE,
          payloadJson = "{}",
          syncStatus = SyncStatus.FAILED,
          nextRetryAt = base + 2_000L,
          createdAt = base + 50L,
        ),
      ),
    )

    assertEquals(base + 100L, db.syncOutboxDao().observeLatestPendingCreatedAt().first())
    assertEquals(base + 2_000L, db.syncOutboxDao().observeNextFailedRetryAt().first())
    assertEquals(listOf("cust-1"), db.syncOutboxDao().getEntityIdsWithUnresolvedCreate(SyncEntityType.CUSTOMER))
    assertEquals(listOf("order-1"), db.syncOutboxDao().getEntityIdsWithUnresolvedCreate(SyncEntityType.ORDER))

    // Coalescing order-1 up to o1_update marks both CREATE (FAILED) and UPDATE (PENDING) SYNCED
    db.syncOutboxDao().markSyncedForEntityUpTo(SyncEntityType.ORDER, "order-1", base + 100L)
    assertNull(db.syncOutboxDao().observeLatestPendingCreatedAt().first())
    assertTrue(db.syncOutboxDao().getEntityIdsWithUnresolvedCreate(SyncEntityType.ORDER).isEmpty())
    assertEquals(1, db.syncOutboxDao().observePendingCount().first())
  }

  @Test
  fun `saveMeasurement enqueues cloud update clearing previous isCurrent flag and applier keeps single current`() = runBlocking {
    val customer = customerRepo.createCustomer(
      name = "Bilal Ahmed",
      rawPhone = "0300-5551234",
      deviceId = "phone-1",
      nowMillis = 10_000L,
    ).getOrThrow()

    val snap = MeasurementSnapshot(
      kameezLambai = 40.0,
      tera = 18.0,
      bazu = 24.0,
      chati = 41.0,
      kamar = 37.0,
      gheraDaman = 42.0,
      galaCollar = 16.0,
      cuff = 9.0,
      shalwarLambai = 39.0,
      paincha = 7.5,
      gheraAsan = 15.5,
    )

    val m1 = customerRepo.saveMeasurement(
      customerId = customer.customerId,
      snapshot = snap,
      pocketStyle = PocketStyle.ONE_SIDE,
      deviceId = "phone-1",
      nowMillis = 11_000L,
    ).getOrThrow()

    val m2 = customerRepo.saveMeasurement(
      customerId = customer.customerId,
      snapshot = snap.copy(chati = 42.0),
      pocketStyle = PocketStyle.TWO_SIDE,
      deviceId = "phone-1",
      nowMillis = 12_000L,
    ).getOrThrow()

    val m1InDb = db.measurementDao().getById(m1.measurementId)!!
    val m2InDb = db.measurementDao().getById(m2.measurementId)!!
    assertFalse(m1InDb.isCurrent)
    assertTrue(m2InDb.isCurrent)

    val outboxForM1 = db.syncOutboxDao().getAllEvents().filter { it.entityId == m1.measurementId }
    assertEquals(2, outboxForM1.size) // CREATE (true) + UPDATE (false)
    assertEquals(com.example.core.model.SyncOperation.UPDATE, outboxForM1.last().operation)
    assertTrue(outboxForM1.last().payloadJson.contains("\"isCurrent\":false"))

    // Verify SyncRemoteApplier keeps only newest isCurrent=true when multiple arrive together
    val applier = SyncRemoteApplier(db)
    val remoteCust = customer.copy(customerId = "cust-remote", version = 1L)
    applier.applyRemoteCustomers(listOf(remoteCust))
    val rOld = m1.copy(
      measurementId = "r-old",
      customerId = "cust-remote",
      isCurrent = true,
      updatedAt = 20_000L,
      createdAt = 20_000L,
    )
    val rNew = m2.copy(
      measurementId = "r-new",
      customerId = "cust-remote",
      isCurrent = true,
      updatedAt = 25_000L,
      createdAt = 25_000L,
    )
    applier.applyRemoteMeasurements(listOf(rOld, rNew))
    assertFalse(db.measurementDao().getById("r-old")!!.isCurrent)
    assertTrue(db.measurementDao().getById("r-new")!!.isCurrent)
  }

  @Test
  fun `delta planner overlap window handles shared timestamps, empty bootstrap, and held outbox records`() {
    assertNull(DeltaSyncPlanner.computeQuerySinceMillis(null))
    assertEquals(0L, DeltaSyncPlanner.computeQuerySinceMillis(0L))
    assertEquals(0L, DeltaSyncPlanner.computeQuerySinceMillis(5_000L))
    assertEquals(90_000L, DeltaSyncPlanner.computeQuerySinceMillis(100_000L))
    assertEquals(100_000L, DeltaSyncPlanner.computeQuerySinceMillis(100_000L, overlapMs = 0L))

    // Empty server-confirmed bootstrap advances cursor from null -> 0L; offline empty cache stays null
    assertEquals(
      0L,
      DeltaSyncPlanner.computeSafeNextCursor(
        serverTsById = emptyMap(),
        heldOrDeferredIds = emptySet(),
        isEmptyServerConfirmed = true,
      ),
    )
    assertNull(
      DeltaSyncPlanner.computeSafeNextCursor(
        serverTsById = emptyMap(),
        heldOrDeferredIds = emptySet(),
        isEmptyServerConfirmed = false,
      ),
    )

    // Multiple documents sharing timestamp T=5000 advance cleanly to 5000
    assertEquals(
      5_000L,
      DeltaSyncPlanner.computeSafeNextCursor(
        serverTsById = mapOf("d1" to 5_000L, "d2" to 5_000L),
        heldOrDeferredIds = emptySet(),
        isEmptyServerConfirmed = false,
      ),
    )

    // If d2 (at 2000) is held by local outbox, cursor must not skip past d2
    assertEquals(
      1_000L,
      DeltaSyncPlanner.computeSafeNextCursor(
        serverTsById = mapOf("d1" to 1_000L, "d2" to 2_000L, "d3" to 3_000L),
        heldOrDeferredIds = setOf("d2"),
        isEmptyServerConfirmed = false,
      ),
    )
    assertEquals(
      1_999L,
      DeltaSyncPlanner.computeSafeNextCursor(
        serverTsById = mapOf("d2" to 2_000L, "d3" to 3_000L),
        heldOrDeferredIds = setOf("d2"),
        isEmptyServerConfirmed = false,
      ),
    )
  }

  @Test
  fun `failed Room transaction rolls back pull cursor and prevents skipping records`(): Unit = runBlocking {
    val device = deviceSyncRepo.ensureLocalDeviceConfig()
    val applier = SyncRemoteApplier(db)
    val cust = customerRepo.createCustomer(
      name = "Existing Client",
      rawPhone = "0300-8889900",
      deviceId = device.deviceId,
      nowMillis = 1_000L,
    ).getOrThrow()
    db.syncOutboxDao().markSyncedBatch(db.syncOutboxDao().getAllEvents().map { it.eventId })

    // Simulate a transaction failure mid-apply
    applier.beforeCursorPersistTestHook = {
      throw IllegalStateException("Simulated Room transaction crash")
    }

    val incomingRemote = cust.copy(
      customerId = "remote-cust-rollback",
      name = "Should Roll Back",
      version = 2L,
      updatedAt = 20_000L,
    )
    val failed = runCatching {
      applier.applyRemoteCustomers(
        remoteList = listOf(incomingRemote),
        deviceId = device.deviceId,
        serverUpdatedAtById = mapOf(incomingRemote.customerId to 55_000L),
      )
    }
    assertTrue(failed.isFailure)
    assertNull(db.customerDao().getById("remote-cust-rollback"))
    assertNull(db.deviceSyncDao().getSyncMetadata(device.deviceId)?.lastPulledCustomers)

    // Retry cleanly without failure -> persists entity AND advances cursor transactionally
    applier.beforeCursorPersistTestHook = null
    val appliedCount = applier.applyRemoteCustomers(
      remoteList = listOf(incomingRemote),
      deviceId = device.deviceId,
      serverUpdatedAtById = mapOf(incomingRemote.customerId to 55_000L),
    )
    assertEquals(1, appliedCount)
    assertNotNull(db.customerDao().getById("remote-cust-rollback"))
    assertEquals(55_000L, db.deviceSyncDao().getSyncMetadata(device.deviceId)?.lastPulledCustomers)

    // Duplicate delivery from overlap window is idempotent
    val duplicateApplied = applier.applyRemoteCustomers(
      remoteList = listOf(incomingRemote),
      deviceId = device.deviceId,
      serverUpdatedAtById = mapOf(incomingRemote.customerId to 55_000L),
    )
    assertEquals(0, duplicateApplied)

    // Tombstone update (deleted = true) propagates and advances cursor
    val tombstone = incomingRemote.copy(isDeleted = true, deletedAt = 60_000L, version = 3L, updatedAt = 60_000L)
    val tombstoneApplied = applier.applyRemoteCustomers(
      remoteList = listOf(tombstone),
      deviceId = device.deviceId,
      serverUpdatedAtById = mapOf(tombstone.customerId to 60_000L),
    )
    assertEquals(1, tombstoneApplied)
    assertTrue(db.customerDao().getById("remote-cust-rollback")!!.isDeleted)
    assertEquals(60_000L, db.deviceSyncDao().getSyncMetadata(device.deviceId)?.lastPulledCustomers)
  }

  @Test
  fun `startRealtimeSync is duplicate-safe across repeated calls for the same shop`() = runBlocking {
    val device = deviceSyncRepo.ensureLocalDeviceConfig()
    deviceSyncRepo.updateDeviceAuthorization(
      deviceId = device.deviceId,
      shopId = "shop_uid",
      deviceName = "Phone",
      deviceRole = "PHONE",
      status = DeviceRegistrationStatus.AUTHORIZED,
      registeredAtMillis = 1_000L,
    )
    syncEngine.startRealtimeSync("shop_uid")
    syncEngine.startRealtimeSync("shop_uid")
    syncEngine.startRealtimeSync("shop_uid")
    assertEquals(0L, syncEngine.readStats.value.sessionReads)
    syncEngine.stopRealtimeSync()
    assertEquals(0, syncEngine.readStats.value.activeListenerCount)
  }

  @Test
  fun `applyRemoteCustomers advances cursor for server-confirmed legacy docs without updatedAt`(): Unit = runBlocking {
    val device = deviceSyncRepo.ensureLocalDeviceConfig()
    val applier = SyncRemoteApplier(db)
    val legacyCust = CustomerEntity(
      customerId = "legacy_cust_no_ts",
      shopId = ShopRepository.DEFAULT_SHOP_ID,
      name = "Legacy Customer",
      phone = "0300-1234567",
      normalizedPhone = "03001234567",
      createdAt = 1_000L,
      updatedAt = 1_000L,
      version = 1L,
      lastModifiedByDevice = "legacy-import",
    )

    // Offline cache result with missing server updatedAt map must NOT advance null cursor
    applier.applyRemoteCustomers(
      remoteList = listOf(legacyCust),
      deviceId = device.deviceId,
      serverUpdatedAtById = emptyMap(),
      confirmEmptyCursor = false,
    )
    assertNull(db.deviceSyncDao().getSyncMetadata(device.deviceId)?.lastPulledCustomers)

    // Server-confirmed bootstrap result with missing updatedAt advances null cursor cleanly to 0L
    applier.applyRemoteCustomers(
      remoteList = listOf(legacyCust),
      deviceId = device.deviceId,
      serverUpdatedAtById = emptyMap(),
      confirmEmptyCursor = true,
    )
    assertEquals(0L, db.deviceSyncDao().getSyncMetadata(device.deviceId)?.lastPulledCustomers)
  }

  @Test
  fun `sync telemetry logs only positive server reads with user_role and truncated device_name`(): Unit = runBlocking {
    val device = deviceSyncRepo.ensureLocalDeviceConfig()
    val longDeviceName = "Counter Tablet Front Desk Extremely Long Device Label 123456"
    deviceSyncRepo.updateDeviceAuthorization(
      deviceId = device.deviceId,
      shopId = "shop_uid",
      deviceName = longDeviceName,
      deviceRole = "TABLET",
      status = DeviceRegistrationStatus.AUTHORIZED,
      userUid = "shop_uid",
      userRole = "STAFF",
      registeredAtMillis = 1_000L,
    )

    assertEquals("customers", SyncCollection.CUSTOMERS.telemetryName)
    assertEquals("measurements", SyncCollection.MEASUREMENTS.telemetryName)
    assertEquals("orders", SyncCollection.ORDERS.telemetryName)
    assertEquals("payments", SyncCollection.PAYMENTS.telemetryName)
    assertEquals("reservations", SyncCollection.RESERVATIONS.telemetryName)

    // Zero or negative reads must not emit analytics events
    syncEngine.logSyncBatchTelemetry(SyncMode.DELTA, 0L, SyncCollection.CUSTOMERS.telemetryName)
    syncEngine.logSyncBatchTelemetry(SyncMode.FULL_RESET, 0L, SyncTelemetryLogger.COLLECTION_ALL)
    assertTrue(recordedTelemetry.isEmpty())

    // Positive reads emit exact sync_mode, reads_count, collection, user_role, and device_name (max 36 chars)
    syncEngine.logSyncBatchTelemetry(SyncMode.DELTA, 14L, SyncCollection.ORDERS.telemetryName)
    syncEngine.logSyncBatchTelemetry(SyncMode.FULL_RESET, 869L, SyncTelemetryLogger.COLLECTION_ALL)

    val expectedDeviceName = longDeviceName.take(36)
    assertEquals(
      listOf(
        RecordedSyncBatch(SyncMode.DELTA, 14L, "orders", "STAFF", expectedDeviceName),
        RecordedSyncBatch(SyncMode.FULL_RESET, 869L, "all", "STAFF", expectedDeviceName),
      ),
      recordedTelemetry,
    )
    assertEquals("delta", SyncMode.DELTA.analyticsValue)
    assertEquals("full_reset", SyncMode.FULL_RESET.analyticsValue)

    // Real FirebaseSyncTelemetryLogger initializes & logs safely under Robolectric
    val firebaseLogger = FirebaseSyncTelemetryLogger(context)
    firebaseLogger.logFirestoreSyncBatch(SyncMode.DELTA, 0L, "customers", "OWNER", "Phone")
    firebaseLogger.logFirestoreSyncBatch(SyncMode.DELTA, 5L, "customers", "STAFF", longDeviceName)
    firebaseLogger.logShopLedgerAction(LedgerEntityType.CUSTOMER, LedgerOperation.CREATE, "STAFF")
  }

  @Test
  fun `repositories log shop_ledger_action without PII across create, update, and delete`(): Unit = runBlocking {
    val device = deviceSyncRepo.ensureLocalDeviceConfig()
    deviceSyncRepo.updateDeviceAuthorization(
      deviceId = device.deviceId,
      shopId = "shop_uid",
      deviceName = "Staff Phone",
      deviceRole = "PHONE",
      status = DeviceRegistrationStatus.AUTHORIZED,
      userUid = "shop_uid",
      userRole = "STAFF",
      registeredAtMillis = 1_000L,
    )

    val customer = customerRepo.createCustomer(
      name = "Waleed Baloch",
      rawPhone = "0300-1234567",
      deviceId = device.deviceId,
    ).getOrThrow()
    customerRepo.updateCustomer(
      customerId = customer.customerId,
      name = "Waleed Mazhar Baloch",
      rawPhone = "0300-1234567",
      notes = "",
      deviceId = device.deviceId,
    ).getOrThrow()
    val meas = customerRepo.saveMeasurement(
      customerId = customer.customerId,
      snapshot = MeasurementSnapshot(
        kameezLambai = 40.0,
        tera = 18.0,
        bazu = 24.0,
        chati = 41.0,
        kamar = 37.0,
        gheraDaman = 42.0,
        galaCollar = 16.0,
        cuff = 9.0,
        shalwarLambai = 39.0,
        paincha = 7.5,
        gheraAsan = 15.5,
      ),
      deviceId = device.deviceId,
    ).getOrThrow()
    val order = orderRepo.createOrder(
      customerId = customer.customerId,
      suitCount = 1,
      deliveryDateMillis = 999_999L,
      totalAmountPkr = 4000L,
      initialAdvancePkr = 1000L,
      measurementSnapshot = meas.toMeasurementSnapshot(),
      styleSnapshot = meas.toStyleSnapshot(),
      deviceId = device.deviceId,
    ).getOrThrow()
    orderRepo.updateOrderStatus(order.orderId, OrderStatus.READY, device.deviceId).getOrThrow()
    orderRepo.recordPayment(
      orderId = order.orderId,
      amountPkr = 500L,
      paymentMethod = PaymentMethod.CASH,
      deviceId = device.deviceId,
    ).getOrThrow()
    orderRepo.softDeleteOrder(order.orderId, device.deviceId).getOrThrow()
    customerRepo.softDeleteMeasurement(
      customerId = customer.customerId,
      measurementId = meas.measurementId,
      deviceId = device.deviceId,
    ).getOrThrow()
    customerRepo.softDeleteCustomer(customer.customerId, device.deviceId).getOrThrow()

    assertEquals(
      listOf(
        RecordedShopAction(LedgerEntityType.CUSTOMER, LedgerOperation.CREATE, "STAFF"),
        RecordedShopAction(LedgerEntityType.CUSTOMER, LedgerOperation.UPDATE, "STAFF"),
        RecordedShopAction(LedgerEntityType.MEASUREMENT, LedgerOperation.CREATE, "STAFF"),
        RecordedShopAction(LedgerEntityType.ORDER, LedgerOperation.CREATE, "STAFF"),
        RecordedShopAction(LedgerEntityType.PAYMENT, LedgerOperation.CREATE, "STAFF"),
        RecordedShopAction(LedgerEntityType.ORDER, LedgerOperation.UPDATE, "STAFF"),
        RecordedShopAction(LedgerEntityType.PAYMENT, LedgerOperation.CREATE, "STAFF"),
        RecordedShopAction(LedgerEntityType.ORDER, LedgerOperation.DELETE, "STAFF"),
        RecordedShopAction(LedgerEntityType.MEASUREMENT, LedgerOperation.DELETE, "STAFF"),
        RecordedShopAction(LedgerEntityType.CUSTOMER, LedgerOperation.DELETE, "STAFF"),
      ),
      recordedShopActions,
    )
  }

  @Test
  fun `multi-page bootstrap cursor stops before deferred item on page 1 and resists page 2 advancement`() = runBlocking {
    val device = deviceSyncRepo.ensureLocalDeviceConfig()
    val applier = SyncRemoteApplier(db)
    val custA = customerRepo.createCustomer("Customer A", "0300-1111111", deviceId = device.deviceId, nowMillis = 5_000L).getOrThrow()
    val custB = customerRepo.createCustomer("Customer B", "0300-2222222", deviceId = device.deviceId, nowMillis = 5_100L).getOrThrow()
    db.syncOutboxDao().markSyncedBatch(db.syncOutboxDao().getAllEvents().map { it.eventId })

    val mA = MeasurementEntity(
      measurementId = "m_a",
      customerId = custA.customerId,
      kameezLambai = 40.0,
      tera = 18.0,
      bazu = 24.0,
      chati = 41.0,
      kamar = 37.0,
      gheraDaman = 42.0,
      galaCollar = 16.0,
      cuff = 9.0,
      shalwarLambai = 39.0,
      paincha = 7.5,
      gheraAsan = 15.5,
      createdAt = 10_000L,
      updatedAt = 10_000L,
      version = 1L,
      lastModifiedByDevice = "other",
    )
    // mB references customer not present locally yet AND transient parent lookup fails (isAuthoritative = false)
    val mB = mA.copy(measurementId = "m_b", customerId = "missing_parent_b", updatedAt = 20_000L, createdAt = 20_000L)
    val mC = mA.copy(measurementId = "m_c", customerId = custB.customerId, updatedAt = 30_000L, createdAt = 30_000L)
    val mD = mA.copy(measurementId = "m_d", customerId = custB.customerId, updatedAt = 40_000L, createdAt = 40_000L)

    var minDeferredTs: Long? = null
    var hasUnTimestamped = false
    var accMaxTs: Long? = null
    var accMaxBeforeDeferred: Long? = null
    var sawDocs = false

    suspend fun applyPage(
      docs: List<MeasurementEntity>,
      serverMap: Map<String, Long>,
      hasMorePages: Boolean,
      lastTs: Long?,
      fetchMissing: suspend (List<String>) -> MissingParentFetchResult<CustomerEntity>,
    ) {
      var committed: BootstrapPageDecision? = null
      applier.applyRemoteMeasurements(
        remoteList = docs,
        fetchMissingCustomers = fetchMissing,
        deviceId = device.deviceId,
        serverUpdatedAtById = serverMap,
        confirmEmptyCursor = !hasMorePages,
        onCursorDecision = { map, heldIds ->
        val d = DeltaSyncPlanner.computeBootstrapPageDecision(
          strategy = BootstrapScanStrategy.ORDERED_UPDATED_AT,
          pageServerTsById = map,
          pageHeldOrDeferredIds = heldIds,
          priorMinDeferredTs = minDeferredTs,
          priorHasUnTimestampedDeferral = hasUnTimestamped,
          priorAccumulatedMaxServerTs = accMaxTs,
          priorAccumulatedMaxBeforeDeferredTs = accMaxBeforeDeferred,
          priorSawAnyServerConfirmedDocs = sawDocs,
          hasMorePages = hasMorePages,
          lastDocServerTs = lastTs,
          isServerConfirmed = true,
        )
        committed = d
        d.safeCursorToPersist
      },
      )
      committed?.let {
        minDeferredTs = it.nextMinDeferredTs
        hasUnTimestamped = it.hasUnTimestampedDeferral
        accMaxTs = it.nextAccumulatedMaxServerTs
        accMaxBeforeDeferred = it.nextAccumulatedMaxBeforeDeferredTs
        sawDocs = it.sawAnyServerConfirmedDocs
      }
    }

    // Page 1: mA (10s) and deferred mB (20s, transient parent failure) -> cursor commits 10s
    applyPage(
      docs = listOf(mA, mB),
      serverMap = mapOf("m_a" to 10_000L, "m_b" to 20_000L),
      hasMorePages = true,
      lastTs = 20_000L,
      fetchMissing = { MissingParentFetchResult(isAuthoritative = false) },
    )
    assertEquals(10_000L, db.deviceSyncDao().getSyncMetadata(device.deviceId)?.lastPulledMeasurements)

    // Page 2: mC (30s) and mD (40s) succeed -> cursor MUST stay at 10s (not jump to 40s!)
    applyPage(
      docs = listOf(mC, mD),
      serverMap = mapOf("m_c" to 30_000L, "m_d" to 40_000L),
      hasMorePages = false,
      lastTs = 40_000L,
      fetchMissing = { MissingParentFetchResult(isAuthoritative = true) },
    )
    assertEquals(10_000L, db.deviceSyncDao().getSyncMetadata(device.deviceId)?.lastPulledMeasurements)
    assertNull(db.measurementDao().getById("m_b"))
    assertNotNull(db.measurementDao().getById("m_c"))
    assertNotNull(db.measurementDao().getById("m_d"))

    // Delta recovery once missing_parent_b becomes available -> mB applies and cursor reaches 20s cleanly
    applier.applyRemoteMeasurements(
      remoteList = listOf(mB),
      fetchMissingCustomers = { ids ->
        MissingParentFetchResult(
          fetched = ids.map { custA.copy(customerId = it, name = "Parent B") },
          isAuthoritative = true,
        )
      },
      deviceId = device.deviceId,
      serverUpdatedAtById = mapOf("m_b" to 20_000L),
      confirmEmptyCursor = true,
    )
    assertNotNull(db.measurementDao().getById("m_b"))
    assertEquals(20_000L, db.deviceSyncDao().getSyncMetadata(device.deviceId)?.lastPulledMeasurements)
  }

  @Test
  fun `confirmed orphan measurements do not pin cursor while active outbox conflicts hold safely`() = runBlocking {
    val device = deviceSyncRepo.ensureLocalDeviceConfig()
    val applier = SyncRemoteApplier(db)
    val cust = customerRepo.createCustomer("Base Client", "0300-3333333", deviceId = device.deviceId, nowMillis = 1_000L).getOrThrow()
    db.syncOutboxDao().markSyncedBatch(db.syncOutboxDao().getAllEvents().map { it.eventId })

    val m1 = MeasurementEntity(
      measurementId = "m1",
      customerId = cust.customerId,
      kameezLambai = 40.0,
      tera = 18.0,
      bazu = 24.0,
      chati = 41.0,
      kamar = 37.0,
      gheraDaman = 42.0,
      galaCollar = 16.0,
      cuff = 9.0,
      shalwarLambai = 39.0,
      paincha = 7.5,
      gheraAsan = 15.5,
      createdAt = 10_000L,
      updatedAt = 10_000L,
      version = 1L,
      lastModifiedByDevice = "other",
    )
    val mOrphan = m1.copy(measurementId = "m_orphan", customerId = "deleted_cust", updatedAt = 20_000L)
    val mConflict = m1.copy(measurementId = "m_conflict", customerId = cust.customerId, updatedAt = 30_000L)

    // Confirmed orphan (isAuthoritative = true, customer in confirmedMissingIds) advances past m_orphan to m3=25s
    val m3 = m1.copy(measurementId = "m3", customerId = cust.customerId, updatedAt = 25_000L)
    applier.applyRemoteMeasurements(
      remoteList = listOf(m1, mOrphan, m3),
      fetchMissingCustomers = { ids -> MissingParentFetchResult(confirmedMissingIds = ids.toSet(), isAuthoritative = true) },
      deviceId = device.deviceId,
      serverUpdatedAtById = mapOf("m1" to 10_000L, "m_orphan" to 20_000L, "m3" to 25_000L),
      confirmEmptyCursor = true,
    )
    assertEquals(25_000L, db.deviceSyncDao().getSyncMetadata(device.deviceId)?.lastPulledMeasurements)

    // Active outbox entry on m_conflict pins cursor before 30s
    db.syncOutboxDao().enqueue(
      SyncOutboxEntity(
        eventId = "outbox_conflict_m",
        entityType = SyncEntityType.MEASUREMENT,
        entityId = "m_conflict",
        operation = SyncOperation.CREATE,
        payloadJson = "{}",
        createdAt = 29_000L,
      ),
    )
    applier.applyRemoteMeasurements(
      remoteList = listOf(mConflict),
      deviceId = device.deviceId,
      serverUpdatedAtById = mapOf("m_conflict" to 30_000L),
      confirmEmptyCursor = true,
    )
    assertEquals(29_999L, db.deviceSyncDao().getSyncMetadata(device.deviceId)?.lastPulledMeasurements)
  }

  @Test
  fun `onAppBackgrounded pauses listeners even with pending offline outbox and handles rapid foreground-background cycles without duplicates`() = runBlocking {
    val device = deviceSyncRepo.ensureLocalDeviceConfig()
    deviceSyncRepo.updateDeviceAuthorization(
      deviceId = device.deviceId,
      shopId = "shop_uid",
      deviceName = "Staff Phone",
      deviceRole = "PHONE",
      status = DeviceRegistrationStatus.AUTHORIZED,
      userUid = "shop_uid",
      userRole = "STAFF",
      registeredAtMillis = 1_000L,
    )
    customerRepo.createCustomer("Offline Client", "0300-9990001", deviceId = device.deviceId).getOrThrow()
    assertEquals(1, db.syncOutboxDao().observePendingCount().first())

    val attachCount = AtomicInteger(0)
    val fastEngine = SyncEngine(
      database = db,
      db = FirebaseFirestore.getInstance(),
      authSessionProvider = authProvider,
      connectivityMonitor = connectivity,
      deviceSyncRepository = deviceSyncRepo,
      shopRepository = shopRepo,
      orderRepository = orderRepo,
      telemetryLogger = testTelemetryLogger,
      backgroundPauseDelayMs = 40L,
    )
    fastEngine.listenerAttachTestHook = { _, _, _ -> attachCount.incrementAndGet() }

    try {
      fastEngine.startRealtimeSync("shop_uid")
      val deadline1 = System.currentTimeMillis() + 3_000L
      while (attachCount.get() < 1 && System.currentTimeMillis() < deadline1) {
        delay(20L)
      }
      assertEquals(1, attachCount.get())
      assertTrue(fastEngine.isListenerLoopActive())
      assertTrue(fastEngine.isOutboxLoopActive())

      // App goes to background while offline + pending outbox exists -> listeners MUST still pause
      fastEngine.onAppBackgrounded()
      val deadline2 = System.currentTimeMillis() + 3_000L
      while (!fastEngine.isListenersPausedForBackground() && System.currentTimeMillis() < deadline2) {
        delay(20L)
      }
      assertTrue(fastEngine.isListenersPausedForBackground())
      assertFalse(fastEngine.isListenerLoopActive())
      assertTrue(fastEngine.isOutboxLoopActive())
      assertEquals(0, fastEngine.readStats.value.activeListenerCount)
      assertEquals(1, db.syncOutboxDao().observePendingCount().first())

      // Repeated foreground/background cycles must not duplicate listeners
      fastEngine.onAppForegrounded("shop_uid")
      fastEngine.onAppForegrounded("shop_uid")
      fastEngine.onAppForegrounded("shop_uid")
      assertEquals(2, attachCount.get())
      assertFalse(fastEngine.isListenersPausedForBackground())
      assertTrue(fastEngine.isListenerLoopActive())

      fastEngine.onAppBackgrounded()
      delay(15L)
      fastEngine.onAppForegrounded("shop_uid")
      // Cancelled pending background pause before firing, still active without extra attach
      assertEquals(2, attachCount.get())
      assertTrue(fastEngine.isListenerLoopActive())

      fastEngine.onAppBackgrounded()
      val deadline3 = System.currentTimeMillis() + 3_000L
      while (!fastEngine.isListenersPausedForBackground() && System.currentTimeMillis() < deadline3) {
        delay(20L)
      }
      assertTrue(fastEngine.isListenersPausedForBackground())
      assertFalse(fastEngine.isListenerLoopActive())
    } finally {
      fastEngine.stopRealtimeSync()
    }
  }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SyncCenterUiRobolectricTest {

  private val authRule = AuthorizedShopTestRule(initialSignedIn = true, authorizeLocalDevice = true, initialOnline = false)
  private val composeTestRule = createAndroidComposeRule<MainActivity>()

  @get:Rule
  val ruleChain: RuleChain = RuleChain.outerRule(authRule).around(composeTestRule)

  @Test
  fun `topbar sync pill displays offline state and navigates to Sync Center with conflict resolution`() {
    val app = ApplicationProvider.getApplicationContext<TailorApp>()
    val conflictId = runBlocking {
      val cust = app.container.customerRepository.createCustomer(
        name = "Tariq Mehmood",
        rawPhone = "0300-7778899",
        deviceId = "phone-test",
      ).getOrThrow()
      val conflict = ConflictResolver.createCustomerConflict(
        local = cust,
        remote = cust.copy(name = "Tariq Khan (Cloud)", version = 2L, lastModifiedByDevice = "tablet-2"),
      )
      app.container.database.deviceSyncDao().upsertConflict(conflict)
      conflict.conflictId
    }

    composeTestRule.waitUntil(timeoutMillis = 5_000L) {
      composeTestRule.onAllNodesWithTag("topbar_sync_pill").fetchSemanticsNodes().isNotEmpty()
    }
    composeTestRule.onNodeWithTag("topbar_sync_pill").assertIsDisplayed().performClick()
    composeTestRule.waitForIdle()

    composeTestRule.onNodeWithTag("sync_status_screen").assertIsDisplayed()
    val keepLocalTag = "conflict_keep_local_$conflictId"
    composeTestRule.waitUntil(timeoutMillis = 5_000L) {
      composeTestRule.onAllNodesWithTag("sync_no_conflicts_text").fetchSemanticsNodes().isEmpty()
    }
    composeTestRule.onNodeWithTag("sync_status_list").performScrollToNode(hasTestTag(keepLocalTag))
    composeTestRule.onNodeWithTag(keepLocalTag).assertIsDisplayed().performClick()
    composeTestRule.waitUntil(timeoutMillis = 5_000L) {
      composeTestRule.onAllNodesWithTag("sync_no_conflicts_text").fetchSemanticsNodes().isNotEmpty()
    }
    composeTestRule.onNodeWithTag("sync_status_list").performScrollToNode(hasTestTag("sync_no_conflicts_text"))
    composeTestRule.onNodeWithTag("sync_no_conflicts_text").assertIsDisplayed()

    composeTestRule.onNodeWithTag("sync_status_list").performScrollToNode(hasTestTag("sync_read_counters_card"))
    composeTestRule.onNodeWithTag("sync_read_counters_card").assertIsDisplayed()
    composeTestRule.onNodeWithTag("sync_session_reads_value").assertIsDisplayed()
    composeTestRule.onNodeWithTag("sync_last_sync_reads_value").assertIsDisplayed().assertTextEquals("Unknown")
    composeTestRule.onNodeWithTag("sync_total_reads_value").assertIsDisplayed()
    composeTestRule.onNodeWithTag("sync_collection_last_customers").assertIsDisplayed()

    composeTestRule.onNodeWithTag("sync_status_list").performScrollToNode(hasTestTag("sync_diagnostics_card"))
    composeTestRule.onNodeWithTag("sync_diagnostics_card").assertIsDisplayed()
    composeTestRule.onNodeWithTag("sync_diag_status_pill").assertIsDisplayed()
    composeTestRule.onNodeWithTag("sync_diagnostics_expand_button").assertIsDisplayed().performClick()
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("sync_diag_empty_details").assertIsDisplayed()

    composeTestRule.onNodeWithTag("sync_status_list").performScrollToNode(hasTestTag("sync_reset_resync_button"))
    composeTestRule.onNodeWithTag("sync_reset_resync_button").assertIsDisplayed()
  }
}
