package com.example.data.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

interface ConnectivityMonitor {
  val isOnline: StateFlow<Boolean>
  fun refresh(): Boolean = isOnline.value
}

class AndroidConnectivityMonitor(
  context: Context,
) : ConnectivityMonitor {

  private val connectivityManager =
    context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

  private val _isOnline = MutableStateFlow(checkCurrentlyOnline())
  override val isOnline: StateFlow<Boolean> = _isOnline.asStateFlow()

  private val networkCallback = object : ConnectivityManager.NetworkCallback() {
    override fun onAvailable(network: Network) {
      _isOnline.value = checkNetworkOnline(network)
    }

    override fun onLost(network: Network) {
      _isOnline.value = checkCurrentlyOnline(excludingNetwork = network)
    }

    override fun onUnavailable() {
      _isOnline.value = false
    }

    override fun onCapabilitiesChanged(
      network: Network,
      networkCapabilities: NetworkCapabilities,
    ) {
      _isOnline.value = hasUsableInternet(networkCapabilities)
    }

    override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
      _isOnline.value = if (blocked) false else checkNetworkOnline(network)
    }
  }

  init {
    runCatching {
      connectivityManager?.registerDefaultNetworkCallback(networkCallback)
    }
  }

  override fun refresh(): Boolean {
    val online = checkCurrentlyOnline()
    _isOnline.value = online
    return online
  }

  private fun checkNetworkOnline(network: Network): Boolean {
    val cm = connectivityManager ?: return false
    return runCatching {
      val caps = cm.getNetworkCapabilities(network) ?: return false
      hasUsableInternet(caps)
    }.getOrDefault(false)
  }

  private fun checkCurrentlyOnline(excludingNetwork: Network? = null): Boolean {
    val cm = connectivityManager ?: return false
    return runCatching {
      val active = cm.activeNetwork ?: return false
      if (excludingNetwork != null && active == excludingNetwork) return false
      val caps = cm.getNetworkCapabilities(active) ?: return false
      hasUsableInternet(caps)
    }.getOrDefault(false)
  }

  private fun hasUsableInternet(caps: NetworkCapabilities): Boolean {
    val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    val isValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    val notSuspended = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
      caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)
    } else {
      true
    }
    return hasInternet && isValidated && notSuspended
  }
}
