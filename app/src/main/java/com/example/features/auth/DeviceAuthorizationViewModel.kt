package com.example.features.auth

import android.content.Context
import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.core.model.DeviceRegistrationStatus
import com.example.core.model.ShopUserRole
import com.example.core.ui.localizedAppText
import com.example.data.local.entities.DeviceConfigEntity
import com.example.data.local.repository.DeviceSyncRepository
import com.example.data.local.repository.ShopRepository
import com.example.data.remote.AuthSessionProvider
import com.example.data.remote.DeviceAccessState
import com.example.data.remote.DeviceRegistrationDoc
import com.example.data.remote.SessionStatusUpdate
import com.example.data.remote.ShopCloudRepository
import com.google.firebase.analytics.FirebaseAnalytics
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

sealed interface DeviceGateState {
  data object Checking : DeviceGateState
  data class Authorized(
    val device: DeviceConfigEntity,
    val shopId: String = device.shopId,
    val userRole: ShopUserRole = ShopUserRole.fromString(device.userRole),
  ) : DeviceGateState
  data class NeedsRegistration(
    val localDevice: DeviceConfigEntity,
    val registeredDevices: List<DeviceRegistrationDoc>,
    val defaultName: String,
    val userRole: ShopUserRole = ShopUserRole.fromString(localDevice.userRole),
  ) : DeviceGateState
  data class DeviceLimitReached(
    val localDevice: DeviceConfigEntity,
    val registeredDevices: List<DeviceRegistrationDoc>,
    val userRole: ShopUserRole = ShopUserRole.fromString(localDevice.userRole),
  ) : DeviceGateState
  data class Revoked(
    val localDevice: DeviceConfigEntity,
    val registeredDevices: List<DeviceRegistrationDoc>,
    val userRole: ShopUserRole = ShopUserRole.fromString(localDevice.userRole),
  ) : DeviceGateState
  data class StaffAccessRevoked(
    val email: String,
  ) : DeviceGateState
  data class Error(val message: String) : DeviceGateState
}

class DeviceAuthorizationViewModel(
  private val uid: String,
  private val deviceSyncRepository: DeviceSyncRepository,
  private val shopCloudRepository: ShopCloudRepository,
  private val authSessionProvider: AuthSessionProvider,
  private val appContext: Context? = null,
) : ViewModel() {

  private val _gateState = MutableStateFlow<DeviceGateState>(DeviceGateState.Checking)
  val gateState: StateFlow<DeviceGateState> = _gateState.asStateFlow()

  private val _isBusy = MutableStateFlow(false)
  val isBusy: StateFlow<Boolean> = _isBusy.asStateFlow()

  private val _actionError = MutableStateFlow<String?>(null)
  val actionError: StateFlow<String?> = _actionError.asStateFlow()

  private var sessionObserverJob: Job? = null
  private var evaluateJob: Job? = null
  private var activeObserverKey: Triple<String, String, ShopUserRole>? = null

  init {
    evaluateDeviceAccess()
    viewModelScope.launch {
      var hasBeenSignedIn = authSessionProvider.currentUser?.uid == uid
      var sawSignOutAfterSignIn = false
      authSessionProvider.authStateFlow
        .map { it?.uid == uid }
        .distinctUntilChanged()
        .collect { signedInAsUser ->
          if (signedInAsUser) {
            hasBeenSignedIn = true
            if (sawSignOutAfterSignIn) {
              sawSignOutAfterSignIn = false
              evaluateDeviceAccess(forceRefresh = true)
            }
          } else if (hasBeenSignedIn) {
            sawSignOutAfterSignIn = true
            evaluateJob?.cancel()
            sessionObserverJob?.cancel()
            activeObserverKey = null
            clearAnalyticsUserId(appContext)
            _gateState.value = DeviceGateState.Checking
          }
        }
    }
  }

  fun evaluateDeviceAccess(forceRefresh: Boolean = false) {
    if (!forceRefresh && evaluateJob?.isActive == true) return
    if (forceRefresh) {
      evaluateJob?.cancel()
    }
    evaluateJob = viewModelScope.launch {
      _actionError.value = null
      val existingForUser = deviceSyncRepository.getDeviceConfigForUser(uid)
        ?: deviceSyncRepository.getUnclaimedDeviceConfig()?.takeIf {
          it.registrationStatus == DeviceRegistrationStatus.AUTHORIZED &&
            it.shopId.isNotBlank() &&
            it.shopId != ShopRepository.DEFAULT_SHOP_ID
        }
      val cacheOwnedByUserShop = existingForUser != null &&
        existingForUser.shopId.isNotBlank() &&
        existingForUser.shopId != ShopRepository.DEFAULT_SHOP_ID &&
        deviceSyncRepository.isLocalCacheOwnedByShop(existingForUser.shopId)

      if (existingForUser != null &&
        existingForUser.registrationStatus == DeviceRegistrationStatus.AUTHORIZED &&
        cacheOwnedByUserShop
      ) {
        val localDevice = deviceSyncRepository.ensureLocalDeviceConfigForUser(userUid = uid)
        val role = ShopUserRole.fromString(localDevice.userRole)
        // Offline-first: unlock immediately for an already-authorized user device
        // when the local Room cache already belongs to this user's shop.
        publishAuthorizedGate(
          device = localDevice,
          shopId = localDevice.shopId,
          userRole = role,
        )
        startSessionObserver(localDevice.shopId, localDevice.deviceId, role)
        shopCloudRepository.ensureShopAndInspectDevice().onSuccess { access ->
          when (access) {
            is DeviceAccessState.Revoked,
            is DeviceAccessState.StaffAccessRevoked,
            is DeviceAccessState.DeviceLimitReached,
            -> applyAccessState(access)
            is DeviceAccessState.Authorized -> {
              publishAuthorizedGate(
                device = access.currentDevice,
                shopId = access.shopId,
                userRole = access.userRole,
              )
              startSessionObserver(access.shopId, access.currentDevice.deviceId, access.userRole)
            }
            is DeviceAccessState.NeedsRegistration -> Unit
          }
        }
        return@launch
      }

      sessionObserverJob?.cancel()
      activeObserverKey = null
      _gateState.value = DeviceGateState.Checking
      shopCloudRepository.ensureShopAndInspectDevice().fold(
        onSuccess = { access -> applyAccessState(access) },
        onFailure = { err ->
          _gateState.value = DeviceGateState.Error(
            err.localizedMessage ?: localizedAppText(
              "Unable to verify device with cloud. Check connection and retry.",
              "کلاؤڈ کے ساتھ ڈیوائس کی تصدیق نہیں ہو سکی۔ انٹرنیٹ چیک کریں اور دوبارہ کوشش کریں۔",
            ),
          )
        },
      )
    }
  }

  fun registerCurrentDevice(deviceName: String, deviceRole: String) {
    viewModelScope.launch {
      _isBusy.value = true
      _actionError.value = null
      shopCloudRepository.registerCurrentDevice(deviceName, deviceRole).fold(
        onSuccess = { updated ->
          _isBusy.value = false
          val role = ShopUserRole.fromString(updated.userRole)
          publishAuthorizedGate(
            device = updated,
            shopId = updated.shopId,
            userRole = role,
          )
          startSessionObserver(updated.shopId, updated.deviceId, role)
        },
        onFailure = { err ->
          _isBusy.value = false
          _actionError.value = err.message
            ?: localizedAppText("Failed to authorize device.", "ڈیوائس کی تصدیق نہیں ہو سکی۔")
        },
      )
    }
  }

  fun revokeDevice(targetDeviceId: String) {
    viewModelScope.launch {
      _isBusy.value = true
      _actionError.value = null
      shopCloudRepository.revokeDevice(targetDeviceId).fold(
        onSuccess = {
          _isBusy.value = false
          evaluateDeviceAccess(forceRefresh = true)
        },
        onFailure = { err ->
          _isBusy.value = false
          _actionError.value = err.message
            ?: localizedAppText("Failed to revoke device.", "ڈیوائس کی رسائی ختم نہیں ہو سکی۔")
        },
      )
    }
  }

  fun reauthorizeCurrentDevice(deviceId: String) {
    viewModelScope.launch {
      _isBusy.value = true
      _actionError.value = null
      shopCloudRepository.reauthorizeDevice(deviceId).fold(
        onSuccess = {
          _isBusy.value = false
          evaluateDeviceAccess(forceRefresh = true)
        },
        onFailure = { err ->
          _isBusy.value = false
          _actionError.value = err.message
            ?: localizedAppText("Failed to re-authorize device.", "ڈیوائس کو دوبارہ اجازت نہیں دی جا سکی۔")
        },
      )
    }
  }

  fun signOut(context: Context) {
    evaluateJob?.cancel()
    sessionObserverJob?.cancel()
    activeObserverKey = null
    clearAnalyticsUserId(context)
    viewModelScope.launch {
      authSessionProvider.signOut(context)
    }
  }

  private fun applyAccessState(access: DeviceAccessState) {
    val modelLabel = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Shop Android"
    when (access) {
      is DeviceAccessState.Authorized -> {
        publishAuthorizedGate(
          device = access.currentDevice,
          shopId = access.shopId,
          userRole = access.userRole,
        )
        startSessionObserver(access.shopId, access.currentDevice.deviceId, access.userRole)
      }
      is DeviceAccessState.NeedsRegistration -> {
        sessionObserverJob?.cancel()
        _gateState.value = DeviceGateState.NeedsRegistration(
          localDevice = access.currentDevice,
          registeredDevices = access.allDevices,
          defaultName = modelLabel.take(40),
          userRole = access.userRole,
        )
      }
      is DeviceAccessState.DeviceLimitReached -> {
        sessionObserverJob?.cancel()
        _gateState.value = DeviceGateState.DeviceLimitReached(
          localDevice = access.currentDevice,
          registeredDevices = access.allDevices,
          userRole = access.userRole,
        )
      }
      is DeviceAccessState.Revoked -> {
        viewModelScope.launch {
          forceSignOutOnSessionEnded(access.allDevices, access.currentDevice, access.userRole)
        }
      }
      is DeviceAccessState.StaffAccessRevoked -> {
        sessionObserverJob?.cancel()
        _gateState.value = DeviceGateState.StaffAccessRevoked(email = access.email)
      }
    }
  }

  private suspend fun forceSignOutOnSessionEnded(
    allDevices: List<DeviceRegistrationDoc> = emptyList(),
    localDevice: DeviceConfigEntity? = null,
    userRole: ShopUserRole = ShopUserRole.OWNER,
  ) {
    val activeObserverJob = sessionObserverJob
    sessionObserverJob = null
    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
      activeObserverJob?.cancel()
      val existing = localDevice ?: deviceSyncRepository.getDeviceConfigForUser(uid)
      if (existing != null) {
        deviceSyncRepository.updateDeviceAuthorization(
          deviceId = existing.deviceId,
          shopId = existing.shopId,
          deviceName = existing.deviceName,
          deviceRole = existing.deviceRole,
          status = DeviceRegistrationStatus.UNREGISTERED,
          userUid = uid,
          userRole = userRole.name,
        )
      }
      val ctx = appContext
      clearAnalyticsUserId(ctx)
      if (ctx != null) {
        authSessionProvider.signOut(ctx)
      } else if (existing != null) {
        _gateState.value = DeviceGateState.Revoked(
          localDevice = existing,
          registeredDevices = allDevices,
          userRole = userRole,
        )
      }
    }
  }

  private fun publishAuthorizedGate(
    device: DeviceConfigEntity,
    shopId: String,
    userRole: ShopUserRole,
  ) {
    val nextGate = DeviceGateState.Authorized(
      device = device,
      shopId = shopId,
      userRole = userRole,
    )
    if (_gateState.value != nextGate) {
      _gateState.value = nextGate
    }
    applyAuthorizedAnalyticsIdentity(device, userRole)
  }

  private fun applyAuthorizedAnalyticsIdentity(
    device: DeviceConfigEntity,
    userRole: ShopUserRole,
  ) {
    val ctx = appContext ?: return
    val resolvedUid = device.userUid.takeIf { it.isNotBlank() } ?: uid
    val resolvedRole = device.userRole.takeIf { it.isNotBlank() } ?: userRole.name
    val resolvedDeviceName = device.deviceName.trim().take(36)
    runCatching {
      val analytics = FirebaseAnalytics.getInstance(ctx)
      analytics.setUserId(resolvedUid)
      analytics.setUserProperty("user_role", resolvedRole)
      if (resolvedDeviceName.isNotEmpty()) {
        analytics.setUserProperty("device_name", resolvedDeviceName)
      }
    }
  }

  private fun clearAnalyticsUserId(context: Context? = appContext) {
    val ctx = context?.applicationContext ?: return
    runCatching {
      FirebaseAnalytics.getInstance(ctx).setUserId(null)
    }
  }

  private fun startSessionObserver(shopId: String, deviceId: String, userRole: ShopUserRole) {
    if (shopId.isBlank() || shopId == ShopRepository.DEFAULT_SHOP_ID) return
    val key = Triple(shopId, deviceId, userRole)
    if (activeObserverKey == key && sessionObserverJob?.isActive == true) return
    activeObserverKey = key
    sessionObserverJob?.cancel()
    sessionObserverJob = viewModelScope.launch {
      shopCloudRepository.observeCurrentSessionStatus(
        shopId = shopId,
        uid = uid,
        deviceId = deviceId,
        userRole = userRole,
      )
        .catch { err ->
          if (err is CancellationException) throw err
        }
        .collect { status ->
          when (status) {
            is SessionStatusUpdate.StaffRevoked -> {
              val existing = deviceSyncRepository.getDeviceConfigForUser(uid)
              if (existing != null) {
                deviceSyncRepository.updateDeviceAuthorization(
                  deviceId = existing.deviceId,
                  shopId = shopId,
                  deviceName = existing.deviceName,
                  deviceRole = existing.deviceRole,
                  status = DeviceRegistrationStatus.REVOKED,
                  userUid = uid,
                  userRole = userRole.name,
                )
              }
              _gateState.value = DeviceGateState.StaffAccessRevoked(
                email = authSessionProvider.currentUser?.email.orEmpty(),
              )
            }
            is SessionStatusUpdate.DeviceRevoked -> {
              forceSignOutOnSessionEnded(userRole = userRole)
            }
            is SessionStatusUpdate.Active -> Unit
          }
        }
    }
  }

  override fun onCleared() {
    evaluateJob?.cancel()
    sessionObserverJob?.cancel()
    activeObserverKey = null
    super.onCleared()
  }

  class Factory(
    private val uid: String,
    private val deviceSyncRepository: DeviceSyncRepository,
    private val shopCloudRepository: ShopCloudRepository,
    private val authSessionProvider: AuthSessionProvider,
    private val appContext: Context? = null,
  ) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
      return DeviceAuthorizationViewModel(
        uid = uid,
        deviceSyncRepository = deviceSyncRepository,
        shopCloudRepository = shopCloudRepository,
        authSessionProvider = authSessionProvider,
        appContext = appContext?.applicationContext,
      ) as T
    }
  }
}
