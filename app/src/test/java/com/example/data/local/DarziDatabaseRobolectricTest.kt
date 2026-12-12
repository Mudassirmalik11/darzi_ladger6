package com.example.data.local

import android.content.Context
import android.database.sqlite.SQLiteDatabase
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
import com.example.core.model.ShalwarType
import com.example.core.model.ShopUserRole
import com.example.core.model.ShoulderType
import com.example.core.model.SilaiStyle
import com.example.core.model.SleeveStyle
import com.example.core.model.SnapshotJson
import com.example.core.model.StyleSnapshot
import com.example.core.model.SyncEntityType
import com.example.core.model.SyncStatus
import com.example.data.local.database.DarziDatabase
import com.example.data.local.repository.CustomerRepository
import com.example.data.local.repository.DeviceSyncRepository
import com.example.data.local.repository.DuplicateCustomerException
import com.example.data.local.repository.OrderRepository
import com.example.data.local.repository.ShopRepository
import java.io.File
import kotlinx.coroutines.flow.first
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
class DarziDatabaseRobolectricTest {

  private lateinit var context: Context
  private lateinit var db: DarziDatabase
  private lateinit var shopRepo: ShopRepository
  private lateinit var customerRepo: CustomerRepository
  private lateinit var orderRepo: OrderRepository
  private lateinit var deviceSyncRepo: DeviceSyncRepository

  private val sampleMeasurements = MeasurementSnapshot(
    kameezLambai = 42.0,
    tera = 18.5,
    bazu = 24.5,
    chati = 43.0,
    kamar = 39.0,
    gheraDaman = 44.0,
    galaCollar = 16.5,
    cuff = 9.5,
    shalwarLambai = 40.0,
    paincha = 7.5,
    gheraAsan = 16.5,
    shalwarGhair = 88.0,
    rawValues = mapOf("BAZU" to "23/12"),
    notes = "Loose fitting sleeves",
  )

  private val sampleStyle = StyleSnapshot(
    neckStyle = NeckStyle.BAN,
    damanStyle = DamanStyle.GOL,
    pocketStyle = PocketStyle.TWO_SIDE,
    sleeveStyle = SleeveStyle.KAF,
    silaiStyle = SilaiStyle.DOUBLE,
    shalwarType = ShalwarType.BALOCHI,
    shoulderType = ShoulderType.DOWN_SHOULDER,
  )

  @Before
  fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    db = Room.inMemoryDatabaseBuilder(context, DarziDatabase::class.java)
      .allowMainThreadQueries()
      .build()
    shopRepo = ShopRepository(db)
    customerRepo = CustomerRepository(db, shopRepo)
    orderRepo = OrderRepository(db, shopRepo)
    deviceSyncRepo = DeviceSyncRepository(db)
  }

  @After
  fun tearDown() {
    db.close()
  }

  @Test
  fun `customer CRUD, duplicate phone guard, and offline search work`(): Unit = runBlocking {
    val created = customerRepo.createCustomer(
      name = "Tariq Mahmood",
      rawPhone = "+92 300 5551234",
      notes = "Prefers starched collar",
      deviceId = "phone-1",
    ).getOrThrow()

    assertEquals("0300-5551234", created.phone)
    assertEquals("03005551234", created.normalizedPhone)

    val duplicateResult = customerRepo.createCustomer(
      name = "Tariq Duplicate",
      rawPhone = "03005551234",
      deviceId = "phone-1",
    )
    assertTrue(duplicateResult.exceptionOrNull() is DuplicateCustomerException)

    val byName = customerRepo.searchCustomers("tariq").first()
    assertEquals(1, byName.size)

    val byPhone = customerRepo.searchCustomers("0300-555").first()
    assertEquals(1, byPhone.size)

    val updated = customerRepo.updateCustomer(
      customerId = created.customerId,
      name = "Tariq Mahmood Khan",
      rawPhone = "03005551234",
      notes = "VIP",
      deviceId = "tablet-1",
    ).getOrThrow()
    assertEquals(2L, updated.version)

    val byFirstAndLast = customerRepo.searchCustomers("tariq khan").first()
    assertEquals(1, byFirstAndLast.size)
    val midWordMiss = customerRepo.searchCustomers("hmood").first()
    assertEquals(0, midWordMiss.size)

    val outboxEvents = db.syncOutboxDao().getAllEvents()
    assertEquals(2, outboxEvents.size)
    assertTrue(outboxEvents.all { it.syncStatus == SyncStatus.PENDING })
  }

  @Test
  fun `measurements preserve history and order snapshots remain immutable`(): Unit = runBlocking {
    val customer = customerRepo.createCustomer(
      name = "Bilal Ahmed",
      rawPhone = "0321-7778899",
      deviceId = "phone-1",
    ).getOrThrow()

    val m1 = customerRepo.saveMeasurement(
      customerId = customer.customerId,
      snapshot = sampleMeasurements,
      neckStyle = sampleStyle.neckStyle,
      damanStyle = sampleStyle.damanStyle,
      pocketStyle = sampleStyle.pocketStyle,
      sleeveStyle = sampleStyle.sleeveStyle,
      silaiStyle = sampleStyle.silaiStyle,
      shalwarType = sampleStyle.shalwarType,
      shoulderType = sampleStyle.shoulderType,
      deviceId = "phone-1",
      nowMillis = 1000L,
    ).getOrThrow()
    assertEquals(88.0, m1.shalwarGhair, 0.001)
    assertEquals(ShalwarType.BALOCHI, m1.shalwarType)
    assertEquals(ShoulderType.DOWN_SHOULDER, m1.shoulderType)
    assertEquals(mapOf("BAZU" to "23/12"), m1.rawInputsMap())

    deviceSyncRepo.addOrderNumberReservation(
      deviceId = "phone-1",
      startNumber = 1001,
      endNumber = 1002,
    )

    val order = orderRepo.createOrder(
      customerId = customer.customerId,
      suitCount = 2,
      deliveryDateMillis = 50000L,
      totalAmountPkr = 7000L,
      initialAdvancePkr = 2000L,
      measurementSnapshot = m1.toMeasurementSnapshot(),
      styleSnapshot = m1.toStyleSnapshot(),
      deviceId = "phone-1",
      nowMillis = 2000L,
    ).getOrThrow()

    assertEquals(1001, order.orderNumber)
    assertEquals(5000L, order.remainingAmountPkr)
    assertEquals(PaymentStatus.PARTIAL, order.paymentStatus)

    // Update customer measurements later
    customerRepo.saveMeasurement(
      customerId = customer.customerId,
      snapshot = sampleMeasurements.copy(kameezLambai = 44.5),
      neckStyle = NeckStyle.COLLAR,
      damanStyle = DamanStyle.CHORASI,
      pocketStyle = PocketStyle.FRONT,
      sleeveStyle = SleeveStyle.PLAIN,
      silaiStyle = SilaiStyle.SINGLE,
      deviceId = "phone-1",
      nowMillis = 3000L,
    ).getOrThrow()

    val history = customerRepo.observeMeasurementHistory(customer.customerId).first()
    assertEquals(2, history.size)
    assertEquals(44.5, customerRepo.getCurrentMeasurement(customer.customerId)?.kameezLambai ?: 0.0, 0.001)

    // Saved order snapshot MUST retain original 42.0 and BAN neck!
    val savedOrder = db.orderDao().getById(order.orderId)!!
    val orderMeas = SnapshotJson.decodeMeasurement(savedOrder.measurementSnapshotJson)
    val orderStyle = SnapshotJson.decodeStyle(savedOrder.styleSnapshotJson)
    assertEquals(42.0, orderMeas.kameezLambai, 0.001)
    assertEquals(NeckStyle.BAN, orderStyle.neckStyle)
  }

  @Test
  fun `order numbers stay unique, handle offline exhaustion, and assign when new reservation arrives`(): Unit = runBlocking {
    val customer = customerRepo.createCustomer(
      name = "Usman Raza",
      rawPhone = "0333-1122334",
      deviceId = "phone-1",
    ).getOrThrow()

    deviceSyncRepo.addOrderNumberReservation(
      deviceId = "phone-1",
      startNumber = 1001,
      endNumber = 1001,
    )

    val firstOrder = orderRepo.createOrder(
      customerId = customer.customerId,
      suitCount = 1,
      deliveryDateMillis = 90000L,
      totalAmountPkr = 3500L,
      initialAdvancePkr = 0L,
      measurementSnapshot = sampleMeasurements,
      styleSnapshot = sampleStyle,
      deviceId = "phone-1",
      nowMillis = 1000L,
    ).getOrThrow()
    assertEquals(1001, firstOrder.orderNumber)

    // Reservation exhausted: second order created offline has null orderNumber
    val pendingNumberOrder = orderRepo.createOrder(
      customerId = customer.customerId,
      suitCount = 1,
      deliveryDateMillis = 95000L,
      totalAmountPkr = 3500L,
      initialAdvancePkr = 500L,
      measurementSnapshot = sampleMeasurements,
      styleSnapshot = sampleStyle,
      deviceId = "phone-1",
      nowMillis = 2000L,
    ).getOrThrow()
    assertNull(pendingNumberOrder.orderNumber)

    // New reservation arrives when back online
    deviceSyncRepo.addOrderNumberReservation(
      deviceId = "phone-1",
      startNumber = 1051,
      endNumber = 1100,
    )
    val assigned = orderRepo.assignPendingOrderNumbers("phone-1", nowMillis = 3000L)
    assertEquals(1, assigned)
    assertEquals(1051, db.orderDao().getById(pendingNumberOrder.orderId)?.orderNumber)
  }

  @Test
  fun `partial payments, remaining balance settlement, and independent order statuses work`(): Unit = runBlocking {
    val customer = customerRepo.createCustomer(
      name = "Kamran Ali",
      rawPhone = "0345-9988776",
      deviceId = "tablet-1",
    ).getOrThrow()

    val order = orderRepo.createOrder(
      customerId = customer.customerId,
      suitCount = 1,
      deliveryDateMillis = 80000L,
      totalAmountPkr = 4000L,
      initialAdvancePkr = 1000L,
      measurementSnapshot = sampleMeasurements,
      styleSnapshot = sampleStyle,
      deviceId = "tablet-1",
    ).getOrThrow()

    // Order can be delivered while balance still remains
    val delivered = orderRepo.updateOrderStatus(order.orderId, OrderStatus.READY, "tablet-1")
      .flatMap { orderRepo.updateOrderStatus(order.orderId, OrderStatus.DELIVERED, "tablet-1") }
      .getOrThrow()
    assertEquals(OrderStatus.DELIVERED, delivered.orderStatus)
    assertEquals(3000L, delivered.remainingAmountPkr)

    // Over-payment rejected
    val overpayment = orderRepo.recordPayment(order.orderId, 3500L, PaymentMethod.CASH, "", "tablet-1")
    assertTrue(overpayment.isFailure)

    // One-tap remaining settlement
    val settled = orderRepo.recordRemainingBalancePayment(order.orderId, PaymentMethod.JAZZCASH, "tablet-1").getOrThrow()
    assertEquals(4000L, settled.paidAmountPkr)
    assertEquals(0L, settled.remainingAmountPkr)
    assertEquals(PaymentStatus.PAID, settled.paymentStatus)

    val payments = orderRepo.observePaymentsForOrder(order.orderId).first()
    assertEquals(2, payments.size)
    assertEquals(1000L, payments[0].amountPkr)
    assertEquals(3000L, payments[1].amountPkr)
  }

  @Test
  fun `data persists across database close and reopen`(): Unit = runBlocking {
    val dbFile = File(context.cacheDir, "test_persist_darzi.db")
    if (dbFile.exists()) dbFile.delete()

    val db1 = Room.databaseBuilder(context, DarziDatabase::class.java, dbFile.absolutePath)
      .allowMainThreadQueries()
      .build()
    val customerRepo1 = CustomerRepository(db1, ShopRepository(db1))
    val created = customerRepo1.createCustomer("Faisal Iqbal", "0301-2233445", deviceId = "phone-1").getOrThrow()
    db1.close()

    val db2 = Room.databaseBuilder(context, DarziDatabase::class.java, dbFile.absolutePath)
      .allowMainThreadQueries()
      .build()
    val reloaded = db2.customerDao().getById(created.customerId)
    assertNotNull(reloaded)
    assertEquals("Faisal Iqbal", reloaded?.name)
    val outbox = db2.syncOutboxDao().getAllEvents()
    assertEquals(1, outbox.size)
    assertEquals(SyncEntityType.CUSTOMER, outbox.first().entityType)
    db2.close()
    dbFile.delete()
  }

  @Test
  fun `migration from v1 to v2 adds sync_conflicts table cleanly`() {
    val dbFile = File(context.cacheDir, "test_migration_v1_v2.db")
    if (dbFile.exists()) dbFile.delete()

    // Create minimal v1 database matching all 10 initial tables
    val sqlite = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
    sqlite.execSQL("PRAGMA user_version = 1")
    sqlite.execSQL("CREATE TABLE IF NOT EXISTS `shops` (`shopId` TEXT NOT NULL, `shopName` TEXT NOT NULL, `contactNumber` TEXT NOT NULL, `email` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `version` INTEGER NOT NULL, PRIMARY KEY(`shopId`))")
    sqlite.execSQL("CREATE TABLE IF NOT EXISTS `customers` (`customerId` TEXT NOT NULL, `shopId` TEXT NOT NULL, `name` TEXT NOT NULL, `phone` TEXT NOT NULL, `normalizedPhone` TEXT NOT NULL, `notes` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `version` INTEGER NOT NULL, `lastModifiedByDevice` TEXT NOT NULL, `isDeleted` INTEGER NOT NULL, `deletedAt` INTEGER, PRIMARY KEY(`customerId`), FOREIGN KEY(`shopId`) REFERENCES `shops`(`shopId`) ON UPDATE NO ACTION ON DELETE RESTRICT)")
    sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_customers_shopId` ON `customers` (`shopId`)")
    sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_customers_name` ON `customers` (`name`)")
    sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_customers_normalizedPhone` ON `customers` (`normalizedPhone`)")
    sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_customers_updatedAt` ON `customers` (`updatedAt`)")
    sqlite.execSQL("CREATE TABLE IF NOT EXISTS `measurements` (`measurementId` TEXT NOT NULL, `customerId` TEXT NOT NULL, `label` TEXT NOT NULL, `isCurrent` INTEGER NOT NULL, `kameezLambai` REAL NOT NULL, `tera` REAL NOT NULL, `bazu` REAL NOT NULL, `chati` REAL NOT NULL, `kamar` REAL NOT NULL, `gheraDaman` REAL NOT NULL, `galaCollar` REAL NOT NULL, `cuff` REAL NOT NULL, `shalwarLambai` REAL NOT NULL, `paincha` REAL NOT NULL, `gheraAsan` REAL NOT NULL, `neckStyle` TEXT NOT NULL, `damanStyle` TEXT NOT NULL, `pocketStyle` TEXT NOT NULL, `sleeveStyle` TEXT NOT NULL, `silaiStyle` TEXT NOT NULL, `notes` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `version` INTEGER NOT NULL, `lastModifiedByDevice` TEXT NOT NULL, `isDeleted` INTEGER NOT NULL, PRIMARY KEY(`measurementId`), FOREIGN KEY(`customerId`) REFERENCES `customers`(`customerId`) ON UPDATE NO ACTION ON DELETE CASCADE)")
    sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_measurements_customerId` ON `measurements` (`customerId`)")
    sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_measurements_customerId_isCurrent` ON `measurements` (`customerId`, `isCurrent`)")
    sqlite.execSQL("CREATE TABLE IF NOT EXISTS `orders` (`orderId` TEXT NOT NULL, `shopId` TEXT NOT NULL, `customerId` TEXT NOT NULL, `orderNumber` INTEGER, `suitCount` INTEGER NOT NULL, `deliveryDate` INTEGER NOT NULL, `totalAmountPkr` INTEGER NOT NULL, `paidAmountPkr` INTEGER NOT NULL, `remainingAmountPkr` INTEGER NOT NULL, `orderStatus` TEXT NOT NULL, `paymentStatus` TEXT NOT NULL, `measurementSnapshotJson` TEXT NOT NULL, `styleSnapshotJson` TEXT NOT NULL, `notes` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `version` INTEGER NOT NULL, `lastModifiedByDevice` TEXT NOT NULL, `isDeleted` INTEGER NOT NULL, PRIMARY KEY(`orderId`), FOREIGN KEY(`shopId`) REFERENCES `shops`(`shopId`) ON UPDATE NO ACTION ON DELETE RESTRICT, FOREIGN KEY(`customerId`) REFERENCES `customers`(`customerId`) ON UPDATE NO ACTION ON DELETE RESTRICT)")
    sqlite.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_orders_orderNumber` ON `orders` (`orderNumber`)")
    sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_orders_shopId` ON `orders` (`shopId`)")
    sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_orders_customerId` ON `orders` (`customerId`)")
    sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_orders_orderStatus` ON `orders` (`orderStatus`)")
    sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_orders_deliveryDate` ON `orders` (`deliveryDate`)")
    sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_orders_createdAt` ON `orders` (`createdAt`)")
    sqlite.execSQL("CREATE TABLE IF NOT EXISTS `payments` (`paymentId` TEXT NOT NULL, `orderId` TEXT NOT NULL, `amountPkr` INTEGER NOT NULL, `paymentMethod` TEXT NOT NULL, `note` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `deviceId` TEXT NOT NULL, PRIMARY KEY(`paymentId`), FOREIGN KEY(`orderId`) REFERENCES `orders`(`orderId`) ON UPDATE NO ACTION ON DELETE RESTRICT)")
    sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_payments_orderId` ON `payments` (`orderId`)")
    sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_payments_createdAt` ON `payments` (`createdAt`)")
    sqlite.execSQL("CREATE TABLE IF NOT EXISTS `sync_outbox` (`eventId` TEXT NOT NULL, `entityType` TEXT NOT NULL, `entityId` TEXT NOT NULL, `operation` TEXT NOT NULL, `payloadJson` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `retryCount` INTEGER NOT NULL, `nextRetryAt` INTEGER NOT NULL, `syncStatus` TEXT NOT NULL, `lastError` TEXT, PRIMARY KEY(`eventId`))")
    sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_sync_outbox_syncStatus` ON `sync_outbox` (`syncStatus`)")
    sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_sync_outbox_createdAt` ON `sync_outbox` (`createdAt`)")
    sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_sync_outbox_entityType_entityId` ON `sync_outbox` (`entityType`, `entityId`)")
    sqlite.execSQL("CREATE TABLE IF NOT EXISTS `sync_metadata` (`deviceId` TEXT NOT NULL, `lastSuccessfulSyncAt` INTEGER, `lastSyncAttemptAt` INTEGER, `syncStatus` TEXT NOT NULL, `lastError` TEXT, PRIMARY KEY(`deviceId`))")
    sqlite.execSQL("CREATE TABLE IF NOT EXISTS `device_config` (`deviceId` TEXT NOT NULL, `shopId` TEXT NOT NULL, `deviceName` TEXT NOT NULL, `deviceRole` TEXT NOT NULL, `registrationStatus` TEXT NOT NULL, `registeredAt` INTEGER, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`deviceId`))")
    sqlite.execSQL("CREATE TABLE IF NOT EXISTS `order_number_reservations` (`reservationId` TEXT NOT NULL, `deviceId` TEXT NOT NULL, `startNumber` INTEGER NOT NULL, `endNumber` INTEGER NOT NULL, `nextAvailableNumber` INTEGER NOT NULL, `isExhausted` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`reservationId`))")
    sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_order_number_reservations_deviceId_isExhausted` ON `order_number_reservations` (`deviceId`, `isExhausted`)")
    sqlite.execSQL("CREATE TABLE IF NOT EXISTS `printer_config` (`printerId` TEXT NOT NULL, `printerAddress` TEXT NOT NULL, `printerName` TEXT NOT NULL, `paperWidthMm` INTEGER NOT NULL, `connectionSettingsJson` TEXT NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`printerId`))")
    sqlite.close()

    val migratedDb = Room.databaseBuilder(context, DarziDatabase::class.java, dbFile.absolutePath)
      .addMigrations(
        DarziDatabase.MIGRATION_1_2,
        DarziDatabase.MIGRATION_2_3,
        DarziDatabase.MIGRATION_3_4,
        DarziDatabase.MIGRATION_4_5,
        DarziDatabase.MIGRATION_5_6,
        DarziDatabase.MIGRATION_6_7,
        DarziDatabase.MIGRATION_7_8,
        DarziDatabase.MIGRATION_8_9,
        DarziDatabase.MIGRATION_9_10,
        DarziDatabase.MIGRATION_10_11,
        DarziDatabase.MIGRATION_11_12,
        DarziDatabase.MIGRATION_12_13,
        DarziDatabase.MIGRATION_13_14,
      )
      .allowMainThreadQueries()
      .build()

    runBlocking {
      val conflicts = migratedDb.deviceSyncDao().observeUnresolvedConflicts().first()
      assertTrue(conflicts.isEmpty())
      val customers = migratedDb.customerDao().observeAllActive().first()
      assertTrue(customers.isEmpty())
      val device = DeviceSyncRepository(migratedDb).ensureLocalDeviceConfigForUser(
        userUid = "owner_uid_1",
        shopId = "owner_uid_1",
        userRole = ShopUserRole.OWNER,
      )
      assertEquals("owner_uid_1", device.userUid)
      assertEquals("OWNER", device.userRole)

      val migratedCustRepo = CustomerRepository(migratedDb, ShopRepository(migratedDb))
      val createdCust = migratedCustRepo.createCustomer(
        name = "Migration Check",
        rawPhone = "0300-1110000",
        deviceId = device.deviceId,
      ).getOrThrow()
      val savedMeas = migratedCustRepo.saveMeasurement(
        customerId = createdCust.customerId,
        snapshot = sampleMeasurements,
        neckStyle = null,
        damanStyle = null,
        pocketStyles = emptySet(),
        sleeveStyle = null,
        silaiStyles = emptySet(),
        shalwarType = null,
        shoulderType = null,
        deviceId = device.deviceId,
      ).getOrThrow()
      assertNull(savedMeas.neckStyle)
      assertNull(savedMeas.damanStyle)
      assertNull(savedMeas.sleeveStyle)
      assertTrue(savedMeas.silaiStyles.isEmpty())
      assertNull(savedMeas.shalwarType)
      assertNull(savedMeas.shoulderType)
      assertEquals(88.0, savedMeas.shalwarGhair, 0.001)
      assertEquals(mapOf("BAZU" to "23/12"), savedMeas.rawInputsMap())

      val legacyStyle = com.example.core.model.SnapshotJson.decodeStyle(
        """{"silaiStyle":"CHAMAK_DHAGA","shoulderType":"HANGER_SHOULDER"}""",
      )
      assertEquals(SilaiStyle.KAMANDO_DHAGA, legacyStyle.silaiStyle)
      assertEquals(listOf(SilaiStyle.KAMANDO_DHAGA), legacyStyle.effectiveSilaiStyles())
      assertEquals(ShoulderType.HANGER_SHOULDER, legacyStyle.shoulderType)

      val migratedMeta = migratedDb.deviceSyncDao().getSyncMetadata(device.deviceId)
      assertNotNull(migratedMeta)
      assertNull(migratedMeta?.lastPulledCustomers)
      assertNull(migratedMeta?.lastPulledMeasurements)
      assertNull(migratedMeta?.lastPulledOrders)
      assertNull(migratedMeta?.lastPulledPayments)
      assertNull(migratedMeta?.lastPulledReservations)
      assertEquals(0, migratedMeta?.lastSyncReadsCount)
      assertEquals(0L, migratedMeta?.totalReadsCount)
    }
    migratedDb.close()
    dbFile.delete()
  }

  @Test
  fun `per-collection pull cursors stay monotonic, preserve across status updates, and reset on shop switch`(): Unit = runBlocking {
    val ownerDevice = deviceSyncRepo.ensureLocalDeviceConfigForUser(
      userUid = "owner_cursor_uid",
      shopId = "owner_cursor_uid",
      userRole = ShopUserRole.OWNER,
    )
    val dao = db.deviceSyncDao()
    dao.updateLastPulledCustomers(ownerDevice.deviceId, 50_000L)
    dao.updateLastPulledCustomers(ownerDevice.deviceId, 30_000L) // out-of-order older value must NOT regress
    dao.updateLastPulledOrders(ownerDevice.deviceId, 75_000L)
    dao.updateLastPulledPayments(ownerDevice.deviceId, 0L) // empty bootstrap sentinel
    dao.recordManualSyncReads(ownerDevice.deviceId, lastSyncReads = 12, readsDelta = 12L)
    dao.incrementTotalReadsCount(ownerDevice.deviceId, readsDelta = 3L)

    // Atomic state update must NOT clobber pull cursors or read counters
    dao.updateSyncStateMetadata(
      deviceId = ownerDevice.deviceId,
      state = com.example.core.model.SyncState.IDLE,
      attemptAt = 99_000L,
      successAt = 99_000L,
      error = null,
    )

    val meta = dao.getSyncMetadata(ownerDevice.deviceId)!!
    assertEquals(50_000L, meta.lastPulledCustomers)
    assertEquals(75_000L, meta.lastPulledOrders)
    assertEquals(0L, meta.lastPulledPayments)
    assertEquals(12, meta.lastSyncReadsCount)
    assertEquals(15L, meta.totalReadsCount)

    // Switching to another shop clears pull cursors so the new shop bootstraps cleanly
    deviceSyncRepo.updateDeviceAuthorization(
      deviceId = ownerDevice.deviceId,
      shopId = "owner_cursor_uid",
      deviceName = "Owner Phone",
      deviceRole = "PHONE",
      status = DeviceRegistrationStatus.AUTHORIZED,
      userUid = "owner_cursor_uid",
      userRole = ShopUserRole.OWNER.name,
    )
    assertTrue(deviceSyncRepo.clearShopDataIfSwitchingShops("different_shop_uid"))
    val afterSwitch = dao.getSyncMetadata(ownerDevice.deviceId)!!
    assertNull(afterSwitch.lastPulledCustomers)
    assertNull(afterSwitch.lastPulledOrders)
    assertNull(afterSwitch.lastPulledPayments)
    assertEquals(0, afterSwitch.lastSyncReadsCount)
  }

  @Test
  fun `per-user device configs isolate device ids and shop switch clears stale data`(): Unit = runBlocking {
    val ownerDevice = deviceSyncRepo.ensureLocalDeviceConfigForUser(
      userUid = "owner_uid",
      shopId = "owner_uid",
      userRole = ShopUserRole.OWNER,
    )
    deviceSyncRepo.updateDeviceAuthorization(
      deviceId = ownerDevice.deviceId,
      shopId = "owner_uid",
      deviceName = "Owner Phone",
      deviceRole = "PHONE",
      status = DeviceRegistrationStatus.AUTHORIZED,
      userUid = "owner_uid",
      userRole = ShopUserRole.OWNER.name,
    )

    val staffDevice = deviceSyncRepo.ensureLocalDeviceConfigForUser(
      userUid = "staff_uid_1",
      shopId = "owner_uid",
      userRole = ShopUserRole.STAFF,
    )
    assertTrue(staffDevice.deviceId != ownerDevice.deviceId)
    assertEquals("owner_uid", staffDevice.shopId)
    assertEquals("STAFF", staffDevice.userRole)

    // Create a customer under owner_uid shop, confirm same-shop switch does NOT clear data
    customerRepo.createCustomer(
      name = "Shared Customer",
      rawPhone = "0300-9998877",
      deviceId = ownerDevice.deviceId,
    ).getOrThrow()
    val clearedSameShop = deviceSyncRepo.clearShopDataIfSwitchingShops("owner_uid")
    assertEquals(false, clearedSameShop)
    assertEquals(1, customerRepo.observeAllCustomers().first().size)

    // Switching to a completely different shop clears stale local business records
    val clearedOtherShop = deviceSyncRepo.clearShopDataIfSwitchingShops("other_owner_uid")
    assertEquals(true, clearedOtherShop)
    assertEquals(0, customerRepo.observeAllCustomers().first().size)
  }

  @Test
  fun `upserting shop, customer, and order with existing children preserves foreign keys and child rows`(): Unit = runBlocking {
    val customer = customerRepo.createCustomer(
      name = "Asir Malik",
      rawPhone = "0300-1234567",
      deviceId = "phone-1",
      nowMillis = 1000L,
    ).getOrThrow()

    val measurement = customerRepo.saveMeasurement(
      customerId = customer.customerId,
      snapshot = sampleMeasurements,
      neckStyle = sampleStyle.neckStyle,
      damanStyle = sampleStyle.damanStyle,
      pocketStyle = sampleStyle.pocketStyle,
      sleeveStyle = sampleStyle.sleeveStyle,
      silaiStyle = sampleStyle.silaiStyle,
      deviceId = "phone-1",
      nowMillis = 2000L,
    ).getOrThrow()

    val order = orderRepo.createOrder(
      customerId = customer.customerId,
      suitCount = 1,
      deliveryDateMillis = 90_000L,
      totalAmountPkr = 5000L,
      initialAdvancePkr = 1500L,
      initialPaymentMethod = PaymentMethod.CASH,
      measurementSnapshot = measurement.toMeasurementSnapshot(),
      styleSnapshot = measurement.toStyleSnapshot(),
      deviceId = "phone-1",
      nowMillis = 3000L,
    ).getOrThrow()

    // 1. Syncing shop from remote & updating shop profile must NOT trigger ON DELETE RESTRICT on customers/orders
    val syncedShop = shopRepo.syncFromRemote(
      shopId = ShopRepository.DEFAULT_SHOP_ID,
      shopName = "Malik Bespoke Tailors",
      contactNumber = "0300-1234567",
      email = "mdasirmalik11@gmail.com",
      version = 4L,
      nowMillis = 4000L,
    )
    assertEquals("Malik Bespoke Tailors", syncedShop.shopName)

    val updatedShop = shopRepo.updateShopProfile(
      shopName = "Malik Royal Tailors",
      contactNumber = "0300-1234567",
      email = "mdasirmalik11@gmail.com",
      nowMillis = 5000L,
    )
    assertEquals("Malik Royal Tailors", updatedShop.shopName)
    assertEquals(5L, updatedShop.version)

    // 2. Upserting customer (as SyncEngine/Backup does) must NOT fail RESTRICT on orders or CASCADE-wipe measurements
    db.customerDao().insert(
      customer.copy(name = "Asir Malik Cloud", version = 3L, updatedAt = 6000L),
    )
    assertEquals("Asir Malik Cloud", db.customerDao().getById(customer.customerId)?.name)
    assertNotNull(db.measurementDao().getById(measurement.measurementId))

    // 3. Upserting order (as SyncEngine/Backup does) must NOT fail RESTRICT on payments
    db.orderDao().insert(
      order.copy(orderStatus = OrderStatus.READY, version = 3L, updatedAt = 7000L),
    )
    assertEquals(OrderStatus.READY, db.orderDao().getById(order.orderId)?.orderStatus)
    val payments = db.paymentDao().getPaymentsForOrder(order.orderId)
    assertEquals(1, payments.size)
    assertEquals(1500L, payments.first().amountPkr)
  }

  @Test
  fun `migration from v9 to v10 converts legacy silaiStyle values and supports multi-select SilaiStyle and COLLAR_NOK_PATTI`() {
    val dbFile = File(context.cacheDir, "test_migration_v9_v10.db")
    if (dbFile.exists()) dbFile.delete()

    val v9Helper = androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory().create(
      androidx.sqlite.db.SupportSQLiteOpenHelper.Configuration.builder(context)
        .name(dbFile.absolutePath)
        .callback(
          object : androidx.sqlite.db.SupportSQLiteOpenHelper.Callback(9) {
            override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
              db.execSQL("CREATE TABLE IF NOT EXISTS `shops` (`shopId` TEXT NOT NULL, `shopName` TEXT NOT NULL, `contactNumber` TEXT NOT NULL, `email` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `version` INTEGER NOT NULL, PRIMARY KEY(`shopId`))")
              db.execSQL("CREATE TABLE IF NOT EXISTS `customers` (`customerId` TEXT NOT NULL, `shopId` TEXT NOT NULL, `name` TEXT NOT NULL, `phone` TEXT NOT NULL, `normalizedPhone` TEXT NOT NULL, `notes` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `version` INTEGER NOT NULL, `lastModifiedByDevice` TEXT NOT NULL, `isDeleted` INTEGER NOT NULL, `deletedAt` INTEGER, PRIMARY KEY(`customerId`), FOREIGN KEY(`shopId`) REFERENCES `shops`(`shopId`) ON UPDATE NO ACTION ON DELETE RESTRICT)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_customers_shopId` ON `customers` (`shopId`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_customers_name` ON `customers` (`name`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_customers_normalizedPhone` ON `customers` (`normalizedPhone`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_customers_updatedAt` ON `customers` (`updatedAt`)")
              db.execSQL("CREATE TABLE IF NOT EXISTS `measurements` (`measurementId` TEXT NOT NULL, `customerId` TEXT NOT NULL, `label` TEXT NOT NULL, `isCurrent` INTEGER NOT NULL, `kameezLambai` REAL NOT NULL, `tera` REAL NOT NULL, `bazu` REAL NOT NULL, `chati` REAL NOT NULL, `kamar` REAL NOT NULL, `gheraDaman` REAL NOT NULL, `galaCollar` REAL NOT NULL, `cuff` REAL NOT NULL, `shalwarLambai` REAL NOT NULL, `paincha` REAL NOT NULL, `gheraAsan` REAL NOT NULL, `neckStyle` TEXT NOT NULL, `damanStyle` TEXT NOT NULL, `pocketStyle` TEXT NOT NULL, `sleeveStyle` TEXT NOT NULL, `silaiStyle` TEXT NOT NULL, `notes` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `version` INTEGER NOT NULL, `lastModifiedByDevice` TEXT NOT NULL, `isDeleted` INTEGER NOT NULL, PRIMARY KEY(`measurementId`), FOREIGN KEY(`customerId`) REFERENCES `customers`(`customerId`) ON UPDATE NO ACTION ON DELETE CASCADE)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_measurements_customerId` ON `measurements` (`customerId`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_measurements_customerId_isCurrent` ON `measurements` (`customerId`, `isCurrent`)")
              db.execSQL("CREATE TABLE IF NOT EXISTS `orders` (`orderId` TEXT NOT NULL, `shopId` TEXT NOT NULL, `customerId` TEXT NOT NULL, `orderNumber` INTEGER, `suitCount` INTEGER NOT NULL, `deliveryDate` INTEGER NOT NULL, `totalAmountPkr` INTEGER NOT NULL, `paidAmountPkr` INTEGER NOT NULL, `remainingAmountPkr` INTEGER NOT NULL, `orderStatus` TEXT NOT NULL, `paymentStatus` TEXT NOT NULL, `measurementSnapshotJson` TEXT NOT NULL, `styleSnapshotJson` TEXT NOT NULL, `notes` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `version` INTEGER NOT NULL, `lastModifiedByDevice` TEXT NOT NULL, `isDeleted` INTEGER NOT NULL, PRIMARY KEY(`orderId`), FOREIGN KEY(`shopId`) REFERENCES `shops`(`shopId`) ON UPDATE NO ACTION ON DELETE RESTRICT, FOREIGN KEY(`customerId`) REFERENCES `customers`(`customerId`) ON UPDATE NO ACTION ON DELETE RESTRICT)")
              db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_orders_orderNumber` ON `orders` (`orderNumber`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_orders_shopId` ON `orders` (`shopId`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_orders_customerId` ON `orders` (`customerId`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_orders_orderStatus` ON `orders` (`orderStatus`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_orders_deliveryDate` ON `orders` (`deliveryDate`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_orders_createdAt` ON `orders` (`createdAt`)")
              db.execSQL("CREATE TABLE IF NOT EXISTS `payments` (`paymentId` TEXT NOT NULL, `orderId` TEXT NOT NULL, `amountPkr` INTEGER NOT NULL, `paymentMethod` TEXT NOT NULL, `note` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `deviceId` TEXT NOT NULL, PRIMARY KEY(`paymentId`), FOREIGN KEY(`orderId`) REFERENCES `orders`(`orderId`) ON UPDATE NO ACTION ON DELETE RESTRICT)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_payments_orderId` ON `payments` (`orderId`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_payments_createdAt` ON `payments` (`createdAt`)")
              db.execSQL("CREATE TABLE IF NOT EXISTS `sync_outbox` (`eventId` TEXT NOT NULL, `entityType` TEXT NOT NULL, `entityId` TEXT NOT NULL, `operation` TEXT NOT NULL, `payloadJson` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `retryCount` INTEGER NOT NULL, `nextRetryAt` INTEGER NOT NULL, `syncStatus` TEXT NOT NULL, `lastError` TEXT, PRIMARY KEY(`eventId`))")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_sync_outbox_syncStatus` ON `sync_outbox` (`syncStatus`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_sync_outbox_createdAt` ON `sync_outbox` (`createdAt`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_sync_outbox_entityType_entityId` ON `sync_outbox` (`entityType`, `entityId`)")
              db.execSQL("CREATE TABLE IF NOT EXISTS `sync_metadata` (`deviceId` TEXT NOT NULL, `lastSuccessfulSyncAt` INTEGER, `lastSyncAttemptAt` INTEGER, `syncStatus` TEXT NOT NULL, `lastError` TEXT, PRIMARY KEY(`deviceId`))")
              db.execSQL("CREATE TABLE IF NOT EXISTS `device_config` (`deviceId` TEXT NOT NULL, `shopId` TEXT NOT NULL, `deviceName` TEXT NOT NULL, `deviceRole` TEXT NOT NULL, `registrationStatus` TEXT NOT NULL, `registeredAt` INTEGER, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`deviceId`))")
              db.execSQL("CREATE TABLE IF NOT EXISTS `order_number_reservations` (`reservationId` TEXT NOT NULL, `deviceId` TEXT NOT NULL, `startNumber` INTEGER NOT NULL, `endNumber` INTEGER NOT NULL, `nextAvailableNumber` INTEGER NOT NULL, `isExhausted` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`reservationId`))")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_order_number_reservations_deviceId_isExhausted` ON `order_number_reservations` (`deviceId`, `isExhausted`)")
              db.execSQL("CREATE TABLE IF NOT EXISTS `printer_config` (`printerId` TEXT NOT NULL, `printerAddress` TEXT NOT NULL, `printerName` TEXT NOT NULL, `paperWidthMm` INTEGER NOT NULL, `connectionSettingsJson` TEXT NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`printerId`))")
              DarziDatabase.MIGRATION_1_2.migrate(db)
              DarziDatabase.MIGRATION_2_3.migrate(db)
              DarziDatabase.MIGRATION_3_4.migrate(db)
              DarziDatabase.MIGRATION_4_5.migrate(db)
              DarziDatabase.MIGRATION_5_6.migrate(db)
              DarziDatabase.MIGRATION_6_7.migrate(db)
              DarziDatabase.MIGRATION_7_8.migrate(db)
              DarziDatabase.MIGRATION_8_9.migrate(db)
              db.execSQL("INSERT INTO `shops` (`shopId`, `shopName`, `contactNumber`, `email`, `createdAt`, `updatedAt`, `version`) VALUES ('default_shop', 'Test Shop', '0300-0000000', '', 1000, 1000, 1)")
              db.execSQL("INSERT INTO `customers` (`customerId`, `shopId`, `name`, `phone`, `normalizedPhone`, `notes`, `createdAt`, `updatedAt`, `version`, `lastModifiedByDevice`, `isDeleted`, `deletedAt`, `customId`) VALUES ('cust_v9', 'default_shop', 'Ali', '0300-1111111', '03001111111', '', 1000, 1000, 1, 'phone-1', 0, NULL, '')")
              db.execSQL("INSERT INTO `measurements` (`measurementId`, `customerId`, `label`, `isCurrent`, `kameezLambai`, `tera`, `bazu`, `chati`, `kamar`, `gheraDaman`, `galaCollar`, `cuff`, `shalwarLambai`, `paincha`, `gheraAsan`, `neckStyle`, `damanStyle`, `pocketStyle`, `sleeveStyle`, `silaiStyle`, `notes`, `createdAt`, `updatedAt`, `version`, `lastModifiedByDevice`, `isDeleted`, `shalwarGhair`, `shalwarType`, `rawInputsJson`, `shoulderType`) VALUES ('meas_null', 'cust_v9', 'Standard', 0, 40, 18, 24, 41, 0, 42, 16, 0, 39, 7.5, 0, NULL, NULL, '', NULL, NULL, '', 1000, 1000, 1, 'phone-1', 0, 0, NULL, '{}', NULL)")
              db.execSQL("INSERT INTO `measurements` (`measurementId`, `customerId`, `label`, `isCurrent`, `kameezLambai`, `tera`, `bazu`, `chati`, `kamar`, `gheraDaman`, `galaCollar`, `cuff`, `shalwarLambai`, `paincha`, `gheraAsan`, `neckStyle`, `damanStyle`, `pocketStyle`, `sleeveStyle`, `silaiStyle`, `notes`, `createdAt`, `updatedAt`, `version`, `lastModifiedByDevice`, `isDeleted`, `shalwarGhair`, `shalwarType`, `rawInputsJson`, `shoulderType`) VALUES ('meas_kamdo', 'cust_v9', 'Standard', 1, 40, 18, 24, 41, 0, 42, 16, 0, 39, 7.5, 0, 'COLLAR', NULL, '', NULL, 'KAMDO_DHAGA', '', 1000, 1000, 1, 'phone-1', 0, 0, NULL, '{}', NULL)")
            }

            override fun onUpgrade(
              db: androidx.sqlite.db.SupportSQLiteDatabase,
              oldVersion: Int,
              newVersion: Int,
            ) = Unit
          },
        )
        .build(),
    )
    v9Helper.writableDatabase.close()
    v9Helper.close()

    val migratedDb = Room.databaseBuilder(context, DarziDatabase::class.java, dbFile.absolutePath)
      .addMigrations(
        DarziDatabase.MIGRATION_9_10,
        DarziDatabase.MIGRATION_10_11,
        DarziDatabase.MIGRATION_11_12,
        DarziDatabase.MIGRATION_12_13,
        DarziDatabase.MIGRATION_13_14,
      )
      .allowMainThreadQueries()
      .build()

    runBlocking {
      val nullMeas = migratedDb.measurementDao().getById("meas_null")!!
      assertTrue(nullMeas.silaiStyles.isEmpty())

      val kamdoMeas = migratedDb.measurementDao().getById("meas_kamdo")!!
      assertEquals(setOf(SilaiStyle.KAMANDO_DHAGA), kamdoMeas.silaiStyles)

      val custRepo = CustomerRepository(migratedDb, ShopRepository(migratedDb))
      val multi = custRepo.saveMeasurement(
        customerId = "cust_v9",
        snapshot = sampleMeasurements,
        neckStyle = NeckStyle.COLLAR_NOK_PATTI,
        pocketStyles = setOf(PocketStyle.FRONT, PocketStyle.SHALWAR_POCKET),
        silaiStyles = setOf(SilaiStyle.KAMANDO_DHAGA, SilaiStyle.SINGLE, SilaiStyle.DOUBLE),
        deviceId = "phone-1",
      ).getOrThrow()
      val reloaded = migratedDb.measurementDao().getById(multi.measurementId)!!
      assertEquals(NeckStyle.COLLAR_NOK_PATTI, reloaded.neckStyle)
      assertEquals(
        setOf(SilaiStyle.SINGLE, SilaiStyle.DOUBLE, SilaiStyle.KAMANDO_DHAGA),
        reloaded.silaiStyles,
      )
      assertEquals(
        listOf(SilaiStyle.SINGLE, SilaiStyle.DOUBLE, SilaiStyle.KAMANDO_DHAGA),
        reloaded.toStyleSnapshot().effectiveSilaiStyles(),
      )
    }
    migratedDb.close()
    dbFile.delete()
  }

  @Test
  fun `same-shop relogin inherits pull cursors and preserves cache while different shop or full reset wipes`(): Unit = runBlocking {
    val ownerDevice = deviceSyncRepo.ensureLocalDeviceConfigForUser(
      userUid = "owner_A",
      shopId = "shop_A",
      userRole = ShopUserRole.OWNER,
    )
    deviceSyncRepo.updateDeviceAuthorization(
      deviceId = ownerDevice.deviceId,
      shopId = "shop_A",
      deviceName = "Owner Phone",
      deviceRole = "PHONE",
      status = DeviceRegistrationStatus.AUTHORIZED,
      userUid = "owner_A",
      userRole = ShopUserRole.OWNER.name,
    )
    val dao = db.deviceSyncDao()
    dao.updateLastPulledCustomers(ownerDevice.deviceId, 123_000L)
    dao.updateLastPulledMeasurements(ownerDevice.deviceId, 124_000L)
    dao.updateLastPulledOrders(ownerDevice.deviceId, 125_000L)
    dao.updateLastPulledPayments(ownerDevice.deviceId, 126_000L)
    dao.updateLastPulledReservations(ownerDevice.deviceId, 127_000L)

    val customer = customerRepo.createCustomer(
      name = "Cached Customer",
      rawPhone = "0300-7771122",
      deviceId = ownerDevice.deviceId,
    ).getOrThrow()
    customerRepo.saveMeasurement(
      customerId = customer.customerId,
      snapshot = sampleMeasurements,
      deviceId = ownerDevice.deviceId,
    ).getOrThrow()

    // Another user of the SAME shop logs in -> cache stays intact AND cursors are inherited
    assertTrue(!deviceSyncRepo.clearShopDataIfSwitchingShops("shop_A"))
    val staffDevice = deviceSyncRepo.ensureLocalDeviceConfigForUser(
      userUid = "staff_A",
      shopId = "shop_A",
      userRole = ShopUserRole.STAFF,
    )
    val staffMeta = dao.getSyncMetadata(staffDevice.deviceId)!!
    assertEquals(123_000L, staffMeta.lastPulledCustomers)
    assertEquals(124_000L, staffMeta.lastPulledMeasurements)
    assertEquals(125_000L, staffMeta.lastPulledOrders)
    assertEquals(126_000L, staffMeta.lastPulledPayments)
    assertEquals(127_000L, staffMeta.lastPulledReservations)
    assertEquals(1, customerRepo.observeAllCustomers().first().size)
    assertTrue(deviceSyncRepo.isLocalCacheOwnedByShop("shop_A"))
    assertTrue(!deviceSyncRepo.isLocalCacheOwnedByShop("shop_B"))

    // Manual Reset & Full Re-sync wipes business tables, pull cursors, bootstrap progress, and deferred rows while keeping device_config
    db.syncBootstrapDao().upsert(
      com.example.data.local.entities.SyncBootstrapProgressEntity(
        deviceId = staffDevice.deviceId,
        shopId = "shop_A",
        collection = "customers",
        strategy = "ORDERED_UPDATED_AT",
        status = com.example.data.local.entities.BootstrapProgressStatus.IN_PROGRESS,
        lastDocumentId = "c_50",
        pageNumber = 1,
        bootstrapStartedAt = 100_000L,
        updatedAt = 101_000L,
      ),
    )
    db.syncDeferredDao().upsertAll(
      listOf(
        com.example.data.local.entities.SyncDeferredDocumentEntity(
          deviceId = staffDevice.deviceId,
          shopId = "shop_A",
          childCollection = "measurements",
          childDocumentId = "m_50",
          blockerType = com.example.data.local.entities.DeferredBlockerType.PARENT_ENTITY,
          blockerCollection = "customers",
          blockerId = "c_missing",
          reason = com.example.data.local.entities.DeferredBlockerReason.MISSING_PARENT,
          firstSeenAt = 100_000L,
          nextAttemptAt = 100_000L,
        ),
      ),
    )
    deviceSyncRepo.resetLocalShopCacheForFullResync()
    assertEquals(0, customerRepo.observeAllCustomers().first().size)
    assertNull(db.syncBootstrapDao().getProgress(staffDevice.deviceId, "shop_A", "customers"))
    assertEquals(0, db.syncDeferredDao().getAllForDeviceShop(staffDevice.deviceId, "shop_A").size)
    val resetStaffMeta = dao.getSyncMetadata(staffDevice.deviceId)!!
    assertNull(resetStaffMeta.lastPulledCustomers)
    assertNull(resetStaffMeta.lastPulledMeasurements)
    assertNull(resetStaffMeta.lastPulledOrders)
    assertNull(resetStaffMeta.lastPulledPayments)
    assertNull(resetStaffMeta.lastPulledReservations)
    assertNotNull(dao.getDeviceConfigForUser("staff_A"))

    // Populate shop_A again including bootstrap/deferred rows, then switch to shop_B -> wipes all shop_A state
    customerRepo.createCustomer("Shop A Again", "0300-1112233", deviceId = ownerDevice.deviceId).getOrThrow()
    dao.updateLastPulledCustomers(ownerDevice.deviceId, 200_000L)
    db.syncBootstrapDao().upsert(
      com.example.data.local.entities.SyncBootstrapProgressEntity(
        deviceId = ownerDevice.deviceId,
        shopId = "shop_A",
        collection = "orders",
        strategy = "PAGINATED_DOCUMENT_ID",
        status = com.example.data.local.entities.BootstrapProgressStatus.CATCH_UP,
        lastDocumentId = "o_400",
        pageNumber = 1,
        bootstrapStartedAt = 120_000L,
        catchupWatermark = 110_000L,
        updatedAt = 121_000L,
      ),
    )
    assertTrue(deviceSyncRepo.clearShopDataIfSwitchingShops("shop_B"))
    assertNull(db.syncBootstrapDao().getProgress(ownerDevice.deviceId, "shop_A", "orders"))
    assertEquals(0, customerRepo.observeAllCustomers().first().size)
    assertNull(dao.getDeviceConfigForUser("owner_A"))
    assertNull(dao.getDeviceConfigForUser("staff_A"))

    val shopBDevice = deviceSyncRepo.ensureLocalDeviceConfigForUser(
      userUid = "owner_B",
      shopId = "shop_B",
      userRole = ShopUserRole.OWNER,
    )
    assertTrue(deviceSyncRepo.isLocalCacheOwnedByShop("shop_B"))
    assertTrue(!deviceSyncRepo.isLocalCacheOwnedByShop("shop_A"))
    assertNull(dao.getSyncMetadata(shopBDevice.deviceId)?.lastPulledCustomers)
  }

  @Test
  fun `migration from v10 to v11 preserves existing sync_metadata and defaults diagnostic fields to NULL`(): Unit = runBlocking {
    val dbFile = File(context.cacheDir, "test_migration_v10_v11.db")
    if (dbFile.exists()) dbFile.delete()

    val v10Helper = androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory().create(
      androidx.sqlite.db.SupportSQLiteOpenHelper.Configuration.builder(context)
        .name(dbFile.absolutePath)
        .callback(
          object : androidx.sqlite.db.SupportSQLiteOpenHelper.Callback(10) {
            override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
              db.execSQL("CREATE TABLE IF NOT EXISTS `shops` (`shopId` TEXT NOT NULL, `shopName` TEXT NOT NULL, `contactNumber` TEXT NOT NULL, `email` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `version` INTEGER NOT NULL, PRIMARY KEY(`shopId`))")
              db.execSQL("CREATE TABLE IF NOT EXISTS `customers` (`customerId` TEXT NOT NULL, `shopId` TEXT NOT NULL, `name` TEXT NOT NULL, `phone` TEXT NOT NULL, `normalizedPhone` TEXT NOT NULL, `notes` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `version` INTEGER NOT NULL, `lastModifiedByDevice` TEXT NOT NULL, `isDeleted` INTEGER NOT NULL, `deletedAt` INTEGER, PRIMARY KEY(`customerId`), FOREIGN KEY(`shopId`) REFERENCES `shops`(`shopId`) ON UPDATE NO ACTION ON DELETE RESTRICT)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_customers_shopId` ON `customers` (`shopId`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_customers_name` ON `customers` (`name`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_customers_normalizedPhone` ON `customers` (`normalizedPhone`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_customers_updatedAt` ON `customers` (`updatedAt`)")
              db.execSQL("CREATE TABLE IF NOT EXISTS `measurements` (`measurementId` TEXT NOT NULL, `customerId` TEXT NOT NULL, `label` TEXT NOT NULL, `isCurrent` INTEGER NOT NULL, `kameezLambai` REAL NOT NULL, `tera` REAL NOT NULL, `bazu` REAL NOT NULL, `chati` REAL NOT NULL, `kamar` REAL NOT NULL, `gheraDaman` REAL NOT NULL, `galaCollar` REAL NOT NULL, `cuff` REAL NOT NULL, `shalwarLambai` REAL NOT NULL, `paincha` REAL NOT NULL, `gheraAsan` REAL NOT NULL, `neckStyle` TEXT NOT NULL, `damanStyle` TEXT NOT NULL, `pocketStyle` TEXT NOT NULL, `sleeveStyle` TEXT NOT NULL, `silaiStyle` TEXT NOT NULL, `notes` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `version` INTEGER NOT NULL, `lastModifiedByDevice` TEXT NOT NULL, `isDeleted` INTEGER NOT NULL, PRIMARY KEY(`measurementId`), FOREIGN KEY(`customerId`) REFERENCES `customers`(`customerId`) ON UPDATE NO ACTION ON DELETE CASCADE)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_measurements_customerId` ON `measurements` (`customerId`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_measurements_customerId_isCurrent` ON `measurements` (`customerId`, `isCurrent`)")
              db.execSQL("CREATE TABLE IF NOT EXISTS `orders` (`orderId` TEXT NOT NULL, `shopId` TEXT NOT NULL, `customerId` TEXT NOT NULL, `orderNumber` INTEGER, `suitCount` INTEGER NOT NULL, `deliveryDate` INTEGER NOT NULL, `totalAmountPkr` INTEGER NOT NULL, `paidAmountPkr` INTEGER NOT NULL, `remainingAmountPkr` INTEGER NOT NULL, `orderStatus` TEXT NOT NULL, `paymentStatus` TEXT NOT NULL, `measurementSnapshotJson` TEXT NOT NULL, `styleSnapshotJson` TEXT NOT NULL, `notes` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `version` INTEGER NOT NULL, `lastModifiedByDevice` TEXT NOT NULL, `isDeleted` INTEGER NOT NULL, PRIMARY KEY(`orderId`), FOREIGN KEY(`shopId`) REFERENCES `shops`(`shopId`) ON UPDATE NO ACTION ON DELETE RESTRICT, FOREIGN KEY(`customerId`) REFERENCES `customers`(`customerId`) ON UPDATE NO ACTION ON DELETE RESTRICT)")
              db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_orders_orderNumber` ON `orders` (`orderNumber`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_orders_shopId` ON `orders` (`shopId`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_orders_customerId` ON `orders` (`customerId`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_orders_orderStatus` ON `orders` (`orderStatus`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_orders_deliveryDate` ON `orders` (`deliveryDate`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_orders_createdAt` ON `orders` (`createdAt`)")
              db.execSQL("CREATE TABLE IF NOT EXISTS `payments` (`paymentId` TEXT NOT NULL, `orderId` TEXT NOT NULL, `amountPkr` INTEGER NOT NULL, `paymentMethod` TEXT NOT NULL, `note` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `deviceId` TEXT NOT NULL, PRIMARY KEY(`paymentId`), FOREIGN KEY(`orderId`) REFERENCES `orders`(`orderId`) ON UPDATE NO ACTION ON DELETE RESTRICT)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_payments_orderId` ON `payments` (`orderId`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_payments_createdAt` ON `payments` (`createdAt`)")
              db.execSQL("CREATE TABLE IF NOT EXISTS `sync_outbox` (`eventId` TEXT NOT NULL, `entityType` TEXT NOT NULL, `entityId` TEXT NOT NULL, `operation` TEXT NOT NULL, `payloadJson` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `retryCount` INTEGER NOT NULL, `nextRetryAt` INTEGER NOT NULL, `syncStatus` TEXT NOT NULL, `lastError` TEXT, PRIMARY KEY(`eventId`))")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_sync_outbox_syncStatus` ON `sync_outbox` (`syncStatus`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_sync_outbox_createdAt` ON `sync_outbox` (`createdAt`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_sync_outbox_entityType_entityId` ON `sync_outbox` (`entityType`, `entityId`)")
              db.execSQL("CREATE TABLE IF NOT EXISTS `sync_metadata` (`deviceId` TEXT NOT NULL, `lastSuccessfulSyncAt` INTEGER, `lastSyncAttemptAt` INTEGER, `syncStatus` TEXT NOT NULL, `lastError` TEXT, PRIMARY KEY(`deviceId`))")
              db.execSQL("CREATE TABLE IF NOT EXISTS `device_config` (`deviceId` TEXT NOT NULL, `shopId` TEXT NOT NULL, `deviceName` TEXT NOT NULL, `deviceRole` TEXT NOT NULL, `registrationStatus` TEXT NOT NULL, `registeredAt` INTEGER, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`deviceId`))")
              db.execSQL("CREATE TABLE IF NOT EXISTS `order_number_reservations` (`reservationId` TEXT NOT NULL, `deviceId` TEXT NOT NULL, `startNumber` INTEGER NOT NULL, `endNumber` INTEGER NOT NULL, `nextAvailableNumber` INTEGER NOT NULL, `isExhausted` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`reservationId`))")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_order_number_reservations_deviceId_isExhausted` ON `order_number_reservations` (`deviceId`, `isExhausted`)")
              db.execSQL("CREATE TABLE IF NOT EXISTS `printer_config` (`printerId` TEXT NOT NULL, `printerAddress` TEXT NOT NULL, `printerName` TEXT NOT NULL, `paperWidthMm` INTEGER NOT NULL, `connectionSettingsJson` TEXT NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`printerId`))")
              DarziDatabase.MIGRATION_1_2.migrate(db)
              DarziDatabase.MIGRATION_2_3.migrate(db)
              DarziDatabase.MIGRATION_3_4.migrate(db)
              DarziDatabase.MIGRATION_4_5.migrate(db)
              DarziDatabase.MIGRATION_5_6.migrate(db)
              DarziDatabase.MIGRATION_6_7.migrate(db)
              DarziDatabase.MIGRATION_7_8.migrate(db)
              DarziDatabase.MIGRATION_8_9.migrate(db)
              DarziDatabase.MIGRATION_9_10.migrate(db)
              db.execSQL("INSERT INTO `shops` (`shopId`, `shopName`, `contactNumber`, `email`, `createdAt`, `updatedAt`, `version`) VALUES ('default_shop', 'V10 Shop', '0300-1234567', '', 1000, 1000, 1)")
              db.execSQL("INSERT INTO `customers` (`customerId`, `shopId`, `name`, `phone`, `normalizedPhone`, `notes`, `createdAt`, `updatedAt`, `version`, `lastModifiedByDevice`, `isDeleted`, `deletedAt`, `customId`) VALUES ('cust_v10', 'default_shop', 'Preserved V10', '0300-2223344', '03002223344', '', 1000, 1000, 1, 'dev_v10', 0, NULL, '')")
              db.execSQL("INSERT INTO `sync_metadata` (`deviceId`, `lastSuccessfulSyncAt`, `lastSyncAttemptAt`, `syncStatus`, `lastError`, `lastPulledCustomers`, `lastPulledMeasurements`, `lastPulledOrders`, `lastPulledPayments`, `lastPulledReservations`, `lastSyncReadsCount`, `totalReadsCount`) VALUES ('dev_v10', 40000, 41000, 'IDLE', NULL, 50000, 51000, 0, 0, 0, 13, 6840)")
            }

            override fun onUpgrade(
              db: androidx.sqlite.db.SupportSQLiteDatabase,
              oldVersion: Int,
              newVersion: Int,
            ) = Unit
          },
        )
        .build(),
    )
    v10Helper.writableDatabase.close()
    v10Helper.close()

    val migratedDb = Room.databaseBuilder(context, DarziDatabase::class.java, dbFile.absolutePath)
      .addMigrations(
        DarziDatabase.MIGRATION_10_11,
        DarziDatabase.MIGRATION_11_12,
        DarziDatabase.MIGRATION_12_13,
        DarziDatabase.MIGRATION_13_14,
      )
      .allowMainThreadQueries()
      .build()

    try {
      val preservedCust = migratedDb.customerDao().getById("cust_v10")
      assertNotNull(preservedCust)
      assertEquals("Preserved V10", preservedCust?.name)

      val meta = migratedDb.deviceSyncDao().getSyncMetadata("dev_v10")!!
      assertEquals(50_000L, meta.lastPulledCustomers)
      assertEquals(51_000L, meta.lastPulledMeasurements)
      assertEquals(0L, meta.lastPulledOrders)
      assertEquals(13, meta.lastSyncReadsCount)
      assertEquals(6_840L, meta.totalReadsCount)

      // All 13 new nullable columns must default to NULL (Unknown), never 0
      assertNull(meta.lastSyncCustomersReads)
      assertNull(meta.lastSyncMeasurementsReads)
      assertNull(meta.lastSyncOrdersReads)
      assertNull(meta.lastSyncPaymentsReads)
      assertNull(meta.lastSyncReservationsReads)
      assertNull(meta.lastSyncOutsideReads)
      assertNull(meta.lastSyncStartedAt)
      assertNull(meta.lastSyncCompletedAt)
      assertNull(meta.lastSyncSucceeded)
      assertNull(meta.lastSyncMode)
      assertNull(meta.lastSyncListenersBefore)
      assertNull(meta.lastSyncListenersAfter)
      assertNull(meta.lastSyncDiagnosticsJson)

      // Recording diagnostics atomically increments totalReadsCount and preserves pull cursors
      migratedDb.deviceSyncDao().recordManualSyncDiagnostics(
        deviceId = "dev_v10",
        lastSyncReads = 22,
        readsDelta = 22L,
        customersReads = 5,
        measurementsReads = 14,
        ordersReads = 0,
        paymentsReads = 0,
        reservationsReads = 0,
        outsideReads = 3,
        startedAt = 100_000L,
        completedAt = 100_900L,
        succeeded = true,
        syncMode = "delta",
        listenersBefore = 5,
        listenersAfter = 5,
        diagnosticsJson = """{"syncMode":"delta","startedAtMillis":100000,"completedAtMillis":100900,"succeeded":true,"collectionAttributedReads":19,"outsideReads":3,"totalRecordedReads":22}""",
      )
      val updated = migratedDb.deviceSyncDao().getSyncMetadata("dev_v10")!!
      assertEquals(50_000L, updated.lastPulledCustomers)
      assertEquals(22, updated.lastSyncReadsCount)
      assertEquals(6_862L, updated.totalReadsCount)
      assertEquals(5, updated.lastSyncCustomersReads)
      assertEquals(14, updated.lastSyncMeasurementsReads)
      assertEquals(0, updated.lastSyncOrdersReads)
      assertEquals(3, updated.lastSyncOutsideReads)
      assertEquals("delta", updated.lastSyncMode)
      assertEquals(true, updated.lastSyncSucceeded)
      assertEquals(5, updated.lastSyncListenersBefore)
      assertEquals(5, updated.lastSyncListenersAfter)
      assertNotNull(updated.lastSyncDiagnosticsJson)
    } finally {
      migratedDb.close()
      dbFile.delete()
    }
  }

  @Test
  fun `migration from v11 to v12 preserves all existing tables and creates bootstrap and deferred tables with indexes`(): Unit = runBlocking {
    val dbFile = File(context.cacheDir, "test_migration_v11_v12.db")
    if (dbFile.exists()) dbFile.delete()

    val v11Helper = androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory().create(
      androidx.sqlite.db.SupportSQLiteOpenHelper.Configuration.builder(context)
        .name(dbFile.absolutePath)
        .callback(
          object : androidx.sqlite.db.SupportSQLiteOpenHelper.Callback(11) {
            override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
              db.execSQL("CREATE TABLE IF NOT EXISTS `shops` (`shopId` TEXT NOT NULL, `shopName` TEXT NOT NULL, `contactNumber` TEXT NOT NULL, `email` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `version` INTEGER NOT NULL, PRIMARY KEY(`shopId`))")
              db.execSQL("CREATE TABLE IF NOT EXISTS `customers` (`customerId` TEXT NOT NULL, `shopId` TEXT NOT NULL, `name` TEXT NOT NULL, `phone` TEXT NOT NULL, `normalizedPhone` TEXT NOT NULL, `notes` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `version` INTEGER NOT NULL, `lastModifiedByDevice` TEXT NOT NULL, `isDeleted` INTEGER NOT NULL, `deletedAt` INTEGER, PRIMARY KEY(`customerId`), FOREIGN KEY(`shopId`) REFERENCES `shops`(`shopId`) ON UPDATE NO ACTION ON DELETE RESTRICT)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_customers_shopId` ON `customers` (`shopId`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_customers_name` ON `customers` (`name`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_customers_normalizedPhone` ON `customers` (`normalizedPhone`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_customers_updatedAt` ON `customers` (`updatedAt`)")
              db.execSQL("CREATE TABLE IF NOT EXISTS `measurements` (`measurementId` TEXT NOT NULL, `customerId` TEXT NOT NULL, `label` TEXT NOT NULL, `isCurrent` INTEGER NOT NULL, `kameezLambai` REAL NOT NULL, `tera` REAL NOT NULL, `bazu` REAL NOT NULL, `chati` REAL NOT NULL, `kamar` REAL NOT NULL, `gheraDaman` REAL NOT NULL, `galaCollar` REAL NOT NULL, `cuff` REAL NOT NULL, `shalwarLambai` REAL NOT NULL, `paincha` REAL NOT NULL, `gheraAsan` REAL NOT NULL, `neckStyle` TEXT NOT NULL, `damanStyle` TEXT NOT NULL, `pocketStyle` TEXT NOT NULL, `sleeveStyle` TEXT NOT NULL, `silaiStyle` TEXT NOT NULL, `notes` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `version` INTEGER NOT NULL, `lastModifiedByDevice` TEXT NOT NULL, `isDeleted` INTEGER NOT NULL, PRIMARY KEY(`measurementId`), FOREIGN KEY(`customerId`) REFERENCES `customers`(`customerId`) ON UPDATE NO ACTION ON DELETE CASCADE)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_measurements_customerId` ON `measurements` (`customerId`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_measurements_customerId_isCurrent` ON `measurements` (`customerId`, `isCurrent`)")
              db.execSQL("CREATE TABLE IF NOT EXISTS `orders` (`orderId` TEXT NOT NULL, `shopId` TEXT NOT NULL, `customerId` TEXT NOT NULL, `orderNumber` INTEGER, `suitCount` INTEGER NOT NULL, `deliveryDate` INTEGER NOT NULL, `totalAmountPkr` INTEGER NOT NULL, `paidAmountPkr` INTEGER NOT NULL, `remainingAmountPkr` INTEGER NOT NULL, `orderStatus` TEXT NOT NULL, `paymentStatus` TEXT NOT NULL, `measurementSnapshotJson` TEXT NOT NULL, `styleSnapshotJson` TEXT NOT NULL, `notes` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `version` INTEGER NOT NULL, `lastModifiedByDevice` TEXT NOT NULL, `isDeleted` INTEGER NOT NULL, PRIMARY KEY(`orderId`), FOREIGN KEY(`shopId`) REFERENCES `shops`(`shopId`) ON UPDATE NO ACTION ON DELETE RESTRICT, FOREIGN KEY(`customerId`) REFERENCES `customers`(`customerId`) ON UPDATE NO ACTION ON DELETE RESTRICT)")
              db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_orders_orderNumber` ON `orders` (`orderNumber`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_orders_shopId` ON `orders` (`shopId`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_orders_customerId` ON `orders` (`customerId`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_orders_orderStatus` ON `orders` (`orderStatus`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_orders_deliveryDate` ON `orders` (`deliveryDate`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_orders_createdAt` ON `orders` (`createdAt`)")
              db.execSQL("CREATE TABLE IF NOT EXISTS `payments` (`paymentId` TEXT NOT NULL, `orderId` TEXT NOT NULL, `amountPkr` INTEGER NOT NULL, `paymentMethod` TEXT NOT NULL, `note` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `deviceId` TEXT NOT NULL, PRIMARY KEY(`paymentId`), FOREIGN KEY(`orderId`) REFERENCES `orders`(`orderId`) ON UPDATE NO ACTION ON DELETE RESTRICT)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_payments_orderId` ON `payments` (`orderId`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_payments_createdAt` ON `payments` (`createdAt`)")
              db.execSQL("CREATE TABLE IF NOT EXISTS `sync_outbox` (`eventId` TEXT NOT NULL, `entityType` TEXT NOT NULL, `entityId` TEXT NOT NULL, `operation` TEXT NOT NULL, `payloadJson` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `retryCount` INTEGER NOT NULL, `nextRetryAt` INTEGER NOT NULL, `syncStatus` TEXT NOT NULL, `lastError` TEXT, PRIMARY KEY(`eventId`))")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_sync_outbox_syncStatus` ON `sync_outbox` (`syncStatus`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_sync_outbox_createdAt` ON `sync_outbox` (`createdAt`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_sync_outbox_entityType_entityId` ON `sync_outbox` (`entityType`, `entityId`)")
              db.execSQL("CREATE TABLE IF NOT EXISTS `sync_metadata` (`deviceId` TEXT NOT NULL, `lastSuccessfulSyncAt` INTEGER, `lastSyncAttemptAt` INTEGER, `syncStatus` TEXT NOT NULL, `lastError` TEXT, PRIMARY KEY(`deviceId`))")
              db.execSQL("CREATE TABLE IF NOT EXISTS `device_config` (`deviceId` TEXT NOT NULL, `shopId` TEXT NOT NULL, `deviceName` TEXT NOT NULL, `deviceRole` TEXT NOT NULL, `registrationStatus` TEXT NOT NULL, `registeredAt` INTEGER, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`deviceId`))")
              db.execSQL("CREATE TABLE IF NOT EXISTS `order_number_reservations` (`reservationId` TEXT NOT NULL, `deviceId` TEXT NOT NULL, `startNumber` INTEGER NOT NULL, `endNumber` INTEGER NOT NULL, `nextAvailableNumber` INTEGER NOT NULL, `isExhausted` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`reservationId`))")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_order_number_reservations_deviceId_isExhausted` ON `order_number_reservations` (`deviceId`, `isExhausted`)")
              db.execSQL("CREATE TABLE IF NOT EXISTS `printer_config` (`printerId` TEXT NOT NULL, `printerAddress` TEXT NOT NULL, `printerName` TEXT NOT NULL, `paperWidthMm` INTEGER NOT NULL, `connectionSettingsJson` TEXT NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`printerId`))")
              DarziDatabase.MIGRATION_1_2.migrate(db)
              DarziDatabase.MIGRATION_2_3.migrate(db)
              DarziDatabase.MIGRATION_3_4.migrate(db)
              DarziDatabase.MIGRATION_4_5.migrate(db)
              DarziDatabase.MIGRATION_5_6.migrate(db)
              DarziDatabase.MIGRATION_6_7.migrate(db)
              DarziDatabase.MIGRATION_7_8.migrate(db)
              DarziDatabase.MIGRATION_8_9.migrate(db)
              DarziDatabase.MIGRATION_9_10.migrate(db)
              DarziDatabase.MIGRATION_10_11.migrate(db)

              db.execSQL("INSERT INTO `shops` (`shopId`, `shopName`, `contactNumber`, `email`, `createdAt`, `updatedAt`, `version`) VALUES ('default_shop', 'Legacy V11 Shop', '0300-1234567', '', 1000, 1000, 1)")
              db.execSQL("INSERT INTO `customers` (`customerId`, `shopId`, `name`, `phone`, `normalizedPhone`, `notes`, `createdAt`, `updatedAt`, `version`, `lastModifiedByDevice`, `isDeleted`, `deletedAt`, `customId`) VALUES ('cust_v11', 'default_shop', 'V11 Customer', '0300-9998877', '03009998877', '', 1000, 2000, 2, 'dev_v11', 0, NULL, 'C-11')")
              db.execSQL("INSERT INTO `measurements` (`measurementId`, `customerId`, `label`, `isCurrent`, `kameezLambai`, `tera`, `bazu`, `chati`, `kamar`, `gheraDaman`, `galaCollar`, `cuff`, `shalwarLambai`, `paincha`, `gheraAsan`, `shalwarGhair`, `neckStyle`, `damanStyle`, `pocketStyle`, `sleeveStyle`, `silaiStyle`, `shalwarType`, `shoulderType`, `rawInputsJson`, `notes`, `createdAt`, `updatedAt`, `version`, `lastModifiedByDevice`, `isDeleted`) VALUES ('meas_v11', 'cust_v11', 'Standard', 1, 40, 18, 24, 41, 37, 42, 16, 9, 39, 7.5, 15.5, 0, NULL, NULL, 'FRONT', NULL, 'DOUBLE', NULL, NULL, '{}', '', 1000, 2500, 1, 'dev_v11', 0)")
              db.execSQL("INSERT INTO `orders` (`orderId`, `shopId`, `customerId`, `orderNumber`, `suitCount`, `deliveryDate`, `totalAmountPkr`, `paidAmountPkr`, `remainingAmountPkr`, `orderStatus`, `paymentStatus`, `measurementSnapshotJson`, `styleSnapshotJson`, `notes`, `createdAt`, `updatedAt`, `version`, `lastModifiedByDevice`, `isDeleted`) VALUES ('ord_v11', 'default_shop', 'cust_v11', 1001, 1, 9000, 5000, 2000, 3000, 'PENDING', 'PARTIAL', '{}', '{}', '', 1000, 3000, 1, 'dev_v11', 0)")
              db.execSQL("INSERT INTO `payments` (`paymentId`, `orderId`, `amountPkr`, `paymentMethod`, `note`, `createdAt`, `deviceId`) VALUES ('pay_v11', 'ord_v11', 2000, 'CASH', 'Advance', 3000, 'dev_v11')")
              db.execSQL("INSERT INTO `sync_outbox` (`eventId`, `entityType`, `entityId`, `operation`, `payloadJson`, `createdAt`, `retryCount`, `nextRetryAt`, `syncStatus`, `lastError`) VALUES ('evt_v11', 'ORDER', 'ord_v11', 'UPDATE', '{}', 3500, 0, 0, 'PENDING', NULL)")
              db.execSQL("INSERT INTO `sync_conflicts` (`conflictId`, `entityType`, `entityId`, `localPayloadJson`, `remotePayloadJson`, `localVersion`, `remoteVersion`, `detectedAt`, `resolved`, `resolvedAt`) VALUES ('conf_v11', 'CUSTOMER', 'cust_v11', '{}', '{}', 2, 2, 3600, 0, NULL)")
              db.execSQL("INSERT INTO `sync_metadata` (`deviceId`, `lastSuccessfulSyncAt`, `lastSyncAttemptAt`, `syncStatus`, `lastError`, `lastPulledCustomers`, `lastPulledMeasurements`, `lastPulledOrders`, `lastPulledPayments`, `lastPulledReservations`, `lastSyncReadsCount`, `totalReadsCount`) VALUES ('dev_v11', 40000, 41000, 'IDLE', NULL, 50000, 51000, 52000, 53000, 54000, 5, 250)")
            }

            override fun onUpgrade(
              db: androidx.sqlite.db.SupportSQLiteDatabase,
              oldVersion: Int,
              newVersion: Int,
            ) = Unit
          },
        )
        .build(),
    )
    v11Helper.writableDatabase.close()
    v11Helper.close()

    val migratedDb = Room.databaseBuilder(context, DarziDatabase::class.java, dbFile.absolutePath)
      .addMigrations(
        DarziDatabase.MIGRATION_11_12,
        DarziDatabase.MIGRATION_12_13,
        DarziDatabase.MIGRATION_13_14,
      )
      .allowMainThreadQueries()
      .build()

    try {
      assertEquals("V11 Customer", migratedDb.customerDao().getById("cust_v11")?.name)
      assertEquals(1, migratedDb.measurementDao().getByIds(listOf("meas_v11")).size)
      assertEquals(1001, migratedDb.orderDao().getById("ord_v11")?.orderNumber)
      assertEquals(1, migratedDb.paymentDao().getExistingIds(listOf("pay_v11")).size)
      assertEquals(1, migratedDb.syncOutboxDao().getAllEvents().size)
      assertNotNull(migratedDb.deviceSyncDao().getConflictById("conf_v11"))
      val meta = migratedDb.deviceSyncDao().getSyncMetadata("dev_v11")!!
      assertEquals(50_000L, meta.lastPulledCustomers)
      assertEquals(250L, meta.totalReadsCount)

      // Verify new v12 DAOs read/write cleanly without schema mismatch
      migratedDb.syncBootstrapDao().upsert(
        com.example.data.local.entities.SyncBootstrapProgressEntity(
          deviceId = "dev_v11",
          shopId = "shop_v11",
          collection = "measurements",
          strategy = "ORDERED_UPDATED_AT",
          status = com.example.data.local.entities.BootstrapProgressStatus.IN_PROGRESS,
          lastDocumentId = "meas_400",
          pageNumber = 1,
          bootstrapStartedAt = 60_000L,
          updatedAt = 61_000L,
        ),
      )
      assertEquals(
        "meas_400",
        migratedDb.syncBootstrapDao().getProgress("dev_v11", "shop_v11", "measurements")?.lastDocumentId,
      )
      migratedDb.syncDeferredDao().upsertAll(
        listOf(
          com.example.data.local.entities.SyncDeferredDocumentEntity(
            deviceId = "dev_v11",
            shopId = "shop_v11",
            childCollection = "payments",
            childDocumentId = "pay_wait",
            blockerType = com.example.data.local.entities.DeferredBlockerType.PARENT_ENTITY,
            blockerCollection = "orders",
            blockerId = "ord_missing",
            reason = com.example.data.local.entities.DeferredBlockerReason.MISSING_PARENT,
            firstSeenAt = 60_000L,
            nextAttemptAt = 60_000L,
          ),
        ),
      )
      assertEquals(1, migratedDb.syncDeferredDao().getAllForDeviceShop("dev_v11", "shop_v11").size)
    } finally {
      migratedDb.close()
      dbFile.delete()
    }
  }

  @Test
  fun `migration from v12 to v13 adds expectedUntimestampedCount with default 0 and preserves v12 checkpoints`(): Unit = runBlocking {
    val dbFile = File(context.cacheDir, "test_migration_v12_v13.db")
    if (dbFile.exists()) dbFile.delete()

    val v12Helper = androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory().create(
      androidx.sqlite.db.SupportSQLiteOpenHelper.Configuration.builder(context)
        .name(dbFile.absolutePath)
        .callback(
          object : androidx.sqlite.db.SupportSQLiteOpenHelper.Callback(12) {
            override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
              db.execSQL("CREATE TABLE IF NOT EXISTS `shops` (`shopId` TEXT NOT NULL, `shopName` TEXT NOT NULL, `contactNumber` TEXT NOT NULL, `email` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `version` INTEGER NOT NULL, PRIMARY KEY(`shopId`))")
              db.execSQL("CREATE TABLE IF NOT EXISTS `customers` (`customerId` TEXT NOT NULL, `shopId` TEXT NOT NULL, `name` TEXT NOT NULL, `phone` TEXT NOT NULL, `normalizedPhone` TEXT NOT NULL, `notes` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `version` INTEGER NOT NULL, `lastModifiedByDevice` TEXT NOT NULL, `isDeleted` INTEGER NOT NULL, `deletedAt` INTEGER, PRIMARY KEY(`customerId`), FOREIGN KEY(`shopId`) REFERENCES `shops`(`shopId`) ON UPDATE NO ACTION ON DELETE RESTRICT)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_customers_shopId` ON `customers` (`shopId`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_customers_name` ON `customers` (`name`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_customers_normalizedPhone` ON `customers` (`normalizedPhone`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_customers_updatedAt` ON `customers` (`updatedAt`)")
              db.execSQL("CREATE TABLE IF NOT EXISTS `measurements` (`measurementId` TEXT NOT NULL, `customerId` TEXT NOT NULL, `label` TEXT NOT NULL, `isCurrent` INTEGER NOT NULL, `kameezLambai` REAL NOT NULL, `tera` REAL NOT NULL, `bazu` REAL NOT NULL, `chati` REAL NOT NULL, `kamar` REAL NOT NULL, `gheraDaman` REAL NOT NULL, `galaCollar` REAL NOT NULL, `cuff` REAL NOT NULL, `shalwarLambai` REAL NOT NULL, `paincha` REAL NOT NULL, `gheraAsan` REAL NOT NULL, `neckStyle` TEXT NOT NULL, `damanStyle` TEXT NOT NULL, `pocketStyle` TEXT NOT NULL, `sleeveStyle` TEXT NOT NULL, `silaiStyle` TEXT NOT NULL, `notes` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `version` INTEGER NOT NULL, `lastModifiedByDevice` TEXT NOT NULL, `isDeleted` INTEGER NOT NULL, PRIMARY KEY(`measurementId`), FOREIGN KEY(`customerId`) REFERENCES `customers`(`customerId`) ON UPDATE NO ACTION ON DELETE CASCADE)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_measurements_customerId` ON `measurements` (`customerId`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_measurements_customerId_isCurrent` ON `measurements` (`customerId`, `isCurrent`)")
              db.execSQL("CREATE TABLE IF NOT EXISTS `orders` (`orderId` TEXT NOT NULL, `shopId` TEXT NOT NULL, `customerId` TEXT NOT NULL, `orderNumber` INTEGER, `suitCount` INTEGER NOT NULL, `deliveryDate` INTEGER NOT NULL, `totalAmountPkr` INTEGER NOT NULL, `paidAmountPkr` INTEGER NOT NULL, `remainingAmountPkr` INTEGER NOT NULL, `orderStatus` TEXT NOT NULL, `paymentStatus` TEXT NOT NULL, `measurementSnapshotJson` TEXT NOT NULL, `styleSnapshotJson` TEXT NOT NULL, `notes` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `version` INTEGER NOT NULL, `lastModifiedByDevice` TEXT NOT NULL, `isDeleted` INTEGER NOT NULL, PRIMARY KEY(`orderId`), FOREIGN KEY(`shopId`) REFERENCES `shops`(`shopId`) ON UPDATE NO ACTION ON DELETE RESTRICT, FOREIGN KEY(`customerId`) REFERENCES `customers`(`customerId`) ON UPDATE NO ACTION ON DELETE RESTRICT)")
              db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_orders_orderNumber` ON `orders` (`orderNumber`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_orders_shopId` ON `orders` (`shopId`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_orders_customerId` ON `orders` (`customerId`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_orders_orderStatus` ON `orders` (`orderStatus`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_orders_deliveryDate` ON `orders` (`deliveryDate`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_orders_createdAt` ON `orders` (`createdAt`)")
              db.execSQL("CREATE TABLE IF NOT EXISTS `payments` (`paymentId` TEXT NOT NULL, `orderId` TEXT NOT NULL, `amountPkr` INTEGER NOT NULL, `paymentMethod` TEXT NOT NULL, `note` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `deviceId` TEXT NOT NULL, PRIMARY KEY(`paymentId`), FOREIGN KEY(`orderId`) REFERENCES `orders`(`orderId`) ON UPDATE NO ACTION ON DELETE RESTRICT)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_payments_orderId` ON `payments` (`orderId`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_payments_createdAt` ON `payments` (`createdAt`)")
              db.execSQL("CREATE TABLE IF NOT EXISTS `sync_outbox` (`eventId` TEXT NOT NULL, `entityType` TEXT NOT NULL, `entityId` TEXT NOT NULL, `operation` TEXT NOT NULL, `payloadJson` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `retryCount` INTEGER NOT NULL, `nextRetryAt` INTEGER NOT NULL, `syncStatus` TEXT NOT NULL, `lastError` TEXT, PRIMARY KEY(`eventId`))")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_sync_outbox_syncStatus` ON `sync_outbox` (`syncStatus`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_sync_outbox_createdAt` ON `sync_outbox` (`createdAt`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_sync_outbox_entityType_entityId` ON `sync_outbox` (`entityType`, `entityId`)")
              db.execSQL("CREATE TABLE IF NOT EXISTS `sync_metadata` (`deviceId` TEXT NOT NULL, `lastSuccessfulSyncAt` INTEGER, `lastSyncAttemptAt` INTEGER, `syncStatus` TEXT NOT NULL, `lastError` TEXT, PRIMARY KEY(`deviceId`))")
              db.execSQL("CREATE TABLE IF NOT EXISTS `device_config` (`deviceId` TEXT NOT NULL, `shopId` TEXT NOT NULL, `deviceName` TEXT NOT NULL, `deviceRole` TEXT NOT NULL, `registrationStatus` TEXT NOT NULL, `registeredAt` INTEGER, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`deviceId`))")
              db.execSQL("CREATE TABLE IF NOT EXISTS `order_number_reservations` (`reservationId` TEXT NOT NULL, `deviceId` TEXT NOT NULL, `startNumber` INTEGER NOT NULL, `endNumber` INTEGER NOT NULL, `nextAvailableNumber` INTEGER NOT NULL, `isExhausted` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`reservationId`))")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_order_number_reservations_deviceId_isExhausted` ON `order_number_reservations` (`deviceId`, `isExhausted`)")
              db.execSQL("CREATE TABLE IF NOT EXISTS `printer_config` (`printerId` TEXT NOT NULL, `printerAddress` TEXT NOT NULL, `printerName` TEXT NOT NULL, `paperWidthMm` INTEGER NOT NULL, `connectionSettingsJson` TEXT NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`printerId`))")
              DarziDatabase.MIGRATION_1_2.migrate(db)
              DarziDatabase.MIGRATION_2_3.migrate(db)
              DarziDatabase.MIGRATION_3_4.migrate(db)
              DarziDatabase.MIGRATION_4_5.migrate(db)
              DarziDatabase.MIGRATION_5_6.migrate(db)
              DarziDatabase.MIGRATION_6_7.migrate(db)
              DarziDatabase.MIGRATION_7_8.migrate(db)
              DarziDatabase.MIGRATION_8_9.migrate(db)
              DarziDatabase.MIGRATION_9_10.migrate(db)
              DarziDatabase.MIGRATION_10_11.migrate(db)
              DarziDatabase.MIGRATION_11_12.migrate(db)
              db.execSQL(
                "INSERT INTO `sync_bootstrap_progress` (`deviceId`, `shopId`, `collection`, `strategy`, `status`, `lastDocumentId`, `pageNumber`, `bootstrapStartedAt`, `catchupWatermark`, `resumeUpdatedAtMillis`, `minDeferredTimestamp`, `hasUntimestampedDeferral`, `accumulatedMaxServerTimestamp`, `maxTimestampBeforeDeferred`, `sawAnyServerConfirmedDocuments`, `checkpointVersion`, `updatedAt`) VALUES ('dev_v12', 'shop_v12', 'measurements', 'PAGINATED_DOCUMENT_ID', 'CATCH_UP', 'm_400', 2, 10000, 9000, 9500, NULL, 0, 12000, 12000, 1, 3, 15000)",
              )
            }

            override fun onUpgrade(
              db: androidx.sqlite.db.SupportSQLiteDatabase,
              oldVersion: Int,
              newVersion: Int,
            ) = Unit
          },
        )
        .build(),
    )
    v12Helper.writableDatabase.close()
    v12Helper.close()

    val migratedDb = Room.databaseBuilder(context, DarziDatabase::class.java, dbFile.absolutePath)
      .addMigrations(
        DarziDatabase.MIGRATION_12_13,
        DarziDatabase.MIGRATION_13_14,
      )
      .allowMainThreadQueries()
      .build()

    try {
      val preserved = migratedDb.syncBootstrapDao().getProgress("dev_v12", "shop_v12", "measurements")!!
      assertEquals(0L, preserved.expectedUntimestampedCount)
      assertEquals("CATCH_UP", preserved.status)
      assertEquals(9000L, preserved.catchupWatermark)
      assertEquals("m_400", preserved.lastDocumentId)

      migratedDb.syncBootstrapDao().upsert(preserved.copy(expectedUntimestampedCount = 7L, checkpointVersion = 4L))
      assertEquals(7L, migratedDb.syncBootstrapDao().getProgress("dev_v12", "shop_v12", "measurements")?.expectedUntimestampedCount)
    } finally {
      migratedDb.close()
      dbFile.delete()
    }
  }

  @Test
  fun `migration from v13 to v14 adds resumeTimestampSeconds and resumeTimestampNanos and preserves v13 checkpoints`(): Unit = runBlocking {
    val dbFile = File(context.cacheDir, "test_migration_v13_v14.db")
    if (dbFile.exists()) dbFile.delete()

    val v13Helper = androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory().create(
      androidx.sqlite.db.SupportSQLiteOpenHelper.Configuration.builder(context)
        .name(dbFile.absolutePath)
        .callback(
          object : androidx.sqlite.db.SupportSQLiteOpenHelper.Callback(13) {
            override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
              db.execSQL("CREATE TABLE IF NOT EXISTS `shops` (`shopId` TEXT NOT NULL, `shopName` TEXT NOT NULL, `contactNumber` TEXT NOT NULL, `email` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `version` INTEGER NOT NULL, PRIMARY KEY(`shopId`))")
              db.execSQL("CREATE TABLE IF NOT EXISTS `customers` (`customerId` TEXT NOT NULL, `shopId` TEXT NOT NULL, `name` TEXT NOT NULL, `phone` TEXT NOT NULL, `normalizedPhone` TEXT NOT NULL, `notes` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `version` INTEGER NOT NULL, `lastModifiedByDevice` TEXT NOT NULL, `isDeleted` INTEGER NOT NULL, `deletedAt` INTEGER, PRIMARY KEY(`customerId`), FOREIGN KEY(`shopId`) REFERENCES `shops`(`shopId`) ON UPDATE NO ACTION ON DELETE RESTRICT)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_customers_shopId` ON `customers` (`shopId`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_customers_name` ON `customers` (`name`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_customers_normalizedPhone` ON `customers` (`normalizedPhone`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_customers_updatedAt` ON `customers` (`updatedAt`)")
              db.execSQL("CREATE TABLE IF NOT EXISTS `measurements` (`measurementId` TEXT NOT NULL, `customerId` TEXT NOT NULL, `label` TEXT NOT NULL, `isCurrent` INTEGER NOT NULL, `kameezLambai` REAL NOT NULL, `tera` REAL NOT NULL, `bazu` REAL NOT NULL, `chati` REAL NOT NULL, `kamar` REAL NOT NULL, `gheraDaman` REAL NOT NULL, `galaCollar` REAL NOT NULL, `cuff` REAL NOT NULL, `shalwarLambai` REAL NOT NULL, `paincha` REAL NOT NULL, `gheraAsan` REAL NOT NULL, `neckStyle` TEXT NOT NULL, `damanStyle` TEXT NOT NULL, `pocketStyle` TEXT NOT NULL, `sleeveStyle` TEXT NOT NULL, `silaiStyle` TEXT NOT NULL, `notes` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `version` INTEGER NOT NULL, `lastModifiedByDevice` TEXT NOT NULL, `isDeleted` INTEGER NOT NULL, PRIMARY KEY(`measurementId`), FOREIGN KEY(`customerId`) REFERENCES `customers`(`customerId`) ON UPDATE NO ACTION ON DELETE CASCADE)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_measurements_customerId` ON `measurements` (`customerId`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_measurements_customerId_isCurrent` ON `measurements` (`customerId`, `isCurrent`)")
              db.execSQL("CREATE TABLE IF NOT EXISTS `orders` (`orderId` TEXT NOT NULL, `shopId` TEXT NOT NULL, `customerId` TEXT NOT NULL, `orderNumber` INTEGER, `suitCount` INTEGER NOT NULL, `deliveryDate` INTEGER NOT NULL, `totalAmountPkr` INTEGER NOT NULL, `paidAmountPkr` INTEGER NOT NULL, `remainingAmountPkr` INTEGER NOT NULL, `orderStatus` TEXT NOT NULL, `paymentStatus` TEXT NOT NULL, `measurementSnapshotJson` TEXT NOT NULL, `styleSnapshotJson` TEXT NOT NULL, `notes` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `version` INTEGER NOT NULL, `lastModifiedByDevice` TEXT NOT NULL, `isDeleted` INTEGER NOT NULL, PRIMARY KEY(`orderId`), FOREIGN KEY(`shopId`) REFERENCES `shops`(`shopId`) ON UPDATE NO ACTION ON DELETE RESTRICT, FOREIGN KEY(`customerId`) REFERENCES `customers`(`customerId`) ON UPDATE NO ACTION ON DELETE RESTRICT)")
              db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_orders_orderNumber` ON `orders` (`orderNumber`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_orders_shopId` ON `orders` (`shopId`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_orders_customerId` ON `orders` (`customerId`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_orders_orderStatus` ON `orders` (`orderStatus`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_orders_deliveryDate` ON `orders` (`deliveryDate`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_orders_createdAt` ON `orders` (`createdAt`)")
              db.execSQL("CREATE TABLE IF NOT EXISTS `payments` (`paymentId` TEXT NOT NULL, `orderId` TEXT NOT NULL, `amountPkr` INTEGER NOT NULL, `paymentMethod` TEXT NOT NULL, `note` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `deviceId` TEXT NOT NULL, PRIMARY KEY(`paymentId`), FOREIGN KEY(`orderId`) REFERENCES `orders`(`orderId`) ON UPDATE NO ACTION ON DELETE RESTRICT)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_payments_orderId` ON `payments` (`orderId`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_payments_createdAt` ON `payments` (`createdAt`)")
              db.execSQL("CREATE TABLE IF NOT EXISTS `sync_outbox` (`eventId` TEXT NOT NULL, `entityType` TEXT NOT NULL, `entityId` TEXT NOT NULL, `operation` TEXT NOT NULL, `payloadJson` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `retryCount` INTEGER NOT NULL, `nextRetryAt` INTEGER NOT NULL, `syncStatus` TEXT NOT NULL, `lastError` TEXT, PRIMARY KEY(`eventId`))")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_sync_outbox_syncStatus` ON `sync_outbox` (`syncStatus`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_sync_outbox_createdAt` ON `sync_outbox` (`createdAt`)")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_sync_outbox_entityType_entityId` ON `sync_outbox` (`entityType`, `entityId`)")
              db.execSQL("CREATE TABLE IF NOT EXISTS `sync_metadata` (`deviceId` TEXT NOT NULL, `lastSuccessfulSyncAt` INTEGER, `lastSyncAttemptAt` INTEGER, `syncStatus` TEXT NOT NULL, `lastError` TEXT, PRIMARY KEY(`deviceId`))")
              db.execSQL("CREATE TABLE IF NOT EXISTS `device_config` (`deviceId` TEXT NOT NULL, `shopId` TEXT NOT NULL, `deviceName` TEXT NOT NULL, `deviceRole` TEXT NOT NULL, `registrationStatus` TEXT NOT NULL, `registeredAt` INTEGER, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`deviceId`))")
              db.execSQL("CREATE TABLE IF NOT EXISTS `order_number_reservations` (`reservationId` TEXT NOT NULL, `deviceId` TEXT NOT NULL, `startNumber` INTEGER NOT NULL, `endNumber` INTEGER NOT NULL, `nextAvailableNumber` INTEGER NOT NULL, `isExhausted` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`reservationId`))")
              db.execSQL("CREATE INDEX IF NOT EXISTS `index_order_number_reservations_deviceId_isExhausted` ON `order_number_reservations` (`deviceId`, `isExhausted`)")
              db.execSQL("CREATE TABLE IF NOT EXISTS `printer_config` (`printerId` TEXT NOT NULL, `printerAddress` TEXT NOT NULL, `printerName` TEXT NOT NULL, `paperWidthMm` INTEGER NOT NULL, `connectionSettingsJson` TEXT NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`printerId`))")
              DarziDatabase.MIGRATION_1_2.migrate(db)
              DarziDatabase.MIGRATION_2_3.migrate(db)
              DarziDatabase.MIGRATION_3_4.migrate(db)
              DarziDatabase.MIGRATION_4_5.migrate(db)
              DarziDatabase.MIGRATION_5_6.migrate(db)
              DarziDatabase.MIGRATION_6_7.migrate(db)
              DarziDatabase.MIGRATION_7_8.migrate(db)
              DarziDatabase.MIGRATION_8_9.migrate(db)
              DarziDatabase.MIGRATION_9_10.migrate(db)
              DarziDatabase.MIGRATION_10_11.migrate(db)
              DarziDatabase.MIGRATION_11_12.migrate(db)
              DarziDatabase.MIGRATION_12_13.migrate(db)
              db.execSQL(
                "INSERT INTO `shops` (`shopId`, `shopName`, `contactNumber`, `email`, `createdAt`, `updatedAt`, `version`) VALUES ('shop_v13', 'V13 Shop', '0300', 'v13@darzi.pk', 1000, 1000, 1)",
              )
              db.execSQL(
                "INSERT INTO `customers` (`customerId`, `shopId`, `name`, `phone`, `normalizedPhone`, `notes`, `customId`, `createdAt`, `updatedAt`, `version`, `lastModifiedByDevice`, `isDeleted`, `deletedAt`) VALUES ('cust_v13', 'shop_v13', 'V13 Customer', '0300', '0300', '', '', 1000, 2000, 1, 'dev_v13', 0, NULL)",
              )
              db.execSQL(
                "INSERT INTO `sync_bootstrap_progress` (`deviceId`, `shopId`, `collection`, `strategy`, `status`, `lastDocumentId`, `pageNumber`, `bootstrapStartedAt`, `catchupWatermark`, `resumeUpdatedAtMillis`, `minDeferredTimestamp`, `hasUntimestampedDeferral`, `accumulatedMaxServerTimestamp`, `maxTimestampBeforeDeferred`, `sawAnyServerConfirmedDocuments`, `expectedUntimestampedCount`, `checkpointVersion`, `updatedAt`) VALUES ('dev_v13', 'shop_v13', 'customers', 'PAGINATED_DOCUMENT_ID', 'CATCH_UP', 'cust_200', 2, 10000, 9000, 50000, NULL, 0, 50000, 50000, 1, 3, 5, 51000)",
              )
            }

            override fun onUpgrade(
              db: androidx.sqlite.db.SupportSQLiteDatabase,
              oldVersion: Int,
              newVersion: Int,
            ) = Unit
          },
        )
        .build(),
    )
    v13Helper.writableDatabase.close()
    v13Helper.close()

    val migratedDb = Room.databaseBuilder(context, DarziDatabase::class.java, dbFile.absolutePath)
      .addMigrations(DarziDatabase.MIGRATION_13_14)
      .allowMainThreadQueries()
      .build()

    try {
      assertEquals("V13 Customer", migratedDb.customerDao().getById("cust_v13")?.name)
      val preserved = migratedDb.syncBootstrapDao().getProgress("dev_v13", "shop_v13", "customers")!!
      assertEquals("CATCH_UP", preserved.status)
      assertEquals("cust_200", preserved.lastDocumentId)
      assertEquals(50_000L, preserved.resumeUpdatedAtMillis)
      assertEquals(3L, preserved.expectedUntimestampedCount)
      assertEquals(null, preserved.resumeTimestampSeconds)
      assertEquals(null, preserved.resumeTimestampNanos)

      migratedDb.syncBootstrapDao().upsert(
        preserved.copy(
          resumeTimestampSeconds = 50L,
          resumeTimestampNanos = 123_456_000,
          checkpointVersion = 6L,
        ),
      )
      val updated = migratedDb.syncBootstrapDao().getProgress("dev_v13", "shop_v13", "customers")!!
      assertEquals(50L, updated.resumeTimestampSeconds)
      assertEquals(123_456_000, updated.resumeTimestampNanos)
    } finally {
      migratedDb.close()
      dbFile.delete()
    }
  }
}

private inline fun <T, R> Result<T>.flatMap(transform: (T) -> Result<R>): Result<R> =
  fold(onSuccess = transform, onFailure = { Result.failure(it) })
