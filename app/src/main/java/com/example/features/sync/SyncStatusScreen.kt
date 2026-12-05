package com.example.features.sync

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.ConfirmationNumber
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.core.model.SyncState
import com.example.core.ui.AtelierCard
import com.example.core.ui.DateFormatUtils
import com.example.core.ui.StatusPill
import com.example.data.local.entities.OrderNumberReservationEntity
import com.example.data.local.entities.OrderSyncLogEntity
import com.example.data.local.entities.OrderSyncLogOperation
import com.example.data.local.entities.OrderSyncLogStatus
import com.example.data.local.entities.SyncConflictEntity
import com.example.data.local.entities.SyncMetadataEntity
import com.example.data.sync.ConflictResolutionChoice
import com.example.data.sync.ConflictResolver
import com.example.data.sync.SyncReadStats
import com.example.ui.theme.MonoMetricStyle

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SyncStatusScreen(
  viewModel: SyncStatusViewModel,
  onNavigateBack: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val isOnline by viewModel.isOnline.collectAsStateWithLifecycle()
  val syncState by viewModel.syncState.collectAsStateWithLifecycle()
  val lastSyncError by viewModel.lastSyncError.collectAsStateWithLifecycle()
  val pendingCount by viewModel.pendingOutboxCount.collectAsStateWithLifecycle()
  val failedCount by viewModel.failedOutboxCount.collectAsStateWithLifecycle()
  val orderSyncLogs by viewModel.orderSyncLogs.collectAsStateWithLifecycle()
  val conflicts by viewModel.unresolvedConflicts.collectAsStateWithLifecycle()
  val metadata by viewModel.syncMetadata.collectAsStateWithLifecycle()
  val readStats by viewModel.readStats.collectAsStateWithLifecycle()
  val reservations by viewModel.reservations.collectAsStateWithLifecycle()
  val isBusy by viewModel.isBusy.collectAsStateWithLifecycle()
  val actionMessage by viewModel.actionMessage.collectAsStateWithLifecycle()

  val snackbarHostState = remember { SnackbarHostState() }
  var showResetConfirmDialog by rememberSaveable { mutableStateOf(false) }

  LaunchedEffect(actionMessage) {
    val msg = actionMessage
    if (!msg.isNullOrBlank()) {
      snackbarHostState.showSnackbar(msg)
      viewModel.clearMessage()
    }
  }

  if (showResetConfirmDialog) {
    AlertDialog(
      onDismissRequest = { showResetConfirmDialog = false },
      modifier = Modifier.testTag("sync_reset_confirm_dialog"),
      title = {
        Text(text = stringResource(R.string.sync_reset_dialog_title))
      },
      text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          Text(
            text = stringResource(R.string.sync_reset_dialog_body),
            style = MaterialTheme.typography.bodyMedium,
          )
          if (pendingCount > 0) {
            Text(
              text = stringResource(R.string.sync_reset_pending_warning, pendingCount),
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.error,
            )
          }
        }
      },
      confirmButton = {
        Button(
          onClick = {
            showResetConfirmDialog = false
            viewModel.resetAndFullResync()
          },
          colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.error,
            contentColor = MaterialTheme.colorScheme.onError,
          ),
          modifier = Modifier
            .heightIn(min = 48.dp)
            .testTag("sync_reset_confirm_button"),
        ) {
          Text(text = stringResource(R.string.sync_reset_confirm_button))
        }
      },
      dismissButton = {
        TextButton(
          onClick = { showResetConfirmDialog = false },
          modifier = Modifier
            .heightIn(min = 48.dp)
            .testTag("sync_reset_cancel_button"),
        ) {
          Text(text = stringResource(R.string.sync_reset_cancel_button))
        }
      },
    )
  }

  Scaffold(
    modifier = modifier
      .fillMaxSize()
      .testTag("sync_status_screen"),
    snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
    topBar = {
      TopAppBar(
        title = {
          Text(
            text = stringResource(R.string.sync_screen_title),
            style = MaterialTheme.typography.titleLarge,
          )
        },
        navigationIcon = {
          IconButton(
            onClick = onNavigateBack,
            modifier = Modifier.testTag("sync_back_button"),
          ) {
            Icon(
              imageVector = Icons.AutoMirrored.Filled.ArrowBack,
              contentDescription = stringResource(R.string.action_back),
            )
          }
        },
        colors = TopAppBarDefaults.topAppBarColors(
          containerColor = MaterialTheme.colorScheme.background,
          titleContentColor = MaterialTheme.colorScheme.onBackground,
        ),
      )
    },
  ) { innerPadding ->
    LazyColumn(
      modifier = Modifier
        .fillMaxSize()
        .padding(innerPadding)
        .testTag("sync_status_list"),
      contentPadding = PaddingValues(16.dp),
      verticalArrangement = Arrangement.spacedBy(16.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      item {
        Column(
          modifier = Modifier
            .fillMaxWidth()
            .widthIn(max = 720.dp),
          verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
          // Overview & Actions Card
          AtelierCard {
            Column(
              modifier = Modifier.padding(16.dp),
              verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
              ) {
                Row(
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                  val hasSyncError = conflicts.isNotEmpty() || syncState == SyncState.ERROR || failedCount > 0
                  Icon(
                    imageVector = when {
                      !isOnline -> Icons.Filled.CloudOff
                      syncState == SyncState.SYNCING -> Icons.Filled.CloudSync
                      hasSyncError -> Icons.Filled.WarningAmber
                      else -> Icons.Filled.CloudDone
                    },
                    contentDescription = null,
                    tint = if (!isOnline || hasSyncError) {
                      MaterialTheme.colorScheme.error
                    } else {
                      MaterialTheme.colorScheme.primary
                    },
                  )
                  Text(
                    text = stringResource(
                      if (isOnline) R.string.sync_network_online else R.string.sync_network_offline,
                    ),
                    style = MaterialTheme.typography.titleMedium,
                  )
                }

                val hasSyncError = conflicts.isNotEmpty() || (isOnline && (syncState == SyncState.ERROR || failedCount > 0))
                val statusLabel = when {
                  conflicts.isNotEmpty() -> stringResource(R.string.sync_status_conflict, conflicts.size)
                  !isOnline -> stringResource(R.string.sync_status_offline)
                  syncState == SyncState.SYNCING -> stringResource(R.string.sync_status_syncing)
                  syncState == SyncState.ERROR || failedCount > 0 -> stringResource(R.string.sync_status_error)
                  pendingCount > 0 -> stringResource(R.string.sync_status_pending, pendingCount)
                  else -> stringResource(R.string.sync_status_synced)
                }
                StatusPill(
                  label = statusLabel,
                  containerColor = if (hasSyncError) {
                    MaterialTheme.colorScheme.errorContainer
                  } else {
                    MaterialTheme.colorScheme.primaryContainer
                  },
                  contentColor = if (hasSyncError) {
                    MaterialTheme.colorScheme.onErrorContainer
                  } else {
                    MaterialTheme.colorScheme.onPrimaryContainer
                  },
                  modifier = Modifier.testTag("sync_overview_pill"),
                )
              }

              Text(
                text = stringResource(R.string.sync_pending_local_changes, pendingCount),
                style = MaterialTheme.typography.bodyMedium,
              )

              val lastSyncText = metadata?.lastSuccessfulSyncAt?.let {
                stringResource(R.string.sync_last_synced_at, DateFormatUtils.formatDateTime(it))
              } ?: stringResource(R.string.sync_last_synced_never)
              Text(
                text = lastSyncText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )

              val errorText = lastSyncError ?: metadata?.lastError
              if (!errorText.isNullOrBlank()) {
                Text(
                  text = errorText,
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.error,
                )
              }

              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
              ) {
                Button(
                  onClick = viewModel::syncNow,
                  enabled = !isBusy && isOnline,
                  shape = RoundedCornerShape(14.dp),
                  contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                  modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 52.dp)
                    .testTag("sync_now_button"),
                ) {
                  if (isBusy) {
                    CircularProgressIndicator(
                      modifier = Modifier.size(18.dp),
                      strokeWidth = 2.dp,
                      color = MaterialTheme.colorScheme.onPrimary,
                    )
                  } else {
                    Icon(
                      imageVector = Icons.Filled.Sync,
                      contentDescription = null,
                      modifier = Modifier.padding(end = 6.dp),
                    )
                    Text(
                      text = stringResource(R.string.sync_now_button),
                      textAlign = TextAlign.Center,
                      maxLines = 2,
                      overflow = TextOverflow.Ellipsis,
                    )
                  }
                }

                OutlinedButton(
                  onClick = viewModel::reserveBlock,
                  enabled = !isBusy && isOnline,
                  shape = RoundedCornerShape(14.dp),
                  contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                  modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 52.dp)
                    .testTag("reserve_block_button"),
                ) {
                  Icon(
                    imageVector = Icons.Filled.ConfirmationNumber,
                    contentDescription = null,
                    modifier = Modifier.padding(end = 6.dp),
                  )
                  Text(
                    text = stringResource(R.string.sync_reserve_block_button),
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                  )
                }
              }

              OutlinedButton(
                onClick = { showResetConfirmDialog = true },
                enabled = !isBusy && isOnline,
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.outlinedButtonColors(
                  contentColor = MaterialTheme.colorScheme.error,
                ),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                modifier = Modifier
                  .fillMaxWidth()
                  .heightIn(min = 48.dp)
                  .testTag("sync_reset_resync_button"),
              ) {
                Icon(
                  imageVector = Icons.Filled.RestartAlt,
                  contentDescription = null,
                  modifier = Modifier.padding(end = 6.dp),
                )
                Text(
                  text = stringResource(R.string.sync_reset_resync_button),
                  textAlign = TextAlign.Center,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                )
              }
            }
          }

          // Cloud Reads & Delta Sync Card
          CloudReadsDeltaCard(
            readStats = readStats,
            metadata = metadata,
          )

          // Order Number Reservation Blocks Card
          AtelierCard {
            Column(
              modifier = Modifier.padding(16.dp),
              verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
              Text(
                text = stringResource(R.string.sync_reservations_section),
                style = MaterialTheme.typography.titleMedium,
              )
              if (reservations.isEmpty()) {
                Text(
                  text = stringResource(R.string.sync_reservations_empty),
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
              } else {
                reservations.forEach { block ->
                  ReservationBlockRow(block = block)
                }
              }
            }
          }

          // Conflicts Header
          Text(
            text = stringResource(R.string.sync_conflicts_section),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(top = 4.dp),
          )
        }
      }

      if (conflicts.isEmpty()) {
        item {
          AtelierCard(
            modifier = Modifier
              .fillMaxWidth()
              .widthIn(max = 720.dp),
          ) {
            Text(
              text = stringResource(R.string.sync_conflicts_empty),
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier
                .padding(16.dp)
                .testTag("sync_no_conflicts_text"),
            )
          }
        }
      } else {
        items(conflicts, key = { it.conflictId }) { conflict ->
          ConflictCard(
            conflict = conflict,
            isBusy = isBusy,
            onKeepLocal = {
              viewModel.resolveConflict(conflict.conflictId, ConflictResolutionChoice.KEEP_LOCAL)
            },
            onUseCloud = {
              viewModel.resolveConflict(conflict.conflictId, ConflictResolutionChoice.USE_CLOUD)
            },
            modifier = Modifier
              .fillMaxWidth()
              .widthIn(max = 720.dp),
          )
        }
      }

      // Order Sync Status Log Header
      item {
        Row(
          modifier = Modifier
            .fillMaxWidth()
            .widthIn(max = 720.dp)
            .padding(top = 4.dp),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Text(
            text = stringResource(R.string.sync_order_logs_section),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.testTag("sync_order_logs_header"),
          )
          if (orderSyncLogs.isNotEmpty()) {
            TextButton(
              onClick = viewModel::clearOrderSyncLogs,
              modifier = Modifier
                .heightIn(min = 48.dp)
                .testTag("clear_order_sync_logs_button"),
            ) {
              Text(stringResource(R.string.sync_order_logs_clear))
            }
          }
        }
      }

      if (orderSyncLogs.isEmpty()) {
        item {
          AtelierCard(
            modifier = Modifier
              .fillMaxWidth()
              .widthIn(max = 720.dp),
          ) {
            Text(
              text = stringResource(R.string.sync_order_logs_empty),
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier
                .padding(16.dp)
                .testTag("sync_order_logs_empty"),
            )
          }
        }
      } else {
        items(orderSyncLogs, key = { it.logId }) { log ->
          OrderSyncLogCard(
            log = log,
            modifier = Modifier
              .fillMaxWidth()
              .widthIn(max = 720.dp),
          )
        }
      }
    }
  }
}

@Composable
private fun CloudReadsDeltaCard(
  readStats: SyncReadStats,
  metadata: SyncMetadataEntity?,
) {
  val lastSyncReads = if (readStats.lastSyncReads > 0) {
    readStats.lastSyncReads
  } else {
    metadata?.lastSyncReadsCount ?: 0
  }
  val totalReads = maxOf(readStats.sessionReads, metadata?.totalReadsCount ?: 0L)

  AtelierCard(
    modifier = Modifier.testTag("sync_read_counters_card"),
  ) {
    Column(
      modifier = Modifier.padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(8.dp),
          modifier = Modifier.weight(1f),
        ) {
          Icon(
            imageVector = Icons.Filled.CloudDownload,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
          )
          Text(
            text = stringResource(R.string.sync_read_counters_section),
            style = MaterialTheme.typography.titleMedium,
          )
        }
        StatusPill(
          label = stringResource(R.string.sync_active_listeners_label, readStats.activeListenerCount),
          containerColor = if (readStats.activeListenerCount > 0) {
            MaterialTheme.colorScheme.primaryContainer
          } else {
            MaterialTheme.colorScheme.surfaceVariant
          },
          contentColor = if (readStats.activeListenerCount > 0) {
            MaterialTheme.colorScheme.onPrimaryContainer
          } else {
            MaterialTheme.colorScheme.onSurfaceVariant
          },
          modifier = Modifier.testTag("sync_active_listeners_text"),
        )
      }

      Text(
        text = stringResource(R.string.sync_read_counters_subtitle),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        ReadMetricColumn(
          label = stringResource(R.string.sync_session_reads_label),
          value = readStats.sessionReads.toString(),
          valueTag = "sync_session_reads_value",
          modifier = Modifier.weight(1f),
        )
        ReadMetricColumn(
          label = stringResource(R.string.sync_last_sync_reads_label),
          value = lastSyncReads.toString(),
          valueTag = "sync_last_sync_reads_value",
          modifier = Modifier.weight(1f),
        )
        ReadMetricColumn(
          label = stringResource(R.string.sync_total_reads_label),
          value = totalReads.toString(),
          valueTag = "sync_total_reads_value",
          modifier = Modifier.weight(1f),
        )
      }

      HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

      val collectionRows = listOf(
        Triple(R.string.sync_entity_customer, metadata?.lastPulledCustomers != null, readStats.customersReads),
        Triple(R.string.sync_entity_measurement, metadata?.lastPulledMeasurements != null, readStats.measurementsReads),
        Triple(R.string.sync_entity_order, metadata?.lastPulledOrders != null, readStats.ordersReads),
        Triple(R.string.sync_entity_payment, metadata?.lastPulledPayments != null, readStats.paymentsReads),
        Triple(R.string.sync_entity_reservation, metadata?.lastPulledReservations != null, readStats.reservationsReads),
      )
      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        collectionRows.forEach { (labelRes, isDeltaActive, sessionReads) ->
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Text(
              text = stringResource(labelRes),
              style = MaterialTheme.typography.bodyMedium,
            )
            Row(
              horizontalArrangement = Arrangement.spacedBy(8.dp),
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Text(
                text = stringResource(R.string.sync_collection_reads_badge, sessionReads.toInt()),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
              StatusPill(
                label = stringResource(
                  if (isDeltaActive) R.string.sync_delta_mode_active else R.string.sync_delta_mode_bootstrap,
                ),
                containerColor = if (isDeltaActive) {
                  MaterialTheme.colorScheme.secondaryContainer
                } else {
                  MaterialTheme.colorScheme.surfaceVariant
                },
                contentColor = if (isDeltaActive) {
                  MaterialTheme.colorScheme.onSecondaryContainer
                } else {
                  MaterialTheme.colorScheme.onSurfaceVariant
                },
              )
            }
          }
        }
      }
    }
  }
}

@Composable
private fun ReadMetricColumn(
  label: String,
  value: String,
  valueTag: String,
  modifier: Modifier = Modifier,
) {
  Column(
    modifier = modifier.padding(vertical = 4.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(2.dp),
  ) {
    Text(
      text = value,
      style = MonoMetricStyle.copy(fontSize = MaterialTheme.typography.titleLarge.fontSize),
      color = MaterialTheme.colorScheme.primary,
      modifier = Modifier.testTag(valueTag),
    )
    Text(
      text = label,
      style = MaterialTheme.typography.labelSmall,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      textAlign = TextAlign.Center,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
    )
  }
}

@Composable
private fun ReservationBlockRow(block: OrderNumberReservationEntity) {
  val remaining = if (block.isExhausted) 0 else (block.endNumber - block.nextAvailableNumber + 1).coerceAtLeast(0)
  Row(
    modifier = Modifier
      .fillMaxWidth()
      .padding(vertical = 4.dp),
    horizontalArrangement = Arrangement.SpaceBetween,
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Column {
      Text(
        text = "#${block.startNumber} – #${block.endNumber}",
        style = MonoMetricStyle.copy(fontSize = MaterialTheme.typography.titleSmall.fontSize),
      )
      Text(
        text = if (block.isExhausted) {
          stringResource(R.string.sync_block_exhausted)
        } else {
          stringResource(R.string.sync_block_next_available, block.nextAvailableNumber)
        },
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
    StatusPill(
      label = stringResource(R.string.sync_block_remaining, remaining),
      containerColor = if (block.isExhausted) {
        MaterialTheme.colorScheme.surfaceVariant
      } else {
        MaterialTheme.colorScheme.secondaryContainer
      },
      contentColor = if (block.isExhausted) {
        MaterialTheme.colorScheme.onSurfaceVariant
      } else {
        MaterialTheme.colorScheme.onSecondaryContainer
      },
    )
  }
}

@Composable
private fun ConflictCard(
  conflict: SyncConflictEntity,
  isBusy: Boolean,
  onKeepLocal: () -> Unit,
  onUseCloud: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val (localSummary, cloudSummary) = remember(conflict) {
    ConflictResolver.describeConflict(conflict)
  }

  AtelierCard(
    modifier = modifier.testTag("conflict_card_${conflict.conflictId}"),
    containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.25f),
  ) {
    Column(
      modifier = Modifier.padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        val entityLabel = stringResource(
          when (conflict.entityType) {
            com.example.core.model.SyncEntityType.SHOP -> R.string.sync_entity_shop
            com.example.core.model.SyncEntityType.CUSTOMER -> R.string.sync_entity_customer
            com.example.core.model.SyncEntityType.MEASUREMENT -> R.string.sync_entity_measurement
            com.example.core.model.SyncEntityType.ORDER -> R.string.sync_entity_order
            com.example.core.model.SyncEntityType.PAYMENT -> R.string.sync_entity_payment
            com.example.core.model.SyncEntityType.DEVICE_CONFIG -> R.string.sync_entity_device
            com.example.core.model.SyncEntityType.ORDER_RESERVATION -> R.string.sync_entity_reservation
          },
        )
        Text(
          text = stringResource(R.string.sync_conflict_title, entityLabel),
          style = MaterialTheme.typography.titleSmall,
          color = MaterialTheme.colorScheme.error,
        )
        Text(
          text = DateFormatUtils.formatDateTime(conflict.detectedAt),
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }

      Text(text = localSummary, style = MaterialTheme.typography.bodyMedium)
      HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
      Text(text = cloudSummary, style = MaterialTheme.typography.bodyMedium)

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        Button(
          onClick = onKeepLocal,
          enabled = !isBusy,
          modifier = Modifier
            .weight(1f)
            .heightIn(min = 48.dp)
            .testTag("conflict_keep_local_${conflict.conflictId}"),
        ) {
          Text(stringResource(R.string.sync_keep_local))
        }
        OutlinedButton(
          onClick = onUseCloud,
          enabled = !isBusy,
          modifier = Modifier
            .weight(1f)
            .heightIn(min = 48.dp)
            .testTag("conflict_use_cloud_${conflict.conflictId}"),
        ) {
          Text(stringResource(R.string.sync_use_cloud))
        }
      }
    }
  }
}

@Composable
private fun OrderSyncLogCard(
  log: OrderSyncLogEntity,
  modifier: Modifier = Modifier,
) {
  val statusLabel = stringResource(
    when (log.status) {
      OrderSyncLogStatus.QUEUED -> R.string.sync_log_status_queued
      OrderSyncLogStatus.ATTEMPTING -> R.string.sync_log_status_attempting
      OrderSyncLogStatus.SUCCEEDED -> R.string.sync_log_status_succeeded
      OrderSyncLogStatus.FAILED -> R.string.sync_log_status_failed
      OrderSyncLogStatus.CONFLICT -> R.string.sync_log_status_conflict
      OrderSyncLogStatus.REMOTE_APPLIED -> R.string.sync_log_status_remote_applied
      OrderSyncLogStatus.SKIPPED -> R.string.sync_log_status_skipped
      else -> R.string.sync_log_status_queued
    },
  )
  val opLabel = stringResource(
    when (log.operation) {
      OrderSyncLogOperation.CREATE -> R.string.sync_log_op_create
      OrderSyncLogOperation.PAYMENT -> R.string.sync_log_op_payment
      OrderSyncLogOperation.STATUS -> R.string.sync_log_op_status
      OrderSyncLogOperation.DELETE -> R.string.sync_log_op_delete
      OrderSyncLogOperation.ORDER_NUMBER -> R.string.sync_log_op_order_number
      OrderSyncLogOperation.REMOTE_SYNC -> R.string.sync_log_op_remote
      else -> R.string.sync_log_op_update
    },
  )
  val (pillBg, pillFg) = when (log.status) {
    OrderSyncLogStatus.FAILED,
    OrderSyncLogStatus.CONFLICT ->
      MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
    OrderSyncLogStatus.SUCCEEDED,
    OrderSyncLogStatus.REMOTE_APPLIED ->
      MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer
    else ->
      MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
  }
  val orderTitle = if (log.orderNumber != null) {
    stringResource(R.string.sync_log_order_number, log.orderNumber)
  } else {
    stringResource(R.string.sync_log_order_pending, log.orderId.take(8))
  }

  AtelierCard(
    modifier = modifier.testTag("order_sync_log_item_${log.logId}"),
  ) {
    Column(
      modifier = Modifier.padding(14.dp),
      verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          text = "$orderTitle • $opLabel (v${log.orderVersion})",
          style = MaterialTheme.typography.titleSmall,
        )
        StatusPill(
          label = statusLabel,
          containerColor = pillBg,
          contentColor = pillFg,
        )
      }
      Text(
        text = log.summary,
        style = MaterialTheme.typography.bodySmall,
      )
      if (!log.errorMessage.isNullOrBlank()) {
        Text(
          text = log.errorMessage,
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.error,
        )
      }
      Text(
        text = DateFormatUtils.formatDateTime(log.timestamp),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
  }
}
