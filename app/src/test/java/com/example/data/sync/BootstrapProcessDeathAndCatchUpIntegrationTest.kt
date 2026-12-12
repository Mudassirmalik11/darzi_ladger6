package com.example.data.sync

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.core.model.DeviceRegistrationStatus
import com.example.core.model.PaymentMethod
import com.example.core.model.ShopUserRole
import com.example.data.local.database.DarziDatabase
import com.example.data.local.entities.BootstrapProgressStatus
import com.example.data.local.entities.CustomerEntity
import com.example.data.local.entities.PaymentEntity
import com.example.data.local.repository.DeviceSyncRepository
import com.example.data.local.repository.OrderRepository
import com.example.data.local.repository.ShopRepository
import com.example.data.remote.AuthUser
import com.example.testing.FakeAuthSessionProvider
import com.example.testing.FakeConnectivityMonitor
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.firestore.FirebaseFirestore
import java.io.File
import kotlinx.coroutines.CancellationException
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
class BootstrapProcessDeathAndCatchUpIntegrationTest {

  private class FakeBootstrapRemoteGateway : BootstrapRemoteGateway {
    data class StoredRemoteDoc(
      val collection: SyncCollection,
      val record: RemoteSyncRecord,
      val updatedAtSortMillis: Long?,
      val createdAtSortMillis: Long? = updatedAtSortMillis,
    )

    val docsByCollection = HashMap<SyncCollection, LinkedHashMap<String, StoredRemoteDoc>>()
    var countAllCalls = 0
    var countUpdatedAtCalls = 0
    var fetchLatestCalls = 0
    var fetchOrderedPageCalls = 0
    var fetchDocIdPageCalls = 0
    var fetchCatchupPageCalls = 0

    var failOnDocIdPageAttempt: Int? = null
    var failOnOrderedPageAttempt: Int? = null
    var failOnCatchupPageAttempt: Int? = null
    var onBeforeDocIdPageFetch: ((attemptNumber: Int, afterDocumentId: String?) -> Unit)? = null

    fun resetCallCounters() {
      countAllCalls = 0
      countUpdatedAtCalls = 0
      fetchLatestCalls = 0
      fetchOrderedPageCalls = 0
      fetchDocIdPageCalls = 0
      fetchCatchupPageCalls = 0
    }

    val callLog = mutableListOf<String>()

    fun putDoc(
      collection: SyncCollection,
      record: RemoteSyncRecord,
      updatedAtFieldMillis: Long?,
      createdAtFieldMillis: Long? = updatedAtFieldMillis,
    ) {
      val map = docsByCollection.getOrPut(collection) { LinkedHashMap() }
      map[record.id] = StoredRemoteDoc(
        collection = collection,
        record = record,
        updatedAtSortMillis = updatedAtFieldMillis,
        createdAtSortMillis = createdAtFieldMillis,
      )
    }

    override suspend fun countAll(shopId: String, collection: SyncCollection): Long {
      countAllCalls += 1
      callLog.add("countAll")
      return docsByCollection[collection]?.size?.toLong() ?: 0L
    }

    override suspend fun countWithUpdatedAt(shopId: String, collection: SyncCollection): Long {
      countUpdatedAtCalls += 1
      callLog.add("countWithUpdatedAt")
      return docsByCollection[collection]?.values?.count { it.updatedAtSortMillis != null }?.toLong() ?: 0L
    }

    override suspend fun fetchLatestUpdatedAtMillis(
      shopId: String,
      localShopId: String,
      collection: SyncCollection,
    ): LatestTimestampFetchResult {
      fetchLatestCalls += 1
      callLog.add("fetchLatest")
      val maxDoc = docsByCollection[collection]?.values
        ?.filter { it.updatedAtSortMillis != null }
        ?.maxByOrNull { it.updatedAtSortMillis!! }
      return LatestTimestampFetchResult(
        serverUpdatedAtMillis = maxDoc?.record?.serverUpdatedAtMillis,
        rawDocumentCount = if (maxDoc != null) 1 else 0,
        isFromCache = false,
      )
    }

    override suspend fun fetchOrderedUpdatedAtPage(
      shopId: String,
      localShopId: String,
      collection: SyncCollection,
      afterCursor: BootstrapPageCursor?,
      resumeUpdatedAtMillis: Long?,
      pageSize: Long,
    ): BootstrapRemotePage {
      fetchOrderedPageCalls += 1
      callLog.add("fetchOrdered")
      if (failOnOrderedPageAttempt == fetchOrderedPageCalls) {
        failOnOrderedPageAttempt = null
        throw IllegalStateException("Simulated network/process failure on ordered page #$fetchOrderedPageCalls")
      }
      val allSorted = docsByCollection[collection]?.values
        .orEmpty()
        .filter { it.updatedAtSortMillis != null }
        .sortedWith(compareBy<StoredRemoteDoc> { it.updatedAtSortMillis!! }.thenBy { it.record.id })

      val keyCursor = afterCursor?.toKeyCursor()
      val filtered = when {
        keyCursor?.resumeUpdatedAtMillis != null && !keyCursor.lastDocumentId.isNullOrBlank() ->
          allSorted.filter { doc ->
            val ts = doc.updatedAtSortMillis!!
            ts > keyCursor.resumeUpdatedAtMillis ||
              (ts == keyCursor.resumeUpdatedAtMillis && doc.record.id > keyCursor.lastDocumentId)
          }
        resumeUpdatedAtMillis != null ->
          allSorted.filter { it.updatedAtSortMillis!! > resumeUpdatedAtMillis }
        else -> allSorted
      }
      val slice = filtered.take(pageSize.toInt())
      val last = slice.lastOrNull()
      return BootstrapRemotePage(
        records = slice.map { it.record },
        rawDocumentCount = slice.size,
        isFromCache = false,
        nextCursor = last?.let {
          BootstrapPageCursor.KeyCursor(
            lastDocumentId = it.record.id,
            resumeUpdatedAtMillis = it.updatedAtSortMillis,
          )
        },
      )
    }

    override suspend fun fetchDocumentIdPage(
      shopId: String,
      localShopId: String,
      collection: SyncCollection,
      afterCursor: BootstrapPageCursor?,
      afterDocumentId: String?,
      pageSize: Long,
    ): BootstrapRemotePage {
      fetchDocIdPageCalls += 1
      val effectiveAfterId = (afterCursor as? BootstrapPageCursor.KeyCursor)?.lastDocumentId ?: afterDocumentId
      callLog.add("fetchDocId(after=$effectiveAfterId)")
      onBeforeDocIdPageFetch?.invoke(fetchDocIdPageCalls, effectiveAfterId)
      if (failOnDocIdPageAttempt == fetchDocIdPageCalls) {
        failOnDocIdPageAttempt = null
        throw IllegalStateException("Simulated process death on documentId page #$fetchDocIdPageCalls")
      }
      val sorted = docsByCollection[collection]?.values
        .orEmpty()
        .sortedBy { it.record.id }
      val filtered = if (!effectiveAfterId.isNullOrBlank()) {
        sorted.filter { it.record.id > effectiveAfterId }
      } else {
        sorted
      }
      val page = filtered.take(pageSize.toInt())
      val lastId = page.lastOrNull()?.record?.id
      return BootstrapRemotePage(
        records = page.map { it.record },
        rawDocumentCount = page.size,
        isFromCache = false,
        nextCursor = lastId?.let { BootstrapPageCursor.KeyCursor(lastDocumentId = it) },
      )
    }

    override suspend fun fetchCatchupPage(
      shopId: String,
      localShopId: String,
      collection: SyncCollection,
      fieldName: String,
      sinceMillis: Long,
      afterCursor: BootstrapPageCursor?,
      pageSize: Long,
    ): BootstrapRemotePage {
      fetchCatchupPageCalls += 1
      val keyCursor = afterCursor?.toKeyCursor()
      callLog.add("fetchCatchup(field=$fieldName,since=$sinceMillis,after=${keyCursor?.lastDocumentId})")
      if (failOnCatchupPageAttempt == fetchCatchupPageCalls) {
        failOnCatchupPageAttempt = null
        throw IllegalStateException("Simulated process death on catchup page #$fetchCatchupPageCalls")
      }
      val allSorted = docsByCollection[collection]?.values
        .orEmpty()
        .mapNotNull { doc ->
          val fieldTs = if (fieldName == "createdAt") doc.createdAtSortMillis else doc.updatedAtSortMillis
          if (fieldTs != null && fieldTs > sinceMillis) fieldTs to doc else null
        }
        .sortedWith(compareBy<Pair<Long, StoredRemoteDoc>> { it.first }.thenBy { it.second.record.id })

      val filtered = if (keyCursor?.resumeUpdatedAtMillis != null && !keyCursor.lastDocumentId.isNullOrBlank()) {
        allSorted.filter { (ts, doc) ->
          ts > keyCursor.resumeUpdatedAtMillis ||
            (ts == keyCursor.resumeUpdatedAtMillis && doc.record.id > keyCursor.lastDocumentId)
        }
      } else {
        allSorted
      }
      val page = filtered.take(pageSize.toInt())
      val last = page.lastOrNull()
      return BootstrapRemotePage(
        records = page.map { it.second.record },
        rawDocumentCount = page.size,
        isFromCache = false,
        nextCursor = last?.let { (ts, doc) ->
          BootstrapPageCursor.KeyCursor(
            lastDocumentId = doc.record.id,
            resumeUpdatedAtMillis = ts,
            resumeTimestampSeconds = ts / 1_000L,
            resumeTimestampNanos = ((ts % 1_000L) * 1_000_000L).toInt(),
          )
        },
      )
    }
  }

  private lateinit var context: Context
  private lateinit var firestore: FirebaseFirestore
  private lateinit var dbFile: File
  private val remoteShopId = "shop_remote_1"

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
    dbFile = File(context.cacheDir, "test_bootstrap_process_death_${System.nanoTime()}.db")
    if (dbFile.exists()) dbFile.delete()
  }

  @After
  fun tearDown() {
    if (dbFile.exists()) dbFile.delete()
  }

  private fun openDiskDb(): DarziDatabase = Room.databaseBuilder(context, DarziDatabase::class.java, dbFile.absolutePath)
    .allowMainThreadQueries()
    .build()

  private fun initDeviceAndShop(db: DarziDatabase): Pair<String, String> = runBlocking {
    val shopRepo = ShopRepository(db)
    val deviceRepo = DeviceSyncRepository(db)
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

  private fun createSyncEngine(
    db: DarziDatabase,
    gateway: BootstrapRemoteGateway,
    pageSize: Long = 3L,
  ): SyncEngine {
    val shopRepo = ShopRepository(db)
    val engine = SyncEngine(
      database = db,
      db = firestore,
      authSessionProvider = FakeAuthSessionProvider(AuthUser("owner_1", "Owner", "owner@darzi.pk")),
      connectivityMonitor = FakeConnectivityMonitor(initialOnline = true),
      deviceSyncRepository = DeviceSyncRepository(db),
      shopRepository = shopRepo,
      orderRepository = OrderRepository(db, shopRepo),
    )
    engine.bootstrapRemoteGateway = gateway
    engine.bootstrapPageSize = pageSize
    return engine
  }

  private fun customerRecord(
    localShopId: String,
    id: String,
    updatedAt: Long,
    hasUpdatedAtField: Boolean = true,
  ): RemoteSyncRecord.Customer = RemoteSyncRecord.Customer(
    id = id,
    serverUpdatedAtMillis = if (hasUpdatedAtField) updatedAt else null,
    hasServerUpdatedAtField = hasUpdatedAtField,
    entity = CustomerEntity(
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
    ),
  )

  private fun paymentRecord(
    id: String,
    orderId: String,
    createdAt: Long,
    updatedAtFieldMillis: Long?,
  ): RemoteSyncRecord.Payment = RemoteSyncRecord.Payment(
    id = id,
    serverUpdatedAtMillis = updatedAtFieldMillis ?: createdAt,
    hasServerUpdatedAtField = updatedAtFieldMillis != null,
    entity = PaymentEntity(
      paymentId = id,
      orderId = orderId,
      amountPkr = 1000L,
      paymentMethod = PaymentMethod.CASH,
      note = "Advance",
      createdAt = createdAt,
      deviceId = "remote_dev",
    ),
  )

  @Test
  fun `process death after initial IN_PROGRESS checkpoint before Page 1 resumes without repeating aggregation queries`() = runBlocking {
    val gateway = FakeBootstrapRemoteGateway()
    val db1 = openDiskDb()
    val (deviceId, localShopId) = initDeviceAndShop(db1)

    // Populate mixed timestamped/untimestamped docs to exercise PAGINATED_DOCUMENT_ID + catchupWatermark
    gateway.putDoc(SyncCollection.CUSTOMERS, customerRecord(localShopId, "c_1", 10_000L, hasUpdatedAtField = true), updatedAtFieldMillis = 10_000L)
    gateway.putDoc(SyncCollection.CUSTOMERS, customerRecord(localShopId, "c_2", 30_000L, hasUpdatedAtField = false), updatedAtFieldMillis = null)
    gateway.putDoc(SyncCollection.CUSTOMERS, customerRecord(localShopId, "c_3", 50_000L, hasUpdatedAtField = true), updatedAtFieldMillis = 50_000L)

    val engine1 = createSyncEngine(db1, gateway, pageSize = 2L)
    engine1.beforeFirstBootstrapPageTestHook = {
      throw CancellationException("Simulated process termination before Page 1 fetch")
    }

    val crashed = runCatching {
      engine1.runCollectionBootstrap(remoteShopId, deviceId, SyncCollection.CUSTOMERS)
    }.exceptionOrNull()
    assertTrue(crashed is CancellationException)
    assertEquals(1, gateway.countAllCalls)
    assertEquals(1, gateway.countUpdatedAtCalls)
    assertEquals(1, gateway.fetchLatestCalls)
    assertEquals(0, gateway.fetchDocIdPageCalls)

    val persistedInitial = db1.syncBootstrapDao().getProgress(deviceId, remoteShopId, "customers")
    assertNotNull(persistedInitial)
    assertEquals(BootstrapProgressStatus.IN_PROGRESS, persistedInitial?.status)
    assertEquals(0, persistedInitial?.pageNumber)
    assertEquals(40_000L, persistedInitial?.catchupWatermark)
    assertEquals(1L, persistedInitial?.expectedUntimestampedCount)
    assertEquals(1L, persistedInitial?.checkpointVersion)
    engine1.stopRealtimeSync()
    db1.close()

    // Restart with fresh Room DB & SyncEngine, reset gateway call counters
    gateway.resetCallCounters()
    val db2 = openDiskDb()
    try {
      val engine2 = createSyncEngine(db2, gateway, pageSize = 2L)
      val finalCursor = engine2.runCollectionBootstrap(remoteShopId, deviceId, SyncCollection.CUSTOMERS)
      engine2.stopRealtimeSync()

      // Must NOT repeat initial count() or latest-timestamp queries (note: Phase 2 end performs 2 post-verification counts!)
      assertEquals(0, gateway.fetchLatestCalls)
      assertEquals(1, gateway.countAllCalls) // only Phase 2 post-verification countAll
      assertEquals(1, gateway.countUpdatedAtCalls) // only Phase 2 post-verification countWithUpdatedAt
      assertEquals(50_000L, finalCursor)
      assertEquals(3, db2.customerDao().getByIds(listOf("c_1", "c_2", "c_3")).size)
      val completed = db2.syncBootstrapDao().getProgress(deviceId, remoteShopId, "customers")!!
      assertEquals(BootstrapProgressStatus.COMPLETED, completed.status)
    } finally {
      db2.close()
    }
  }

  @Test
  fun `process death mid ORDERED_UPDATED_AT with timestamp ties resumes cleanly without skipping boundary ties`() = runBlocking {
    val gateway = FakeBootstrapRemoteGateway()
    val db1 = openDiskDb()
    val (deviceId, localShopId) = initDeviceAndShop(db1)

    // Page 1 (size 3) will fetch c_1(10s), c_2(20s), c_3(20s); boundary tie c_4(20s) + c_5(30s) live on Page 2
    gateway.putDoc(SyncCollection.CUSTOMERS, customerRecord(localShopId, "c_1", 10_000L), 10_000L)
    gateway.putDoc(SyncCollection.CUSTOMERS, customerRecord(localShopId, "c_2", 20_000L), 20_000L)
    gateway.putDoc(SyncCollection.CUSTOMERS, customerRecord(localShopId, "c_3", 20_000L), 20_000L)
    gateway.putDoc(SyncCollection.CUSTOMERS, customerRecord(localShopId, "c_4", 20_000L), 20_000L)
    gateway.putDoc(SyncCollection.CUSTOMERS, customerRecord(localShopId, "c_5", 30_000L), 30_000L)

    // Simulate process death when requesting Page 2 after Page 1 commits
    gateway.failOnOrderedPageAttempt = 2
    val engine1 = createSyncEngine(db1, gateway, pageSize = 3L)
    val err = runCatching {
      engine1.runCollectionBootstrap(remoteShopId, deviceId, SyncCollection.CUSTOMERS)
    }.exceptionOrNull()
    assertNotNull(err)

    val checkpoint = db1.syncBootstrapDao().getProgress(deviceId, remoteShopId, "customers")!!
    assertEquals(BootstrapProgressStatus.IN_PROGRESS, checkpoint.status)
    assertEquals(1, checkpoint.pageNumber)
    assertEquals(10_000L, checkpoint.resumeUpdatedAtMillis)
    assertEquals(10_000L, db1.deviceSyncDao().getSyncMetadata(deviceId)?.lastPulledCustomers)
    engine1.stopRealtimeSync()
    db1.close()

    // Restart and resume ORDERED_UPDATED_AT without repeating initial aggregation counts
    gateway.resetCallCounters()
    val db2 = openDiskDb()
    try {
      val engine2 = createSyncEngine(db2, gateway, pageSize = 3L)
      val finalCursor = engine2.runCollectionBootstrap(remoteShopId, deviceId, SyncCollection.CUSTOMERS)
      engine2.stopRealtimeSync()

      assertEquals(0, gateway.countAllCalls)
      assertEquals(0, gateway.countUpdatedAtCalls)
      assertEquals(30_000L, finalCursor)
      val allLoaded = db2.customerDao().getByIds(listOf("c_1", "c_2", "c_3", "c_4", "c_5"))
      assertEquals(setOf("c_1", "c_2", "c_3", "c_4", "c_5"), allLoaded.map { it.customerId }.toSet())
      assertEquals(
        BootstrapProgressStatus.COMPLETED,
        db2.syncBootstrapDao().getProgress(deviceId, remoteShopId, "customers")?.status,
      )
    } finally {
      db2.close()
    }
  }

  @Test
  fun `process death mid PAGINATED_DOCUMENT_ID Phase 1 and Phase 2 CATCH_UP resumes from checkpoints cleanly`() = runBlocking {
    val gateway = FakeBootstrapRemoteGateway()
    val db1 = openDiskDb()
    val (deviceId, localShopId) = initDeviceAndShop(db1)

    gateway.putDoc(SyncCollection.CUSTOMERS, customerRecord(localShopId, "c_1", 10_000L, hasUpdatedAtField = false), updatedAtFieldMillis = null)
    gateway.putDoc(SyncCollection.CUSTOMERS, customerRecord(localShopId, "c_2", 20_000L, hasUpdatedAtField = true), updatedAtFieldMillis = 20_000L)
    gateway.putDoc(SyncCollection.CUSTOMERS, customerRecord(localShopId, "c_3", 30_000L, hasUpdatedAtField = true), updatedAtFieldMillis = 30_000L)
    gateway.putDoc(SyncCollection.CUSTOMERS, customerRecord(localShopId, "c_4", 40_000L, hasUpdatedAtField = true), updatedAtFieldMillis = 40_000L)

    // Crash on Page 2 of Phase 1 (after c_1, c_2 committed)
    gateway.failOnDocIdPageAttempt = 2
    val engine1 = createSyncEngine(db1, gateway, pageSize = 2L)
    assertTrue(
      runCatching { engine1.runCollectionBootstrap(remoteShopId, deviceId, SyncCollection.CUSTOMERS) }.isFailure,
    )
    val midPhase1 = db1.syncBootstrapDao().getProgress(deviceId, remoteShopId, "customers")!!
    assertEquals(BootstrapProgressStatus.IN_PROGRESS, midPhase1.status)
    assertEquals("c_2", midPhase1.lastDocumentId)
    assertNull(db1.deviceSyncDao().getSyncMetadata(deviceId)?.lastPulledCustomers)
    engine1.stopRealtimeSync()
    db1.close()

    // Resume Phase 1 (starts after c_2), complete Phase 1 -> enter CATCH_UP, then simulate crash right before CATCH_UP queries
    gateway.resetCallCounters()
    val db2 = openDiskDb()
    val engine2 = createSyncEngine(db2, gateway, pageSize = 2L)
    engine2.beforeCatchupPhaseTestHook = {
      throw CancellationException("Simulated process death right after Phase 1 committed CATCH_UP")
    }
    val catchupCrash = runCatching {
      engine2.runCollectionBootstrap(remoteShopId, deviceId, SyncCollection.CUSTOMERS)
    }.exceptionOrNull()
    assertTrue(catchupCrash is CancellationException)
    assertEquals(BootstrapProgressStatus.CATCH_UP, db2.syncBootstrapDao().getProgress(deviceId, remoteShopId, "customers")?.status)
    assertNull(db2.deviceSyncDao().getSyncMetadata(deviceId)?.lastPulledCustomers)
    engine2.stopRealtimeSync()
    db2.close()

    // While paused between restarts, c_5 arrives remotely
    gateway.putDoc(SyncCollection.CUSTOMERS, customerRecord(localShopId, "c_5", 60_000L, hasUpdatedAtField = true), updatedAtFieldMillis = 60_000L)

    // Final resume from CATCH_UP must skip Phase 1 documentId scans entirely, catch c_5 first,
    // and only run untimestamped reconciliation afterwards since untimestamped c_1 still exists.
    gateway.callLog.clear()
    gateway.resetCallCounters()
    val db3 = openDiskDb()
    try {
      val engine3 = createSyncEngine(db3, gateway, pageSize = 2L)
      val finalCursor = engine3.runCollectionBootstrap(remoteShopId, deviceId, SyncCollection.CUSTOMERS)
      engine3.stopRealtimeSync()

      val firstCatchupIdx = gateway.callLog.indexOfFirst { it.startsWith("fetchCatchup") }
      val firstDocIdIdx = gateway.callLog.indexOfFirst { it.startsWith("fetchDocId") }
      assertTrue(firstCatchupIdx >= 0)
      assertTrue(firstDocIdIdx > firstCatchupIdx) // Phase 1 was skipped; docId calls occurred only during Phase 3 reconciliation
      assertTrue(gateway.fetchCatchupPageCalls >= 1)
      assertEquals(60_000L, finalCursor)
      assertEquals(5, db3.customerDao().getByIds(listOf("c_1", "c_2", "c_3", "c_4", "c_5")).size)
      assertEquals(
        BootstrapProgressStatus.COMPLETED,
        db3.syncBootstrapDao().getProgress(deviceId, remoteShopId, "customers")?.status,
      )
    } finally {
      db3.close()
    }
  }

  @Test
  fun `untimestamped 0L fallback watermark catches concurrent timestamped write, legacy createdAt payment, and rogue untimestamped insert`() = runBlocking {
    // 1. All existing customers lack `updatedAt` (catchupWatermark = 0L); concurrent timestamped doc sorts BEFORE scan cursor
    val db1 = openDiskDb()
    val (deviceId, localShopId) = initDeviceAndShop(db1)
    try {
      val gateway = FakeBootstrapRemoteGateway()
      gateway.putDoc(SyncCollection.CUSTOMERS, customerRecord(localShopId, "c_b", 10_000L, hasUpdatedAtField = false), updatedAtFieldMillis = null)
      gateway.putDoc(SyncCollection.CUSTOMERS, customerRecord(localShopId, "c_d", 10_000L, hasUpdatedAtField = false), updatedAtFieldMillis = null)
      gateway.putDoc(SyncCollection.CUSTOMERS, customerRecord(localShopId, "c_f", 10_000L, hasUpdatedAtField = false), updatedAtFieldMillis = null)
      var injected = false
      gateway.onBeforeDocIdPageFetch = { attempt, _ ->
        // Inject right after Page 1 (before Page 2) so "a_concurrent_ts" & "a_rogue_nots" sort before Phase 1's startAfter("c_d")
        if (attempt == 2 && !injected) {
          injected = true
          gateway.putDoc(
            SyncCollection.CUSTOMERS,
            customerRecord(localShopId, "a_concurrent_ts", 50_000L, hasUpdatedAtField = true),
            updatedAtFieldMillis = 50_000L,
          )
          gateway.putDoc(
            SyncCollection.CUSTOMERS,
            customerRecord(localShopId, "a_rogue_nots", 12_000L, hasUpdatedAtField = false),
            updatedAtFieldMillis = null,
          )
        }
      }

      val engine = createSyncEngine(db1, gateway, pageSize = 2L)
      val customerCursor = engine.runCollectionBootstrap(remoteShopId, deviceId, SyncCollection.CUSTOMERS)
      assertEquals(50_000L, customerCursor)
      val recoveredCustomers = db1.customerDao().getByIds(listOf("a_concurrent_ts", "a_rogue_nots", "c_b", "c_d", "c_f"))
      assertEquals(
        setOf("a_concurrent_ts", "a_rogue_nots", "c_b", "c_d", "c_f"),
        recoveredCustomers.map { it.customerId }.toSet(),
      )

      // 2. Payments: legacy untimestamped createdAt-only payment arriving mid-Phase 1 before current scan cursor
      db1.orderDao().insert(
        com.example.data.local.entities.OrderEntity(
          orderId = "ord_1",
          shopId = localShopId,
          customerId = "c_b",
          orderNumber = 1001,
          suitCount = 1,
          deliveryDate = 90_000L,
          totalAmountPkr = 5000L,
          paidAmountPkr = 0L,
          remainingAmountPkr = 5000L,
          orderStatus = com.example.core.model.OrderStatus.PENDING,
          paymentStatus = com.example.core.model.PaymentStatus.UNPAID,
          measurementSnapshotJson = com.example.core.model.SnapshotJson.encodeMeasurement(
            com.example.core.model.MeasurementSnapshot(
              kameezLambai = 40.0,
              tera = 18.0,
              bazu = 24.0,
              chati = 42.0,
              kamar = 38.0,
              gheraDaman = 22.0,
              galaCollar = 16.0,
              cuff = 9.0,
              shalwarLambai = 38.0,
              paincha = 8.0,
              gheraAsan = 16.0,
            ),
          ),
          styleSnapshotJson = com.example.core.model.SnapshotJson.encodeStyle(
            com.example.core.model.StyleSnapshot(
              neckStyle = com.example.core.model.NeckStyle.BAN,
              damanStyle = com.example.core.model.DamanStyle.GOL,
              pocketStyle = com.example.core.model.PocketStyle.FRONT,
              sleeveStyle = com.example.core.model.SleeveStyle.PLAIN,
              silaiStyle = com.example.core.model.SilaiStyle.SINGLE,
            ),
          ),
          createdAt = 10_000L,
          updatedAt = 10_000L,
          version = 1L,
          lastModifiedByDevice = "remote_dev",
        ),
      )

      gateway.onBeforeDocIdPageFetch = null
      gateway.resetCallCounters()
      gateway.putDoc(SyncCollection.PAYMENTS, paymentRecord("p_b", "ord_1", createdAt = 10_000L, updatedAtFieldMillis = null), updatedAtFieldMillis = null, createdAtFieldMillis = 10_000L)
      gateway.putDoc(SyncCollection.PAYMENTS, paymentRecord("p_d", "ord_1", createdAt = 20_000L, updatedAtFieldMillis = null), updatedAtFieldMillis = null, createdAtFieldMillis = 20_000L)
      gateway.putDoc(SyncCollection.PAYMENTS, paymentRecord("p_f", "ord_1", createdAt = 30_000L, updatedAtFieldMillis = null), updatedAtFieldMillis = null, createdAtFieldMillis = 30_000L)

      var injectedPay = false
      gateway.onBeforeDocIdPageFetch = { attempt, _ ->
        if (attempt == 2 && !injectedPay) {
          injectedPay = true
          gateway.putDoc(
            SyncCollection.PAYMENTS,
            paymentRecord("p_a_legacy_concurrent", "ord_1", createdAt = 75_000L, updatedAtFieldMillis = null),
            updatedAtFieldMillis = null,
            createdAtFieldMillis = 75_000L,
          )
        }
      }

      val paymentCursor = engine.runCollectionBootstrap(remoteShopId, deviceId, SyncCollection.PAYMENTS)
      engine.stopRealtimeSync()
      assertEquals(75_000L, paymentCursor)
      assertNotNull(db1.paymentDao().getExistingIds(listOf("p_a_legacy_concurrent")).singleOrNull())
      assertEquals(
        setOf("p_a_legacy_concurrent", "p_b", "p_d", "p_f"),
        db1.paymentDao().getExistingIds(listOf("p_a_legacy_concurrent", "p_b", "p_d", "p_f")).toSet(),
      )
    } finally {
      db1.close()
    }
  }
}
