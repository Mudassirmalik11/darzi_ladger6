package com.example.data.sync

import android.util.Log
import androidx.room.withTransaction
import com.example.core.model.DeviceRegistrationStatus
import com.example.core.model.ShopUserRole
import com.example.core.model.SyncEntityType
import com.example.core.model.SyncOperation
import com.example.core.model.SyncState
import com.example.core.model.SyncStatus
import com.example.data.local.database.DarziDatabase
import com.example.data.local.entities.CustomerEntity
import com.example.data.local.entities.MeasurementEntity
import com.example.data.local.entities.OrderEntity
import com.example.data.local.entities.OrderNumberReservationEntity
import com.example.data.local.entities.OrderSyncLogEntity
import com.example.data.local.entities.OrderSyncLogOperation
import com.example.data.local.entities.OrderSyncLogStatus
import com.example.data.local.entities.PaymentEntity
import com.example.data.local.entities.ShopEntity
import com.example.data.local.entities.SyncBootstrapProgressEntity
import com.example.data.local.entities.BootstrapProgressStatus
import com.example.data.local.entities.SyncMetadataEntity
import com.example.data.local.entities.SyncOutboxEntity
import com.example.data.local.repository.DeviceSyncRepository
import com.example.data.local.repository.OrderRepository
import com.example.data.local.repository.ShopRepository
import com.example.data.remote.AuthSessionProvider
import com.example.data.remote.CustomerDoc
import com.example.data.remote.MeasurementDoc
import com.google.firebase.firestore.AggregateSource
import com.google.firebase.firestore.DocumentChange
import com.example.data.remote.OperationType
import com.example.data.remote.OrderDoc
import com.example.data.remote.OrderReservationDoc
import com.example.data.remote.PaymentDoc
import com.example.data.remote.handleFirestoreError
import com.example.data.sync.DeltaSyncPlanner.cursorFor
import com.example.data.sync.SyncMappers.toLocalEntity
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldPath
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.snapshots
import com.google.firebase.Timestamp
import java.util.Collections
import java.util.Date
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

data class SyncSummary(
  val pushedCount: Int = 0,
  val pulledCount: Int = 0,
  val assignedOrderNumbers: Int = 0,
  val conflictsDetected: Int = 0,
)

class SyncEngine(
  private val database: DarziDatabase,
  private val db: FirebaseFirestore,
  private val authSessionProvider: AuthSessionProvider,
  private val connectivityMonitor: ConnectivityMonitor,
  private val deviceSyncRepository: DeviceSyncRepository,
  private val shopRepository: ShopRepository,
  private val orderRepository: OrderRepository,
  private val telemetryLogger: SyncTelemetryLogger = SyncTelemetryLogger.NO_OP,
  private val backgroundPauseDelayMs: Long = BACKGROUND_LISTENER_PAUSE_DELAY_MS,
) {
  private val customerDao = database.customerDao()
  private val measurementDao = database.measurementDao()
  private val orderDao = database.orderDao()
  private val deviceSyncDao = database.deviceSyncDao()
  private val outboxDao = database.syncOutboxDao()
  private val orderSyncLogDao = database.orderSyncLogDao()
  private val syncBootstrapDao = database.syncBootstrapDao()
  private val syncDeferredDao = database.syncDeferredDao()
  private val remoteApplier = SyncRemoteApplier(database)
  internal var deferredDocumentFetcher: DeferredDocumentFetcher = FirestoreDeferredDocumentFetcher(db)
  internal var bootstrapRemoteGateway: BootstrapRemoteGateway = FirestoreBootstrapRemoteGateway(db)
  internal var bootstrapPageSize: Long = BOOTSTRAP_PAGE_SIZE
  internal var beforeFirstBootstrapPageTestHook: ((SyncCollection) -> Unit)? = null
  internal var beforeCatchupPhaseTestHook: ((SyncCollection) -> Unit)? = null
  internal var beforeCursorPersistTestHook: (() -> Unit)?
    get() = remoteApplier.beforeCursorPersistTestHook
    set(value) {
      remoteApplier.beforeCursorPersistTestHook = value
    }

  private val deferredRetryCoordinator = SyncDeferredRetryCoordinator(
    database = database,
    db = db,
    remoteApplier = remoteApplier,
    fetchMissingCustomers = ::fetchMissingCustomers,
    fetchMissingOrders = ::fetchMissingOrders,
    isOnline = { connectivityMonitor.isOnline.value },
    recordOutsideReads = ::recordOutsideReads,
    logTelemetry = { readsCount, collection ->
      logSyncBatchTelemetry(
        syncMode = SyncMode.DELTA,
        readsCount = readsCount,
        collection = collection,
      )
    },
    documentFetcher = object : DeferredDocumentFetcher {
      override suspend fun fetchByDocumentIds(
        remoteShopId: String,
        localShopId: String,
        collection: SyncCollection,
        documentIds: List<String>,
      ): TargetedFetchBatchResult = deferredDocumentFetcher.fetchByDocumentIds(
        remoteShopId = remoteShopId,
        localShopId = localShopId,
        collection = collection,
        documentIds = documentIds,
      )
    },
  )

  private val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
  }

  private val lifecycleLock = Any()
  private val listenerLock = Any()
  private val inFlightSyncLock = Any()
  private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val pushMutex = Mutex()
  private val pullMutex = Mutex()
  private val manualSyncMutex = Mutex()
  private val pushResyncRequested = AtomicBoolean(false)
  private val isPushActive = AtomicBoolean(false)
  private val isPullActive = AtomicBoolean(false)
  private val activeListenerCollections = HashSet<SyncCollection>()
  private val confirmedMissingCustomerIdsCache = Collections.synchronizedSet(HashSet<String>())
  private val confirmedMissingOrderIdsCache = Collections.synchronizedSet(HashSet<String>())
  private var inFlightSyncDeferred: CompletableDeferred<Result<SyncSummary>>? = null
  private var lastStatsShopId: String? = null
  private var pendingListenerReportUpdate: Pair<String, ManualSyncDiagnosticsReport>? = null
  private var activeOutboxJob: Job? = null
  private var activeListenerJob: Job? = null
  private var listenerScopeDeviceId: String? = null
  private var backgroundPauseJob: Job? = null
  private var listenersPausedForBackground = false
  private var activeShopId: String? = null

  // Optional test-only hook to observe listener attachment/restarts without hitting live Firestore watch streams
  internal var listenerAttachTestHook: ((shopId: String, deviceId: String, ioScope: CoroutineScope) -> Unit)? = null

  private val _syncState = MutableStateFlow(SyncState.IDLE)
  val syncState: StateFlow<SyncState> = _syncState.asStateFlow()

  private val _lastError = MutableStateFlow<String?>(null)
  val lastError: StateFlow<String?> = _lastError.asStateFlow()

  private val _readStats = MutableStateFlow(SyncReadStats())
  val readStats: StateFlow<SyncReadStats> = _readStats.asStateFlow()

  @Deprecated("Use startRealtimeSync(shopId); SyncEngine owns an application-lifetime scope.")
  fun startRealtimeSync(shopId: String, @Suppress("UNUSED_PARAMETER") scope: CoroutineScope) {
    startRealtimeSync(shopId)
  }

  fun startRealtimeSync(shopId: String) {
    if (shopId.isBlank()) return
    synchronized(lifecycleLock) {
      startRealtimeSyncLocked(shopId)
    }
  }

  private fun startRealtimeSyncLocked(shopId: String) {
    backgroundPauseJob?.cancel()
    backgroundPauseJob = null
    listenersPausedForBackground = false
    if (activeShopId == shopId && activeOutboxJob?.isActive == true && activeListenerJob?.isActive == true) {
      return
    }
    val preserveStats = (lastStatsShopId == null || lastStatsShopId == shopId)
    stopRealtimeSyncLocked(preserveReadStats = preserveStats)
    lastStatsShopId = shopId
    activeShopId = shopId

    val outboxJob = SupervisorJob(engineScope.coroutineContext[Job])
    val outboxScope = CoroutineScope(engineScope.coroutineContext + outboxJob)
    activeOutboxJob = outboxJob

    var wasOnline = connectivityMonitor.refresh()

    // Separate connectivity/outbox loop from listener lifecycle so pausing idle listeners
    // in background never cancels active pushes or blocks indefinitely on offline outbox rows.
    combine(
      connectivityMonitor.isOnline,
      deviceSyncRepository.observeDeviceConfig(),
    ) { online, device ->
      online to (if (device?.registrationStatus == DeviceRegistrationStatus.AUTHORIZED) device else null)
    }
      .distinctUntilChanged { old, new -> old.first == new.first && old.second?.deviceId == new.second?.deviceId }
      .onEach { (online, authorizedDevice) ->
        val authorizedDeviceId = authorizedDevice?.deviceId
        if (!online) {
          wasOnline = false
          _syncState.value = SyncState.OFFLINE
          if (authorizedDeviceId != null) {
            outboxScope.launch {
              deviceSyncRepository.ensureSyncMetadataForDevice(authorizedDeviceId, shopId)
              synchronized(lifecycleLock) {
                if (activeShopId == shopId && !listenersPausedForBackground && activeListenerJob?.isActive != true) {
                  startListenersLocked(shopId, authorizedDeviceId)
                } else {
                  listenerScopeDeviceId = authorizedDeviceId
                }
              }
            }
          }
        } else if (authorizedDeviceId != null) {
          val reconnected = !wasOnline
          wasOnline = true
          val shouldForceRetry = reconnected && isOfflineSyncError(_lastError.value)
          outboxScope.launch {
            deviceSyncRepository.ensureSyncMetadataForDevice(authorizedDeviceId, shopId)
            pushPendingOutboxNow(forceRetry = shouldForceRetry)
            val localShopId = shopRepository.ensureDefaultShop().shopId
            deferredRetryCoordinator.retryEligible(
              remoteShopId = shopId,
              localShopId = localShopId,
              deviceId = authorizedDeviceId,
              trigger = if (reconnected) {
                DeferredRetryTrigger.CONNECTIVITY_RESTORED
              } else {
                DeferredRetryTrigger.STARTUP_OR_RESUME
              },
            )
            synchronized(lifecycleLock) {
              if (activeShopId == shopId && !listenersPausedForBackground && activeListenerJob?.isActive != true) {
                startListenersLocked(shopId, authorizedDeviceId)
              } else {
                listenerScopeDeviceId = authorizedDeviceId
              }
            }
          }
        }
      }
      .launchIn(outboxScope)

    // Fast push-only auto-flush whenever local PENDING outbox items arrive (no blocking pull)
    combine(
      outboxDao.observePendingCount(),
      outboxDao.observeLatestPendingCreatedAt(),
    ) { pending, latestPendingAt ->
      (pending > 0) to latestPendingAt
    }
      .distinctUntilChanged()
      .onEach { (hasPending, latestPendingAt) ->
        if (hasPending && latestPendingAt != null && connectivityMonitor.isOnline.value) {
          val device = deviceSyncDao.getDeviceConfig()
          if (device?.registrationStatus == DeviceRegistrationStatus.AUTHORIZED) {
            triggerPushOrQueue(outboxScope)
          }
        }
      }
      .launchIn(outboxScope)

    // Automatic retry wakeup timer when FAILED outbox events reach nextRetryAt
    outboxScope.launch {
      combine(
        outboxDao.observeNextFailedRetryAt(),
        connectivityMonitor.isOnline,
      ) { nextRetryAt, online ->
        if (online) nextRetryAt else null
      }
        .distinctUntilChanged()
        .collectLatest { nextRetryAt ->
          if (nextRetryAt == null) return@collectLatest
          val delayMs = (nextRetryAt - System.currentTimeMillis()).coerceAtLeast(100L)
          delay(delayMs)
          val device = deviceSyncDao.getDeviceConfig()
          if (connectivityMonitor.isOnline.value &&
            device?.registrationStatus == DeviceRegistrationStatus.AUTHORIZED
          ) {
            pushPendingOutboxNow(forceRetry = false)
          }
        }
    }

    // Automatic retry wakeup timer when durable deferred documents reach nextAttemptAt
    @OptIn(ExperimentalCoroutinesApi::class)
    outboxScope.launch {
      combine(
        connectivityMonitor.isOnline,
        deviceSyncRepository.observeDeviceConfig(),
      ) { online, device ->
        if (online && device?.registrationStatus == DeviceRegistrationStatus.AUTHORIZED) {
          device.deviceId
        } else {
          null
        }
      }
        .distinctUntilChanged()
        .flatMapLatest { authorizedDeviceId ->
          if (authorizedDeviceId == null) {
            flowOf(null)
          } else {
            deferredRetryCoordinator.observeNextRetryAt(authorizedDeviceId, shopId)
              .distinctUntilChanged()
              .flatMapLatest { nextRetryAt -> flowOf(authorizedDeviceId to nextRetryAt) }
          }
        }
        .collectLatest { pair ->
          val (authorizedDeviceId, nextRetryAt) = pair ?: return@collectLatest
          if (nextRetryAt == null) return@collectLatest
          val delayMs = (nextRetryAt - System.currentTimeMillis()).coerceAtLeast(250L)
          delay(delayMs)
          val device = deviceSyncDao.getDeviceConfig()
          if (connectivityMonitor.isOnline.value &&
            device?.registrationStatus == DeviceRegistrationStatus.AUTHORIZED &&
            device.deviceId == authorizedDeviceId
          ) {
            val localShopId = shopRepository.ensureDefaultShop().shopId
            deferredRetryCoordinator.retryEligible(
              remoteShopId = shopId,
              localShopId = localShopId,
              deviceId = authorizedDeviceId,
              trigger = DeferredRetryTrigger.TIMER_DUE,
            )
          }
        }
    }
  }

  private fun startListenersLocked(shopId: String, deviceId: String) {
    activeListenerJob?.cancel()
    listenerScopeDeviceId = deviceId
    val listenerJob = SupervisorJob(engineScope.coroutineContext[Job])
    val listenerScope = CoroutineScope(engineScope.coroutineContext + listenerJob)
    activeListenerJob = listenerJob
    val hook = listenerAttachTestHook
    if (hook != null) {
      hook.invoke(shopId, deviceId, listenerScope)
    } else {
      attachSnapshotListeners(shopId, deviceId, listenerScope)
    }
  }

  private fun attachSnapshotListeners(
    shopId: String,
    deviceId: String,
    ioScope: CoroutineScope,
  ) {
    val customersReady = CompletableDeferred<Unit>()
    val ordersReady = CompletableDeferred<Unit>()

    // Real-time delta snapshot listeners on Dispatchers.IO (paginated, resumable one-time bootstrap if cursor is null)
    observeRemoteCollection(
      shopId = shopId,
      deviceId = deviceId,
      collection = SyncCollection.CUSTOMERS,
      ioScope = ioScope,
      signalReady = customersReady,
    )

    observeRemoteCollection(
      shopId = shopId,
      deviceId = deviceId,
      collection = SyncCollection.MEASUREMENTS,
      ioScope = ioScope,
      waitForParentReady = customersReady,
    )

    observeRemoteCollection(
      shopId = shopId,
      deviceId = deviceId,
      collection = SyncCollection.ORDERS,
      ioScope = ioScope,
      waitForParentReady = customersReady,
      signalReady = ordersReady,
    ) {
      markRealtimeSnapshotSynced()
    }

    observeRemoteCollection(
      shopId = shopId,
      deviceId = deviceId,
      collection = SyncCollection.PAYMENTS,
      ioScope = ioScope,
      waitForParentReady = ordersReady,
    )

    observeRemoteCollection(
      shopId = shopId,
      deviceId = deviceId,
      collection = SyncCollection.RESERVATIONS,
      ioScope = ioScope,
    )
  }

  private suspend fun markRealtimeSnapshotSynced() {
    val currentUid = authSessionProvider.currentUser?.uid?.takeIf { it.isNotBlank() } ?: return
    val device = deviceSyncRepository.getDeviceConfigForUser(currentUid) ?: return
    if (isPushActive.get() || isPullActive.get()) return
    if (outboxDao.getFailedCount() == 0 && _syncState.value != SyncState.ERROR) {
      val now = System.currentTimeMillis()
      val existing = deviceSyncDao.getSyncMetadata(device.deviceId)
      val lastSuccess = existing?.lastSuccessfulSyncAt
      if (lastSuccess == null || now - lastSuccess >= SNAPSHOT_SYNC_TIMESTAMP_THROTTLE_MS) {
        updateSyncMetadata(
          deviceId = device.deviceId,
          state = SyncState.IDLE,
          attemptAt = now,
          successAt = now,
          error = null,
        )
      }
    }
  }

  fun onAppForegrounded(shopId: String) {
    if (shopId.isBlank()) return
    synchronized(lifecycleLock) {
      backgroundPauseJob?.cancel()
      backgroundPauseJob = null
      val paused = listenersPausedForBackground
      listenersPausedForBackground = false
      if (activeShopId != shopId || activeOutboxJob?.isActive != true) {
        startRealtimeSyncLocked(shopId)
      } else if (paused || activeListenerJob?.isActive != true) {
        val deviceId = listenerScopeDeviceId
        if (deviceId != null) {
          startListenersLocked(shopId, deviceId)
        } else {
          startRealtimeSyncLocked(shopId)
        }
      }
    }
  }

  fun onAppBackgrounded() {
    synchronized(lifecycleLock) {
      if (activeOutboxJob?.isActive != true && activeListenerJob?.isActive != true) return
      backgroundPauseJob?.cancel()
      backgroundPauseJob = engineScope.launch {
        delay(backgroundPauseDelayMs)
        // Wait only if a manual pull is currently mid-flight; do NOT wait on pending outbox items
        // or pushes, which run on activeOutboxJob independently and must stay queued offline.
        while (isActive && isPullActive.get()) {
          delay(500L)
        }
        if (!isActive) return@launch
        synchronized(lifecycleLock) {
          if (activeListenerJob?.isActive == true || activeOutboxJob?.isActive == true) {
            listenersPausedForBackground = true
            stopRealtimeListenersLocked(preserveReadStats = true)
          }
          backgroundPauseJob = null
        }
      }
    }
  }

  internal fun isListenersPausedForBackground(): Boolean = synchronized(lifecycleLock) {
    listenersPausedForBackground
  }

  internal fun isOutboxLoopActive(): Boolean = synchronized(lifecycleLock) {
    activeOutboxJob?.isActive == true
  }

  internal fun isListenerLoopActive(): Boolean = synchronized(lifecycleLock) {
    activeListenerJob?.isActive == true
  }

  fun stopRealtimeSync() {
    synchronized(lifecycleLock) {
      backgroundPauseJob?.cancel()
      backgroundPauseJob = null
      listenersPausedForBackground = false
      stopRealtimeSyncLocked(preserveReadStats = false)
    }
  }

  private fun pauseRealtimeSyncForResync() {
    synchronized(lifecycleLock) {
      backgroundPauseJob?.cancel()
      backgroundPauseJob = null
      listenersPausedForBackground = false
      stopRealtimeSyncLocked(preserveReadStats = true)
    }
  }

  private fun stopRealtimeListenersLocked(preserveReadStats: Boolean = true) {
    activeListenerJob?.cancel()
    activeListenerJob = null
    isPullActive.set(false)
    synchronized(listenerLock) {
      activeListenerCollections.clear()
      if (!preserveReadStats) {
        pendingListenerReportUpdate = null
      }
    }
    if (preserveReadStats) {
      _readStats.update {
        it.copy(
          activeListenerCount = 0,
          activeListenerCollections = emptySet(),
        )
      }
    }
  }

  private fun stopRealtimeSyncLocked(preserveReadStats: Boolean = false) {
    activeOutboxJob?.cancel()
    activeOutboxJob = null
    listenerScopeDeviceId = null
    activeShopId = null
    isPushActive.set(false)
    stopRealtimeListenersLocked(preserveReadStats = preserveReadStats)
    if (!preserveReadStats) {
      lastStatsShopId = null
      confirmedMissingCustomerIdsCache.clear()
      confirmedMissingOrderIdsCache.clear()
      _readStats.value = SyncReadStats()
    }
    _lastError.value = null
    _syncState.value = if (connectivityMonitor.isOnline.value) SyncState.IDLE else SyncState.OFFLINE
  }

  private fun markListenerActive(collection: SyncCollection, active: Boolean) {
    val (snapshot, pendingUpdate) = synchronized(listenerLock) {
      if (active) {
        activeListenerCollections.add(collection)
      } else {
        activeListenerCollections.remove(collection)
      }
      val copy = activeListenerCollections.toSet()
      val pending = if (active) pendingListenerReportUpdate else null
      copy to pending
    }
    _readStats.update { current ->
      val latest = synchronized(listenerLock) { activeListenerCollections.toSet() }
      current.copy(
        activeListenerCount = latest.size,
        activeListenerCollections = latest,
      )
    }
    if (pendingUpdate != null && snapshot.isNotEmpty()) {
      val (deviceId, report) = pendingUpdate
      val updatedReport = report.copy(listenersAfter = snapshot.size)
      synchronized(listenerLock) {
        if (pendingListenerReportUpdate?.first == deviceId) {
          pendingListenerReportUpdate = if (snapshot.size >= SyncCollection.entries.size) {
            null
          } else {
            deviceId to updatedReport
          }
        }
      }
      engineScope.launch {
        runCatching {
          deviceSyncDao.updateLastSyncListenersAfter(
            deviceId = deviceId,
            listenersAfter = snapshot.size,
            diagnosticsJson = SyncDiagnosticsCodec.encode(updatedReport),
          )
        }
      }
    }
  }

  private fun triggerPushOrQueue(ioScope: CoroutineScope) {
    if (pushMutex.isLocked) {
      pushResyncRequested.set(true)
    } else {
      ioScope.launch { pushPendingOutboxNow(forceRetry = false) }
    }
  }

  suspend fun pushPendingOutboxNow(forceRetry: Boolean = false): Result<SyncSummary> =
    pushPendingOutboxNowInternal(forceRetry = forceRetry, tracker = null, skipReservationPrecheckIfNoPendingOrders = false)

  private suspend fun pushPendingOutboxNowInternal(
    forceRetry: Boolean = false,
    tracker: SyncRunTracker? = null,
    skipReservationPrecheckIfNoPendingOrders: Boolean = false,
  ): Result<SyncSummary> =
    withContext(Dispatchers.IO) {
      pushMutex.withLock {
        val currentUid = authSessionProvider.currentUser?.uid?.takeIf { it.isNotBlank() }
          ?: return@withLock Result.failure(IllegalStateException("Sign-In required before syncing."))

        if (!connectivityMonitor.refresh()) {
          _syncState.value = SyncState.OFFLINE
          return@withLock Result.failure(IllegalStateException("Device is offline. Changes stay queued safely."))
        }

        val device = deviceSyncRepository.getDeviceConfigForUser(currentUid)
          ?: deviceSyncRepository.ensureLocalDeviceConfig()
        if (device.registrationStatus != DeviceRegistrationStatus.AUTHORIZED) {
          return@withLock Result.failure(IllegalStateException("This device is not authorized for cloud sync."))
        }
        val shopId = device.shopId.takeIf { it.isNotBlank() && it != ShopRepository.DEFAULT_SHOP_ID } ?: currentUid

        isPushActive.set(true)
        _syncState.value = SyncState.SYNCING
        _lastError.value = null
        val now = System.currentTimeMillis()
        updateSyncMetadata(device.deviceId, SyncState.SYNCING, attemptAt = now)

        try {
          outboxDao.resetStaleInProgress()
          if (forceRetry) {
            outboxDao.resetFailedForImmediateRetry(now)
          }

          var assignedTotal = 0
          var totalPushed = 0
          var totalConflicts = 0
          var totalFailed = 0
          var latestFailedMsg: String? = null
          var reservationError: String? = null
          do {
            pushResyncRequested.set(false)
            val shouldCheckReservation = !skipReservationPrecheckIfNoPendingOrders ||
              orderDao.getOrdersPendingOfficialNumber().isNotEmpty()
            reservationError = if (shouldCheckReservation) {
              tryEnsureOrderNumberReservationBlock(shopId, device.deviceId, tracker)
            } else {
              null
            }
            assignedTotal += orderRepository.assignPendingOrderNumbers(device.deviceId)
            val stats = processOutbox(shopId, device.deviceId, device.userRole, tracker)
            totalPushed += stats.pushed
            totalConflicts += stats.conflicts
            totalFailed += stats.failed
            if (stats.latestError != null) {
              latestFailedMsg = stats.latestError
            }
          } while (pushResyncRequested.getAndSet(false) && connectivityMonitor.isOnline.value)

          isPushActive.set(false)
          val completedAt = System.currentTimeMillis()
          val remainingFailedCount = outboxDao.getFailedCount()
          val persistedFailedError = if (remainingFailedCount > 0) outboxDao.getLatestFailedError() else null
          val unnumberedWaiting = if (reservationError != null) {
            orderDao.getOrdersPendingOfficialNumber().isNotEmpty()
          } else {
            false
          }
          val conflictMsg = if (totalConflicts > 0) "$totalConflicts sync conflict(s) require resolution." else null
          val failureMsg = conflictMsg ?: when {
            remainingFailedCount > 0 || totalFailed > 0 ->
              persistedFailedError
                ?: latestFailedMsg
                ?: "$remainingFailedCount sync item(s) failed. Retrying automatically."
            unnumberedWaiting -> reservationError
            else -> null
          }
          connectivityMonitor.refresh()
          val finishedState = resolveFinishedState(totalConflicts, failureMsg)
          _lastError.value = failureMsg
          updateSyncMetadata(
            deviceId = device.deviceId,
            state = finishedState,
            attemptAt = completedAt,
            successAt = if (failureMsg == null) completedAt else null,
            error = failureMsg,
          )
          _syncState.value = finishedState
          Result.success(
            SyncSummary(
              pushedCount = totalPushed,
              pulledCount = 0,
              assignedOrderNumbers = assignedTotal,
              conflictsDetected = totalConflicts,
            ),
          )
        } catch (e: TimeoutCancellationException) {
          isPushActive.set(false)
          withContext(NonCancellable) { outboxDao.resetStaleInProgress() }
          val msg = "Sync timed out (${e.message ?: "slow network"}). Will retry automatically."
          _lastError.value = msg
          val onlineNow = connectivityMonitor.refresh()
          _syncState.value = if (!onlineNow || isOfflineSyncError(msg)) SyncState.OFFLINE else SyncState.ERROR
          updateSyncMetadata(device.deviceId, _syncState.value, attemptAt = System.currentTimeMillis(), error = msg)
          Result.failure(e)
        } catch (e: CancellationException) {
          isPushActive.set(false)
          withContext(NonCancellable) { outboxDao.resetStaleInProgress() }
          throw e
        } catch (e: Exception) {
          isPushActive.set(false)
          withContext(NonCancellable) { outboxDao.resetStaleInProgress() }
          val msg = e.localizedMessage ?: "Sync failed. Will retry automatically."
          _lastError.value = msg
          val onlineNow = connectivityMonitor.refresh()
          _syncState.value = if (!onlineNow || isOfflineSyncError(msg)) SyncState.OFFLINE else SyncState.ERROR
          updateSyncMetadata(device.deviceId, _syncState.value, attemptAt = System.currentTimeMillis(), error = msg)
          Result.failure(e)
        }
      }
    }

  suspend fun syncNow(forceRetry: Boolean = false): Result<SyncSummary> {
    val existingOrNew = synchronized(inFlightSyncLock) {
      val existing = inFlightSyncDeferred
      if (existing != null && !existing.isCompleted) {
        existing to false
      } else {
        val created = CompletableDeferred<Result<SyncSummary>>()
        inFlightSyncDeferred = created
        created to true
      }
    }
    val deferred = existingOrNew.first
    if (!existingOrNew.second) {
      return deferred.await()
    }
    return try {
      val result = manualSyncMutex.withLock {
        syncNowLocked(
          forceRetry = forceRetry,
          syncMode = SyncMode.DELTA,
          listenersBeforeOverride = null,
        )
      }
      deferred.complete(result)
      result
    } catch (t: Throwable) {
      if (t is CancellationException) {
        deferred.cancel(t)
        throw t
      }
      val failure = Result.failure<SyncSummary>(t)
      deferred.complete(failure)
      failure
    } finally {
      synchronized(inFlightSyncLock) {
        if (inFlightSyncDeferred === deferred) {
          inFlightSyncDeferred = null
        }
      }
    }
  }

  private suspend fun syncNowLocked(
    forceRetry: Boolean,
    syncMode: SyncMode,
    listenersBeforeOverride: Int?,
  ): Result<SyncSummary> = withContext(Dispatchers.IO) {
    val currentUid = authSessionProvider.currentUser?.uid?.takeIf { it.isNotBlank() }
      ?: return@withContext Result.failure(IllegalStateException("Sign-In required before syncing."))
    if (!connectivityMonitor.refresh()) {
      _syncState.value = SyncState.OFFLINE
      return@withContext Result.failure(IllegalStateException("Device is offline. Changes stay queued safely."))
    }
    val device = deviceSyncRepository.getDeviceConfigForUser(currentUid)
      ?: deviceSyncRepository.ensureLocalDeviceConfig()
    if (device.registrationStatus != DeviceRegistrationStatus.AUTHORIZED) {
      return@withContext Result.failure(IllegalStateException("This device is not authorized for cloud sync."))
    }
    val shopId = device.shopId.takeIf { it.isNotBlank() && it != ShopRepository.DEFAULT_SHOP_ID } ?: currentUid

    val tracker = SyncRunTracker(
      syncMode = syncMode,
      startedAtMillis = System.currentTimeMillis(),
      listenersBefore = listenersBeforeOverride ?: _readStats.value.activeListenerCount,
    )

    val hasPendingPush = outboxDao.getPendingCount() > 0 || orderDao.getOrdersPendingOfficialNumber().isNotEmpty()
    val pushSummary = if (hasPendingPush) {
      val pushResult = pushPendingOutboxNowInternal(
        forceRetry = forceRetry,
        tracker = tracker,
        skipReservationPrecheckIfNoPendingOrders = true,
      )
      pushResult.getOrElse {
        persistFailedManualSyncTracker(device.deviceId, tracker, it.localizedMessage ?: "Outbox push failed")
        return@withContext Result.failure(it)
      }
    } else {
      SyncSummary()
    }

    val pulled = pullMutex.withLock {
      isPullActive.set(true)
      _syncState.value = SyncState.SYNCING
      try {
        pullAllRemoteCollections(
          uid = shopId,
          localDeviceId = device.deviceId,
          syncMode = syncMode,
          tracker = tracker,
          deferDiagnosticsCommit = true,
        )
      } catch (e: TimeoutCancellationException) {
        isPullActive.set(false)
        val msg = "Sync timed out (${e.message ?: "slow network"}). Will retry automatically."
        _lastError.value = msg
        val onlineNow = connectivityMonitor.refresh()
        _syncState.value = if (!onlineNow || isOfflineSyncError(msg)) SyncState.OFFLINE else SyncState.ERROR
        updateSyncMetadata(device.deviceId, _syncState.value, attemptAt = System.currentTimeMillis(), error = msg)
        persistManualSyncTracker(
          deviceId = device.deviceId,
          tracker = tracker,
          pulledDocs = 0,
          succeeded = false,
          errorMessage = msg,
          expectListenerRestart = (syncMode == SyncMode.FULL_RESET),
        )
        return@withContext Result.failure(e)
      } catch (e: CancellationException) {
        isPullActive.set(false)
        throw e
      } catch (e: Exception) {
        isPullActive.set(false)
        val msg = e.localizedMessage ?: "Sync failed. Will retry automatically."
        _lastError.value = msg
        val onlineNow = connectivityMonitor.refresh()
        _syncState.value = if (!onlineNow || isOfflineSyncError(msg)) SyncState.OFFLINE else SyncState.ERROR
        updateSyncMetadata(device.deviceId, _syncState.value, attemptAt = System.currentTimeMillis(), error = msg)
        persistManualSyncTracker(
          deviceId = device.deviceId,
          tracker = tracker,
          pulledDocs = 0,
          succeeded = false,
          errorMessage = msg,
          expectListenerRestart = (syncMode == SyncMode.FULL_RESET),
        )
        return@withContext Result.failure(e)
      } finally {
        isPullActive.set(false)
      }
    }

    // Ensure at least one local order-number block exists after pulling existing reservations,
    // avoiding duplicate pre-pull queries when the outbox was empty.
    val reservationError = tryEnsureOrderNumberReservationBlock(shopId, device.deviceId, tracker)

    var extraPushed = 0
    var extraAssigned = 0
    var extraConflicts = 0
    if (pushResyncRequested.getAndSet(false) && connectivityMonitor.isOnline.value) {
      val followUp = pushPendingOutboxNowInternal(
        forceRetry = false,
        tracker = tracker,
        skipReservationPrecheckIfNoPendingOrders = true,
      ).getOrNull()
      if (followUp != null) {
        extraPushed = followUp.pushedCount
        extraAssigned = followUp.assignedOrderNumbers
        extraConflicts = followUp.conflictsDetected
      }
    }

    val totalConflicts = pushSummary.conflictsDetected + extraConflicts
    val completedAt = System.currentTimeMillis()
    val remainingFailedCount = outboxDao.getFailedCount()
    val persistedFailedError = if (remainingFailedCount > 0) outboxDao.getLatestFailedError() else null
    val conflictMsg = if (totalConflicts > 0) "$totalConflicts sync conflict(s) require resolution." else null
    val failureMsg = conflictMsg ?: when {
      remainingFailedCount > 0 ->
        persistedFailedError
          ?: _lastError.value
          ?: "$remainingFailedCount sync item(s) failed. Retrying automatically."
      reservationError != null && orderDao.getOrdersPendingOfficialNumber().isNotEmpty() -> reservationError
      else -> null
    }

    val report = persistManualSyncTracker(
      deviceId = device.deviceId,
      tracker = tracker,
      pulledDocs = pulled,
      succeeded = (failureMsg == null),
      errorMessage = failureMsg,
      expectListenerRestart = (syncMode == SyncMode.FULL_RESET),
    )
    logSyncBatchTelemetry(
      syncMode = syncMode,
      readsCount = report.totalRecordedReads.toLong(),
      collection = SyncTelemetryLogger.COLLECTION_ALL,
    )

    val finalState = resolveFinishedState(totalConflicts, failureMsg)
    _lastError.value = failureMsg
    updateSyncMetadata(
      deviceId = device.deviceId,
      state = finalState,
      attemptAt = completedAt,
      successAt = if (failureMsg == null) completedAt else null,
      error = failureMsg,
    )
    _syncState.value = finalState
    Result.success(
      SyncSummary(
        pushedCount = pushSummary.pushedCount + extraPushed,
        pulledCount = pulled,
        assignedOrderNumbers = pushSummary.assignedOrderNumbers + extraAssigned,
        conflictsDetected = totalConflicts,
      ),
    )
  }

  suspend fun resetAndFullResync(): Result<SyncSummary> = withContext(Dispatchers.IO) {
    manualSyncMutex.withLock {
      val currentUid = authSessionProvider.currentUser?.uid?.takeIf { it.isNotBlank() }
        ?: return@withLock Result.failure(IllegalStateException("Sign-In required before resetting cache."))
      if (!connectivityMonitor.refresh()) {
        _syncState.value = SyncState.OFFLINE
        return@withLock Result.failure(IllegalStateException("Internet connection required to reset and re-sync."))
      }
      val device = deviceSyncRepository.getDeviceConfigForUser(currentUid)
        ?: deviceSyncRepository.ensureLocalDeviceConfig()
      if (device.registrationStatus != DeviceRegistrationStatus.AUTHORIZED) {
        return@withLock Result.failure(IllegalStateException("This device is not authorized for cloud sync."))
      }
      val shopId = device.shopId.takeIf { it.isNotBlank() && it != ShopRepository.DEFAULT_SHOP_ID } ?: currentUid
      val listenersBeforeReset = _readStats.value.activeListenerCount

      pauseRealtimeSyncForResync()
      confirmedMissingCustomerIdsCache.clear()
      confirmedMissingOrderIdsCache.clear()
      pullMutex.withLock {
        pushMutex.withLock {
          deviceSyncRepository.resetLocalShopCacheForFullResync()
          shopRepository.ensureDefaultShop(email = authSessionProvider.currentUser?.email.orEmpty())
        }
      }
      try {
        syncNowLocked(
          forceRetry = true,
          syncMode = SyncMode.FULL_RESET,
          listenersBeforeOverride = listenersBeforeReset,
        )
      } finally {
        if (coroutineContext.isActive) {
          startRealtimeSync(shopId)
        }
      }
    }
  }

  private fun resolveFinishedState(conflicts: Int, errorMsg: String?): SyncState = when {
    !connectivityMonitor.isOnline.value -> SyncState.OFFLINE
    isPushActive.get() || isPullActive.get() -> SyncState.SYNCING
    conflicts > 0 -> SyncState.ERROR
    errorMsg != null && isOfflineSyncError(errorMsg) -> SyncState.OFFLINE
    errorMsg != null -> SyncState.ERROR
    else -> SyncState.IDLE
  }

  suspend fun reserveAdditionalNumberBlock(): Result<OrderNumberReservationEntity> {
    val currentUid = authSessionProvider.currentUser?.uid?.takeIf { it.isNotBlank() }
      ?: return Result.failure(IllegalStateException("Sign-In required."))
    if (!connectivityMonitor.refresh()) {
      _syncState.value = SyncState.OFFLINE
      return Result.failure(IllegalStateException("Internet connection required to reserve order numbers."))
    }
    val device = deviceSyncRepository.getDeviceConfigForUser(currentUid)
      ?: deviceSyncRepository.ensureLocalDeviceConfig()
    if (device.registrationStatus != DeviceRegistrationStatus.AUTHORIZED) {
      return Result.failure(IllegalStateException("Device must be authorized first."))
    }
    val shopId = device.shopId.takeIf { it.isNotBlank() && it != ShopRepository.DEFAULT_SHOP_ID } ?: currentUid
    return try {
      val reserved = reserveBlockTransaction(shopId, device.deviceId)
      orderRepository.assignPendingOrderNumbers(device.deviceId)
      Result.success(reserved)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      handleFirestoreError(e, OperationType.WRITE, "shops/$shopId/order_reservations")
      Result.failure(e)
    }
  }

  suspend fun resolveConflict(
    conflictId: String,
    choice: ConflictResolutionChoice,
  ): Result<Unit> {
    val device = deviceSyncRepository.ensureLocalDeviceConfig()
    val conflict = deviceSyncDao.getConflictById(conflictId)
      ?: return Result.failure(IllegalArgumentException("Conflict not found."))

    return runCatching {
      val now = System.currentTimeMillis()
      database.withTransaction {
        when (choice) {
          ConflictResolutionChoice.KEEP_LOCAL -> {
            val bumpedVersion = maxOf(conflict.localVersion, conflict.remoteVersion) + 1L
            val newPayloadJson = when (conflict.entityType) {
              SyncEntityType.CUSTOMER -> {
                val local = json.decodeFromString<CustomerEntity>(conflict.localPayloadJson)
                  .copy(version = bumpedVersion, updatedAt = now, lastModifiedByDevice = device.deviceId)
                customerDao.update(local)
                json.encodeToString(local)
              }
              SyncEntityType.MEASUREMENT -> {
                val local = json.decodeFromString<MeasurementEntity>(conflict.localPayloadJson)
                  .copy(version = bumpedVersion, updatedAt = now, lastModifiedByDevice = device.deviceId)
                measurementDao.insert(local)
                json.encodeToString(local)
              }
              SyncEntityType.ORDER -> {
                val local = json.decodeFromString<OrderEntity>(conflict.localPayloadJson)
                  .copy(version = bumpedVersion, updatedAt = now, lastModifiedByDevice = device.deviceId)
                orderDao.update(local)
                json.encodeToString(local)
              }
              else -> conflict.localPayloadJson
            }

            val conflictEvent = outboxDao.findConflictEventForEntity(conflict.entityType, conflict.entityId)
            if (conflictEvent != null) {
              outboxDao.updatePayloadAndReset(conflictEvent.eventId, newPayloadJson, now)
            } else {
              outboxDao.enqueue(
                SyncOutboxEntity(
                  eventId = UUID.randomUUID().toString(),
                  entityType = conflict.entityType,
                  entityId = conflict.entityId,
                  operation = SyncOperation.UPDATE,
                  payloadJson = newPayloadJson,
                  createdAt = now,
                ),
              )
            }
          }

          ConflictResolutionChoice.USE_CLOUD -> {
            when (conflict.entityType) {
              SyncEntityType.CUSTOMER -> {
                val remote = json.decodeFromString<CustomerEntity>(conflict.remotePayloadJson)
                customerDao.insert(remote)
              }
              SyncEntityType.MEASUREMENT -> {
                val remote = json.decodeFromString<MeasurementEntity>(conflict.remotePayloadJson)
                if (remote.isCurrent) {
                  measurementDao.clearCurrentFlagExcept(remote.customerId, remote.measurementId, now)
                }
                measurementDao.insert(remote)
              }
              SyncEntityType.ORDER -> {
                val remote = json.decodeFromString<OrderEntity>(conflict.remotePayloadJson)
                orderDao.insert(remote)
              }
              else -> Unit
            }
            val conflictEvent = outboxDao.findConflictEventForEntity(conflict.entityType, conflict.entityId)
            if (conflictEvent != null) {
              outboxDao.updateStatus(conflictEvent.eventId, SyncStatus.SYNCED, null)
            }
          }
        }
        deviceSyncDao.markConflictResolved(conflictId, now)
      }

      if (choice == ConflictResolutionChoice.KEEP_LOCAL && connectivityMonitor.isOnline.value) {
        pushPendingOutboxNow(forceRetry = false)
      } else if (choice == ConflictResolutionChoice.USE_CLOUD && connectivityMonitor.isOnline.value) {
        val currentUid = authSessionProvider.currentUser?.uid?.takeIf { it.isNotBlank() }
        val remoteShopId = device.shopId.takeIf { it.isNotBlank() && it != ShopRepository.DEFAULT_SHOP_ID } ?: currentUid
        if (!remoteShopId.isNullOrBlank()) {
          engineScope.launch {
            val localShopId = shopRepository.ensureDefaultShop().shopId
            deferredRetryCoordinator.onOutboxSynced(
              remoteShopId = remoteShopId,
              localShopId = localShopId,
              deviceId = device.deviceId,
              entityType = conflict.entityType,
              entityId = conflict.entityId,
              fromConflictResolution = true,
            )
          }
        }
      }
    }
  }

  private suspend fun applyRemoteRecordsBatch(
    shopId: String,
    deviceId: String,
    collection: SyncCollection,
    records: List<RemoteSyncRecord>,
    serverUpdatedAtById: Map<String, Long>,
    confirmEmptyCursor: Boolean,
    onCursorDecision: ((Map<String, Long>, Set<String>) -> Long?)?,
    bootstrapCheckpointBuilder: ((Long?, Set<String>) -> SyncBootstrapProgressEntity?)?,
    ioScope: CoroutineScope? = null,
    onOrdersApplied: (suspend () -> Unit)? = null,
  ): RemoteApplyBatchOutcome {
    val localShopId = shopRepository.ensureDefaultShop().shopId
    return when (collection) {
      SyncCollection.CUSTOMERS -> {
        val entities = records.filterIsInstance<RemoteSyncRecord.Customer>().map { it.entity }
        if (entities.isNotEmpty()) {
          confirmedMissingCustomerIdsCache.removeAll(entities.map { it.customerId }.toSet())
        }
        var batchOutcome = RemoteApplyBatchOutcome()
        remoteApplier.applyRemoteCustomers(
          remoteList = entities,
          deviceId = deviceId,
          serverUpdatedAtById = serverUpdatedAtById,
          confirmEmptyCursor = confirmEmptyCursor,
          onCursorDecision = onCursorDecision,
          shopId = shopId,
          persistDurableDeferrals = true,
          bootstrapCheckpointBuilder = bootstrapCheckpointBuilder,
          onBatchOutcome = { batchOutcome = it },
        )
        if (batchOutcome.appliedIds.isNotEmpty() && ioScope != null) {
          ioScope.launch {
            deferredRetryCoordinator.onParentsApplied(
              remoteShopId = shopId,
              localShopId = localShopId,
              deviceId = deviceId,
              parentCollection = SyncCollection.CUSTOMERS,
              parentIds = batchOutcome.appliedIds,
            )
          }
        }
        batchOutcome
      }
      SyncCollection.MEASUREMENTS -> {
        val entities = records.filterIsInstance<RemoteSyncRecord.Measurement>().map { it.entity }
        var batchOutcome = RemoteApplyBatchOutcome()
        remoteApplier.applyRemoteMeasurements(
          remoteList = entities,
          fetchMissingCustomers = { missingIds -> fetchMissingCustomers(shopId, localShopId, deviceId, missingIds) },
          deviceId = deviceId,
          serverUpdatedAtById = serverUpdatedAtById,
          confirmEmptyCursor = confirmEmptyCursor,
          onCursorDecision = onCursorDecision,
          shopId = shopId,
          persistDurableDeferrals = true,
          bootstrapCheckpointBuilder = bootstrapCheckpointBuilder,
          onBatchOutcome = { batchOutcome = it },
        )
        batchOutcome
      }
      SyncCollection.ORDERS -> {
        val entities = records.filterIsInstance<RemoteSyncRecord.Order>().map { it.entity }
        if (entities.isNotEmpty()) {
          confirmedMissingOrderIdsCache.removeAll(entities.map { it.orderId }.toSet())
        }
        var batchOutcome = RemoteApplyBatchOutcome()
        remoteApplier.applyRemoteOrders(
          remoteList = entities,
          fetchMissingCustomers = { missingIds -> fetchMissingCustomers(shopId, localShopId, deviceId, missingIds) },
          deviceId = deviceId,
          serverUpdatedAtById = serverUpdatedAtById,
          confirmEmptyCursor = confirmEmptyCursor,
          onCursorDecision = onCursorDecision,
          shopId = shopId,
          persistDurableDeferrals = true,
          bootstrapCheckpointBuilder = bootstrapCheckpointBuilder,
          onBatchOutcome = { batchOutcome = it },
        )
        if (batchOutcome.appliedIds.isNotEmpty() && ioScope != null) {
          ioScope.launch {
            deferredRetryCoordinator.onParentsApplied(
              remoteShopId = shopId,
              localShopId = localShopId,
              deviceId = deviceId,
              parentCollection = SyncCollection.ORDERS,
              parentIds = batchOutcome.appliedIds,
            )
          }
        }
        onOrdersApplied?.invoke()
        batchOutcome
      }
      SyncCollection.PAYMENTS -> {
        val entities = records.filterIsInstance<RemoteSyncRecord.Payment>().map { it.entity }
        var batchOutcome = RemoteApplyBatchOutcome()
        remoteApplier.applyRemotePayments(
          remoteList = entities,
          fetchMissingOrders = { missingOrderIds -> fetchMissingOrders(shopId, localShopId, deviceId, missingOrderIds) },
          fetchMissingCustomers = { missingCustIds -> fetchMissingCustomers(shopId, localShopId, deviceId, missingCustIds) },
          deviceId = deviceId,
          serverUpdatedAtById = serverUpdatedAtById,
          confirmEmptyCursor = confirmEmptyCursor,
          onCursorDecision = onCursorDecision,
          shopId = shopId,
          persistDurableDeferrals = true,
          bootstrapCheckpointBuilder = bootstrapCheckpointBuilder,
          onBatchOutcome = { batchOutcome = it },
        )
        batchOutcome
      }
      SyncCollection.RESERVATIONS -> {
        val localDeviceId = deviceSyncDao.getDeviceConfig()?.deviceId ?: deviceId
        val entities = records.filterIsInstance<RemoteSyncRecord.Reservation>()
          .filter { it.deviceId == localDeviceId }
          .map { it.entity }
        val applied = remoteApplier.applyRemoteReservations(
          remoteList = entities,
          deviceId = deviceId,
          serverUpdatedAtById = serverUpdatedAtById,
          confirmEmptyCursor = confirmEmptyCursor,
          onCursorDecision = onCursorDecision,
          bootstrapCheckpointBuilder = bootstrapCheckpointBuilder,
        )
        RemoteApplyBatchOutcome(
          appliedIds = if (applied > 0) entities.map { it.reservationId }.toSet() else emptySet(),
        )
      }
    }
  }

  private fun Map<String, Long>.toServerTimestampMapOrRecords(records: List<RemoteSyncRecord>): Map<String, Long> =
    if (isNotEmpty()) this else records.serverTimestampMap()

  private fun List<RemoteSyncRecord>.serverTimestampMap(): Map<String, Long> {
    if (isEmpty()) return emptyMap()
    val map = HashMap<String, Long>(size)
    for (rec in this) {
      rec.serverUpdatedAtMillis?.let { map[rec.id] = it }
    }
    return map
  }

  internal suspend fun runCollectionBootstrap(
    shopId: String,
    deviceId: String,
    collection: SyncCollection,
    ioScope: CoroutineScope? = null,
    onOrdersApplied: (suspend () -> Unit)? = null,
  ): Long? = coroutineScope {
    val collectionName = collection.firestoreName
    val localShopId = shopRepository.ensureDefaultShop().shopId
    val pageSize = bootstrapPageSize.coerceAtLeast(1L)
    val existingProgress = syncBootstrapDao.getProgress(deviceId, shopId, collectionName)
    val nowStart = System.currentTimeMillis()
    var aggregationReads = 0
    val strategy: BootstrapScanStrategy
    var pageNumber: Int
    val bootstrapStartedAt: Long
    var catchupWatermark: Long?
    var resumeUpdatedAtMillis: Long?
    var resumeTimestampSeconds: Long?
    var resumeTimestampNanos: Int?
    var lastDocumentId: String?
    var accumulatedMaxServerTs: Long?
    var sawAnyServerConfirmedDocs: Boolean
    var expectedUntimestampedCount: Long
    var checkpointVersion: Long
    var resumeStatus: String

    if (
      existingProgress != null &&
      (
        existingProgress.status == BootstrapProgressStatus.IN_PROGRESS ||
          existingProgress.status == BootstrapProgressStatus.CATCH_UP ||
          existingProgress.status == BootstrapProgressStatus.LEGACY_CREATED_AT_CATCH_UP ||
          existingProgress.status == BootstrapProgressStatus.RECONCILING ||
          existingProgress.status == BootstrapProgressStatus.FAILED
        )
    ) {
      strategy = runCatching {
        BootstrapScanStrategy.valueOf(existingProgress.strategy)
      }.getOrDefault(BootstrapScanStrategy.PAGINATED_DOCUMENT_ID)
      pageNumber = existingProgress.pageNumber
      bootstrapStartedAt = existingProgress.bootstrapStartedAt
      catchupWatermark = existingProgress.catchupWatermark
      resumeUpdatedAtMillis = existingProgress.resumeUpdatedAtMillis
      resumeTimestampSeconds = existingProgress.resumeTimestampSeconds
      resumeTimestampNanos = existingProgress.resumeTimestampNanos
      lastDocumentId = existingProgress.lastDocumentId
      accumulatedMaxServerTs = existingProgress.accumulatedMaxServerTimestamp
      sawAnyServerConfirmedDocs = existingProgress.sawAnyServerConfirmedDocuments
      expectedUntimestampedCount = existingProgress.expectedUntimestampedCount
      checkpointVersion = existingProgress.checkpointVersion
      resumeStatus = when (existingProgress.status) {
        BootstrapProgressStatus.CATCH_UP -> BootstrapProgressStatus.CATCH_UP
        BootstrapProgressStatus.LEGACY_CREATED_AT_CATCH_UP -> BootstrapProgressStatus.LEGACY_CREATED_AT_CATCH_UP
        BootstrapProgressStatus.RECONCILING -> BootstrapProgressStatus.RECONCILING
        else -> BootstrapProgressStatus.IN_PROGRESS
      }
    } else {
      val totalCount = bootstrapRemoteGateway.countAll(shopId, collection)
      aggregationReads += DeltaSyncPlanner.estimateCountQueryReads(totalCount)
      var updatedAtCount = 0L
      strategy = if (totalCount <= 0L) {
        BootstrapScanStrategy.EMPTY_COLLECTION
      } else {
        updatedAtCount = bootstrapRemoteGateway.countWithUpdatedAt(shopId, collection)
        aggregationReads += DeltaSyncPlanner.estimateCountQueryReads(updatedAtCount)
        DeltaSyncPlanner.selectBootstrapScanStrategy(
          totalServerCount = totalCount,
          updatedAtCount = updatedAtCount,
        )
      }
      pageNumber = 0
      bootstrapStartedAt = nowStart
      resumeUpdatedAtMillis = null
      resumeTimestampSeconds = null
      resumeTimestampNanos = null
      lastDocumentId = null
      accumulatedMaxServerTs = null
      sawAnyServerConfirmedDocs = false
      expectedUntimestampedCount = if (totalCount <= 0L) {
        0L
      } else {
        DeltaSyncPlanner.computeExpectedUntimestampedCount(
          totalServerCount = totalCount,
          updatedAtCount = updatedAtCount,
        )
      }
      checkpointVersion = 1L
      resumeStatus = BootstrapProgressStatus.IN_PROGRESS

      catchupWatermark = if (strategy == BootstrapScanStrategy.PAGINATED_DOCUMENT_ID) {
        if (updatedAtCount <= 0L) {
          0L
        } else {
          val topResult = bootstrapRemoteGateway.fetchLatestUpdatedAtMillis(
            shopId = shopId,
            localShopId = localShopId,
            collection = collection,
          )
          if (topResult.isFromCache) {
            throw IllegalStateException("Offline cache returned while capturing bootstrap catch-up watermark")
          }
          val topReads = topResult.rawDocumentCount.coerceAtLeast(1)
          aggregationReads += topReads
          DeltaSyncPlanner.computeCatchUpWatermark(
            maxServerTsBeforeBootstrap = topResult.serverUpdatedAtMillis,
            hasTimestampedDocs = true,
          )
        }
      } else {
        null
      }
      if (aggregationReads > 0) {
        recordCollectionReads(deviceId, collection, aggregationReads)
      }

      // Gap 1: Persist an initial IN_PROGRESS checkpoint immediately after strategy & watermark
      // selection so process death before Page 1 resumes without repeating aggregation queries.
      syncBootstrapDao.upsert(
        SyncBootstrapProgressEntity(
          deviceId = deviceId,
          shopId = shopId,
          collection = collectionName,
          strategy = strategy.name,
          status = BootstrapProgressStatus.IN_PROGRESS,
          lastDocumentId = null,
          pageNumber = 0,
          bootstrapStartedAt = bootstrapStartedAt,
          catchupWatermark = catchupWatermark,
          resumeUpdatedAtMillis = null,
          resumeTimestampSeconds = null,
          resumeTimestampNanos = null,
          minDeferredTimestamp = null,
          hasUntimestampedDeferral = false,
          accumulatedMaxServerTimestamp = null,
          maxTimestampBeforeDeferred = null,
          sawAnyServerConfirmedDocuments = false,
          expectedUntimestampedCount = expectedUntimestampedCount,
          checkpointVersion = checkpointVersion,
          updatedAt = System.currentTimeMillis(),
        ),
      )
    }

    beforeFirstBootstrapPageTestHook?.invoke(collection)

    var abortedFromCache = false
    if (strategy == BootstrapScanStrategy.EMPTY_COLLECTION) {
      val nowDone = System.currentTimeMillis()
      applyRemoteRecordsBatch(
        shopId = shopId,
        deviceId = deviceId,
        collection = collection,
        records = emptyList(),
        serverUpdatedAtById = emptyMap(),
        confirmEmptyCursor = true,
        onCursorDecision = null,
        bootstrapCheckpointBuilder = { _, _ ->
          checkpointVersion += 1L
          SyncBootstrapProgressEntity(
            deviceId = deviceId,
            shopId = shopId,
            collection = collectionName,
            strategy = strategy.name,
            status = BootstrapProgressStatus.COMPLETED,
            lastDocumentId = null,
            pageNumber = 0,
            bootstrapStartedAt = bootstrapStartedAt,
            catchupWatermark = null,
            resumeUpdatedAtMillis = null,
            resumeTimestampSeconds = null,
            resumeTimestampNanos = null,
            minDeferredTimestamp = null,
            hasUntimestampedDeferral = false,
            accumulatedMaxServerTimestamp = 0L,
            maxTimestampBeforeDeferred = null,
            sawAnyServerConfirmedDocuments = false,
            expectedUntimestampedCount = expectedUntimestampedCount,
            checkpointVersion = checkpointVersion,
            updatedAt = nowDone,
          )
        },
        ioScope = ioScope,
        onOrdersApplied = onOrdersApplied,
      )
      if (aggregationReads > 0) {
        logSyncBatchTelemetry(
          syncMode = SyncMode.DELTA,
          readsCount = aggregationReads.toLong(),
          collection = collection.telemetryName,
        )
      }
    } else {
      // Phase 1: Paginated primary scan (skipped cleanly if resuming in CATCH_UP / LEGACY_CREATED_AT_CATCH_UP / RECONCILING)
      if (resumeStatus == BootstrapProgressStatus.IN_PROGRESS) {
        var liveCursor: BootstrapPageCursor? = null
        while (isActive) {
          val page = when (strategy) {
            BootstrapScanStrategy.ORDERED_UPDATED_AT -> bootstrapRemoteGateway.fetchOrderedUpdatedAtPage(
              shopId = shopId,
              localShopId = localShopId,
              collection = collection,
              afterCursor = liveCursor,
              resumeUpdatedAtMillis = resumeUpdatedAtMillis,
              pageSize = pageSize,
            )
            BootstrapScanStrategy.PAGINATED_DOCUMENT_ID -> bootstrapRemoteGateway.fetchDocumentIdPage(
              shopId = shopId,
              localShopId = localShopId,
              collection = collection,
              afterCursor = liveCursor,
              afterDocumentId = lastDocumentId,
              pageSize = pageSize,
            )
            BootstrapScanStrategy.EMPTY_COLLECTION -> bootstrapRemoteGateway.fetchDocumentIdPage(
              shopId = shopId,
              localShopId = localShopId,
              collection = collection,
              afterCursor = null,
              afterDocumentId = null,
              pageSize = pageSize,
            )
          }

          val records = page.records
          if (page.isFromCache) {
            if (records.isNotEmpty()) {
              applyRemoteRecordsBatch(
                shopId = shopId,
                deviceId = deviceId,
                collection = collection,
                records = records,
                serverUpdatedAtById = records.serverTimestampMap(),
                confirmEmptyCursor = false,
                onCursorDecision = { _, _ -> null },
                bootstrapCheckpointBuilder = null,
                ioScope = ioScope,
                onOrdersApplied = onOrdersApplied,
              )
            }
            abortedFromCache = true
            break
          }

          val pageServerReads = page.rawDocumentCount.coerceAtLeast(1)
          recordCollectionReads(deviceId, collection, pageServerReads)
          val serverMap = records.serverTimestampMap()
          val hasMorePages = page.rawDocumentCount.toLong() >= pageSize
          val lastDocServerTs = records.lastOrNull()?.let { serverMap[it.id] }
          pageNumber += 1
          val nextLastDocId = records.lastOrNull()?.id ?: lastDocumentId
          val nextResumeTs = if (strategy == BootstrapScanStrategy.ORDERED_UPDATED_AT && hasMorePages) {
            DeltaSyncPlanner.computeStrictlyBeforeBoundaryMillis(serverMap, lastDocServerTs)
              ?: resumeUpdatedAtMillis
          } else {
            null
          }
          val nextStatus = when {
            hasMorePages -> BootstrapProgressStatus.IN_PROGRESS
            strategy == BootstrapScanStrategy.PAGINATED_DOCUMENT_ID -> BootstrapProgressStatus.CATCH_UP
            else -> BootstrapProgressStatus.COMPLETED
          }
          // Reset cursor columns when entering CATCH_UP so Phase 2 starts cleanly from page 1.
          val checkpointLastDocId = if (nextStatus == BootstrapProgressStatus.CATCH_UP) null else nextLastDocId
          val checkpointResumeTs = if (nextStatus == BootstrapProgressStatus.CATCH_UP) null else nextResumeTs

          var committedDecision: BootstrapPageDecision? = null
          applyRemoteRecordsBatch(
            shopId = shopId,
            deviceId = deviceId,
            collection = collection,
            records = records,
            serverUpdatedAtById = serverMap,
            confirmEmptyCursor = !hasMorePages && strategy != BootstrapScanStrategy.PAGINATED_DOCUMENT_ID,
            onCursorDecision = { map, heldIds ->
              val decision = DeltaSyncPlanner.computeBootstrapPageDecision(
                strategy = strategy,
                pageServerTsById = map,
                pageHeldOrDeferredIds = heldIds,
                priorMinDeferredTs = null,
                priorHasUnTimestampedDeferral = false,
                priorAccumulatedMaxServerTs = accumulatedMaxServerTs,
                priorAccumulatedMaxBeforeDeferredTs = accumulatedMaxServerTs,
                priorSawAnyServerConfirmedDocs = sawAnyServerConfirmedDocs,
                hasMorePages = hasMorePages,
                lastDocServerTs = lastDocServerTs,
                isServerConfirmed = true,
                allowAdvancePastDurablyDeferred = true,
              )
              committedDecision = decision
              if (strategy == BootstrapScanStrategy.PAGINATED_DOCUMENT_ID) {
                null // Promote final cursor only after Catch-Up and untimestamped reconciliation complete
              } else {
                decision.safeCursorToPersist
              }
            },
            bootstrapCheckpointBuilder = { _, _ ->
              checkpointVersion += 1L
              val nextMaxTs = committedDecision?.nextAccumulatedMaxServerTs ?: accumulatedMaxServerTs
              val nextSawDocs = committedDecision?.sawAnyServerConfirmedDocs ?: sawAnyServerConfirmedDocs
              SyncBootstrapProgressEntity(
                deviceId = deviceId,
                shopId = shopId,
                collection = collectionName,
                strategy = strategy.name,
                status = nextStatus,
                lastDocumentId = checkpointLastDocId,
                pageNumber = pageNumber,
                bootstrapStartedAt = bootstrapStartedAt,
                catchupWatermark = catchupWatermark,
                resumeUpdatedAtMillis = checkpointResumeTs,
                resumeTimestampSeconds = null,
                resumeTimestampNanos = null,
                minDeferredTimestamp = null,
                hasUntimestampedDeferral = false,
                accumulatedMaxServerTimestamp = nextMaxTs,
                maxTimestampBeforeDeferred = nextMaxTs,
                sawAnyServerConfirmedDocuments = nextSawDocs,
                expectedUntimestampedCount = expectedUntimestampedCount,
                checkpointVersion = checkpointVersion,
                updatedAt = System.currentTimeMillis(),
              )
            },
            ioScope = ioScope,
            onOrdersApplied = onOrdersApplied,
          )
          committedDecision?.let { decision ->
            accumulatedMaxServerTs = decision.nextAccumulatedMaxServerTs
            sawAnyServerConfirmedDocs = decision.sawAnyServerConfirmedDocs
          }
          lastDocumentId = checkpointLastDocId
          resumeUpdatedAtMillis = checkpointResumeTs
          resumeTimestampSeconds = null
          resumeTimestampNanos = null
          resumeStatus = nextStatus

          logSyncBatchTelemetry(
            syncMode = SyncMode.DELTA,
            readsCount = pageServerReads.toLong(),
            collection = collection.telemetryName,
          )

          if (!hasMorePages) {
            break
          }
          liveCursor = page.nextCursor
        }
      }

      // Phase 2a: Durable composite Catch-Up pagination on `updatedAt` after PAGINATED_DOCUMENT_ID
      if (!abortedFromCache &&
        strategy == BootstrapScanStrategy.PAGINATED_DOCUMENT_ID &&
        resumeStatus == BootstrapProgressStatus.CATCH_UP
      ) {
        beforeCatchupPhaseTestHook?.invoke(collection)

        val catchupSinceMillis = catchupWatermark ?: 0L
        var liveCatchupCursor: BootstrapPageCursor? =
          if (!lastDocumentId.isNullOrBlank() &&
            (resumeUpdatedAtMillis != null || (resumeTimestampSeconds != null && resumeTimestampNanos != null))
          ) {
            BootstrapPageCursor.KeyCursor(
              lastDocumentId = lastDocumentId,
              resumeUpdatedAtMillis = resumeUpdatedAtMillis,
              resumeTimestampSeconds = resumeTimestampSeconds,
              resumeTimestampNanos = resumeTimestampNanos,
            )
          } else {
            null
          }

        while (isActive) {
          val catchupPage = bootstrapRemoteGateway.fetchCatchupPage(
            shopId = shopId,
            localShopId = localShopId,
            collection = collection,
            fieldName = "updatedAt",
            sinceMillis = catchupSinceMillis,
            afterCursor = liveCatchupCursor,
            pageSize = pageSize,
          )
          val catchupRecords = catchupPage.records
          if (catchupPage.isFromCache) {
            if (catchupRecords.isNotEmpty()) {
              applyRemoteRecordsBatch(
                shopId = shopId,
                deviceId = deviceId,
                collection = collection,
                records = catchupRecords,
                serverUpdatedAtById = catchupRecords.serverTimestampMap(),
                confirmEmptyCursor = false,
                onCursorDecision = { _, _ -> null },
                bootstrapCheckpointBuilder = null,
                ioScope = ioScope,
                onOrdersApplied = onOrdersApplied,
              )
            }
            abortedFromCache = true
            break
          }

          val catchupReads = catchupPage.rawDocumentCount.coerceAtLeast(1)
          recordCollectionReads(deviceId, collection, catchupReads)
          val serverMap = catchupRecords.serverTimestampMap()
          val cursorAfterPage = catchupPage.nextCursor?.toKeyCursor()
          val lastRecord = catchupRecords.lastOrNull()
          val nextCatchupDocId = cursorAfterPage?.lastDocumentId ?: lastRecord?.id
          val nextCatchupMillis = cursorAfterPage?.resumeUpdatedAtMillis ?: lastRecord?.let { serverMap[it.id] }
          val nextCatchupSec = cursorAfterPage?.resumeTimestampSeconds
          val nextCatchupNanos = cursorAfterPage?.resumeTimestampNanos
          val hasMoreCatchup = catchupPage.rawDocumentCount.toLong() >= pageSize && !nextCatchupDocId.isNullOrBlank()
          val pageMaxTs = serverMap.values.maxOrNull()
          accumulatedMaxServerTs = listOfNotNull(accumulatedMaxServerTs, pageMaxTs).maxOrNull()
          sawAnyServerConfirmedDocs = sawAnyServerConfirmedDocs || catchupRecords.isNotEmpty()
          pageNumber += 1

          val nextStatus = when {
            hasMoreCatchup -> BootstrapProgressStatus.CATCH_UP
            collection == SyncCollection.PAYMENTS && expectedUntimestampedCount > 0L ->
              BootstrapProgressStatus.LEGACY_CREATED_AT_CATCH_UP
            else -> BootstrapProgressStatus.RECONCILING
          }
          val checkpointDocId = if (hasMoreCatchup) nextCatchupDocId else null
          val checkpointMillis = if (hasMoreCatchup) nextCatchupMillis else null
          val checkpointSec = if (hasMoreCatchup) nextCatchupSec else null
          val checkpointNanos = if (hasMoreCatchup) nextCatchupNanos else null

          applyRemoteRecordsBatch(
            shopId = shopId,
            deviceId = deviceId,
            collection = collection,
            records = catchupRecords,
            serverUpdatedAtById = serverMap,
            confirmEmptyCursor = false,
            onCursorDecision = { _, _ -> null },
            bootstrapCheckpointBuilder = { _, _ ->
              checkpointVersion += 1L
              SyncBootstrapProgressEntity(
                deviceId = deviceId,
                shopId = shopId,
                collection = collectionName,
                strategy = strategy.name,
                status = nextStatus,
                lastDocumentId = checkpointDocId,
                pageNumber = pageNumber,
                bootstrapStartedAt = bootstrapStartedAt,
                catchupWatermark = catchupWatermark,
                resumeUpdatedAtMillis = checkpointMillis,
                resumeTimestampSeconds = checkpointSec,
                resumeTimestampNanos = checkpointNanos,
                minDeferredTimestamp = null,
                hasUntimestampedDeferral = false,
                accumulatedMaxServerTimestamp = accumulatedMaxServerTs,
                maxTimestampBeforeDeferred = accumulatedMaxServerTs,
                sawAnyServerConfirmedDocuments = sawAnyServerConfirmedDocs,
                expectedUntimestampedCount = expectedUntimestampedCount,
                checkpointVersion = checkpointVersion,
                updatedAt = System.currentTimeMillis(),
              )
            },
            ioScope = ioScope,
            onOrdersApplied = onOrdersApplied,
          )
          lastDocumentId = checkpointDocId
          resumeUpdatedAtMillis = checkpointMillis
          resumeTimestampSeconds = checkpointSec
          resumeTimestampNanos = checkpointNanos
          resumeStatus = nextStatus

          logSyncBatchTelemetry(
            syncMode = SyncMode.DELTA,
            readsCount = catchupReads.toLong(),
            collection = collection.telemetryName,
          )

          if (!hasMoreCatchup) {
            break
          }
          liveCatchupCursor = catchupPage.nextCursor
        }
      }

      // Phase 2b: Durable composite Catch-Up pagination on `createdAt` for legacy Payments without `updatedAt`
      if (!abortedFromCache &&
        strategy == BootstrapScanStrategy.PAGINATED_DOCUMENT_ID &&
        resumeStatus == BootstrapProgressStatus.LEGACY_CREATED_AT_CATCH_UP
      ) {
        if (collection != SyncCollection.PAYMENTS || expectedUntimestampedCount <= 0L) {
          resumeStatus = BootstrapProgressStatus.RECONCILING
          lastDocumentId = null
          resumeUpdatedAtMillis = null
          resumeTimestampSeconds = null
          resumeTimestampNanos = null
        } else {
          val createdAtSinceMillis = catchupWatermark ?: 0L
          var liveCreatedAtCursor: BootstrapPageCursor? =
            if (!lastDocumentId.isNullOrBlank() &&
              (resumeUpdatedAtMillis != null || (resumeTimestampSeconds != null && resumeTimestampNanos != null))
            ) {
              BootstrapPageCursor.KeyCursor(
                lastDocumentId = lastDocumentId,
                resumeUpdatedAtMillis = resumeUpdatedAtMillis,
                resumeTimestampSeconds = resumeTimestampSeconds,
                resumeTimestampNanos = resumeTimestampNanos,
              )
            } else {
              null
            }

          while (isActive) {
            val legacyPage = bootstrapRemoteGateway.fetchCatchupPage(
              shopId = shopId,
              localShopId = localShopId,
              collection = collection,
              fieldName = "createdAt",
              sinceMillis = createdAtSinceMillis,
              afterCursor = liveCreatedAtCursor,
              pageSize = pageSize,
            )
            val legacyRecords = legacyPage.records
            if (legacyPage.isFromCache) {
              if (legacyRecords.isNotEmpty()) {
                applyRemoteRecordsBatch(
                  shopId = shopId,
                  deviceId = deviceId,
                  collection = collection,
                  records = legacyRecords,
                  serverUpdatedAtById = legacyRecords.serverTimestampMap(),
                  confirmEmptyCursor = false,
                  onCursorDecision = { _, _ -> null },
                  bootstrapCheckpointBuilder = null,
                  ioScope = ioScope,
                  onOrdersApplied = onOrdersApplied,
                )
              }
              abortedFromCache = true
              break
            }

            val legacyReads = legacyPage.rawDocumentCount.coerceAtLeast(1)
            recordCollectionReads(deviceId, collection, legacyReads)
            val legacyServerMap = legacyRecords.serverTimestampMap()
            val cursorAfterPage = legacyPage.nextCursor?.toKeyCursor()
            val lastRecord = legacyRecords.lastOrNull()
            val nextLegacyDocId = cursorAfterPage?.lastDocumentId ?: lastRecord?.id
            val nextLegacyMillis = cursorAfterPage?.resumeUpdatedAtMillis ?: lastRecord?.let { legacyServerMap[it.id] }
            val nextLegacySec = cursorAfterPage?.resumeTimestampSeconds
            val nextLegacyNanos = cursorAfterPage?.resumeTimestampNanos
            val hasMoreLegacy = legacyPage.rawDocumentCount.toLong() >= pageSize && !nextLegacyDocId.isNullOrBlank()
            accumulatedMaxServerTs = listOfNotNull(accumulatedMaxServerTs, legacyServerMap.values.maxOrNull()).maxOrNull()
            sawAnyServerConfirmedDocs = sawAnyServerConfirmedDocs || legacyRecords.isNotEmpty()
            pageNumber += 1

            val nextStatus = if (hasMoreLegacy) {
              BootstrapProgressStatus.LEGACY_CREATED_AT_CATCH_UP
            } else {
              BootstrapProgressStatus.RECONCILING
            }
            val checkpointDocId = if (hasMoreLegacy) nextLegacyDocId else null
            val checkpointMillis = if (hasMoreLegacy) nextLegacyMillis else null
            val checkpointSec = if (hasMoreLegacy) nextLegacySec else null
            val checkpointNanos = if (hasMoreLegacy) nextLegacyNanos else null

            applyRemoteRecordsBatch(
              shopId = shopId,
              deviceId = deviceId,
              collection = collection,
              records = legacyRecords,
              serverUpdatedAtById = legacyServerMap,
              confirmEmptyCursor = false,
              onCursorDecision = { _, _ -> null },
              bootstrapCheckpointBuilder = { _, _ ->
                checkpointVersion += 1L
                SyncBootstrapProgressEntity(
                  deviceId = deviceId,
                  shopId = shopId,
                  collection = collectionName,
                  strategy = strategy.name,
                  status = nextStatus,
                  lastDocumentId = checkpointDocId,
                  pageNumber = pageNumber,
                  bootstrapStartedAt = bootstrapStartedAt,
                  catchupWatermark = catchupWatermark,
                  resumeUpdatedAtMillis = checkpointMillis,
                  resumeTimestampSeconds = checkpointSec,
                  resumeTimestampNanos = checkpointNanos,
                  minDeferredTimestamp = null,
                  hasUntimestampedDeferral = false,
                  accumulatedMaxServerTimestamp = accumulatedMaxServerTs,
                  maxTimestampBeforeDeferred = accumulatedMaxServerTs,
                  sawAnyServerConfirmedDocuments = sawAnyServerConfirmedDocs,
                  expectedUntimestampedCount = expectedUntimestampedCount,
                  checkpointVersion = checkpointVersion,
                  updatedAt = System.currentTimeMillis(),
                )
              },
              ioScope = ioScope,
              onOrdersApplied = onOrdersApplied,
            )
            lastDocumentId = checkpointDocId
            resumeUpdatedAtMillis = checkpointMillis
            resumeTimestampSeconds = checkpointSec
            resumeTimestampNanos = checkpointNanos
            resumeStatus = nextStatus

            logSyncBatchTelemetry(
              syncMode = SyncMode.DELTA,
              readsCount = legacyReads.toLong(),
              collection = collection.telemetryName,
            )

            if (!hasMoreLegacy) {
              break
            }
            liveCreatedAtCursor = legacyPage.nextCursor
          }
        }
      }

      // Phase 3: Resumable untimestamped reconciliation + atomic bootstrap finalization
      if (!abortedFromCache &&
        strategy == BootstrapScanStrategy.PAGINATED_DOCUMENT_ID &&
        resumeStatus == BootstrapProgressStatus.RECONCILING
      ) {
        val alreadyScanningRecon = !lastDocumentId.isNullOrBlank()
        val needsReconciliation = if (alreadyScanningRecon) {
          true
        } else {
          val postTotal = bootstrapRemoteGateway.countAll(shopId, collection)
          val postUpdatedAt = bootstrapRemoteGateway.countWithUpdatedAt(shopId, collection)
          val verifyReads = DeltaSyncPlanner.estimateCountQueryReads(postTotal) +
            DeltaSyncPlanner.estimateCountQueryReads(postUpdatedAt)
          recordCollectionReads(deviceId, collection, verifyReads)
          val required = DeltaSyncPlanner.needsUntimestampedReconciliation(
            expectedUntimestampedCount = expectedUntimestampedCount,
            postTotalCount = postTotal,
            postUpdatedAtCount = postUpdatedAt,
          )
          expectedUntimestampedCount = DeltaSyncPlanner.computeExpectedUntimestampedCount(
            totalServerCount = postTotal,
            updatedAtCount = postUpdatedAt,
          )
          required
        }

        if (needsReconciliation) {
          var liveReconCursor: BootstrapPageCursor? = lastDocumentId?.let {
            BootstrapPageCursor.KeyCursor(lastDocumentId = it)
          }
          while (isActive) {
            val reconPage = bootstrapRemoteGateway.fetchDocumentIdPage(
              shopId = shopId,
              localShopId = localShopId,
              collection = collection,
              afterCursor = liveReconCursor,
              afterDocumentId = lastDocumentId,
              pageSize = pageSize,
            )
            if (reconPage.isFromCache) {
              if (reconPage.records.isNotEmpty()) {
                applyRemoteRecordsBatch(
                  shopId = shopId,
                  deviceId = deviceId,
                  collection = collection,
                  records = reconPage.records,
                  serverUpdatedAtById = reconPage.records.serverTimestampMap(),
                  confirmEmptyCursor = false,
                  onCursorDecision = { _, _ -> null },
                  bootstrapCheckpointBuilder = null,
                  ioScope = ioScope,
                  onOrdersApplied = onOrdersApplied,
                )
              }
              abortedFromCache = true
              break
            }
            val reconReads = reconPage.rawDocumentCount.coerceAtLeast(1)
            recordCollectionReads(deviceId, collection, reconReads)
            // Only apply untimestamped records during reconciliation; timestamped records were
            // already handled by Phase 1 + Catch-Up and must not be unnecessarily reprocessed.
            val untimestampedRecords = reconPage.records.filter { !it.hasServerUpdatedAtField }
            accumulatedMaxServerTs = listOfNotNull(
              accumulatedMaxServerTs,
              reconPage.records.serverTimestampMap().values.maxOrNull(),
            ).maxOrNull()
            sawAnyServerConfirmedDocs = sawAnyServerConfirmedDocs || reconPage.records.isNotEmpty()
            pageNumber += 1

            val pageLastDocId = reconPage.records.lastOrNull()?.id
            val hasMoreRecon = reconPage.rawDocumentCount.toLong() >= pageSize && !pageLastDocId.isNullOrBlank()
            val nextReconDocId = pageLastDocId ?: lastDocumentId

            if (!hasMoreRecon) {
              val finalCursorToPromote = listOfNotNull(accumulatedMaxServerTs, catchupWatermark).maxOrNull() ?: 0L
              applyRemoteRecordsBatch(
                shopId = shopId,
                deviceId = deviceId,
                collection = collection,
                records = untimestampedRecords,
                serverUpdatedAtById = untimestampedRecords.serverTimestampMap(),
                confirmEmptyCursor = true,
                onCursorDecision = { _, _ -> finalCursorToPromote },
                bootstrapCheckpointBuilder = { _, _ ->
                  checkpointVersion += 1L
                  SyncBootstrapProgressEntity(
                    deviceId = deviceId,
                    shopId = shopId,
                    collection = collectionName,
                    strategy = strategy.name,
                    status = BootstrapProgressStatus.COMPLETED,
                    lastDocumentId = nextReconDocId,
                    pageNumber = pageNumber,
                    bootstrapStartedAt = bootstrapStartedAt,
                    catchupWatermark = catchupWatermark,
                    resumeUpdatedAtMillis = null,
                    resumeTimestampSeconds = null,
                    resumeTimestampNanos = null,
                    minDeferredTimestamp = null,
                    hasUntimestampedDeferral = false,
                    accumulatedMaxServerTimestamp = finalCursorToPromote,
                    maxTimestampBeforeDeferred = finalCursorToPromote,
                    sawAnyServerConfirmedDocuments = sawAnyServerConfirmedDocs,
                    expectedUntimestampedCount = expectedUntimestampedCount,
                    checkpointVersion = checkpointVersion,
                    updatedAt = System.currentTimeMillis(),
                  )
                },
                ioScope = ioScope,
                onOrdersApplied = onOrdersApplied,
              )
              resumeStatus = BootstrapProgressStatus.COMPLETED
              logSyncBatchTelemetry(
                syncMode = SyncMode.DELTA,
                readsCount = reconReads.toLong(),
                collection = collection.telemetryName,
              )
              break
            } else {
              // Persist reconciliation page cursor atomically even if untimestampedRecords is empty
              // so process restart skips already-completed reconciliation pages.
              applyRemoteRecordsBatch(
                shopId = shopId,
                deviceId = deviceId,
                collection = collection,
                records = untimestampedRecords,
                serverUpdatedAtById = untimestampedRecords.serverTimestampMap(),
                confirmEmptyCursor = false,
                onCursorDecision = { _, _ -> null },
                bootstrapCheckpointBuilder = { _, _ ->
                  checkpointVersion += 1L
                  SyncBootstrapProgressEntity(
                    deviceId = deviceId,
                    shopId = shopId,
                    collection = collectionName,
                    strategy = strategy.name,
                    status = BootstrapProgressStatus.RECONCILING,
                    lastDocumentId = nextReconDocId,
                    pageNumber = pageNumber,
                    bootstrapStartedAt = bootstrapStartedAt,
                    catchupWatermark = catchupWatermark,
                    resumeUpdatedAtMillis = null,
                    resumeTimestampSeconds = null,
                    resumeTimestampNanos = null,
                    minDeferredTimestamp = null,
                    hasUntimestampedDeferral = false,
                    accumulatedMaxServerTimestamp = accumulatedMaxServerTs,
                    maxTimestampBeforeDeferred = accumulatedMaxServerTs,
                    sawAnyServerConfirmedDocuments = sawAnyServerConfirmedDocs,
                    expectedUntimestampedCount = expectedUntimestampedCount,
                    checkpointVersion = checkpointVersion,
                    updatedAt = System.currentTimeMillis(),
                  )
                },
                ioScope = ioScope,
                onOrdersApplied = onOrdersApplied,
              )
              lastDocumentId = nextReconDocId
              liveReconCursor = reconPage.nextCursor
              logSyncBatchTelemetry(
                syncMode = SyncMode.DELTA,
                readsCount = reconReads.toLong(),
                collection = collection.telemetryName,
              )
            }
          }
        }

        // Atomic finalization when reconciliation scan was skipped (0 remaining untimestamped docs)
        if (!abortedFromCache && resumeStatus != BootstrapProgressStatus.COMPLETED) {
          val finalCursorToPromote = listOfNotNull(accumulatedMaxServerTs, catchupWatermark).maxOrNull() ?: 0L
          applyRemoteRecordsBatch(
            shopId = shopId,
            deviceId = deviceId,
            collection = collection,
            records = emptyList(),
            serverUpdatedAtById = emptyMap(),
            confirmEmptyCursor = true,
            onCursorDecision = { _, _ -> finalCursorToPromote },
            bootstrapCheckpointBuilder = { _, _ ->
              checkpointVersion += 1L
              SyncBootstrapProgressEntity(
                deviceId = deviceId,
                shopId = shopId,
                collection = collectionName,
                strategy = strategy.name,
                status = BootstrapProgressStatus.COMPLETED,
                lastDocumentId = lastDocumentId,
                pageNumber = pageNumber,
                bootstrapStartedAt = bootstrapStartedAt,
                catchupWatermark = catchupWatermark,
                resumeUpdatedAtMillis = null,
                resumeTimestampSeconds = null,
                resumeTimestampNanos = null,
                minDeferredTimestamp = null,
                hasUntimestampedDeferral = false,
                accumulatedMaxServerTimestamp = finalCursorToPromote,
                maxTimestampBeforeDeferred = finalCursorToPromote,
                sawAnyServerConfirmedDocuments = sawAnyServerConfirmedDocs,
                expectedUntimestampedCount = expectedUntimestampedCount,
                checkpointVersion = checkpointVersion,
                updatedAt = System.currentTimeMillis(),
              )
            },
            ioScope = ioScope,
            onOrdersApplied = onOrdersApplied,
          )
        }
      }
    }

    if (abortedFromCache) {
      null
    } else {
      deviceSyncDao.getSyncMetadata(deviceId).cursorFor(collection)
    }
  }

  private fun observeRemoteCollection(
    shopId: String,
    deviceId: String,
    collection: SyncCollection,
    ioScope: CoroutineScope,
    waitForParentReady: CompletableDeferred<Unit>? = null,
    signalReady: CompletableDeferred<Unit>? = null,
    onOrdersApplied: (suspend () -> Unit)? = null,
  ) {
    val path = "shops/$shopId/${collection.firestoreName}"
    val collectionRef = db.collection("shops").document(shopId).collection(collection.firestoreName)
    ioScope.launch {
      try {
        // Wait if a manual pull/bootstrap is already active so we don't duplicate collection scans
        while (isActive && isPullActive.get()) {
          delay(250L)
        }
        waitForParentReady?.await()
        if (!isActive) return@launch

        var savedCursor = deviceSyncRepository.ensureSyncMetadataForDevice(deviceId, shopId).cursorFor(collection)
        if (savedCursor == null) {
          var bootstrapRetryAttempt = 0
          // Durable, resumable paginated one-time bootstrap with server-count strategy detection & catch-up phase
          while (isActive && savedCursor == null) {
            connectivityMonitor.isOnline.first { it }
            if (isPullActive.get()) {
              delay(250L)
              savedCursor = deviceSyncDao.getSyncMetadata(deviceId).cursorFor(collection)
              continue
            }
            val bootstrapped = runCatching {
              runCollectionBootstrap(
                shopId = shopId,
                deviceId = deviceId,
                collection = collection,
                ioScope = ioScope,
                onOrdersApplied = onOrdersApplied,
              )
            }.onFailure { error ->
              val firestoreError = generateSequence(error) { it.cause }
                .filterIsInstance<FirebaseFirestoreException>()
                .firstOrNull()
              if (firestoreError == null && error is CancellationException) throw error
              if (authSessionProvider.currentUser != null) {
                handleFirestoreError(firestoreError ?: error, OperationType.LIST, path)
              }
            }.getOrNull()

            if (bootstrapped != null) {
              savedCursor = bootstrapped
              bootstrapRetryAttempt = 0
            } else {
              bootstrapRetryAttempt += 1
              val retryDelay = (BOOTSTRAP_RETRY_DELAY_MS * (1L shl (bootstrapRetryAttempt - 1).coerceAtMost(4)))
                .coerceAtMost(MAX_LISTENER_RETRY_DELAY_MS)
              delay(retryDelay)
            }
          }
        }

        if (!isActive) return@launch
        var activeCursor = savedCursor ?: return@launch
        var retryAttempt = 0
        while (isActive) {
          connectivityMonitor.isOnline.first { it }
          if (!isActive) break
          activeCursor = deviceSyncDao.getSyncMetadata(deviceId).cursorFor(collection) ?: activeCursor
          val query = DeltaSyncPlanner.buildDeltaQuery(collectionRef, activeCursor)
          var initialProcessed = false
          var terminalPermissionError = false
          var failedListener = false
          markListenerActive(collection, active = true)
          try {
            query.snapshots()
              .onEach { snap ->
                retryAttempt = 0
                val isFromCache = snap.metadata.isFromCache
                val isInitial = !initialProcessed
                initialProcessed = true
                val docs = if (isInitial) {
                  snap.documents
                } else {
                  snap.documentChanges
                    .asSequence()
                    .filter { it.type != DocumentChange.Type.REMOVED }
                    .map { it.document }
                    .filter { isFromCache || !it.metadata.hasPendingWrites() }
                    .toList()
                }
                if (!isFromCache) {
                  val serverReads = if (isInitial) snap.documents.size.coerceAtLeast(1) else docs.size
                  if (serverReads > 0) {
                    recordCollectionReads(deviceId, collection, serverReads)
                  }
                }
                if (docs.isNotEmpty()) {
                  val localShopId = shopRepository.ensureDefaultShop().shopId
                  val records = docs.mapNotNull { it.toRemoteSyncRecord(collection, localShopId) }
                  val serverMap = records.serverTimestampMap()
                  applyRemoteRecordsBatch(
                    shopId = shopId,
                    deviceId = deviceId,
                    collection = collection,
                    records = records,
                    serverUpdatedAtById = serverMap,
                    confirmEmptyCursor = !isFromCache && isInitial,
                    onCursorDecision = if (isFromCache) ({ _, _ -> null }) else null,
                    bootstrapCheckpointBuilder = null,
                    ioScope = ioScope,
                    onOrdersApplied = onOrdersApplied,
                  )
                  if (!isFromCache) {
                    val telemetryReads = if (isInitial) docs.size.coerceAtLeast(1) else docs.size
                    logSyncBatchTelemetry(
                      syncMode = SyncMode.DELTA,
                      readsCount = telemetryReads.toLong(),
                      collection = collection.telemetryName,
                    )
                  }
                } else if (isInitial && !isFromCache) {
                  logSyncBatchTelemetry(
                    syncMode = SyncMode.DELTA,
                    readsCount = 1L,
                    collection = collection.telemetryName,
                  )
                }
                signalReady?.complete(Unit)
              }
              .flowOn(Dispatchers.IO)
              .catch { error ->
                val firestoreError = generateSequence(error) { it.cause }
                  .filterIsInstance<FirebaseFirestoreException>()
                  .firstOrNull()
                if (firestoreError == null && error is CancellationException) throw error
                failedListener = true
                if (firestoreError?.code == FirebaseFirestoreException.Code.PERMISSION_DENIED ||
                  firestoreError?.code == FirebaseFirestoreException.Code.UNAUTHENTICATED
                ) {
                  terminalPermissionError = true
                }
                if (authSessionProvider.currentUser != null) {
                  handleFirestoreError(firestoreError ?: error, OperationType.LIST, path)
                }
              }
              .collect {}
          } finally {
            markListenerActive(collection, active = false)
          }
          if (!isActive || terminalPermissionError || !failedListener) break
          signalReady?.complete(Unit)
          retryAttempt += 1
          val retryDelay = (BOOTSTRAP_RETRY_DELAY_MS * (1L shl (retryAttempt - 1).coerceAtMost(4)))
            .coerceAtMost(MAX_LISTENER_RETRY_DELAY_MS)
          delay(retryDelay)
        }
      } finally {
        signalReady?.complete(Unit)
      }
    }
  }

  private suspend fun fetchMissingCustomers(
    remoteShopId: String,
    localShopId: String,
    deviceId: String,
    customerIds: List<String>,
    onServerReads: ((Int) -> Unit)? = null,
  ): MissingParentFetchResult<CustomerEntity> {
    if (customerIds.isEmpty()) {
      return MissingParentFetchResult(isAuthoritative = true)
    }
    val distinctIds = customerIds.distinct()
    val cachedMissing = distinctIds.filter { it in confirmedMissingCustomerIdsCache }.toHashSet()
    val toQuery = distinctIds.filter { it !in cachedMissing }
    if (toQuery.isEmpty()) {
      return MissingParentFetchResult(
        fetched = emptyList(),
        confirmedMissingIds = cachedMissing,
        isAuthoritative = true,
      )
    }

    val serverReads = AtomicInteger(0)
    val confirmedMissing = HashSet<String>(cachedMissing)
    val allChunksAuthoritative = AtomicBoolean(true)

    val chunkResults = coroutineScope {
      toQuery.chunked(FIRESTORE_WHERE_IN_LIMIT).map { chunk ->
        async {
          runCatching {
            withTimeout(PARENT_FETCH_TIMEOUT_MS) {
              val batch = deferredDocumentFetcher.fetchByDocumentIds(
                remoteShopId = remoteShopId,
                localShopId = localShopId,
                collection = SyncCollection.CUSTOMERS,
                documentIds = chunk,
              )
              if (batch.isFromCache) {
                allChunksAuthoritative.set(false)
              } else {
                val readCount = batch.rawDocumentCount.coerceAtLeast(1)
                serverReads.addAndGet(readCount)
                val returnedIds = batch.returnedIds
                chunk.filterTo(confirmedMissing) { it !in returnedIds }
              }
              batch.records.filterIsInstance<RemoteSyncRecord.Customer>().map { it.entity }
            }
          }.getOrElse { error ->
            if (error is CancellationException) throw error
            allChunksAuthoritative.set(false)
            emptyList()
          }
        }
      }.awaitAll()
    }

    val fetched = chunkResults.flatten()
    if (fetched.isNotEmpty()) {
      confirmedMissingCustomerIdsCache.removeAll(fetched.map { it.customerId }.toSet())
    }
    if (allChunksAuthoritative.get() && confirmedMissing.isNotEmpty()) {
      confirmedMissingCustomerIdsCache.addAll(confirmedMissing)
    }

    val totalReads = serverReads.get()
    if (totalReads > 0) {
      if (onServerReads != null) {
        onServerReads(totalReads)
      } else {
        recordCollectionReads(deviceId, SyncCollection.CUSTOMERS, totalReads)
        logSyncBatchTelemetry(
          syncMode = SyncMode.DELTA,
          readsCount = totalReads.toLong(),
          collection = SyncCollection.CUSTOMERS.telemetryName,
        )
      }
    }
    return MissingParentFetchResult(
      fetched = fetched,
      confirmedMissingIds = if (allChunksAuthoritative.get()) confirmedMissing else emptySet(),
      isAuthoritative = allChunksAuthoritative.get(),
    )
  }

  private suspend fun fetchMissingOrders(
    remoteShopId: String,
    localShopId: String,
    deviceId: String,
    orderIds: List<String>,
    onServerReads: ((Int) -> Unit)? = null,
  ): MissingParentFetchResult<OrderEntity> {
    if (orderIds.isEmpty()) {
      return MissingParentFetchResult(isAuthoritative = true)
    }
    val distinctIds = orderIds.distinct()
    val cachedMissing = distinctIds.filter { it in confirmedMissingOrderIdsCache }.toHashSet()
    val toQuery = distinctIds.filter { it !in cachedMissing }
    if (toQuery.isEmpty()) {
      return MissingParentFetchResult(
        fetched = emptyList(),
        confirmedMissingIds = cachedMissing,
        isAuthoritative = true,
      )
    }

    val serverReads = AtomicInteger(0)
    val confirmedMissing = HashSet<String>(cachedMissing)
    val allChunksAuthoritative = AtomicBoolean(true)

    val chunkResults = coroutineScope {
      toQuery.chunked(FIRESTORE_WHERE_IN_LIMIT).map { chunk ->
        async {
          runCatching {
            withTimeout(PARENT_FETCH_TIMEOUT_MS) {
              val batch = deferredDocumentFetcher.fetchByDocumentIds(
                remoteShopId = remoteShopId,
                localShopId = localShopId,
                collection = SyncCollection.ORDERS,
                documentIds = chunk,
              )
              if (batch.isFromCache) {
                allChunksAuthoritative.set(false)
              } else {
                val readCount = batch.rawDocumentCount.coerceAtLeast(1)
                serverReads.addAndGet(readCount)
                val returnedIds = batch.returnedIds
                chunk.filterTo(confirmedMissing) { it !in returnedIds }
              }
              batch.records.filterIsInstance<RemoteSyncRecord.Order>().map { it.entity }
            }
          }.getOrElse { error ->
            if (error is CancellationException) throw error
            allChunksAuthoritative.set(false)
            emptyList()
          }
        }
      }.awaitAll()
    }

    val fetched = chunkResults.flatten()
    if (fetched.isNotEmpty()) {
      confirmedMissingOrderIdsCache.removeAll(fetched.map { it.orderId }.toSet())
    }
    if (allChunksAuthoritative.get() && confirmedMissing.isNotEmpty()) {
      confirmedMissingOrderIdsCache.addAll(confirmedMissing)
    }

    val totalReads = serverReads.get()
    if (totalReads > 0) {
      if (onServerReads != null) {
        onServerReads(totalReads)
      } else {
        recordCollectionReads(deviceId, SyncCollection.ORDERS, totalReads)
        logSyncBatchTelemetry(
          syncMode = SyncMode.DELTA,
          readsCount = totalReads.toLong(),
          collection = SyncCollection.ORDERS.telemetryName,
        )
      }
    }
    return MissingParentFetchResult(
      fetched = fetched,
      confirmedMissingIds = if (allChunksAuthoritative.get()) confirmedMissing else emptySet(),
      isAuthoritative = allChunksAuthoritative.get(),
    )
  }

  private suspend fun tryEnsureOrderNumberReservationBlock(
    uid: String,
    deviceId: String,
    tracker: SyncRunTracker? = null,
  ): String? {
    return try {
      ensureOrderNumberReservationBlock(uid, deviceId, tracker)
      null
    } catch (e: TimeoutCancellationException) {
      Log.w("SyncEngine", "Order number block check timed out; continuing outbox sync: ${e.message}")
      "Order number reservation timed out (${e.message ?: "slow network"}). Will retry automatically."
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      Log.w("SyncEngine", "Order number block reservation failed; continuing outbox sync: ${e.message}")
      formatPushError(e)
    }
  }

  private suspend fun ensureOrderNumberReservationBlock(
    uid: String,
    deviceId: String,
    tracker: SyncRunTracker? = null,
  ) {
    val existingActive = deviceSyncDao.getActiveReservationsForDevice(deviceId)
    val remaining = existingActive.sumOf { (it.endNumber - it.nextAvailableNumber + 1).coerceAtLeast(0) }
    if (remaining >= MIN_NUMBER_BUFFER) return

    val remoteResSnap = withTimeout(RESERVATION_TIMEOUT_MS) {
      db.collection("shops").document(uid).collection("order_reservations")
        .whereEqualTo("deviceId", deviceId)
        .get()
        .await()
    }
    if (!remoteResSnap.metadata.isFromCache) {
      val readCount = remoteResSnap.documents.size.coerceAtLeast(1)
      if (tracker != null) {
        tracker.recordOutsideRead(
          SyncOutsideReadSources.RESERVATION_PRECHECK_QUERY,
          readCount,
        )
      } else {
        recordCollectionReads(deviceId, SyncCollection.RESERVATIONS, readCount)
      }
    }
    val remoteList = remoteResSnap.toObjects(
      OrderReservationDoc::class.java,
      DocumentSnapshot.ServerTimestampBehavior.ESTIMATE,
    ).map { it.toLocalEntity() }
    remoteApplier.applyRemoteReservations(remoteList)

    val refreshedActive = deviceSyncDao.getActiveReservationsForDevice(deviceId)
    val refreshedRemaining = refreshedActive.sumOf { (it.endNumber - it.nextAvailableNumber + 1).coerceAtLeast(0) }
    if (refreshedRemaining < MIN_NUMBER_BUFFER) {
      reserveBlockTransaction(uid, deviceId, tracker)
    }
  }

  private suspend fun reserveBlockTransaction(
    uid: String,
    deviceId: String,
    tracker: SyncRunTracker? = null,
  ): OrderNumberReservationEntity {
    val shopRef = db.collection("shops").document(uid)
    val reservationId = UUID.randomUUID().toString()
    val resRef = shopRef.collection("order_reservations").document(reservationId)
    val txReads = AtomicInteger(0)

    val (startNum, endNum) = withTimeout(RESERVATION_TIMEOUT_MS) {
      db.runTransaction { tx ->
        val shopSnap = tx.get(shopRef)
        if (!shopSnap.metadata.isFromCache) {
          txReads.incrementAndGet()
        }
        val currentNext = (shopSnap.getLong("nextOrderNumber") ?: 1001L).coerceAtLeast(1001L)
        val start = currentNext
        val end = start + ORDER_BLOCK_SIZE - 1L
        tx.update(
          shopRef,
          mapOf(
            "nextOrderNumber" to (end + 1L),
            "updatedAt" to FieldValue.serverTimestamp(),
          ),
        )
        tx.set(
          resRef,
          mapOf(
            "ownerUid" to uid,
            "deviceId" to deviceId,
            "startNumber" to start,
            "endNumber" to end,
            "createdAt" to FieldValue.serverTimestamp(),
            "updatedAt" to FieldValue.serverTimestamp(),
          ),
        )
        start.toInt() to end.toInt()
      }.await()
    }
    recordOutsideReads(
      deviceId = deviceId,
      source = SyncOutsideReadSources.RESERVATION_SHOP_TX,
      count = txReads.get(),
      tracker = tracker,
    )

    return deviceSyncRepository.addOrderNumberReservation(
      deviceId = deviceId,
      startNumber = startNum,
      endNumber = endNum,
      reservationId = reservationId,
    )
  }

  private data class OutboxProcessStats(
    val pushed: Int = 0,
    val conflicts: Int = 0,
    val failed: Int = 0,
    val latestError: String? = null,
  )

  private sealed interface OutboxPushOutcome {
    data class Succeeded(val event: SyncOutboxEntity) : OutboxPushOutcome
    data class Conflicted(val event: SyncOutboxEntity) : OutboxPushOutcome
    data class Failed(val event: SyncOutboxEntity, val error: String) : OutboxPushOutcome
  }

  private suspend fun processOutbox(
    uid: String,
    localDeviceId: String,
    userRole: String = ShopUserRole.OWNER.name,
    tracker: SyncRunTracker? = null,
  ): OutboxProcessStats {
    var pushed = 0
    var conflicts = 0
    var failed = 0
    var latestError: String? = null
    var wroteOrderSyncLogs = false
    val attemptedEventIds = HashSet<String>()

    val syncedEntities = LinkedHashSet<Pair<SyncEntityType, String>>()
    while (connectivityMonitor.isOnline.value) {
      val ready = outboxDao.getReadyEvents(System.currentTimeMillis(), OUTBOX_BATCH_FETCH_SIZE)
        .filter { it.eventId !in attemptedEventIds }
      if (ready.isEmpty()) break

      val tiers = ready
        .sortedWith(compareBy({ dependencyPriority(it.entityType) }, { it.createdAt }))
        .groupBy { dependencyPriority(it.entityType) }
        .toSortedMap()

      for ((priority, tierEvents) in tiers) {
        if (!connectivityMonitor.isOnline.value) break

        // Coalesce multiple active events for the same entityId so only the latest snapshot is pushed sequentially
        val latestPerEntity = ArrayList<SyncOutboxEntity>()
        for ((_, entityGroup) in tierEvents.groupBy { it.entityId }) {
          val sorted = entityGroup.sortedBy { it.createdAt }
          attemptedEventIds.addAll(sorted.map { it.eventId })
          latestPerEntity.add(sorted.last())
        }

        val blockedParentIds: Set<String> = when (priority) {
          dependencyPriority(SyncEntityType.MEASUREMENT),
          dependencyPriority(SyncEntityType.ORDER) ->
            outboxDao.getEntityIdsWithUnresolvedCreate(SyncEntityType.CUSTOMER).toHashSet()
          dependencyPriority(SyncEntityType.PAYMENT) ->
            outboxDao.getEntityIdsWithUnresolvedCreate(SyncEntityType.ORDER).toHashSet()
          else -> emptySet()
        }

        val unblockedEvents = if (blockedParentIds.isEmpty()) {
          latestPerEntity
        } else {
          val unblocked = ArrayList<SyncOutboxEntity>(latestPerEntity.size)
          val deferredFailedIds = ArrayList<String>()
          for (event in latestPerEntity) {
            val parentId = extractParentId(event)
            if (parentId != null && parentId in blockedParentIds) {
              if (event.syncStatus == SyncStatus.FAILED) {
                deferredFailedIds.add(event.eventId)
              }
            } else {
              unblocked.add(event)
            }
          }
          if (deferredFailedIds.isNotEmpty()) {
            outboxDao.resetToPendingBatch(deferredFailedIds)
          }
          unblocked
        }

        for (chunk in unblockedEvents.chunked(MAX_CONCURRENT_WRITES)) {
          if (!connectivityMonitor.isOnline.value) break
          val chunkIds = chunk.map { it.eventId }
          outboxDao.markInProgressBatch(chunkIds)

          val outcomes = try {
            coroutineScope {
              chunk.map { event ->
                async {
                  pushSingleEvent(uid, localDeviceId, userRole, event, tracker)
                }
              }.awaitAll()
            }
          } catch (e: CancellationException) {
            withContext(NonCancellable) {
              outboxDao.resetToPendingBatch(chunkIds)
            }
            throw e
          }

          for (outcome in outcomes) {
            when (outcome) {
              is OutboxPushOutcome.Succeeded -> {
                val ev = outcome.event
                outboxDao.markSyncedForEntityUpTo(ev.entityType, ev.entityId, ev.createdAt)
                if (outboxDao.countActiveForEntity(ev.entityType, ev.entityId) == 0) {
                  syncedEntities.add(ev.entityType to ev.entityId)
                }
                pushed += 1
                if (ev.entityType == SyncEntityType.ORDER || ev.entityType == SyncEntityType.PAYMENT) {
                  wroteOrderSyncLogs = true
                }
              }
              is OutboxPushOutcome.Conflicted -> {
                conflicts += 1
                if (outcome.event.entityType == SyncEntityType.ORDER) {
                  wroteOrderSyncLogs = true
                }
              }
              is OutboxPushOutcome.Failed -> {
                val ev = outcome.event
                val nextRetryAt = System.currentTimeMillis() + ConflictResolver.computeBackoffMillis(ev.retryCount)
                outboxDao.markRetry(
                  eventId = ev.eventId,
                  nextRetryAt = nextRetryAt,
                  error = outcome.error,
                )
                failed += 1
                latestError = outcome.error
                if (isOfflineSyncError(outcome.error)) {
                  connectivityMonitor.refresh()
                }
                if (ev.entityType == SyncEntityType.ORDER || ev.entityType == SyncEntityType.PAYMENT) {
                  logOrderOrPaymentFailure(ev, localDeviceId, outcome.error)
                  wroteOrderSyncLogs = true
                }
              }
            }
          }
        }
      }
    }
    if (wroteOrderSyncLogs) {
      orderSyncLogDao.pruneExcessLogs()
    }
    if (syncedEntities.isNotEmpty() && connectivityMonitor.isOnline.value) {
      val localShopId = shopRepository.ensureDefaultShop().shopId
      for ((entityType, entityId) in syncedEntities) {
        deferredRetryCoordinator.onOutboxSynced(
          remoteShopId = uid,
          localShopId = localShopId,
          deviceId = localDeviceId,
          entityType = entityType,
          entityId = entityId,
        )
      }
    }
    return OutboxProcessStats(
      pushed = pushed,
      conflicts = conflicts,
      failed = failed,
      latestError = latestError,
    )
  }

  private fun extractParentId(event: SyncOutboxEntity): String? = runCatching {
    when (event.entityType) {
      SyncEntityType.MEASUREMENT -> json.decodeFromString<MeasurementEntity>(event.payloadJson).customerId
      SyncEntityType.ORDER -> json.decodeFromString<OrderEntity>(event.payloadJson).customerId
      SyncEntityType.PAYMENT -> json.decodeFromString<PaymentEntity>(event.payloadJson).orderId
      else -> null
    }
  }.getOrNull()

  private suspend fun pushSingleEvent(
    uid: String,
    localDeviceId: String,
    userRole: String,
    event: SyncOutboxEntity,
    tracker: SyncRunTracker? = null,
  ): OutboxPushOutcome {
    val path = "shops/$uid"
    return try {
      when (event.entityType) {
        SyncEntityType.SHOP -> {
          if (userRole == ShopUserRole.OWNER.name) pushShopEvent(uid, localDeviceId, event, tracker)
          OutboxPushOutcome.Succeeded(event)
        }
        SyncEntityType.CUSTOMER -> {
          if (pushCustomerEvent(uid, localDeviceId, event, tracker)) {
            OutboxPushOutcome.Conflicted(event)
          } else {
            OutboxPushOutcome.Succeeded(event)
          }
        }
        SyncEntityType.MEASUREMENT -> {
          if (pushMeasurementEvent(uid, localDeviceId, event, tracker)) {
            OutboxPushOutcome.Conflicted(event)
          } else {
            OutboxPushOutcome.Succeeded(event)
          }
        }
        SyncEntityType.ORDER -> {
          if (pushOrderEvent(uid, localDeviceId, event, tracker)) {
            OutboxPushOutcome.Conflicted(event)
          } else {
            OutboxPushOutcome.Succeeded(event)
          }
        }
        SyncEntityType.PAYMENT -> {
          pushPaymentEvent(uid, localDeviceId, event, tracker)
          OutboxPushOutcome.Succeeded(event)
        }
        SyncEntityType.DEVICE_CONFIG, SyncEntityType.ORDER_RESERVATION ->
          OutboxPushOutcome.Succeeded(event)
      }
    } catch (e: TimeoutCancellationException) {
      handleFirestoreError(e, OperationType.WRITE, "$path/${event.entityType.name.lowercase()}/${event.entityId}")
      OutboxPushOutcome.Failed(
        event = event,
        error = "Upload timed out; retrying automatically.",
      )
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      handleFirestoreError(e, OperationType.WRITE, "$path/${event.entityType.name.lowercase()}/${event.entityId}")
      OutboxPushOutcome.Failed(
        event = event,
        error = formatPushError(e),
      )
    }
  }

  private fun formatPushError(e: Exception): String {
    val fsEx = generateSequence<Throwable>(e) { it.cause }
      .filterIsInstance<FirebaseFirestoreException>()
      .firstOrNull()
    return if (fsEx != null) {
      val detail = fsEx.localizedMessage ?: fsEx.message ?: "Firestore write rejected"
      "[${fsEx.code.name}] $detail"
    } else {
      e.localizedMessage ?: e.message ?: "Push failed"
    }
  }

  private suspend fun pushShopEvent(
    uid: String,
    localDeviceId: String,
    event: SyncOutboxEntity,
    tracker: SyncRunTracker? = null,
  ) {
    val shop = json.decodeFromString<ShopEntity>(event.payloadJson)
    val docRef = db.collection("shops").document(uid)
    withTimeout(WRITE_TIMEOUT_MS) {
      val snap = docRef.get().await()
      if (!snap.metadata.isFromCache) {
        recordOutsideReads(localDeviceId, SyncOutsideReadSources.OUTBOX_CONFLICT_CHECKS, 1, tracker)
      }
      if (snap.exists()) {
        docRef.update(
          mapOf(
            "shopName" to shop.shopName.trim().take(80).ifEmpty { "Darzi Ledger" },
            "contactNumber" to shop.contactNumber.trim().take(25),
            "email" to shop.email.trim().take(120),
            "version" to shop.version.coerceAtLeast(1L),
            "updatedAt" to FieldValue.serverTimestamp(),
          ),
        ).await()
      } else {
        docRef.set(
          mapOf(
            "ownerUid" to uid,
            "shopName" to shop.shopName.trim().take(80).ifEmpty { "Darzi Ledger" },
            "contactNumber" to shop.contactNumber.trim().take(25),
            "email" to shop.email.trim().take(120),
            "nextOrderNumber" to 1001L,
            "version" to shop.version.coerceAtLeast(1L),
            "createdAt" to FieldValue.serverTimestamp(),
            "updatedAt" to FieldValue.serverTimestamp(),
          ),
        ).await()
      }
    }
  }

  private suspend fun pushCustomerEvent(
    uid: String,
    localDeviceId: String,
    event: SyncOutboxEntity,
    tracker: SyncRunTracker? = null,
  ): Boolean {
    val decoded = json.decodeFromString<CustomerEntity>(event.payloadJson)
    val local = if (decoded.lastModifiedByDevice != localDeviceId) {
      decoded.copy(lastModifiedByDevice = localDeviceId)
    } else {
      decoded
    }
    val docRef = db.collection("shops").document(uid).collection("customers").document(local.customerId)
    val remoteSnap = withTimeout(WRITE_TIMEOUT_MS) { docRef.get().await() }
    if (!remoteSnap.metadata.isFromCache) {
      recordOutsideReads(localDeviceId, SyncOutsideReadSources.OUTBOX_CONFLICT_CHECKS, 1, tracker)
    }

    if (!remoteSnap.exists()) {
      withTimeout(WRITE_TIMEOUT_MS) {
        docRef.set(SyncMappers.customerToCreateMap(uid, local)).await()
      }
      return false
    }

    val remoteDoc = remoteSnap.toObject(CustomerDoc::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
    if (remoteDoc != null && ConflictResolver.hasConcurrentUpdateConflict(
        localVersion = local.version,
        localDeviceId = localDeviceId,
        remoteVersion = remoteDoc.version,
        remoteDeviceId = remoteDoc.lastModifiedByDevice,
      )
    ) {
      val conflict = ConflictResolver.createCustomerConflict(
        local = local,
        remote = remoteDoc.toLocalEntity(local.shopId),
      )
      deviceSyncDao.upsertConflict(conflict)
      outboxDao.markConflict(event.eventId, "Customer edited concurrently on another device.")
      return true
    }

    if (remoteDoc != null && remoteDoc.lastModifiedByDevice == localDeviceId && remoteDoc.version > local.version) {
      return false
    }

    withTimeout(WRITE_TIMEOUT_MS) {
      docRef.update(SyncMappers.customerToUpdateMap(local)).await()
    }
    return false
  }

  private suspend fun pushMeasurementEvent(
    uid: String,
    localDeviceId: String,
    event: SyncOutboxEntity,
    tracker: SyncRunTracker? = null,
  ): Boolean {
    val decoded = json.decodeFromString<MeasurementEntity>(event.payloadJson)
    val local = if (decoded.lastModifiedByDevice != localDeviceId) {
      decoded.copy(lastModifiedByDevice = localDeviceId)
    } else {
      decoded
    }
    val docRef = db.collection("shops").document(uid).collection("measurements").document(local.measurementId)
    val remoteSnap = withTimeout(WRITE_TIMEOUT_MS) { docRef.get().await() }
    if (!remoteSnap.metadata.isFromCache) {
      recordOutsideReads(localDeviceId, SyncOutsideReadSources.OUTBOX_CONFLICT_CHECKS, 1, tracker)
    }

    if (!remoteSnap.exists()) {
      withTimeout(WRITE_TIMEOUT_MS) {
        docRef.set(SyncMappers.measurementToCreateMap(uid, local)).await()
      }
      return false
    }

    val remoteDoc = remoteSnap.toObject(MeasurementDoc::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
    if (remoteDoc != null && ConflictResolver.hasConcurrentUpdateConflict(
        localVersion = local.version,
        localDeviceId = localDeviceId,
        remoteVersion = remoteDoc.version,
        remoteDeviceId = remoteDoc.lastModifiedByDevice,
      )
    ) {
      val conflict = ConflictResolver.createMeasurementConflict(
        local = local,
        remote = remoteDoc.toLocalEntity(),
      )
      deviceSyncDao.upsertConflict(conflict)
      outboxDao.markConflict(event.eventId, "Measurement edited concurrently on another device.")
      return true
    }

    if (remoteDoc != null && remoteDoc.lastModifiedByDevice == localDeviceId && remoteDoc.version > local.version) {
      return false
    }

    withTimeout(WRITE_TIMEOUT_MS) {
      docRef.update(SyncMappers.measurementToUpdateMap(local)).await()
    }
    return false
  }

  private suspend fun pushOrderEvent(
    uid: String,
    localDeviceId: String,
    event: SyncOutboxEntity,
    tracker: SyncRunTracker? = null,
  ): Boolean {
    val decoded = json.decodeFromString<OrderEntity>(event.payloadJson)
    val local = if (decoded.lastModifiedByDevice != localDeviceId) {
      decoded.copy(lastModifiedByDevice = localDeviceId)
    } else {
      decoded
    }
    val logOp = resolveOrderLogOperation(event, local)
    recordOrderSyncLog(
      orderId = local.orderId,
      orderNumber = local.orderNumber,
      operation = logOp,
      status = OrderSyncLogStatus.ATTEMPTING,
      summary = "Syncing v${local.version} (${local.orderStatus.name}, ${local.paymentStatus.name}, deleted=${local.isDeleted}) to cloud",
      deviceId = localDeviceId,
      orderVersion = local.version,
    )

    val docRef = db.collection("shops").document(uid).collection("orders").document(local.orderId)
    val remoteSnap = withTimeout(WRITE_TIMEOUT_MS) { docRef.get().await() }
    if (!remoteSnap.metadata.isFromCache) {
      recordOutsideReads(localDeviceId, SyncOutsideReadSources.OUTBOX_CONFLICT_CHECKS, 1, tracker)
    }

    if (!remoteSnap.exists()) {
      withTimeout(WRITE_TIMEOUT_MS) {
        docRef.set(SyncMappers.orderToCreateMap(uid, local)).await()
      }
      recordOrderSyncLog(
        orderId = local.orderId,
        orderNumber = local.orderNumber,
        operation = OrderSyncLogOperation.CREATE,
        status = OrderSyncLogStatus.SUCCEEDED,
        summary = "Created cloud order (${local.orderStatus.name}, ${local.paymentStatus.name}, Rs. ${local.paidAmountPkr}/${local.totalAmountPkr})",
        deviceId = localDeviceId,
        orderVersion = local.version,
      )
      return false
    }

    val remoteDoc = remoteSnap.toObject(OrderDoc::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
    if (remoteDoc != null && ConflictResolver.hasConcurrentUpdateConflict(
        localVersion = local.version,
        localDeviceId = localDeviceId,
        remoteVersion = remoteDoc.version,
        remoteDeviceId = remoteDoc.lastModifiedByDevice,
      )
    ) {
      val conflict = ConflictResolver.createOrderConflict(
        local = local,
        remote = remoteDoc.toLocalEntity(local.shopId),
      )
      deviceSyncDao.upsertConflict(conflict)
      outboxDao.markConflict(event.eventId, "Order edited concurrently on another device.")
      recordOrderSyncLog(
        orderId = local.orderId,
        orderNumber = local.orderNumber,
        operation = logOp,
        status = OrderSyncLogStatus.CONFLICT,
        summary = "Conflict detected: local v${local.version} vs cloud v${remoteDoc.version}",
        errorMessage = "Edited concurrently on device ${remoteDoc.lastModifiedByDevice}",
        deviceId = localDeviceId,
        orderVersion = local.version,
      )
      return true
    }

    if (remoteDoc == null) {
      withTimeout(WRITE_TIMEOUT_MS) {
        docRef.update(
          SyncMappers.orderDetailsUpdateMap(
            entity = local,
            includeOrderNumber = local.orderNumber != null,
          ),
        ).await()
      }
      recordOrderSyncLog(
        orderId = local.orderId,
        orderNumber = local.orderNumber,
        operation = logOp,
        status = OrderSyncLogStatus.SUCCEEDED,
        summary = "Synced order details (${local.orderStatus.name}, deleted=${local.isDeleted})",
        deviceId = localDeviceId,
        orderVersion = local.version,
      )
      return false
    }

    if (remoteDoc.lastModifiedByDevice == localDeviceId && remoteDoc.version > local.version) {
      recordOrderSyncLog(
        orderId = local.orderId,
        orderNumber = local.orderNumber,
        operation = logOp,
        status = OrderSyncLogStatus.SKIPPED,
        summary = "Skipped stale local v${local.version}; cloud already has v${remoteDoc.version} from this device",
        deviceId = localDeviceId,
        orderVersion = local.version,
      )
      return false
    }

    val remotePaid = remoteDoc.paidAmountPkr
    val remoteStatus = remoteDoc.orderStatus
    val remoteNotes = remoteDoc.notes
    val remoteNumber = remoteDoc.orderNumber?.toInt()
    val remoteSuitCount = remoteDoc.suitCount.toInt()
    val remoteDeliveryDate = remoteDoc.deliveryDateMillis

    val paymentChanged = local.paidAmountPkr != remotePaid ||
      local.remainingAmountPkr != remoteDoc.remainingAmountPkr ||
      local.paymentStatus.name != remoteDoc.paymentStatus
    val detailsChanged = local.orderStatus.name != remoteStatus ||
      local.notes != remoteNotes ||
      local.suitCount != remoteSuitCount ||
      local.deliveryDate != remoteDeliveryDate ||
      local.isDeleted != remoteDoc.deleted ||
      (local.orderNumber != null && remoteNumber == null)

    val pushedActions = ArrayList<String>(2)
    withTimeout(WRITE_TIMEOUT_MS) {
      if (paymentChanged) {
        docRef.update(SyncMappers.orderPaymentUpdateMap(local)).await()
        pushedActions.add("payment=${local.paymentStatus.name} (Rs. ${local.paidAmountPkr}/${local.totalAmountPkr})")
      }
      if (detailsChanged || !paymentChanged) {
        docRef.update(
          SyncMappers.orderDetailsUpdateMap(
            entity = local,
            includeOrderNumber = local.orderNumber != null && remoteNumber == null,
          ),
        ).await()
        val detailLabel = buildString {
          append("status=${local.orderStatus.name}")
          if (local.isDeleted) append(", deleted=true")
          if (local.orderNumber != null && remoteNumber == null) append(", #${local.orderNumber}")
        }
        pushedActions.add(detailLabel)
      }
    }
    recordOrderSyncLog(
      orderId = local.orderId,
      orderNumber = local.orderNumber,
      operation = logOp,
      status = OrderSyncLogStatus.SUCCEEDED,
      summary = "Synced to cloud: ${pushedActions.joinToString("; ")}",
      deviceId = localDeviceId,
      orderVersion = local.version,
    )
    return false
  }

  private suspend fun pushPaymentEvent(
    uid: String,
    localDeviceId: String,
    event: SyncOutboxEntity,
    tracker: SyncRunTracker? = null,
  ) {
    val decoded = json.decodeFromString<PaymentEntity>(event.payloadJson)
    val local = if (decoded.deviceId != localDeviceId) {
      decoded.copy(deviceId = localDeviceId)
    } else {
      decoded
    }
    val docRef = db.collection("shops").document(uid).collection("payments").document(local.paymentId)
    withTimeout(WRITE_TIMEOUT_MS) {
      val existing = docRef.get().await()
      if (!existing.metadata.isFromCache) {
        recordOutsideReads(localDeviceId, SyncOutsideReadSources.OUTBOX_CONFLICT_CHECKS, 1, tracker)
      }
      if (!existing.exists()) {
        docRef.set(SyncMappers.paymentToCreateMap(uid, local)).await()
        val orderNum = orderDao.getById(local.orderId)?.orderNumber
        recordOrderSyncLog(
          orderId = local.orderId,
          orderNumber = orderNum,
          operation = OrderSyncLogOperation.PAYMENT,
          status = OrderSyncLogStatus.SUCCEEDED,
          summary = "Uploaded payment receipt Rs. ${local.amountPkr} (${local.paymentMethod.name})",
          deviceId = localDeviceId,
          orderVersion = 1L,
        )
      }
    }
  }

  private suspend fun logOrderOrPaymentFailure(
    event: SyncOutboxEntity,
    localDeviceId: String,
    error: String,
  ) {
    when (event.entityType) {
      SyncEntityType.ORDER -> {
        val order = runCatching { json.decodeFromString<OrderEntity>(event.payloadJson) }.getOrNull()
        recordOrderSyncLog(
          orderId = event.entityId,
          orderNumber = order?.orderNumber,
          operation = resolveOrderLogOperation(event, order),
          status = OrderSyncLogStatus.FAILED,
          summary = "Cloud push failed (retry #${event.retryCount + 1}) for ${order?.orderStatus?.name ?: "ORDER"}/${order?.paymentStatus?.name ?: ""}",
          errorMessage = error,
          deviceId = localDeviceId,
          orderVersion = order?.version ?: 1L,
        )
      }
      SyncEntityType.PAYMENT -> {
        val payment = runCatching { json.decodeFromString<PaymentEntity>(event.payloadJson) }.getOrNull()
        val order = payment?.let { orderDao.getById(it.orderId) }
        recordOrderSyncLog(
          orderId = payment?.orderId ?: event.entityId,
          orderNumber = order?.orderNumber,
          operation = OrderSyncLogOperation.PAYMENT,
          status = OrderSyncLogStatus.FAILED,
          summary = "Payment receipt push failed (retry #${event.retryCount + 1}) for Rs. ${payment?.amountPkr ?: 0}",
          errorMessage = error,
          deviceId = localDeviceId,
          orderVersion = order?.version ?: 1L,
        )
      }
      else -> Unit
    }
  }

  private fun resolveOrderLogOperation(event: SyncOutboxEntity, order: OrderEntity?): String = when {
    event.operation == SyncOperation.CREATE -> OrderSyncLogOperation.CREATE
    event.operation == SyncOperation.DELETE || order?.isDeleted == true -> OrderSyncLogOperation.DELETE
    else -> OrderSyncLogOperation.UPDATE
  }

  private suspend fun recordOrderSyncLog(
    orderId: String,
    orderNumber: Int?,
    operation: String,
    status: String,
    summary: String,
    errorMessage: String? = null,
    deviceId: String,
    orderVersion: Long,
  ) {
    orderSyncLogDao.insert(
      OrderSyncLogEntity(
        logId = UUID.randomUUID().toString(),
        orderId = orderId,
        orderNumber = orderNumber,
        operation = operation,
        status = status,
        summary = summary,
        errorMessage = errorMessage,
        deviceId = deviceId,
        orderVersion = orderVersion,
        timestamp = System.currentTimeMillis(),
      ),
    )
    runCatching {
      val label = orderNumber?.toString() ?: orderId
      val line = "[$status][$operation] order=$label v$orderVersion: $summary${if (errorMessage != null) " | error=$errorMessage" else ""}"
      if (status == OrderSyncLogStatus.FAILED || status == OrderSyncLogStatus.CONFLICT) {
        Log.e("OrderSyncLog", line)
      } else {
        Log.i("OrderSyncLog", line)
      }
    }
  }

  private sealed interface CollectionFetchResult {
    val collection: SyncCollection
    val cursorBefore: Long?
    val queryType: SyncQueryType
    val durationMs: Long

    data class Success(
      override val collection: SyncCollection,
      override val cursorBefore: Long?,
      override val queryType: SyncQueryType,
      override val durationMs: Long,
      val snap: com.google.firebase.firestore.QuerySnapshot,
    ) : CollectionFetchResult

    data class Failure(
      override val collection: SyncCollection,
      override val cursorBefore: Long?,
      override val queryType: SyncQueryType,
      override val durationMs: Long,
      val error: Throwable,
    ) : CollectionFetchResult
  }

  private suspend fun fetchCollectionForPull(
    shopDocRef: com.google.firebase.firestore.DocumentReference,
    collection: SyncCollection,
    cursorBefore: Long?,
  ): CollectionFetchResult {
    val queryType = DeltaSyncPlanner.resolveQueryType(cursorBefore)
    val startMs = System.currentTimeMillis()
    return try {
      val snap = DeltaSyncPlanner.buildDeltaQuery(
        shopDocRef.collection(collection.firestoreName),
        cursorBefore,
      ).get().await()
      CollectionFetchResult.Success(
        collection = collection,
        cursorBefore = cursorBefore,
        queryType = queryType,
        durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L),
        snap = snap,
      )
    } catch (e: CancellationException) {
      throw e
    } catch (t: Throwable) {
      CollectionFetchResult.Failure(
        collection = collection,
        cursorBefore = cursorBefore,
        queryType = queryType,
        durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L),
        error = t,
      )
    }
  }

  private suspend fun pullAllRemoteCollections(
    uid: String,
    localDeviceId: String,
    syncMode: SyncMode = SyncMode.DELTA,
    tracker: SyncRunTracker = SyncRunTracker(syncMode = syncMode),
    deferDiagnosticsCommit: Boolean = false,
  ): Int {
    val shopId = shopRepository.ensureDefaultShop().shopId
    val shopDocRef = db.collection("shops").document(uid)
    val metadata = deviceSyncRepository.ensureSyncMetadataForDevice(localDeviceId, uid)

    val fetches = withTimeout(PULL_TIMEOUT_MS) {
      coroutineScope {
        val custDeferred = async {
          fetchCollectionForPull(shopDocRef, SyncCollection.CUSTOMERS, metadata.cursorFor(SyncCollection.CUSTOMERS))
        }
        val measDeferred = async {
          fetchCollectionForPull(shopDocRef, SyncCollection.MEASUREMENTS, metadata.cursorFor(SyncCollection.MEASUREMENTS))
        }
        val orderDeferred = async {
          fetchCollectionForPull(shopDocRef, SyncCollection.ORDERS, metadata.cursorFor(SyncCollection.ORDERS))
        }
        val payDeferred = async {
          fetchCollectionForPull(shopDocRef, SyncCollection.PAYMENTS, metadata.cursorFor(SyncCollection.PAYMENTS))
        }
        val resDeferred = async {
          fetchCollectionForPull(shopDocRef, SyncCollection.RESERVATIONS, metadata.cursorFor(SyncCollection.RESERVATIONS))
        }
        listOf(
          custDeferred.await(),
          measDeferred.await(),
          orderDeferred.await(),
          payDeferred.await(),
          resDeferred.await(),
        )
      }
    }

    var totalPulled = 0
    var firstFailure: Throwable? = null

    for (fetch in fetches) {
      when (fetch) {
        is CollectionFetchResult.Failure -> {
          if (firstFailure == null) firstFailure = fetch.error
          tracker.recordCollection(
            CollectionSyncDiagnostic(
              collectionName = fetch.collection.firestoreName,
              cursorBeforeMillis = fetch.cursorBefore,
              queryType = fetch.queryType,
              docsReturned = null,
              serverDocsReturned = null,
              cacheDocsReturned = null,
              docsAppliedLocally = null,
              relatedLookupReads = null,
              durationMs = fetch.durationMs,
              cursorAfterMillis = fetch.cursorBefore,
              cursorAdvanced = false,
              error = formatPullFailure(fetch.error),
            ),
          )
        }
        is CollectionFetchResult.Success -> {
          val snap = fetch.snap
          val isFromCache = snap.metadata.isFromCache
          val docsCount = snap.documents.size
          val serverReads = if (isFromCache) 0 else docsCount.coerceAtLeast(1)
          val cacheReads = if (isFromCache) docsCount else 0
          val relatedReads = AtomicInteger(0)
          var appliedDocs = 0
          var applyError: String? = null
          try {
            appliedDocs = when (fetch.collection) {
                SyncCollection.CUSTOMERS -> remoteApplier.applyRemoteCustomers(
                remoteList = snap.toObjects(CustomerDoc::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                  .map { it.toLocalEntity(shopId) },
                deviceId = localDeviceId,
                serverUpdatedAtById = DeltaSyncPlanner.buildServerTimestampMap(snap.documents, isPayment = false),
                confirmEmptyCursor = !isFromCache,
                shopId = uid,
                persistDurableDeferrals = !isFromCache,
              )
              SyncCollection.MEASUREMENTS -> remoteApplier.applyRemoteMeasurements(
                remoteList = snap.toObjects(MeasurementDoc::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                  .map { it.toLocalEntity() },
                fetchMissingCustomers = { missingIds ->
                  fetchMissingCustomers(uid, shopId, localDeviceId, missingIds) { count ->
                    relatedReads.addAndGet(count)
                    tracker.recordOutsideRead(SyncOutsideReadSources.RELATED_PARENT_LOOKUPS, count)
                  }
                },
                deviceId = localDeviceId,
                serverUpdatedAtById = DeltaSyncPlanner.buildServerTimestampMap(snap.documents, isPayment = false),
                confirmEmptyCursor = !isFromCache,
                shopId = uid,
                persistDurableDeferrals = !isFromCache,
              )
              SyncCollection.ORDERS -> remoteApplier.applyRemoteOrders(
                remoteList = snap.toObjects(OrderDoc::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                  .map { it.toLocalEntity(shopId) },
                fetchMissingCustomers = { missingIds ->
                  fetchMissingCustomers(uid, shopId, localDeviceId, missingIds) { count ->
                    relatedReads.addAndGet(count)
                    tracker.recordOutsideRead(SyncOutsideReadSources.RELATED_PARENT_LOOKUPS, count)
                  }
                },
                deviceId = localDeviceId,
                serverUpdatedAtById = DeltaSyncPlanner.buildServerTimestampMap(snap.documents, isPayment = false),
                confirmEmptyCursor = !isFromCache,
                shopId = uid,
                persistDurableDeferrals = !isFromCache,
              )
              SyncCollection.PAYMENTS -> remoteApplier.applyRemotePayments(
                remoteList = snap.toObjects(PaymentDoc::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                  .map { it.toLocalEntity() },
                fetchMissingOrders = { missingOrderIds ->
                  fetchMissingOrders(uid, shopId, localDeviceId, missingOrderIds) { count ->
                    relatedReads.addAndGet(count)
                    tracker.recordOutsideRead(SyncOutsideReadSources.RELATED_PARENT_LOOKUPS, count)
                  }
                },
                fetchMissingCustomers = { missingCustIds ->
                  fetchMissingCustomers(uid, shopId, localDeviceId, missingCustIds) { count ->
                    relatedReads.addAndGet(count)
                    tracker.recordOutsideRead(SyncOutsideReadSources.RELATED_PARENT_LOOKUPS, count)
                  }
                },
                deviceId = localDeviceId,
                serverUpdatedAtById = DeltaSyncPlanner.buildServerTimestampMap(snap.documents, isPayment = true),
                confirmEmptyCursor = !isFromCache,
                shopId = uid,
                persistDurableDeferrals = !isFromCache,
              )
              SyncCollection.RESERVATIONS -> remoteApplier.applyRemoteReservations(
                remoteList = snap.toObjects(OrderReservationDoc::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                  .filter { it.deviceId == localDeviceId }
                  .map { it.toLocalEntity() },
                deviceId = localDeviceId,
                serverUpdatedAtById = DeltaSyncPlanner.buildServerTimestampMap(snap.documents, isPayment = false),
                confirmEmptyCursor = !isFromCache,
              )
            }
            if (fetch.collection != SyncCollection.RESERVATIONS) {
              totalPulled += appliedDocs
            }
          } catch (e: CancellationException) {
            throw e
          } catch (t: Throwable) {
            if (firstFailure == null) firstFailure = t
            applyError = formatPullFailure(t)
          }

          val cursorAfter = deviceSyncDao.getSyncMetadata(localDeviceId).cursorFor(fetch.collection)
          val cursorAdvanced = when {
            cursorAfter == null -> false
            fetch.cursorBefore == null -> true
            else -> cursorAfter > fetch.cursorBefore
          }
          tracker.recordCollection(
            CollectionSyncDiagnostic(
              collectionName = fetch.collection.firestoreName,
              cursorBeforeMillis = fetch.cursorBefore,
              queryType = fetch.queryType,
              docsReturned = docsCount,
              serverDocsReturned = serverReads,
              cacheDocsReturned = cacheReads,
              docsAppliedLocally = appliedDocs,
              relatedLookupReads = relatedReads.get(),
              durationMs = fetch.durationMs,
              cursorAfterMillis = cursorAfter,
              cursorAdvanced = cursorAdvanced,
              error = applyError,
            ),
          )
        }
      }
    }

    if (connectivityMonitor.isOnline.value) {
      val deferredRetryOutcome = deferredRetryCoordinator.retryEligible(
        remoteShopId = uid,
        localShopId = shopId,
        deviceId = localDeviceId,
        trigger = DeferredRetryTrigger.MANUAL_SYNC,
        tracker = tracker,
      )
      totalPulled += deferredRetryOutcome.appliedCount
    }

    if (!deferDiagnosticsCommit) {
      val report = persistManualSyncTracker(
        deviceId = localDeviceId,
        tracker = tracker,
        pulledDocs = totalPulled,
        succeeded = (firstFailure == null),
        errorMessage = firstFailure?.let { formatPullFailure(it) },
        expectListenerRestart = (syncMode == SyncMode.FULL_RESET),
      )
      logSyncBatchTelemetry(
        syncMode = syncMode,
        readsCount = report.totalRecordedReads.toLong(),
        collection = SyncTelemetryLogger.COLLECTION_ALL,
      )
    }

    firstFailure?.let { throw it }
    return totalPulled
  }

  private fun formatPullFailure(error: Throwable): String {
    val fsEx = generateSequence<Throwable>(error) { it.cause }
      .filterIsInstance<FirebaseFirestoreException>()
      .firstOrNull()
    return if (fsEx != null) {
      "[${fsEx.code.name}] ${fsEx.localizedMessage ?: fsEx.message ?: "Firestore query failed"}"
    } else {
      error.localizedMessage ?: error.message ?: "Pull failed"
    }
  }

  private suspend fun persistFailedManualSyncTracker(
    deviceId: String,
    tracker: SyncRunTracker,
    errorMessage: String,
  ) {
    persistManualSyncTracker(
      deviceId = deviceId,
      tracker = tracker,
      pulledDocs = 0,
      succeeded = false,
      errorMessage = errorMessage,
      expectListenerRestart = (tracker.syncMode == SyncMode.FULL_RESET),
    )
  }

  private suspend fun persistManualSyncTracker(
    deviceId: String,
    tracker: SyncRunTracker,
    pulledDocs: Int,
    succeeded: Boolean,
    errorMessage: String?,
    expectListenerRestart: Boolean,
  ): ManualSyncDiagnosticsReport {
    val completedAt = System.currentTimeMillis()
    val listenersAfter = _readStats.value.activeListenerCount
    val report = tracker.buildReport(
      completedAtMillis = completedAt,
      succeeded = succeeded,
      errorMessage = errorMessage,
      listenersAfter = listenersAfter,
    )
    if (expectListenerRestart) {
      synchronized(listenerLock) {
        pendingListenerReportUpdate = deviceId to report
      }
    }
    val byName = report.collections.associateBy { it.collectionName }
    val custReads = byName[SyncCollection.CUSTOMERS.firestoreName]?.serverDocsReturned
    val measReads = byName[SyncCollection.MEASUREMENTS.firestoreName]?.serverDocsReturned
    val orderReads = byName[SyncCollection.ORDERS.firestoreName]?.serverDocsReturned
    val payReads = byName[SyncCollection.PAYMENTS.firestoreName]?.serverDocsReturned
    val resReads = byName[SyncCollection.RESERVATIONS.firestoreName]?.serverDocsReturned

    _readStats.update { current ->
      current
        .incrementedFor(SyncCollection.CUSTOMERS, custReads ?: 0)
        .incrementedFor(SyncCollection.MEASUREMENTS, measReads ?: 0)
        .incrementedFor(SyncCollection.ORDERS, orderReads ?: 0)
        .incrementedFor(SyncCollection.PAYMENTS, payReads ?: 0)
        .incrementedFor(SyncCollection.RESERVATIONS, resReads ?: 0)
        .incrementedOutsideReads(report.outsideReads)
        .copy(
          lastSyncReads = report.totalRecordedReads,
          lastSyncOutsideReads = report.outsideReads,
          lastSyncPulledDocs = pulledDocs,
          lastSyncCompletedAt = completedAt,
          lastSyncMode = tracker.syncMode,
        )
    }

    deviceSyncDao.insertSyncMetadataIfAbsent(SyncMetadataEntity(deviceId = deviceId))
    deviceSyncDao.recordManualSyncDiagnostics(
      deviceId = deviceId,
      lastSyncReads = report.totalRecordedReads,
      readsDelta = report.totalRecordedReads.toLong(),
      customersReads = custReads,
      measurementsReads = measReads,
      ordersReads = orderReads,
      paymentsReads = payReads,
      reservationsReads = resReads,
      outsideReads = report.outsideReads,
      startedAt = report.startedAtMillis,
      completedAt = report.completedAtMillis,
      succeeded = report.succeeded,
      syncMode = report.syncMode,
      listenersBefore = report.listenersBefore,
      listenersAfter = report.listenersAfter,
      diagnosticsJson = SyncDiagnosticsCodec.encode(report),
    )
    return report
  }

  internal suspend fun logSyncBatchTelemetry(
    syncMode: SyncMode,
    readsCount: Long,
    collection: String,
  ) {
    if (readsCount <= 0L) return
    val currentUid = authSessionProvider.currentUser?.uid?.takeIf { it.isNotBlank() }
    val device = currentUid?.let { deviceSyncDao.getDeviceConfigForUser(it) }
      ?: deviceSyncDao.getDeviceConfig()
    val userRole = device?.userRole?.takeIf { it.isNotBlank() } ?: ShopUserRole.OWNER.name
    val deviceName = device?.deviceName?.trim()?.take(36)?.takeIf { it.isNotEmpty() }
      ?: "Shop Android Device"
    telemetryLogger.logFirestoreSyncBatch(
      syncMode = syncMode,
      readsCount = readsCount,
      collection = collection,
      userRole = userRole,
      deviceName = deviceName,
    )
  }

  private suspend fun recordCollectionReads(
    deviceId: String,
    collection: SyncCollection,
    readsDelta: Int,
  ) {
    if (readsDelta <= 0) return
    _readStats.update { it.incrementedFor(collection, readsDelta) }
    deviceSyncDao.insertSyncMetadataIfAbsent(SyncMetadataEntity(deviceId = deviceId))
    deviceSyncDao.incrementTotalReadsCount(deviceId, readsDelta.toLong())
  }

  private suspend fun recordOutsideReads(
    deviceId: String?,
    source: String,
    count: Int,
    tracker: SyncRunTracker? = null,
  ) {
    if (count <= 0) return
    tracker?.recordOutsideRead(source, count)
    if (tracker == null && !deviceId.isNullOrBlank()) {
      _readStats.update { it.incrementedOutsideReads(count) }
      deviceSyncDao.insertSyncMetadataIfAbsent(SyncMetadataEntity(deviceId = deviceId))
      deviceSyncDao.incrementTotalReadsCount(deviceId, count.toLong())
    }
  }

  private suspend fun updateSyncMetadata(
    deviceId: String,
    state: SyncState,
    attemptAt: Long,
    successAt: Long? = null,
    error: String? = null,
  ) {
    deviceSyncDao.insertSyncMetadataIfAbsent(SyncMetadataEntity(deviceId = deviceId))
    deviceSyncDao.updateSyncStateMetadata(
      deviceId = deviceId,
      state = state,
      attemptAt = attemptAt,
      successAt = successAt,
      error = error,
    )
  }

  private fun dependencyPriority(type: SyncEntityType): Int = when (type) {
    SyncEntityType.SHOP -> 0
    SyncEntityType.CUSTOMER -> 1
    SyncEntityType.MEASUREMENT -> 2
    SyncEntityType.ORDER -> 3
    SyncEntityType.PAYMENT -> 4
    SyncEntityType.DEVICE_CONFIG, SyncEntityType.ORDER_RESERVATION -> 5
  }

  companion object {
    const val ORDER_BLOCK_SIZE = 50L
    const val MIN_NUMBER_BUFFER = 5
    const val WRITE_TIMEOUT_MS = 45_000L
    const val RESERVATION_TIMEOUT_MS = 45_000L
    const val PULL_TIMEOUT_MS = 120_000L
    const val PARENT_FETCH_TIMEOUT_MS = 15_000L
    const val SNAPSHOT_SYNC_TIMESTAMP_THROTTLE_MS = 15_000L
    const val BOOTSTRAP_PAGE_SIZE = 400L
    const val FIRESTORE_WHERE_IN_LIMIT = 30
    const val BOOTSTRAP_RETRY_DELAY_MS = 5_000L
    const val MAX_LISTENER_RETRY_DELAY_MS = 60_000L
    const val BACKGROUND_LISTENER_PAUSE_DELAY_MS = 60_000L
    const val OUTBOX_BATCH_FETCH_SIZE = 300
    const val MAX_CONCURRENT_WRITES = 15
  }
}

internal fun isOfflineSyncError(error: String?): Boolean {
  if (error.isNullOrBlank()) return false
  val normalized = error.lowercase()
  return normalized.contains("client is offline") ||
    normalized.contains("device is offline") ||
    normalized.contains("[unavailable]") ||
    normalized.contains("internet connection required")
}
