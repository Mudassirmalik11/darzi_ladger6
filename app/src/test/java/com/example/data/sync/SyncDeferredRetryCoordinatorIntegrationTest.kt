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
import com.example.data.local.entities.CustomerEntity
import com.example.data.local.entities.DeferredBlockerReason
import com.example.data.local.entities.DeferredBlockerType
import com.example.data.local.entities.MeasurementEntity
import com.example.data.local.entities.OrderEntity
import com.example.data.local.entities.PaymentEntity
import com.example.data.local.entities.SyncConflictEntity
import com.example.data.local.entities.SyncDeferredDocumentEntity
import com.example.data.local.entities.SyncOutboxEntity
import com.example.data.local.repository.DeviceSyncRepository
import com.example.data.local.repository.ShopRepository
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.firestore.FirebaseFirestore
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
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
class SyncDeferredRetryCoordinatorIntegrationTest {

  private class FakeDeferredDocumentFetcher : DeferredDocumentFetcher {
    data class FetchCall(
      val collection: SyncCollection,
      val documentIds: List<String>,
    )

    val customers = LinkedHashMap<String, CustomerEntity>()
    val measurements = LinkedHashMap<String, MeasurementEntity>()
    val orders = LinkedHashMap<String, OrderEntity>()
    val payments = LinkedHashMap<String, PaymentEntity>()
    val fetchCalls = mutableListOf<FetchCall>()
    var returnFromCache: Boolean = false
    var simulatedError: Throwable? = null

    override suspend fun fetchByDocumentIds(
      remoteShopId: String,
      localShopId: String,
      collection: SyncCollection,
      documentIds: List<String>,
    ): TargetedFetchBatchResult {
      fetchCalls.add(FetchCall(collection = collection, documentIds = documentIds))
      simulatedError?.let { throw it }
      if (returnFromCache) {
        return TargetedFetchBatchResult(records = emptyList(), returnedIds = emptySet(), rawDocumentCount = 0, isFromCache = true)
      }
      val records: List<RemoteSyncRecord> = when (collection) {
        SyncCollection.CUSTOMERS -> documentIds.mapNotNull { id ->
          customers[id]?.let {
            RemoteSyncRecord.Customer(id = id, serverUpdatedAtMillis = it.updatedAt, hasServerUpdatedAtField = true, entity = it)
          }
        }
        SyncCollection.MEASUREMENTS -> documentIds.mapNotNull { id ->
          measurements[id]?.let {
            RemoteSyncRecord.Measurement(id = id, serverUpdatedAtMillis = it.updatedAt, hasServerUpdatedAtField = true, entity = it)
          }
        }
        SyncCollection.ORDERS -> documentIds.mapNotNull { id ->
          orders[id]?.let {
            RemoteSyncRecord.Order(id = id, serverUpdatedAtMillis = it.updatedAt, hasServerUpdatedAtField = true, entity = it)
          }
        }
        SyncCollection.PAYMENTS -> documentIds.mapNotNull { id ->
          payments[id]?.let {
            RemoteSyncRecord.Payment(id = id, serverUpdatedAtMillis = it.createdAt, hasServerUpdatedAtField = true, entity = it)
          }
        }
        SyncCollection.RESERVATIONS -> emptyList()
      }
      return TargetedFetchBatchResult(
        records = records,
        returnedIds = records.mapTo(HashSet()) { it.id },
        rawDocumentCount = records.size,
        isFromCache = false,
      )
    }
  }

  private lateinit var context: Context
  private lateinit var db: DarziDatabase
  private lateinit var firestore: FirebaseFirestore
  private lateinit var remoteApplier: SyncRemoteApplier
  private lateinit var fakeFetcher: FakeDeferredDocumentFetcher
  private lateinit var coordinator: SyncDeferredRetryCoordinator
  private lateinit var deviceId: String
  private lateinit var localShopId: String
  private val remoteShopId = "shop_remote_1"
  private var isOnline = true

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
    firestore = FirebaseFirestore.getInstance()
    db = Room.inMemoryDatabaseBuilder(context, DarziDatabase::class.java)
      .allowMainThreadQueries()
      .build()
    isOnline = true
    fakeFetcher = FakeDeferredDocumentFetcher()
    val (devId, lShopId) = initDeviceAndShop(db)
    deviceId = devId
    localShopId = lShopId
    remoteApplier = SyncRemoteApplier(db)
    coordinator = createCoordinator(db, fakeFetcher)
  }

  @After
  fun tearDown() {
    db.close()
  }

  private fun initDeviceAndShop(targetDb: DarziDatabase): Pair<String, String> = runBlocking {
    val shopRepo = ShopRepository(targetDb)
    val deviceRepo = DeviceSyncRepository(targetDb)
    val shop = shopRepo.ensureDefaultShop()
    val device = deviceRepo.ensureLocalDeviceConfigForUser(
      userUid = "owner_1",
      shopId = remoteShopId,
      userRole = ShopUserRole.OWNER,
    )
    deviceRepo.updateDeviceAuthorization(
      deviceId = device.deviceId,
      shopId = remoteShopId,
      deviceName = "Owner Phone",
      deviceRole = "PHONE",
      status = DeviceRegistrationStatus.AUTHORIZED,
      userUid = "owner_1",
      userRole = ShopUserRole.OWNER.name,
    )
    device.deviceId to shop.shopId
  }

  private fun createCoordinator(
    targetDb: DarziDatabase,
    fetcher: FakeDeferredDocumentFetcher,
  ): SyncDeferredRetryCoordinator {
    val applier = SyncRemoteApplier(targetDb)
    return SyncDeferredRetryCoordinator(
      database = targetDb,
      db = firestore,
      remoteApplier = applier,
      fetchMissingCustomers = { rShop, lShop, _, ids, onReads ->
        val batch = fetcher.fetchByDocumentIds(rShop, lShop, SyncCollection.CUSTOMERS, ids)
        if (!batch.isFromCache) onReads?.invoke(batch.rawDocumentCount.coerceAtLeast(1))
        val custs = batch.records.filterIsInstance<RemoteSyncRecord.Customer>().map { it.entity }
        MissingParentFetchResult(
          fetched = custs,
          confirmedMissingIds = if (!batch.isFromCache) ids.filter { it !in batch.returnedIds }.toSet() else emptySet(),
          isAuthoritative = !batch.isFromCache,
        )
      },
      fetchMissingOrders = { rShop, lShop, _, ids, onReads ->
        val batch = fetcher.fetchByDocumentIds(rShop, lShop, SyncCollection.ORDERS, ids)
        if (!batch.isFromCache) onReads?.invoke(batch.rawDocumentCount.coerceAtLeast(1))
        val ords = batch.records.filterIsInstance<RemoteSyncRecord.Order>().map { it.entity }
        MissingParentFetchResult(
          fetched = ords,
          confirmedMissingIds = if (!batch.isFromCache) ids.filter { it !in batch.returnedIds }.toSet() else emptySet(),
          isAuthoritative = !batch.isFromCache,
        )
      },
      isOnline = { isOnline },
      recordOutsideReads = { _, _, _, _ -> },
      logTelemetry = { _, _ -> },
      documentFetcher = fetcher,
    )
  }

  private fun customer(id: String, updatedAt: Long = 10_000L) = CustomerEntity(
    customerId = id,
    shopId = localShopId,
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
    shopId = localShopId,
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
  fun `parent arrival triggers targeted whereIn fetch for only matching deferred children`() = runBlocking {
    val m1 = measurement("m_1", "cust_A", 20_000L)
    val m2 = measurement("m_2", "cust_A", 21_000L)
    val m3Other = measurement("m_3", "cust_B", 22_000L)
    fakeFetcher.measurements["m_1"] = m1
    fakeFetcher.measurements["m_2"] = m2
    fakeFetcher.measurements["m_3"] = m3Other

    remoteApplier.applyRemoteMeasurements(
      remoteList = listOf(m1, m2, m3Other),
      fetchMissingCustomers = { MissingParentFetchResult(isAuthoritative = false) },
      deviceId = deviceId,
      serverUpdatedAtById = mapOf("m_1" to 20_000L, "m_2" to 21_000L, "m_3" to 22_000L),
      confirmEmptyCursor = true,
      shopId = remoteShopId,
      persistDurableDeferrals = true,
    )
    assertEquals(3, db.syncDeferredDao().getAllForDeviceShop(deviceId, remoteShopId).size)

    // Only cust_A arrives
    remoteApplier.applyRemoteCustomers(listOf(customer("cust_A", 25_000L)))
    fakeFetcher.fetchCalls.clear()
    val outcome = coordinator.onParentsApplied(
      remoteShopId = remoteShopId,
      localShopId = localShopId,
      deviceId = deviceId,
      parentCollection = SyncCollection.CUSTOMERS,
      parentIds = setOf("cust_A"),
    )

    assertEquals(2, outcome.appliedCount)
    assertEquals(1, outcome.remainingDeferredCount)
    assertEquals(1, fakeFetcher.fetchCalls.size)
    assertEquals(SyncCollection.MEASUREMENTS, fakeFetcher.fetchCalls.single().collection)
    assertEquals(setOf("m_1", "m_2"), fakeFetcher.fetchCalls.single().documentIds.toSet())
    assertNotNull(db.measurementDao().getById("m_1"))
    assertNotNull(db.measurementDao().getById("m_2"))
    assertNull(db.measurementDao().getById("m_3"))
    val remaining = db.syncDeferredDao().getAllForDeviceShop(deviceId, remoteShopId)
    assertEquals(listOf("m_3"), remaining.map { it.childDocumentId })
  }

  @Test
  fun `outbox success unlocks only matching deferred child and clears its deferred row`() = runBlocking {
    val cBusyLocal = customer("cust_busy", 10_000L)
    val cBusyRemote = customer("cust_busy", 30_000L).copy(version = 2L, name = "Updated Cloud Name")
    val cOtherLocal = customer("cust_other", 10_000L)
    val cOtherRemote = customer("cust_other", 31_000L).copy(version = 2L, name = "Other Cloud Name")
    db.customerDao().insertAll(listOf(cBusyLocal, cOtherLocal))
    fakeFetcher.customers["cust_busy"] = cBusyRemote
    fakeFetcher.customers["cust_other"] = cOtherRemote

    db.syncOutboxDao().enqueue(
      SyncOutboxEntity(
        eventId = "evt_busy",
        entityType = SyncEntityType.CUSTOMER,
        entityId = "cust_busy",
        operation = SyncOperation.UPDATE,
        payloadJson = "{}",
        createdAt = 11_000L,
        syncStatus = SyncStatus.PENDING,
      ),
    )
    db.syncOutboxDao().enqueue(
      SyncOutboxEntity(
        eventId = "evt_other",
        entityType = SyncEntityType.CUSTOMER,
        entityId = "cust_other",
        operation = SyncOperation.UPDATE,
        payloadJson = "{}",
        createdAt = 11_500L,
        syncStatus = SyncStatus.PENDING,
      ),
    )

    remoteApplier.applyRemoteCustomers(
      remoteList = listOf(cBusyRemote, cOtherRemote),
      deviceId = deviceId,
      serverUpdatedAtById = mapOf("cust_busy" to 30_000L, "cust_other" to 31_000L),
      confirmEmptyCursor = true,
      shopId = remoteShopId,
      persistDurableDeferrals = true,
    )
    assertEquals(2, db.syncDeferredDao().getAllForDeviceShop(deviceId, remoteShopId).size)

    // Complete only evt_busy
    db.syncOutboxDao().updateStatus("evt_busy", SyncStatus.SYNCED, null)
    fakeFetcher.fetchCalls.clear()
    val outcome = coordinator.onOutboxSynced(
      remoteShopId = remoteShopId,
      localShopId = localShopId,
      deviceId = deviceId,
      entityType = SyncEntityType.CUSTOMER,
      entityId = "cust_busy",
    )

    assertEquals(1, outcome.appliedCount)
    assertEquals(1, outcome.remainingDeferredCount)
    assertEquals(listOf("cust_busy"), fakeFetcher.fetchCalls.single().documentIds)
    assertEquals("Updated Cloud Name", db.customerDao().getById("cust_busy")?.name)
    assertEquals("Customer cust_other", db.customerDao().getById("cust_other")?.name)
  }

  @Test
  fun `unresolved conflict prevents premature retry on parent arrival until conflict resolved`() = runBlocking {
    val mConf = measurement("m_conf", "cust_1", 40_000L)
    fakeFetcher.measurements["m_conf"] = mConf

    db.syncOutboxDao().enqueue(
      SyncOutboxEntity(
        eventId = "evt_m_conf",
        entityType = SyncEntityType.MEASUREMENT,
        entityId = "m_conf",
        operation = SyncOperation.UPDATE,
        payloadJson = "{}",
        createdAt = 20_000L,
        syncStatus = SyncStatus.CONFLICT,
      ),
    )
    db.deviceSyncDao().upsertConflict(
      SyncConflictEntity(
        conflictId = "conf_m_1",
        entityType = SyncEntityType.MEASUREMENT,
        entityId = "m_conf",
        localPayloadJson = "{}",
        remotePayloadJson = "{}",
        localVersion = 1L,
        remoteVersion = 2L,
        detectedAt = 21_000L,
      ),
    )

    // Defer due to missing cust_1 + active conflict
    remoteApplier.applyRemoteMeasurements(
      remoteList = listOf(mConf),
      fetchMissingCustomers = { MissingParentFetchResult(isAuthoritative = false) },
      deviceId = deviceId,
      serverUpdatedAtById = mapOf("m_conf" to 40_000L),
      confirmEmptyCursor = true,
      shopId = remoteShopId,
      persistDurableDeferrals = true,
    )

    // Parent cust_1 arrives -> must prune parent blocker, keep outbox blocker, and NOT fetch
    remoteApplier.applyRemoteCustomers(listOf(customer("cust_1", 45_000L)))
    fakeFetcher.fetchCalls.clear()
    val afterParent = coordinator.onParentsApplied(
      remoteShopId = remoteShopId,
      localShopId = localShopId,
      deviceId = deviceId,
      parentCollection = SyncCollection.CUSTOMERS,
      parentIds = setOf("cust_1"),
    )
    assertEquals(0, afterParent.appliedCount)
    assertEquals(1, afterParent.remainingDeferredCount)
    assertTrue(fakeFetcher.fetchCalls.isEmpty())

    // Manual sync while conflict unresolved -> still blocked with 0 fetches
    val manualWhileConflict = coordinator.retryEligible(
      remoteShopId = remoteShopId,
      localShopId = localShopId,
      deviceId = deviceId,
      trigger = DeferredRetryTrigger.MANUAL_SYNC,
    )
    assertEquals(0, manualWhileConflict.appliedCount)
    assertTrue(fakeFetcher.fetchCalls.isEmpty())

    // Resolve conflict -> immediately targeted-fetches & applies m_conf
    db.deviceSyncDao().markConflictResolved("conf_m_1", 50_000L)
    db.syncOutboxDao().updateStatus("evt_m_conf", SyncStatus.SYNCED, null)
    val afterResolve = coordinator.onOutboxSynced(
      remoteShopId = remoteShopId,
      localShopId = localShopId,
      deviceId = deviceId,
      entityType = SyncEntityType.MEASUREMENT,
      entityId = "m_conf",
      fromConflictResolution = true,
    )
    assertEquals(1, afterResolve.appliedCount)
    assertEquals(0, afterResolve.remainingDeferredCount)
    assertNotNull(db.measurementDao().getById("m_conf"))
    assertTrue(db.syncDeferredDao().getAllForDeviceShop(deviceId, remoteShopId).isEmpty())
  }

  @Test
  fun `multi-blocker order waits for all blockers then cascades parent unlock to dependent payment`() = runBlocking {
    val ord1 = order("ord_1", "cust_1", 30_000L)
    val pay1 = payment("pay_1", "ord_1", 35_000L)
    fakeFetcher.customers["cust_1"] = customer("cust_1", 10_000L)
    fakeFetcher.orders["ord_1"] = ord1
    fakeFetcher.payments["pay_1"] = pay1

    // Outbox blocker active on ord_1 AND parent cust_1 is missing
    db.syncOutboxDao().enqueue(
      SyncOutboxEntity(
        eventId = "evt_ord_1",
        entityType = SyncEntityType.ORDER,
        entityId = "ord_1",
        operation = SyncOperation.CREATE,
        payloadJson = "{}",
        createdAt = 10_000L,
        syncStatus = SyncStatus.PENDING,
      ),
    )

    remoteApplier.applyRemoteOrders(
      remoteList = listOf(ord1),
      fetchMissingCustomers = { MissingParentFetchResult(isAuthoritative = false) },
      deviceId = deviceId,
      serverUpdatedAtById = mapOf("ord_1" to 30_000L),
      confirmEmptyCursor = true,
      shopId = remoteShopId,
      persistDurableDeferrals = true,
    )
    remoteApplier.applyRemotePayments(
      remoteList = listOf(pay1),
      fetchMissingOrders = { MissingParentFetchResult(isAuthoritative = false) },
      deviceId = deviceId,
      serverUpdatedAtById = mapOf("pay_1" to 35_000L),
      confirmEmptyCursor = true,
      shopId = remoteShopId,
      persistDurableDeferrals = true,
    )

    // Step 1: cust_1 arrives -> ord_1 still has active outbox blocker -> NO fetch and pay_1 stays blocked
    remoteApplier.applyRemoteCustomers(listOf(customer("cust_1", 10_000L)))
    fakeFetcher.fetchCalls.clear()
    coordinator.onParentsApplied(
      remoteShopId = remoteShopId,
      localShopId = localShopId,
      deviceId = deviceId,
      parentCollection = SyncCollection.CUSTOMERS,
      parentIds = setOf("cust_1"),
    )
    assertTrue(fakeFetcher.fetchCalls.isEmpty())
    assertNull(db.orderDao().getById("ord_1"))
    assertNull(db.paymentDao().getById("pay_1"))

    // Step 2: ord_1 outbox syncs -> fetches ord_1, inserts it, AND cascades immediately to pay_1!
    db.syncOutboxDao().updateStatus("evt_ord_1", SyncStatus.SYNCED, null)
    val cascadeOutcome = coordinator.onOutboxSynced(
      remoteShopId = remoteShopId,
      localShopId = localShopId,
      deviceId = deviceId,
      entityType = SyncEntityType.ORDER,
      entityId = "ord_1",
    )

    assertEquals(2, cascadeOutcome.appliedCount)
    assertEquals(0, cascadeOutcome.remainingDeferredCount)
    assertEquals(
      listOf(SyncCollection.ORDERS to listOf("ord_1"), SyncCollection.PAYMENTS to listOf("pay_1")),
      fakeFetcher.fetchCalls.map { it.collection to it.documentIds },
    )
    assertNotNull(db.orderDao().getById("ord_1"))
    assertNotNull(db.paymentDao().getById("pay_1"))
    assertTrue(db.syncDeferredDao().getAllForDeviceShop(deviceId, remoteShopId).isEmpty())
  }

  @Test
  fun `cache-only targeted retry retains durable deferral with exponential backoff until server recovery`() = runBlocking {
    val mCache = measurement("m_cache", "cust_1", 40_000L)
    fakeFetcher.measurements["m_cache"] = mCache

    remoteApplier.applyRemoteMeasurements(
      remoteList = listOf(mCache),
      fetchMissingCustomers = { MissingParentFetchResult(isAuthoritative = false) },
      deviceId = deviceId,
      serverUpdatedAtById = mapOf("m_cache" to 40_000L),
      confirmEmptyCursor = true,
      shopId = remoteShopId,
      persistDurableDeferrals = true,
    )
    remoteApplier.applyRemoteCustomers(listOf(customer("cust_1", 45_000L)))

    fakeFetcher.returnFromCache = true
    val cacheOutcome = coordinator.onParentsApplied(
      remoteShopId = remoteShopId,
      localShopId = localShopId,
      deviceId = deviceId,
      parentCollection = SyncCollection.CUSTOMERS,
      parentIds = setOf("cust_1"),
    )
    assertEquals(0, cacheOutcome.appliedCount)
    assertEquals(1, cacheOutcome.remainingDeferredCount)
    val backedOffRow = db.syncDeferredDao().getByChildIds(deviceId, remoteShopId, "measurements", listOf("m_cache")).single()
    assertEquals(1, backedOffRow.attemptCount)
    assertNotNull(backedOffRow.lastAttemptAt)
    assertTrue(backedOffRow.nextAttemptAt > backedOffRow.lastAttemptAt!!)
    assertTrue(backedOffRow.lastError.orEmpty().contains("cache", ignoreCase = true))

    // Connectivity reconnect BEFORE backoff due date skips retry
    fakeFetcher.returnFromCache = false
    fakeFetcher.fetchCalls.clear()
    coordinator.retryEligible(
      remoteShopId = remoteShopId,
      localShopId = localShopId,
      deviceId = deviceId,
      trigger = DeferredRetryTrigger.CONNECTIVITY_RESTORED,
    )
    assertTrue(fakeFetcher.fetchCalls.isEmpty())

    // Simulate due time reached + TIMER_DUE -> fetches from server and clears row
    db.syncDeferredDao().upsertAll(listOf(backedOffRow.copy(nextAttemptAt = System.currentTimeMillis() - 1_000L)))
    val dueOutcome = coordinator.retryEligible(
      remoteShopId = remoteShopId,
      localShopId = localShopId,
      deviceId = deviceId,
      trigger = DeferredRetryTrigger.TIMER_DUE,
    )
    assertEquals(1, dueOutcome.appliedCount)
    assertEquals(0, dueOutcome.remainingDeferredCount)
    assertNotNull(db.measurementDao().getById("m_cache"))
  }

  @Test
  fun `authoritative server deletion during targeted retry removes stale deferred row`() = runBlocking {
    val mGhost = measurement("m_deleted_remote", "cust_1", 40_000L)
    remoteApplier.applyRemoteMeasurements(
      remoteList = listOf(mGhost),
      fetchMissingCustomers = { MissingParentFetchResult(isAuthoritative = false) },
      deviceId = deviceId,
      serverUpdatedAtById = mapOf("m_deleted_remote" to 40_000L),
      confirmEmptyCursor = true,
      shopId = remoteShopId,
      persistDurableDeferrals = true,
    )
    remoteApplier.applyRemoteCustomers(listOf(customer("cust_1", 45_000L)))

    // Remote doc does not exist on server anymore (fetcher has no "m_deleted_remote", isFromCache = false)
    val outcome = coordinator.onParentsApplied(
      remoteShopId = remoteShopId,
      localShopId = localShopId,
      deviceId = deviceId,
      parentCollection = SyncCollection.CUSTOMERS,
      parentIds = setOf("cust_1"),
    )
    assertEquals(0, outcome.appliedCount)
    assertEquals(0, outcome.remainingDeferredCount)
    assertTrue(db.syncDeferredDao().getAllForDeviceShop(deviceId, remoteShopId).isEmpty())
    assertNull(db.measurementDao().getById("m_deleted_remote"))
  }

  @Test
  fun `process restart recovers more than 30 durable deferred children in chunked whereIn batches without full scan`() = runBlocking {
    val dbFile = File(context.cacheDir, "test_deferred_restart_recovery.db")
    if (dbFile.exists()) dbFile.delete()

    val fetcher = FakeDeferredDocumentFetcher()
    val totalChildren = 65
    val deferredMeasurements = (1..totalChildren).map { idx ->
      val meas = measurement("m_$idx", "cust_bulk", 20_000L + idx)
      fetcher.measurements[meas.measurementId] = meas
      meas
    }

    // Session 1: persist 65 deferred measurements cleanly to disk DB, then simulate app restart
    val diskDb1 = Room.databaseBuilder(context, DarziDatabase::class.java, dbFile.absolutePath)
      .allowMainThreadQueries()
      .build()
    val (devId, lShopId) = initDeviceAndShop(diskDb1)
    val applier1 = SyncRemoteApplier(diskDb1)
    applier1.applyRemoteCustomers(listOf(customer("cust_bulk", 10_000L).copy(shopId = lShopId)))
    // Defer them with missing parent first before parent arrives, matching real out-of-order scenario
    diskDb1.syncDeferredDao().upsertAll(
      deferredMeasurements.map { m ->
        SyncDeferredDocumentEntity(
          deviceId = devId,
          shopId = remoteShopId,
          childCollection = SyncCollection.MEASUREMENTS.firestoreName,
          childDocumentId = m.measurementId,
          blockerType = DeferredBlockerType.PARENT_ENTITY,
          blockerCollection = SyncCollection.CUSTOMERS.firestoreName,
          blockerId = "cust_bulk",
          reason = DeferredBlockerReason.MISSING_PARENT,
          remoteUpdatedAt = m.updatedAt,
          firstSeenAt = 1_000L,
          nextAttemptAt = 0L,
        )
      },
    )
    diskDb1.close()

    // Session 2: reopen fresh DB & coordinator, verify targeted chunked whereIn recovery
    val diskDb2 = Room.databaseBuilder(context, DarziDatabase::class.java, dbFile.absolutePath)
      .allowMainThreadQueries()
      .build()
    try {
      val restartedCoordinator = createCoordinator(diskDb2, fetcher)
      val outcome = restartedCoordinator.retryEligible(
        remoteShopId = remoteShopId,
        localShopId = lShopId,
        deviceId = devId,
        trigger = DeferredRetryTrigger.STARTUP_OR_RESUME,
      )

      assertEquals(65, outcome.appliedCount)
      assertEquals(0, outcome.remainingDeferredCount)
      assertEquals(3, fetcher.fetchCalls.size)
      assertEquals(listOf(30, 30, 5), fetcher.fetchCalls.map { it.documentIds.size })
      assertTrue(fetcher.fetchCalls.all { it.documentIds.size <= SyncDeferredRetryCoordinator.FIRESTORE_WHERE_IN_LIMIT })
      assertTrue(diskDb2.syncDeferredDao().getAllForDeviceShop(devId, remoteShopId).isEmpty())
      assertEquals(65, diskDb2.measurementDao().getByIds(deferredMeasurements.map { it.measurementId }).size)
    } finally {
      diskDb2.close()
      dbFile.delete()
    }
  }
}
