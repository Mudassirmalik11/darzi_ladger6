package com.example.data.sync

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.core.model.DamanStyle
import com.example.core.model.DeviceRegistrationStatus
import com.example.core.model.NeckStyle
import com.example.core.model.PocketStyle
import com.example.core.model.ShopUserRole
import com.example.core.model.SilaiStyle
import com.example.core.model.SleeveStyle
import com.example.data.local.database.DarziDatabase
import com.example.data.local.entities.BootstrapProgressStatus
import com.example.data.local.entities.CustomerEntity
import com.example.data.local.entities.MeasurementEntity
import com.example.data.local.repository.DeviceSyncRepository
import com.example.data.local.repository.OrderRepository
import com.example.data.local.repository.ShopRepository
import com.example.data.remote.AuthUser
import com.example.testing.FakeAuthSessionProvider
import com.example.testing.FakeConnectivityMonitor
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class UntimestampedReconciliationIntegrationTest {

  private class RecordingGateway : BootstrapRemoteGateway {
    data class DocEntry(
      val record: RemoteSyncRecord,
      val updatedAtSortMillis: Long?,
    )

    val docs = HashMap<SyncCollection, LinkedHashMap<String, DocEntry>>()
    val docIdAfterHistory = mutableListOf<String?>()
    var countAllCalls = 0
    var countWithUpdatedAtCalls = 0
    var failOnDocIdCallNumber: Int? = null
    var onBeforeDocIdFetch: ((callNumber: Int, afterId: String?) -> Unit)? = null

    fun putDoc(
      collection: SyncCollection,
      record: RemoteSyncRecord,
      updatedAtFieldMillis: Long?,
    ) {
      docs.getOrPut(collection) { LinkedHashMap() }[record.id] = DocEntry(record, updatedAtFieldMillis)
    }

    fun deleteDoc(collection: SyncCollection, id: String) {
      docs[collection]?.remove(id)
    }

    fun resetTracking() {
      docIdAfterHistory.clear()
      countAllCalls = 0
      countWithUpdatedAtCalls = 0
    }

    override suspend fun countAll(shopId: String, collection: SyncCollection): Long {
      countAllCalls += 1
      return docs[collection]?.size?.toLong() ?: 0L
    }

    override suspend fun countWithUpdatedAt(shopId: String, collection: SyncCollection): Long {
      countWithUpdatedAtCalls += 1
      return docs[collection]?.values?.count { it.updatedAtSortMillis != null }?.toLong() ?: 0L
    }

    override suspend fun fetchLatestUpdatedAtMillis(
      shopId: String,
      localShopId: String,
      collection: SyncCollection,
    ): LatestTimestampFetchResult {
      val maxDoc = docs[collection]?.values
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
      val sorted = docs[collection]?.values
        .orEmpty()
        .filter { it.updatedAtSortMillis != null }
        .sortedWith(compareBy<DocEntry> { it.updatedAtSortMillis!! }.thenBy { it.record.id })
      val key = afterCursor?.toKeyCursor()
      val filtered = when {
        key?.resumeUpdatedAtMillis != null && !key.lastDocumentId.isNullOrBlank() ->
          sorted.filter {
            val ts = it.updatedAtSortMillis!!
            ts > key.resumeUpdatedAtMillis || (ts == key.resumeUpdatedAtMillis && it.record.id > key.lastDocumentId)
          }
        resumeUpdatedAtMillis != null ->
          sorted.filter { it.updatedAtSortMillis!! > resumeUpdatedAtMillis }
        else -> sorted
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
      val callNum = docIdAfterHistory.size + 1
      val effectiveAfter = (afterCursor as? BootstrapPageCursor.KeyCursor)?.lastDocumentId ?: afterDocumentId
      docIdAfterHistory.add(effectiveAfter)
      onBeforeDocIdFetch?.invoke(callNum, effectiveAfter)
      if (failOnDocIdCallNumber == callNum) {
        failOnDocIdCallNumber = null
        throw IllegalStateException("Simulated termination on docId call #$callNum")
      }
      val sorted = docs[collection]?.values.orEmpty().sortedBy { it.record.id }
      val filtered = if (!effectiveAfter.isNullOrBlank()) {
        sorted.filter { it.record.id > effectiveAfter }
      } else {
        sorted
      }
      val slice = filtered.take(pageSize.toInt())
      return BootstrapRemotePage(
        records = slice.map { it.record },
        rawDocumentCount = slice.size,
        isFromCache = false,
        nextCursor = slice.lastOrNull()?.let { BootstrapPageCursor.KeyCursor(lastDocumentId = it.record.id) },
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
      val sorted = docs[collection]?.values
        .orEmpty()
        .filter { it.updatedAtSortMillis != null && it.updatedAtSortMillis > sinceMillis }
        .sortedWith(compareBy<DocEntry> { it.updatedAtSortMillis!! }.thenBy { it.record.id })
      val key = afterCursor?.toKeyCursor()
      val filtered = if (key?.resumeUpdatedAtMillis != null && !key.lastDocumentId.isNullOrBlank()) {
        sorted.filter {
          val ts = it.updatedAtSortMillis!!
          ts > key.resumeUpdatedAtMillis || (ts == key.resumeUpdatedAtMillis && it.record.id > key.lastDocumentId)
        }
      } else {
        sorted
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
  }

  private lateinit var context: Context
  private lateinit var firestore: FirebaseFirestore
  private lateinit var dbFile: File
  private val remoteShopId = "shop_remote_recon"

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
    dbFile = File(context.cacheDir, "test_untimestamped_recon_${System.nanoTime()}.db")
    if (dbFile.exists()) dbFile.delete()
  }

  @After
  fun tearDown() {
    if (dbFile.exists()) dbFile.delete()
  }

  private fun openDiskDb(): DarziDatabase =
    Room.databaseBuilder(context, DarziDatabase::class.java, dbFile.absolutePath)
      .allowMainThreadQueries()
      .build()

  private suspend fun initDeviceAndShop(db: DarziDatabase): Pair<String, String> {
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
    return device.deviceId to shop.shopId
  }

  private fun createSyncEngine(
    db: DarziDatabase,
    gateway: BootstrapRemoteGateway,
    pageSize: Long = 2L,
  ): SyncEngine {
    val shopRepo = ShopRepository(db)
    return SyncEngine(
      database = db,
      db = firestore,
      authSessionProvider = FakeAuthSessionProvider(AuthUser("owner_1", "Owner", "owner@darzi.pk")),
      connectivityMonitor = FakeConnectivityMonitor(initialOnline = true),
      deviceSyncRepository = DeviceSyncRepository(db),
      shopRepository = shopRepo,
      orderRepository = OrderRepository(db, shopRepo),
    ).apply {
      bootstrapRemoteGateway = gateway
      bootstrapPageSize = pageSize
    }
  }

  private fun customer(
    localShopId: String,
    id: String,
    name: String = "Customer $id",
    updatedAt: Long = 10_000L,
    version: Long = 1L,
    hasUpdatedAtField: Boolean = true,
  ) = RemoteSyncRecord.Customer(
    id = id,
    serverUpdatedAtMillis = if (hasUpdatedAtField) updatedAt else null,
    hasServerUpdatedAtField = hasUpdatedAtField,
    entity = CustomerEntity(
      customerId = id,
      shopId = localShopId,
      name = name,
      phone = "0300-1111111",
      normalizedPhone = "03001111111",
      notes = "",
      createdAt = 10_000L,
      updatedAt = updatedAt,
      version = version,
      lastModifiedByDevice = "remote_dev",
    ),
  )

  private fun measurement(
    id: String,
    customerId: String,
    chati: Double = 40.0,
    notes: String = "",
    updatedAt: Long = 10_000L,
    version: Long = 1L,
    hasUpdatedAtField: Boolean = true,
  ) = RemoteSyncRecord.Measurement(
    id = id,
    serverUpdatedAtMillis = if (hasUpdatedAtField) updatedAt else null,
    hasServerUpdatedAtField = hasUpdatedAtField,
    entity = MeasurementEntity(
      measurementId = id,
      customerId = customerId,
      label = "Standard",
      isCurrent = true,
      kameezLambai = 40.0,
      tera = 18.0,
      bazu = 24.0,
      chati = chati,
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
      notes = notes,
      createdAt = 10_000L,
      updatedAt = updatedAt,
      version = version,
      lastModifiedByDevice = "remote_dev",
    ),
  )

  @Test
  fun `existing untimestamped customer modified after scan cursor passes its id updates Room row despite unchanged counts`() = runBlocking {
    val db = openDiskDb()
    try {
      val (deviceId, localShopId) = initDeviceAndShop(db)
      val gateway = RecordingGateway()
      gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "c_a", name = "Old Name", updatedAt = 10_000L, version = 1L, hasUpdatedAtField = false), null)
      gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "c_b", updatedAt = 10_000L, hasUpdatedAtField = true), 10_000L)
      gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "c_c", updatedAt = 20_000L, hasUpdatedAtField = true), 20_000L)
      gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "c_d", updatedAt = 30_000L, hasUpdatedAtField = true), 30_000L)

      var modifiedAfterPage1 = false
      gateway.onBeforeDocIdFetch = { callNum, _ ->
        // Page 2 of Phase 1 (after c_a, c_b already committed): update c_a STILL without updatedAt!
        if (callNum == 2 && !modifiedAfterPage1) {
          modifiedAfterPage1 = true
          gateway.putDoc(
            SyncCollection.CUSTOMERS,
            customer(localShopId, "c_a", name = "Updated Untimestamped Name", updatedAt = 45_000L, version = 2L, hasUpdatedAtField = false),
            updatedAtFieldMillis = null,
          )
        }
      }

      val engine = createSyncEngine(db, gateway, pageSize = 2L)
      engine.runCollectionBootstrap(remoteShopId, deviceId, SyncCollection.CUSTOMERS)
      engine.stopRealtimeSync()

      val localCustomer = db.customerDao().getById("c_a")
      assertNotNull(localCustomer)
      assertEquals("Updated Untimestamped Name", localCustomer?.name)
      assertEquals(2L, localCustomer?.version)
    } finally {
      db.close()
    }
  }

  @Test
  fun `existing untimestamped measurement modified during bootstrap updates Room row despite unchanged counts`() = runBlocking {
    val db = openDiskDb()
    try {
      val (deviceId, localShopId) = initDeviceAndShop(db)
      db.customerDao().insert(customer(localShopId, "c_1", updatedAt = 10_000L).entity)

      val gateway = RecordingGateway()
      gateway.putDoc(SyncCollection.MEASUREMENTS, measurement("m_a", "c_1", chati = 38.0, notes = "Old fit", updatedAt = 10_000L, version = 1L, hasUpdatedAtField = false), null)
      gateway.putDoc(SyncCollection.MEASUREMENTS, measurement("m_b", "c_1", updatedAt = 10_000L, hasUpdatedAtField = true), 10_000L)
      gateway.putDoc(SyncCollection.MEASUREMENTS, measurement("m_c", "c_1", updatedAt = 20_000L, hasUpdatedAtField = true), 20_000L)
      gateway.putDoc(SyncCollection.MEASUREMENTS, measurement("m_d", "c_1", updatedAt = 30_000L, hasUpdatedAtField = true), 30_000L)

      var modifiedAfterPage1 = false
      gateway.onBeforeDocIdFetch = { callNum, _ ->
        if (callNum == 2 && !modifiedAfterPage1) {
          modifiedAfterPage1 = true
          gateway.putDoc(
            SyncCollection.MEASUREMENTS,
            measurement("m_a", "c_1", chati = 44.5, notes = "Revised fit", updatedAt = 55_000L, version = 2L, hasUpdatedAtField = false),
            updatedAtFieldMillis = null,
          )
        }
      }

      val engine = createSyncEngine(db, gateway, pageSize = 2L)
      engine.runCollectionBootstrap(remoteShopId, deviceId, SyncCollection.MEASUREMENTS)
      engine.stopRealtimeSync()

      val localMeasurement = db.measurementDao().getById("m_a")
      assertNotNull(localMeasurement)
      assertEquals(44.5, localMeasurement!!.chati, 0.001)
      assertEquals("Revised fit", localMeasurement.notes)
      assertEquals(2L, localMeasurement.version)
    } finally {
      db.close()
    }
  }

  @Test
  fun `untimestamped insert paired with untimestamped delete leaving net count unchanged is discovered during reconciliation`() = runBlocking {
    val db = openDiskDb()
    try {
      val (deviceId, localShopId) = initDeviceAndShop(db)
      val gateway = RecordingGateway()
      gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "c_b", updatedAt = 10_000L, hasUpdatedAtField = false), null)
      gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "c_d", updatedAt = 10_000L, hasUpdatedAtField = false), null)
      gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "c_f", updatedAt = 20_000L, hasUpdatedAtField = true), 20_000L)

      var swapped = false
      gateway.onBeforeDocIdFetch = { callNum, _ ->
        // After Page 1 [c_b, c_d], swap -1/+1 untimestamped docs so count remains exact match (2 untimestamped, 3 total)
        if (callNum == 2 && !swapped) {
          swapped = true
          gateway.deleteDoc(SyncCollection.CUSTOMERS, "c_b")
          gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "c_a_swapped", name = "Swapped In", updatedAt = 35_000L, hasUpdatedAtField = false), null)
        }
      }

      val engine = createSyncEngine(db, gateway, pageSize = 2L)
      engine.runCollectionBootstrap(remoteShopId, deviceId, SyncCollection.CUSTOMERS)
      engine.stopRealtimeSync()

      val inserted = db.customerDao().getById("c_a_swapped")
      assertNotNull(inserted)
      assertEquals("Swapped In", inserted?.name)
    } finally {
      db.close()
    }
  }

  @Test
  fun `current client mappers always include updatedAt serverTimestamp while legacy untimestamped docs still ingest cleanly`() = runBlocking {
    val db = openDiskDb()
    try {
      val (deviceId, localShopId) = initDeviceAndShop(db)
      val cust = customer(localShopId, "c_write").entity
      val meas = measurement("m_write", "c_write").entity
      assertEquals(FieldValue.serverTimestamp(), SyncMappers.customerToCreateMap("uid", cust)["updatedAt"])
      assertEquals(FieldValue.serverTimestamp(), SyncMappers.customerToUpdateMap(cust)["updatedAt"])
      assertEquals(FieldValue.serverTimestamp(), SyncMappers.measurementToCreateMap("uid", meas)["updatedAt"])
      assertEquals(FieldValue.serverTimestamp(), SyncMappers.measurementToUpdateMap(meas)["updatedAt"])

      // Simulate legacy/out-of-band untimestamped write arriving after Phase 1 scan
      val gateway = RecordingGateway()
      gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "c_legacy_1", hasUpdatedAtField = false), null)
      gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "c_legacy_2", hasUpdatedAtField = false), null)
      var injected = false
      gateway.onBeforeDocIdFetch = { callNum, _ ->
        if (callNum == 2 && !injected) {
          injected = true
          gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "c_a_legacy_late", name = "Legacy Late", hasUpdatedAtField = false), null)
        }
      }
      val engine = createSyncEngine(db, gateway, pageSize = 2L)
      engine.runCollectionBootstrap(remoteShopId, deviceId, SyncCollection.CUSTOMERS)
      engine.stopRealtimeSync()

      assertEquals("Legacy Late", db.customerDao().getById("c_a_legacy_late")?.name)
    } finally {
      db.close()
    }
  }

  @Test
  fun `process termination mid reconciliation resumes without losing progress or reprocessing completed pages`() = runBlocking {
    val gateway = RecordingGateway()
    val db1 = openDiskDb()
    val (deviceId, localShopId) = initDeviceAndShop(db1)

    // 6 docs, pageSize = 2 -> Phase 1 takes 3 pages, Phase 2 catch-up takes 1 empty/terminal page,
    // Phase 3 reconciliation takes 3 pages ([d_1, d_2] timestamped-only, [d_3, d_4], [d_5, d_6]).
    // Put untimestamped doc on BOTH page 1 (d_1) and page 3 (d_5) or ONLY timestamped on page 1 (d_1, d_2)
    // and untimestamped on page 2 (d_3) & page 3 (d_5) to prove empty-untimestamped page 1 still checkpoints!
    gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "d_1", updatedAt = 10_000L, hasUpdatedAtField = true), 10_000L)
    gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "d_2", updatedAt = 15_000L, hasUpdatedAtField = true), 15_000L)
    gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "d_3", name = "D3 Old", updatedAt = 20_000L, version = 1L, hasUpdatedAtField = false), null)
    gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "d_4", updatedAt = 25_000L, hasUpdatedAtField = true), 25_000L)
    gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "d_5", name = "D5 Old", updatedAt = 30_000L, version = 1L, hasUpdatedAtField = false), null)
    gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "d_6", updatedAt = 35_000L, hasUpdatedAtField = true), 35_000L)

    // Phase 1 = calls 1..3 (since 6 docs / 2 = 3 pages; call 3 returns 2 docs so Phase 1 makes 4th empty call before ending!).
    // Wait: 6 docs with pageSize 2 -> Phase 1 calls:
    // call 1 -> [d_1, d_2] (size 2 == pageSize -> hasMore = true)
    // call 2 -> [d_3, d_4] (size 2 == pageSize -> hasMore = true)
    // call 3 -> [d_5, d_6] (size 2 == pageSize -> hasMore = true)
    // call 4 -> [] (size 0 < pageSize -> hasMore = false -> CATCH_UP)
    // Phase 3 reconciliation calls start at call 5:
    // call 5 -> recon Page 1 [d_1, d_2] (0 untimestamped records! MUST still checkpoint lastDocumentId = "d_2"!)
    // call 6 -> recon Page 2 -> SIMULATE PROCESS TERMINATION HERE!
    gateway.failOnDocIdCallNumber = 6
    gateway.onBeforeDocIdFetch = { callNum, _ ->
      if (callNum == 5) {
        // Modify untimestamped d_5 before/during reconciliation
        gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "d_5", name = "D5 Updated", updatedAt = 60_000L, version = 2L, hasUpdatedAtField = false), null)
      }
    }

    val engine1 = createSyncEngine(db1, gateway, pageSize = 2L)
    val err = runCatching {
      engine1.runCollectionBootstrap(remoteShopId, deviceId, SyncCollection.CUSTOMERS)
    }.exceptionOrNull()
    assertNotNull(err)

    val checkpoint = db1.syncBootstrapDao().getProgress(deviceId, remoteShopId, "customers")!!
    assertEquals(BootstrapProgressStatus.RECONCILING, checkpoint.status)
    assertEquals("d_2", checkpoint.lastDocumentId)
    engine1.stopRealtimeSync()
    db1.close()

    // Restart and resume reconciliation: MUST skip counts, skip Phase 1, skip Catch-Up, AND start at after="d_2" (Page 2)!
    gateway.resetTracking()
    val db2 = openDiskDb()
    try {
      val engine2 = createSyncEngine(db2, gateway, pageSize = 2L)
      val finalCursor = engine2.runCollectionBootstrap(remoteShopId, deviceId, SyncCollection.CUSTOMERS)
      engine2.stopRealtimeSync()

      assertEquals(0, gateway.countAllCalls)
      assertEquals(0, gateway.countWithUpdatedAtCalls)
      assertEquals(listOf("d_2", "d_4", "d_6"), gateway.docIdAfterHistory) // NEVER refetched Page 1 (null)!
      assertEquals("D5 Updated", db2.customerDao().getById("d_5")?.name)
      assertEquals(35_000L, finalCursor)
      assertEquals(
        BootstrapProgressStatus.COMPLETED,
        db2.syncBootstrapDao().getProgress(deviceId, remoteShopId, "customers")?.status,
      )
    } finally {
      db2.close()
    }
  }

  @Test
  fun `normal timestamped documents and backfilled collections skip reconciliation and stay on fast path`() = runBlocking {
    val db = openDiskDb()
    try {
      val (deviceId, localShopId) = initDeviceAndShop(db)
      val gateway = RecordingGateway()
      gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "t_1", updatedAt = 10_000L, hasUpdatedAtField = true), 10_000L)
      gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "t_2", updatedAt = 20_000L, hasUpdatedAtField = true), 20_000L)
      gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "t_3", updatedAt = 30_000L, hasUpdatedAtField = true), 30_000L)

      val engine = createSyncEngine(db, gateway, pageSize = 2L)
      val cursor = engine.runCollectionBootstrap(remoteShopId, deviceId, SyncCollection.CUSTOMERS)
      engine.stopRealtimeSync()

      assertEquals(30_000L, cursor)
      assertTrue(gateway.docIdAfterHistory.isEmpty()) // ORDERED_UPDATED_AT used, zero docId scans
      assertEquals(1, gateway.countAllCalls)
      assertEquals(1, gateway.countWithUpdatedAtCalls)

      // Also verify PAGINATED_DOCUMENT_ID collection whose lone untimestamped doc gets backfilled during Phase 1
      // skips reconciliation docId scan when postUntimestampedCount == 0
      gateway.docs.clear()
      gateway.resetTracking()
      gateway.putDoc(SyncCollection.ORDERS, customer(localShopId, "o_unused").let {
        RemoteSyncRecord.Order(
          id = "o_1",
          serverUpdatedAtMillis = null,
          hasServerUpdatedAtField = false,
          entity = com.example.data.local.entities.OrderEntity(
            orderId = "o_1",
            shopId = localShopId,
            customerId = "t_1",
            orderNumber = 1001,
            suitCount = 1,
            deliveryDate = 90_000L,
            totalAmountPkr = 3000L,
            paidAmountPkr = 0L,
            remainingAmountPkr = 3000L,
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
                neckStyle = NeckStyle.BAN,
                damanStyle = DamanStyle.GOL,
                pocketStyle = PocketStyle.FRONT,
                sleeveStyle = SleeveStyle.PLAIN,
                silaiStyle = SilaiStyle.SINGLE,
              ),
            ),
            createdAt = 10_000L,
            updatedAt = 10_000L,
            version = 2L,
            lastModifiedByDevice = "remote_dev",
          ),
        )
      }, null)
      gateway.onBeforeDocIdFetch = { callNum, _ ->
        if (callNum == 1) {
          // Backfill o_1 with server updatedAt right as Phase 1 finishes -> catch-up picks it up & 0 untimestamped remain
          gateway.putDoc(
            SyncCollection.ORDERS,
            gateway.docs[SyncCollection.ORDERS]!!["o_1"]!!.record.let { rec ->
              rec as RemoteSyncRecord.Order
              rec.copy(
                serverUpdatedAtMillis = 50_000L,
                hasServerUpdatedAtField = true,
                entity = rec.entity.copy(updatedAt = 50_000L, version = 3L),
              )
            },
            updatedAtFieldMillis = 50_000L,
          )
        }
      }
      val orderCursor = engine.runCollectionBootstrap(remoteShopId, deviceId, SyncCollection.ORDERS)
      engine.stopRealtimeSync()
      assertEquals(50_000L, orderCursor)
      // Only 1 docId call (Phase 1 page 1, count 1 < pageSize 2); 0 reconciliation docId calls!
      assertEquals(1, gateway.docIdAfterHistory.size)
    } finally {
      db.close()
    }
  }
}
