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
import com.example.data.local.database.DarziDatabase
import com.example.data.local.entities.BootstrapProgressStatus
import com.example.data.local.entities.CustomerEntity
import com.example.data.local.entities.OrderEntity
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
class CatchupCompositePaginationIntegrationTest {

  private class CompositeCatchupGateway : BootstrapRemoteGateway {
    data class TimestampedDoc(
      val record: RemoteSyncRecord,
      val fieldSeconds: Long?,
      val fieldNanos: Int?,
      val ceilingMillis: Long?,
      val isLegacyPaymentCreatedAtOnly: Boolean = false,
    ) : Comparable<TimestampedDoc> {
      override fun compareTo(other: TimestampedDoc): Int {
        val secA = fieldSeconds ?: Long.MIN_VALUE
        val secB = other.fieldSeconds ?: Long.MIN_VALUE
        if (secA != secB) return secA.compareTo(secB)
        val nanoA = fieldNanos ?: Int.MIN_VALUE
        val nanoB = other.fieldNanos ?: Int.MIN_VALUE
        if (nanoA != nanoB) return nanoA.compareTo(nanoB)
        return record.id.compareTo(other.record.id)
      }
    }

    data class RecordedCatchupCall(
      val fieldName: String,
      val sinceMillis: Long,
      val cursorDocId: String?,
      val cursorSeconds: Long?,
      val cursorNanos: Int?,
      val returnedIds: List<String>,
      val isFromCache: Boolean,
    )

    val docs = HashMap<SyncCollection, LinkedHashMap<String, TimestampedDoc>>()
    val catchupCalls = mutableListOf<RecordedCatchupCall>()
    var docIdCalls = 0
    var failOnCatchupAttempt: Int? = null
    var returnCacheOnCatchupAttempt: Int? = null
    var onBeforeDocIdCall: ((callNum: Int) -> Unit)? = null
    var onBeforeCatchupPage: ((attemptNum: Int) -> Unit)? = null
    var onAfterCatchupFetchBeforeCommit: ((attemptNum: Int) -> Unit)? = null

    fun putDoc(
      collection: SyncCollection,
      record: RemoteSyncRecord,
      seconds: Long?,
      nanos: Int?,
      isLegacyPaymentCreatedAtOnly: Boolean = false,
    ) {
      val ceiling = if (seconds != null && nanos != null) {
        val base = seconds * 1_000L + (nanos / 1_000_000L)
        if (nanos % 1_000_000 != 0) base + 1L else base
      } else {
        null
      }
      docs.getOrPut(collection) { LinkedHashMap() }[record.id] = TimestampedDoc(
        record = record,
        fieldSeconds = seconds,
        fieldNanos = nanos,
        ceilingMillis = ceiling,
        isLegacyPaymentCreatedAtOnly = isLegacyPaymentCreatedAtOnly,
      )
    }

    fun resetTracking() {
      catchupCalls.clear()
      docIdCalls = 0
    }

    override suspend fun countAll(shopId: String, collection: SyncCollection): Long =
      docs[collection]?.size?.toLong() ?: 0L

    override suspend fun countWithUpdatedAt(shopId: String, collection: SyncCollection): Long =
      docs[collection]?.values?.count { !it.isLegacyPaymentCreatedAtOnly && it.fieldSeconds != null }?.toLong() ?: 0L

    override suspend fun fetchLatestUpdatedAtMillis(
      shopId: String,
      localShopId: String,
      collection: SyncCollection,
    ): LatestTimestampFetchResult {
      val maxDoc = docs[collection]?.values
        ?.filter { !it.isLegacyPaymentCreatedAtOnly && it.ceilingMillis != null }
        ?.maxOrNull()
      return LatestTimestampFetchResult(
        serverUpdatedAtMillis = maxDoc?.ceilingMillis,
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
    ): BootstrapRemotePage = BootstrapRemotePage(emptyList(), 0, false, null)

    override suspend fun fetchDocumentIdPage(
      shopId: String,
      localShopId: String,
      collection: SyncCollection,
      afterCursor: BootstrapPageCursor?,
      afterDocumentId: String?,
      pageSize: Long,
    ): BootstrapRemotePage {
      docIdCalls += 1
      onBeforeDocIdCall?.invoke(docIdCalls)
      val effectiveAfter = (afterCursor as? BootstrapPageCursor.KeyCursor)?.lastDocumentId ?: afterDocumentId
      val sorted = docs[collection]?.values.orEmpty().sortedBy { it.record.id }
      val filtered = if (!effectiveAfter.isNullOrBlank()) sorted.filter { it.record.id > effectiveAfter } else sorted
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
      val attempt = catchupCalls.size + 1
      onBeforeCatchupPage?.invoke(attempt)
      if (failOnCatchupAttempt == attempt) {
        failOnCatchupAttempt = null
        throw IllegalStateException("Simulated catch-up fetch error on attempt #$attempt")
      }

      val isCache = returnCacheOnCatchupAttempt == attempt
      if (isCache) {
        returnCacheOnCatchupAttempt = null
      }

      val key = afterCursor?.toKeyCursor()
      val sinceSec = sinceMillis / 1_000L
      val sinceNanos = ((sinceMillis % 1_000L) * 1_000_000L).toInt()

      val eligible = docs[collection]?.values
        .orEmpty()
        .filter { entry ->
          val sec = entry.fieldSeconds ?: return@filter false
          val nanos = entry.fieldNanos ?: 0
          val fieldMatches = if (fieldName == "createdAt") entry.isLegacyPaymentCreatedAtOnly else !entry.isLegacyPaymentCreatedAtOnly
          fieldMatches && (sec > sinceSec || (sec == sinceSec && nanos > sinceNanos))
        }
        .sorted()

      val afterFiltered = if (key != null && !key.lastDocumentId.isNullOrBlank()) {
        val cSec = key.resumeTimestampSeconds ?: (key.resumeUpdatedAtMillis!! / 1_000L)
        val cNanos = key.resumeTimestampNanos ?: (((key.resumeUpdatedAtMillis!! % 1_000L) * 1_000_000L).toInt())
        val cId = key.lastDocumentId
        eligible.filter { entry ->
          val sec = entry.fieldSeconds!!
          val nanos = entry.fieldNanos!!
          sec > cSec ||
            (sec == cSec && nanos > cNanos) ||
            (sec == cSec && nanos == cNanos && entry.record.id > cId)
        }
      } else {
        eligible
      }

      val slice = afterFiltered.take(pageSize.toInt())
      catchupCalls.add(
        RecordedCatchupCall(
          fieldName = fieldName,
          sinceMillis = sinceMillis,
          cursorDocId = key?.lastDocumentId,
          cursorSeconds = key?.resumeTimestampSeconds,
          cursorNanos = key?.resumeTimestampNanos,
          returnedIds = slice.map { it.record.id },
          isFromCache = isCache,
        ),
      )
      onAfterCatchupFetchBeforeCommit?.invoke(attempt)

      val last = slice.lastOrNull()
      return BootstrapRemotePage(
        records = slice.map { it.record },
        rawDocumentCount = slice.size,
        isFromCache = isCache,
        nextCursor = last?.let {
          BootstrapPageCursor.KeyCursor(
            lastDocumentId = it.record.id,
            resumeUpdatedAtMillis = it.ceilingMillis,
            resumeTimestampSeconds = it.fieldSeconds,
            resumeTimestampNanos = it.fieldNanos,
          )
        },
      )
    }
  }

  private lateinit var context: Context
  private lateinit var firestore: FirebaseFirestore
  private lateinit var dbFile: File
  private val remoteShopId = "shop_remote_catchup"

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
    dbFile = File(context.cacheDir, "test_catchup_composite_${System.nanoTime()}.db")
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
    updatedAtMillis: Long,
    hasUpdatedAtField: Boolean = true,
  ) = RemoteSyncRecord.Customer(
    id = id,
    serverUpdatedAtMillis = if (hasUpdatedAtField) updatedAtMillis else null,
    hasServerUpdatedAtField = hasUpdatedAtField,
    entity = CustomerEntity(
      customerId = id,
      shopId = localShopId,
      name = "Customer $id",
      phone = "0300-1111111",
      normalizedPhone = "03001111111",
      notes = "",
      createdAt = updatedAtMillis,
      updatedAt = updatedAtMillis,
      version = 1L,
      lastModifiedByDevice = "remote_dev",
    ),
  )

  private fun payment(
    id: String,
    orderId: String,
    createdAtMillis: Long,
  ) = RemoteSyncRecord.Payment(
    id = id,
    serverUpdatedAtMillis = createdAtMillis,
    hasServerUpdatedAtField = false,
    entity = PaymentEntity(
      paymentId = id,
      orderId = orderId,
      amountPkr = 1000L,
      paymentMethod = PaymentMethod.CASH,
      note = "Legacy",
      createdAt = createdAtMillis,
      deviceId = "remote_dev",
    ),
  )

  @Test
  fun `catch-up query spans multiple pages with distinct timestamps and promotes cursor cleanly`() = runBlocking {
    val db = openDiskDb()
    try {
      val (deviceId, localShopId) = initDeviceAndShop(db)
      val gateway = CompositeCatchupGateway()
      // Initial docs: c_old_nots (untimestamped -> triggers PAGINATED_DOCUMENT_ID) and c_base(40s -> watermark=30s)
      gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "c_old_nots", 5_000L, hasUpdatedAtField = false), null, null)
      gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "c_base", 40_000L), 40L, 0)

      // Inject 5 concurrent catch-up docs at distinct timestamps (50s..90s) right before Phase 2
      var injected = false
      val engine = createSyncEngine(db, gateway, pageSize = 2L)
      engine.beforeCatchupPhaseTestHook = {
        if (!injected) {
          injected = true
          gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "a_cu1", 50_000L), 50L, 0)
          gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "a_cu2", 60_000L), 60L, 0)
          gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "a_cu3", 70_000L), 70L, 0)
          gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "a_cu4", 80_000L), 80L, 0)
          gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "a_cu5", 90_000L), 90L, 0)
        }
      }

      val finalCursor = engine.runCollectionBootstrap(remoteShopId, deviceId, SyncCollection.CUSTOMERS)
      engine.stopRealtimeSync()

      // Watermark = 30_000L -> fetches c_base(40s), a_cu1(50s), a_cu2(60s), a_cu3(70s), a_cu4(80s), a_cu5(90s)
      // across 3 non-empty pages of 2 + 1 terminating empty probe page!
      val nonEmpty = gateway.catchupCalls.filter { it.returnedIds.isNotEmpty() }
      assertEquals(3, nonEmpty.size)
      assertEquals(4, gateway.catchupCalls.size)
      assertTrue(gateway.catchupCalls.last().returnedIds.isEmpty())
      assertEquals(listOf("c_base", "a_cu1"), nonEmpty[0].returnedIds)
      assertEquals(listOf("a_cu2", "a_cu3"), nonEmpty[1].returnedIds)
      assertEquals(listOf("a_cu4", "a_cu5"), nonEmpty[2].returnedIds)
      assertEquals(90_000L, finalCursor)
      assertEquals(7, db.customerDao().getByIds(listOf("c_old_nots", "c_base", "a_cu1", "a_cu2", "a_cu3", "a_cu4", "a_cu5")).size)
    } finally {
      db.close()
    }
  }

  @Test
  fun `catch-up query spans multiple pages sharing identical updatedAt timestamps without skipping or duplicating`() = runBlocking {
    val db = openDiskDb()
    try {
      val (deviceId, localShopId) = initDeviceAndShop(db)
      val gateway = CompositeCatchupGateway()
      gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "c_old_nots", 5_000L, hasUpdatedAtField = false), null, null)
      gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "c_base", 20_000L), 20L, 0)

      val engine = createSyncEngine(db, gateway, pageSize = 2L)
      engine.beforeCatchupPhaseTestHook = {
        listOf("t_1", "t_2", "t_3", "t_4", "t_5").forEach { id ->
          gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, id, 50_000L), 50L, 0)
        }
      }

      val finalCursor = engine.runCollectionBootstrap(remoteShopId, deviceId, SyncCollection.CUSTOMERS)
      engine.stopRealtimeSync()

      assertEquals(listOf("c_base", "t_1"), gateway.catchupCalls[0].returnedIds)
      assertEquals(listOf("t_2", "t_3"), gateway.catchupCalls[1].returnedIds)
      assertEquals(listOf("t_4", "t_5"), gateway.catchupCalls[2].returnedIds)
      assertEquals(50_000L, finalCursor)
      assertEquals(7, db.customerDao().getByIds(listOf("c_old_nots", "c_base", "t_1", "t_2", "t_3", "t_4", "t_5")).size)
    } finally {
      db.close()
    }
  }

  @Test
  fun `process restart after catch-up page 1 resumes strictly at page 2 without refetching page 1`() = runBlocking {
    val gateway = CompositeCatchupGateway()
    val db1 = openDiskDb()
    val (deviceId, localShopId) = initDeviceAndShop(db1)

    gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "c_old_nots", 5_000L, hasUpdatedAtField = false), null, null)
    gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "c_base", 20_000L), 20L, 0)

    val engine1 = createSyncEngine(db1, gateway, pageSize = 2L)
    engine1.beforeCatchupPhaseTestHook = {
      gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "cu_1", 50_000L), 50L, 0)
      gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "cu_2", 60_000L), 60L, 0)
      gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "cu_3", 70_000L), 70L, 0)
    }
    gateway.failOnCatchupAttempt = 2
    assertTrue(runCatching { engine1.runCollectionBootstrap(remoteShopId, deviceId, SyncCollection.CUSTOMERS) }.isFailure)

    val cp1 = db1.syncBootstrapDao().getProgress(deviceId, remoteShopId, "customers")!!
    assertEquals(BootstrapProgressStatus.CATCH_UP, cp1.status)
    assertEquals("cu_1", cp1.lastDocumentId)
    assertEquals(50_000L, cp1.resumeUpdatedAtMillis)
    assertEquals(50L, cp1.resumeTimestampSeconds)
    assertEquals(0, cp1.resumeTimestampNanos)
    // Pull cursor MUST NOT promote mid-catchup
    assertNull(db1.deviceSyncDao().getSyncMetadata(deviceId)?.lastPulledCustomers)
    engine1.stopRealtimeSync()
    db1.close()

    gateway.resetTracking()
    val db2 = openDiskDb()
    try {
      val engine2 = createSyncEngine(db2, gateway, pageSize = 2L)
      val finalCursor = engine2.runCollectionBootstrap(remoteShopId, deviceId, SyncCollection.CUSTOMERS)
      engine2.stopRealtimeSync()

      val nonEmpty = gateway.catchupCalls.filter { it.returnedIds.isNotEmpty() }
      assertEquals(1, nonEmpty.size)
      assertEquals(10_000L, nonEmpty.single().sinceMillis)
      assertEquals("cu_1", nonEmpty.single().cursorDocId)
      assertEquals(listOf("cu_2", "cu_3"), nonEmpty.single().returnedIds)
      assertTrue(gateway.catchupCalls.last().returnedIds.isEmpty())
      assertEquals(70_000L, finalCursor)
    } finally {
      db2.close()
    }
  }

  @Test
  fun `process restarts across multiple tie pages including sub-millisecond ties skip or refetch zero boundary docs`() = runBlocking {
    val gateway = CompositeCatchupGateway()
    val db1 = openDiskDb()
    val (deviceId, localShopId) = initDeviceAndShop(db1)

    gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "c_old_nots", 5_000L, hasUpdatedAtField = false), null, null)
    gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "c_base", 20_000L), 20L, 0)

    val engine1 = createSyncEngine(db1, gateway, pageSize = 2L)
    engine1.beforeCatchupPhaseTestHook = {
      // Sub-millisecond ties that ALL round to ceiling millis 50_124L, plus exact millisecond ties at 50_124L!
      // Sorted order: tie_1(50s, 123_456_000ns), tie_2(50s, 123_789_000ns), tie_3(50s, 124_000_000ns),
      // tie_4(50s, 124_000_000ns), tie_5(50s, 124_000_000ns)
      gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "tie_1", 50_124L), 50L, 123_456_000)
      gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "tie_2", 50_124L), 50L, 123_789_000)
      gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "tie_3", 50_124L), 50L, 124_000_000)
      gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "tie_4", 50_124L), 50L, 124_000_000)
      gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "tie_5", 50_124L), 50L, 124_000_000)
    }
    // Fail on Page 2 -> Page 1 commits [c_base, tie_1(50s, 123_456_000ns)]
    gateway.failOnCatchupAttempt = 2
    assertTrue(runCatching { engine1.runCollectionBootstrap(remoteShopId, deviceId, SyncCollection.CUSTOMERS) }.isFailure)
    engine1.stopRealtimeSync()
    db1.close()

    // Restart #2: must return [tie_2(50s, 123_789_000ns), tie_3] WITHOUT skipping tie_2 despite sharing ceiling 50_124L, then fail on Page 3
    gateway.resetTracking()
    gateway.failOnCatchupAttempt = 2
    val db2 = openDiskDb()
    val engine2 = createSyncEngine(db2, gateway, pageSize = 2L)
    assertTrue(runCatching { engine2.runCollectionBootstrap(remoteShopId, deviceId, SyncCollection.CUSTOMERS) }.isFailure)
    assertEquals(1, gateway.catchupCalls.size)
    assertEquals(listOf("tie_2", "tie_3"), gateway.catchupCalls[0].returnedIds)
    assertEquals("tie_1", gateway.catchupCalls[0].cursorDocId)
    assertEquals(123_456_000, gateway.catchupCalls[0].cursorNanos)
    engine2.stopRealtimeSync()
    db2.close()

    // Restart #3: must return [tie_4, tie_5] cleanly without skipping or refetching tie_1..tie_3!
    gateway.resetTracking()
    val db3 = openDiskDb()
    try {
      val engine3 = createSyncEngine(db3, gateway, pageSize = 2L)
      val finalCursor = engine3.runCollectionBootstrap(remoteShopId, deviceId, SyncCollection.CUSTOMERS)
      engine3.stopRealtimeSync()

      val nonEmpty3 = gateway.catchupCalls.filter { it.returnedIds.isNotEmpty() }
      assertEquals(1, nonEmpty3.size)
      assertEquals(listOf("tie_4", "tie_5"), nonEmpty3.single().returnedIds)
      assertEquals("tie_3", nonEmpty3.single().cursorDocId)
      assertTrue(gateway.catchupCalls.last().returnedIds.isEmpty())
      assertEquals(50_124L, finalCursor)
      assertEquals(7, db3.customerDao().getByIds(listOf("c_old_nots", "c_base", "tie_1", "tie_2", "tie_3", "tie_4", "tie_5")).size)
    } finally {
      db3.close()
    }
  }

  @Test
  fun `failure during catch-up fetch or rollback before Room commit preserves prior page checkpoint`() = runBlocking {
    val gateway = CompositeCatchupGateway()
    val db1 = openDiskDb()
    val (deviceId, localShopId) = initDeviceAndShop(db1)

    gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "c_old_nots", 5_000L, hasUpdatedAtField = false), null, null)
    gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "c_base", 20_000L), 20L, 0)

    val engine1 = createSyncEngine(db1, gateway, pageSize = 2L)
    engine1.beforeCatchupPhaseTestHook = {
      gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "cu_1", 50_000L), 50L, 0)
      gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "cu_2", 60_000L), 60L, 0)
      gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "cu_3", 70_000L), 70L, 0)
    }

    // Fail AFTER Page 2 is fetched but INSIDE/BEFORE Room transaction commits by making Room's DAO throw via closed DB?
    // Even simpler: fail on fetch #2 first (verifying Page 1 committed "cu_1"), then inject failure during Page 2 before commit via gateway hook?
    // Instead use a failing page fetch on attempt 2, then on attempt 2 in db2 throw inside Room transaction via a helper!
    gateway.failOnCatchupAttempt = 2
    assertTrue(runCatching { engine1.runCollectionBootstrap(remoteShopId, deviceId, SyncCollection.CUSTOMERS) }.isFailure)
    val afterFetchFailure = db1.syncBootstrapDao().getProgress(deviceId, remoteShopId, "customers")!!
    assertEquals("cu_1", afterFetchFailure.lastDocumentId)
    assertEquals(50_000L, afterFetchFailure.resumeUpdatedAtMillis)
    engine1.stopRealtimeSync()
    db1.close()

    // Now test genuine Room transaction rollback AFTER entity upsert and BEFORE checkpoint commit!
    gateway.resetTracking()
    val db2 = openDiskDb()
    val engine2 = createSyncEngine(db2, gateway, pageSize = 2L)
    engine2.beforeCursorPersistTestHook = {
      throw IllegalStateException("Simulated Room transaction crash before checkpoint commit")
    }
    assertTrue(runCatching { engine2.runCollectionBootstrap(remoteShopId, deviceId, SyncCollection.CUSTOMERS) }.isFailure)
    engine2.stopRealtimeSync()
    db2.close()

    // Reopen db3 and verify Page 2 (cu_2, cu_3) rolled back atomically and checkpoint is STILL "cu_1"!
    val db3 = openDiskDb()
    try {
      val checkpoint = db3.syncBootstrapDao().getProgress(deviceId, remoteShopId, "customers")!!
      assertEquals("cu_1", checkpoint.lastDocumentId)
      assertNull(db3.customerDao().getById("cu_2"))
      assertNull(db3.customerDao().getById("cu_3"))
      assertNull(db3.deviceSyncDao().getSyncMetadata(deviceId)?.lastPulledCustomers)

      gateway.resetTracking()
      val engine3 = createSyncEngine(db3, gateway, pageSize = 2L)
      val finalCursor = engine3.runCollectionBootstrap(remoteShopId, deviceId, SyncCollection.CUSTOMERS)
      engine3.stopRealtimeSync()
      val nonEmpty3 = gateway.catchupCalls.filter { it.returnedIds.isNotEmpty() }
      assertEquals(listOf("cu_2", "cu_3"), nonEmpty3.single().returnedIds)
      assertEquals(70_000L, finalCursor)
      assertNotNull(db3.customerDao().getById("cu_2"))
      assertNotNull(db3.customerDao().getById("cu_3"))
    } finally {
      db3.close()
    }
  }

  @Test
  fun `cache-only catch-up page does not advance catch-up checkpoint or pull cursor`() = runBlocking {
    val gateway = CompositeCatchupGateway()
    val db = openDiskDb()
    try {
      val (deviceId, localShopId) = initDeviceAndShop(db)
      gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "c_old_nots", 5_000L, hasUpdatedAtField = false), null, null)
      gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "c_base", 20_000L), 20L, 0)

      val engine = createSyncEngine(db, gateway, pageSize = 2L)
      engine.beforeCatchupPhaseTestHook = {
        gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "cu_1", 50_000L), 50L, 0)
        gateway.putDoc(SyncCollection.CUSTOMERS, customer(localShopId, "cu_2", 60_000L), 60L, 0)
      }
      gateway.returnCacheOnCatchupAttempt = 2

      val result = engine.runCollectionBootstrap(remoteShopId, deviceId, SyncCollection.CUSTOMERS)
      engine.stopRealtimeSync()

      assertNull(result)
      val cp = db.syncBootstrapDao().getProgress(deviceId, remoteShopId, "customers")!!
      assertEquals(BootstrapProgressStatus.CATCH_UP, cp.status)
      assertEquals("cu_1", cp.lastDocumentId)
      assertEquals(50_000L, cp.resumeUpdatedAtMillis)
      assertNull(db.deviceSyncDao().getSyncMetadata(deviceId)?.lastPulledCustomers)
    } finally {
      db.close()
    }
  }

  @Test
  fun `legacy payments createdAt catch-up respects durable composite pagination across restart and promotes cursor only at end`() = runBlocking {
    val gateway = CompositeCatchupGateway()
    val db1 = openDiskDb()
    val (deviceId, localShopId) = initDeviceAndShop(db1)

    db1.customerDao().insert(customer(localShopId, "c_1", 10_000L).entity)
    db1.orderDao().insert(
      OrderEntity(
        orderId = "ord_1",
        shopId = localShopId,
        customerId = "c_1",
        orderNumber = 1001,
        suitCount = 1,
        deliveryDate = 90_000L,
        totalAmountPkr = 10_000L,
        paidAmountPkr = 0L,
        remainingAmountPkr = 10_000L,
        orderStatus = OrderStatus.PENDING,
        paymentStatus = PaymentStatus.UNPAID,
        measurementSnapshotJson = SnapshotJson.encodeMeasurement(
          MeasurementSnapshot(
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
        styleSnapshotJson = SnapshotJson.encodeStyle(
          StyleSnapshot(
            neckStyle = NeckStyle.BAN,
            damanStyle = DamanStyle.GOL,
            pocketStyle = PocketStyle.FRONT,
            sleeveStyle = SleeveStyle.PLAIN,
            silaiStyle = SilaiStyle.SINGLE,
          ),
        ),
        createdAt = 10_000L,
        updatedAt = 10_000L,
        version = 1L,
        lastModifiedByDevice = "remote_dev",
      ),
    )

    // Existing legacy payments without updatedAt (createdAt = 10s, 20s) + timestamped payment p_ts(30s -> watermark=20s)
    gateway.putDoc(SyncCollection.PAYMENTS, payment("p_old1", "ord_1", 10_000L), 10L, 0, isLegacyPaymentCreatedAtOnly = true)
    gateway.putDoc(SyncCollection.PAYMENTS, payment("p_old2", "ord_1", 20_000L), 20L, 0, isLegacyPaymentCreatedAtOnly = true)
    gateway.putDoc(SyncCollection.PAYMENTS, payment("p_ts", "ord_1", 30_000L).copy(hasServerUpdatedAtField = true), 30L, 0, isLegacyPaymentCreatedAtOnly = false)

    val engine1 = createSyncEngine(db1, gateway, pageSize = 2L)
    engine1.beforeCatchupPhaseTestHook = {
      // 3 tied legacy createdAt payments arriving mid-bootstrap at 60_000L
      gateway.putDoc(SyncCollection.PAYMENTS, payment("pay_1", "ord_1", 60_000L), 60L, 0, isLegacyPaymentCreatedAtOnly = true)
      gateway.putDoc(SyncCollection.PAYMENTS, payment("pay_2", "ord_1", 60_000L), 60L, 0, isLegacyPaymentCreatedAtOnly = true)
      gateway.putDoc(SyncCollection.PAYMENTS, payment("pay_3", "ord_1", 60_000L), 60L, 0, isLegacyPaymentCreatedAtOnly = true)
    }
    // Attempt 1 = updatedAt catch-up ([p_ts]), Attempt 2 = createdAt Page 1 ([pay_1, pay_2]), Attempt 3 = createdAt Page 2 (fail!)
    gateway.failOnCatchupAttempt = 3
    assertTrue(runCatching { engine1.runCollectionBootstrap(remoteShopId, deviceId, SyncCollection.PAYMENTS) }.isFailure)

    val cp1 = db1.syncBootstrapDao().getProgress(deviceId, remoteShopId, "payments")!!
    assertEquals(BootstrapProgressStatus.LEGACY_CREATED_AT_CATCH_UP, cp1.status)
    assertEquals("pay_2", cp1.lastDocumentId)
    assertEquals(60_000L, cp1.resumeUpdatedAtMillis)
    // Pull cursor MUST stay null until entire catch-up + reconciliation completes!
    assertNull(db1.deviceSyncDao().getSyncMetadata(deviceId)?.lastPulledPayments)
    engine1.stopRealtimeSync()
    db1.close()

    // Restart: MUST skip Phase 1 AND skip updatedAt catch-up, resuming directly at createdAt Page 2 after pay_2!
    gateway.resetTracking()
    val db2 = openDiskDb()
    try {
      val engine2 = createSyncEngine(db2, gateway, pageSize = 2L)
      val finalCursor = engine2.runCollectionBootstrap(remoteShopId, deviceId, SyncCollection.PAYMENTS)
      engine2.stopRealtimeSync()

      assertEquals(1, gateway.catchupCalls.size)
      assertEquals("createdAt", gateway.catchupCalls.single().fieldName)
      assertEquals("pay_2", gateway.catchupCalls.single().cursorDocId)
      assertEquals(listOf("pay_3"), gateway.catchupCalls.single().returnedIds)
      assertEquals(60_000L, finalCursor)
      assertEquals(60_000L, db2.deviceSyncDao().getSyncMetadata(deviceId)?.lastPulledPayments)
      assertEquals(
        setOf("p_old1", "p_old2", "p_ts", "pay_1", "pay_2", "pay_3"),
        db2.paymentDao().getExistingIds(listOf("p_old1", "p_old2", "p_ts", "pay_1", "pay_2", "pay_3")).toSet(),
      )
    } finally {
      db2.close()
    }
  }
}
