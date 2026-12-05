package com.example.data.local.repository

import androidx.room.withTransaction
import com.example.core.model.DamanStyle
import com.example.core.model.MeasurementSnapshot
import com.example.core.model.NameSearchMatcher
import com.example.core.model.NeckStyle
import com.example.core.model.PhoneNumberUtils
import com.example.core.model.PocketStyle
import com.example.core.model.ShalwarType
import com.example.core.model.ShoulderType
import com.example.core.model.SilaiStyle
import com.example.core.model.SilaiStyleCodec
import com.example.core.model.SleeveStyle
import com.example.core.model.ShopUserRole
import com.example.core.model.SnapshotJson
import com.example.core.model.SyncEntityType
import com.example.core.model.SyncOperation
import com.example.core.model.TailorValidators
import com.example.data.local.database.DarziDatabase
import com.example.data.local.entities.CustomerEntity
import com.example.data.local.entities.MeasurementEntity
import com.example.data.local.entities.SyncOutboxEntity
import com.example.data.sync.LedgerEntityType
import com.example.data.sync.LedgerOperation
import com.example.data.sync.SyncTelemetryLogger
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class CustomerRepository(
  private val database: DarziDatabase,
  private val shopRepository: ShopRepository,
  private val telemetryLogger: SyncTelemetryLogger = SyncTelemetryLogger.NO_OP,
) {
  private val customerDao = database.customerDao()
  private val measurementDao = database.measurementDao()
  private val deviceSyncDao = database.deviceSyncDao()
  private val outboxDao = database.syncOutboxDao()
  private val json = Json { encodeDefaults = true }

  private suspend fun resolveUserRole(): String =
    deviceSyncDao.getDeviceConfig()?.userRole?.ifBlank { ShopUserRole.OWNER.name }
      ?: ShopUserRole.OWNER.name

  fun observeAllCustomers(): Flow<List<CustomerEntity>> = customerDao.observeAllActive()

  fun observeCustomerIdsWithMeasurements(): Flow<List<String>> =
    measurementDao.observeCustomerIdsWithMeasurements()

  fun observeCustomerCount(): Flow<Int> = customerDao.observeActiveCount()

  fun searchCustomers(query: String): Flow<List<CustomerEntity>> {
    val trimmed = query.trim()
    if (trimmed.isEmpty()) return customerDao.observeAllActive()
    val phoneDigits = if (trimmed.any { it.isDigit() }) {
      PhoneNumberUtils.normalizePakistaniPhone(trimmed)
    } else {
      ""
    }
    return customerDao.observeAllActive().map { customers ->
      customers.filter { customer ->
        NameSearchMatcher.matchesName(customer.name, trimmed) ||
          (phoneDigits.isNotEmpty() && customer.normalizedPhone.contains(phoneDigits)) ||
          (customer.customId.isNotBlank() && customer.customId.contains(trimmed, ignoreCase = true))
      }.sortedBy { it.name.lowercase() }
    }
  }

  fun observeCustomer(customerId: String): Flow<CustomerEntity?> =
    customerDao.observeById(customerId)

  suspend fun getCustomer(customerId: String): CustomerEntity? =
    customerDao.getById(customerId)

  suspend fun findDuplicateByPhone(rawPhone: String): CustomerEntity? {
    val normalized = PhoneNumberUtils.normalizePakistaniPhone(rawPhone)
    if (normalized.isEmpty()) return null
    return customerDao.findActiveByNormalizedPhone(normalized)
  }

  fun observeCurrentMeasurement(customerId: String): Flow<MeasurementEntity?> =
    measurementDao.observeCurrentForCustomer(customerId)

  suspend fun getCurrentMeasurement(customerId: String): MeasurementEntity? =
    measurementDao.getCurrentForCustomer(customerId)

  suspend fun getMeasurementById(measurementId: String): MeasurementEntity? =
    measurementDao.getById(measurementId)

  fun observeMeasurementHistory(customerId: String): Flow<List<MeasurementEntity>> =
    measurementDao.observeHistoryForCustomer(customerId)

  suspend fun getMeasurementHistory(customerId: String): List<MeasurementEntity> =
    measurementDao.getHistoryForCustomer(customerId)

  suspend fun createCustomer(
    name: String,
    rawPhone: String,
    notes: String = "",
    customId: String = "",
    deviceId: String,
    allowDuplicatePhone: Boolean = false,
    nowMillis: Long = System.currentTimeMillis(),
  ): Result<CustomerEntity> {
    val validationError = TailorValidators.validateCustomer(name, rawPhone)
    if (validationError != null) {
      return Result.failure(IllegalArgumentException(validationError))
    }

    val normalizedPhone = PhoneNumberUtils.normalizePakistaniPhone(rawPhone)
    val formattedPhone = PhoneNumberUtils.formatPakistaniPhone(rawPhone)

    var actorRole = ShopUserRole.OWNER.name
    return runCatching {
      database.withTransaction {
        if (!allowDuplicatePhone && normalizedPhone.isNotBlank()) {
          val duplicate = customerDao.findActiveByNormalizedPhone(normalizedPhone)
          if (duplicate != null) {
            throw DuplicateCustomerException(duplicate)
          }
        }
        val shop = shopRepository.ensureDefaultShop(nowMillis = nowMillis)
        actorRole = resolveUserRole()
        val customer = CustomerEntity(
          customerId = UUID.randomUUID().toString(),
          shopId = shop.shopId,
          name = name.trim(),
          phone = formattedPhone,
          normalizedPhone = normalizedPhone,
          notes = notes.trim(),
          customId = customId.trim(),
          createdAt = nowMillis,
          updatedAt = nowMillis,
          version = 1L,
          lastModifiedByDevice = deviceId,
        )
        customerDao.insert(customer)
        outboxDao.enqueue(
          SyncOutboxEntity(
            eventId = UUID.randomUUID().toString(),
            entityType = SyncEntityType.CUSTOMER,
            entityId = customer.customerId,
            operation = SyncOperation.CREATE,
            payloadJson = json.encodeToString(customer),
            createdAt = nowMillis,
          ),
        )
        customer
      }
    }.onSuccess {
      telemetryLogger.logShopLedgerAction(
        entityType = LedgerEntityType.CUSTOMER,
        operation = LedgerOperation.CREATE,
        userRole = actorRole,
      )
    }
  }

  suspend fun updateCustomer(
    customerId: String,
    name: String,
    rawPhone: String,
    notes: String,
    customId: String = "",
    deviceId: String,
    nowMillis: Long = System.currentTimeMillis(),
  ): Result<CustomerEntity> {
    val validationError = TailorValidators.validateCustomer(name, rawPhone)
    if (validationError != null) {
      return Result.failure(IllegalArgumentException(validationError))
    }

    var actorRole = ShopUserRole.OWNER.name
    return runCatching {
      database.withTransaction {
        val existing = customerDao.getById(customerId)
          ?: throw IllegalStateException("Customer not found.")
        actorRole = resolveUserRole()
        val normalizedPhone = PhoneNumberUtils.normalizePakistaniPhone(rawPhone)
        val formattedPhone = PhoneNumberUtils.formatPakistaniPhone(rawPhone)

        val updated = existing.copy(
          name = name.trim(),
          phone = formattedPhone,
          normalizedPhone = normalizedPhone,
          notes = notes.trim(),
          customId = customId.trim(),
          updatedAt = nowMillis,
          version = existing.version + 1L,
          lastModifiedByDevice = deviceId,
        )
        customerDao.update(updated)
        outboxDao.enqueue(
          SyncOutboxEntity(
            eventId = UUID.randomUUID().toString(),
            entityType = SyncEntityType.CUSTOMER,
            entityId = updated.customerId,
            operation = SyncOperation.UPDATE,
            payloadJson = json.encodeToString(updated),
            createdAt = nowMillis,
          ),
        )
        updated
      }
    }.onSuccess {
      telemetryLogger.logShopLedgerAction(
        entityType = LedgerEntityType.CUSTOMER,
        operation = LedgerOperation.UPDATE,
        userRole = actorRole,
      )
    }
  }

  suspend fun softDeleteCustomer(
    customerId: String,
    deviceId: String,
    nowMillis: Long = System.currentTimeMillis(),
  ): Result<Unit> {
    var actorRole = ShopUserRole.OWNER.name
    return runCatching {
      database.withTransaction {
        val existing = customerDao.getById(customerId)
          ?: throw IllegalStateException("Customer not found.")
        actorRole = resolveUserRole()
        val deleted = existing.copy(
          isDeleted = true,
          deletedAt = nowMillis,
          updatedAt = nowMillis,
          version = existing.version + 1L,
          lastModifiedByDevice = deviceId,
        )
        customerDao.update(deleted)
        outboxDao.enqueue(
          SyncOutboxEntity(
            eventId = UUID.randomUUID().toString(),
            entityType = SyncEntityType.CUSTOMER,
            entityId = deleted.customerId,
            operation = SyncOperation.DELETE,
            payloadJson = json.encodeToString(deleted),
            createdAt = nowMillis,
          ),
        )
      }
    }.onSuccess {
      telemetryLogger.logShopLedgerAction(
        entityType = LedgerEntityType.CUSTOMER,
        operation = LedgerOperation.DELETE,
        userRole = actorRole,
      )
    }
  }

  suspend fun saveMeasurement(
    customerId: String,
    snapshot: MeasurementSnapshot,
    neckStyle: NeckStyle? = null,
    damanStyle: DamanStyle? = null,
    pocketStyle: PocketStyle?,
    sleeveStyle: SleeveStyle? = null,
    silaiStyle: SilaiStyle? = null,
    shalwarType: ShalwarType? = null,
    shoulderType: ShoulderType? = null,
    label: String = "Standard",
    deviceId: String,
    nowMillis: Long = System.currentTimeMillis(),
  ): Result<MeasurementEntity> = saveMeasurement(
    customerId = customerId,
    snapshot = snapshot,
    neckStyle = neckStyle,
    damanStyle = damanStyle,
    pocketStyles = setOfNotNull(pocketStyle),
    sleeveStyle = sleeveStyle,
    silaiStyles = setOfNotNull(silaiStyle),
    shalwarType = shalwarType,
    shoulderType = shoulderType,
    label = label,
    deviceId = deviceId,
    nowMillis = nowMillis,
  )

  suspend fun saveMeasurement(
    customerId: String,
    snapshot: MeasurementSnapshot,
    neckStyle: NeckStyle? = null,
    damanStyle: DamanStyle? = null,
    pocketStyles: Set<PocketStyle> = emptySet(),
    sleeveStyle: SleeveStyle? = null,
    silaiStyles: Set<SilaiStyle> = emptySet(),
    shalwarType: ShalwarType? = null,
    shoulderType: ShoulderType? = null,
    label: String = "Standard",
    deviceId: String,
    nowMillis: Long = System.currentTimeMillis(),
  ): Result<MeasurementEntity> {
    val validationError = TailorValidators.validateMeasurement(snapshot)
    if (validationError != null) {
      return Result.failure(IllegalArgumentException(validationError))
    }

    var actorRole = ShopUserRole.OWNER.name
    return runCatching {
      database.withTransaction {
        customerDao.getById(customerId)
          ?: throw IllegalStateException("Customer does not exist.")
        actorRole = resolveUserRole()
        val previousCurrentList = measurementDao.getAllCurrentForCustomer(customerId)
        for (prev in previousCurrentList) {
          val clearedPrev = prev.copy(
            isCurrent = false,
            updatedAt = nowMillis,
            version = prev.version + 1L,
            lastModifiedByDevice = deviceId,
          )
          measurementDao.insert(clearedPrev)
          outboxDao.enqueue(
            SyncOutboxEntity(
              eventId = UUID.randomUUID().toString(),
              entityType = SyncEntityType.MEASUREMENT,
              entityId = clearedPrev.measurementId,
              operation = SyncOperation.UPDATE,
              payloadJson = json.encodeToString(clearedPrev),
              createdAt = nowMillis,
            ),
          )
        }
        measurementDao.clearCurrentFlagForCustomer(customerId, nowMillis)

        val entity = MeasurementEntity(
          measurementId = UUID.randomUUID().toString(),
          customerId = customerId,
          label = label.trim().ifEmpty { "Standard" },
          isCurrent = true,
          kameezLambai = snapshot.kameezLambai,
          tera = snapshot.tera,
          bazu = snapshot.bazu,
          chati = snapshot.chati,
          kamar = snapshot.kamar,
          gheraDaman = snapshot.gheraDaman,
          galaCollar = snapshot.galaCollar,
          cuff = snapshot.cuff,
          shalwarLambai = snapshot.shalwarLambai,
          paincha = snapshot.paincha,
          gheraAsan = snapshot.gheraAsan,
          shalwarGhair = snapshot.shalwarGhair,
          neckStyle = neckStyle,
          damanStyle = damanStyle,
          pocketStyles = pocketStyles,
          sleeveStyle = sleeveStyle,
          silaiStyles = SilaiStyleCodec.ordered(silaiStyles).toSet(),
          shalwarType = shalwarType,
          shoulderType = shoulderType,
          rawInputsJson = SnapshotJson.encodeRawMap(snapshot.rawValues),
          notes = snapshot.notes.trim(),
          createdAt = nowMillis,
          updatedAt = nowMillis,
          version = 1L,
          lastModifiedByDevice = deviceId,
        )
        measurementDao.insert(entity)
        outboxDao.enqueue(
          SyncOutboxEntity(
            eventId = UUID.randomUUID().toString(),
            entityType = SyncEntityType.MEASUREMENT,
            entityId = entity.measurementId,
            operation = SyncOperation.CREATE,
            payloadJson = json.encodeToString(entity),
            createdAt = nowMillis,
          ),
        )
        entity
      }
    }.onSuccess {
      telemetryLogger.logShopLedgerAction(
        entityType = LedgerEntityType.MEASUREMENT,
        operation = LedgerOperation.CREATE,
        userRole = actorRole,
      )
    }
  }

  suspend fun updateMeasurement(
    customerId: String,
    measurementId: String,
    snapshot: MeasurementSnapshot,
    neckStyle: NeckStyle? = null,
    damanStyle: DamanStyle? = null,
    pocketStyle: PocketStyle?,
    sleeveStyle: SleeveStyle? = null,
    silaiStyle: SilaiStyle? = null,
    shalwarType: ShalwarType? = null,
    shoulderType: ShoulderType? = null,
    label: String = "Standard",
    deviceId: String,
    nowMillis: Long = System.currentTimeMillis(),
  ): Result<MeasurementEntity> = updateMeasurement(
    customerId = customerId,
    measurementId = measurementId,
    snapshot = snapshot,
    neckStyle = neckStyle,
    damanStyle = damanStyle,
    pocketStyles = setOfNotNull(pocketStyle),
    sleeveStyle = sleeveStyle,
    silaiStyles = setOfNotNull(silaiStyle),
    shalwarType = shalwarType,
    shoulderType = shoulderType,
    label = label,
    deviceId = deviceId,
    nowMillis = nowMillis,
  )

  suspend fun updateMeasurement(
    customerId: String,
    measurementId: String,
    snapshot: MeasurementSnapshot,
    neckStyle: NeckStyle? = null,
    damanStyle: DamanStyle? = null,
    pocketStyles: Set<PocketStyle> = emptySet(),
    sleeveStyle: SleeveStyle? = null,
    silaiStyles: Set<SilaiStyle> = emptySet(),
    shalwarType: ShalwarType? = null,
    shoulderType: ShoulderType? = null,
    label: String = "Standard",
    deviceId: String,
    nowMillis: Long = System.currentTimeMillis(),
  ): Result<MeasurementEntity> {
    val validationError = TailorValidators.validateMeasurement(snapshot)
    if (validationError != null) {
      return Result.failure(IllegalArgumentException(validationError))
    }

    var actorRole = ShopUserRole.OWNER.name
    return runCatching {
      database.withTransaction {
        val existing = measurementDao.getById(measurementId)
          ?.takeIf { it.customerId == customerId && !it.isDeleted }
          ?: throw IllegalStateException("Measurement record not found.")
        actorRole = resolveUserRole()

        val updated = existing.copy(
          label = label.trim().ifEmpty { "Standard" },
          kameezLambai = snapshot.kameezLambai,
          tera = snapshot.tera,
          bazu = snapshot.bazu,
          chati = snapshot.chati,
          kamar = snapshot.kamar,
          gheraDaman = snapshot.gheraDaman,
          galaCollar = snapshot.galaCollar,
          cuff = snapshot.cuff,
          shalwarLambai = snapshot.shalwarLambai,
          paincha = snapshot.paincha,
          gheraAsan = snapshot.gheraAsan,
          shalwarGhair = snapshot.shalwarGhair,
          neckStyle = neckStyle,
          damanStyle = damanStyle,
          pocketStyles = pocketStyles,
          sleeveStyle = sleeveStyle,
          silaiStyles = SilaiStyleCodec.ordered(silaiStyles).toSet(),
          shalwarType = shalwarType,
          shoulderType = shoulderType,
          rawInputsJson = SnapshotJson.encodeRawMap(snapshot.rawValues),
          notes = snapshot.notes.trim(),
          updatedAt = nowMillis,
          version = existing.version + 1L,
          lastModifiedByDevice = deviceId,
        )
        measurementDao.insert(updated)
        outboxDao.enqueue(
          SyncOutboxEntity(
            eventId = UUID.randomUUID().toString(),
            entityType = SyncEntityType.MEASUREMENT,
            entityId = updated.measurementId,
            operation = SyncOperation.UPDATE,
            payloadJson = json.encodeToString(updated),
            createdAt = nowMillis,
          ),
        )
        updated
      }
    }.onSuccess {
      telemetryLogger.logShopLedgerAction(
        entityType = LedgerEntityType.MEASUREMENT,
        operation = LedgerOperation.UPDATE,
        userRole = actorRole,
      )
    }
  }

  suspend fun setCurrentMeasurement(
    customerId: String,
    measurementId: String,
    deviceId: String,
    nowMillis: Long = System.currentTimeMillis(),
  ): Result<Unit> {
    var actorRole = ShopUserRole.OWNER.name
    return runCatching {
      database.withTransaction {
        val target = measurementDao.getById(measurementId)
          ?.takeIf { it.customerId == customerId && !it.isDeleted }
          ?: throw IllegalStateException("Measurement record not found.")
        actorRole = resolveUserRole()

        val previousCurrentList = measurementDao.getAllCurrentForCustomer(customerId)
          .filter { it.measurementId != target.measurementId }
        for (previousCurrent in previousCurrentList) {
          val clearedPrev = previousCurrent.copy(
            isCurrent = false,
            updatedAt = nowMillis,
            version = previousCurrent.version + 1L,
            lastModifiedByDevice = deviceId,
          )
          measurementDao.insert(clearedPrev)
          outboxDao.enqueue(
            SyncOutboxEntity(
              eventId = UUID.randomUUID().toString(),
              entityType = SyncEntityType.MEASUREMENT,
              entityId = clearedPrev.measurementId,
              operation = SyncOperation.UPDATE,
              payloadJson = json.encodeToString(clearedPrev),
              createdAt = nowMillis,
            ),
          )
        }
        measurementDao.clearCurrentFlagExcept(customerId, target.measurementId, nowMillis)

        val updatedTarget = target.copy(
          isCurrent = true,
          updatedAt = nowMillis,
          version = target.version + 1L,
          lastModifiedByDevice = deviceId,
        )
        measurementDao.insert(updatedTarget)
        outboxDao.enqueue(
          SyncOutboxEntity(
            eventId = UUID.randomUUID().toString(),
            entityType = SyncEntityType.MEASUREMENT,
            entityId = updatedTarget.measurementId,
            operation = SyncOperation.UPDATE,
            payloadJson = json.encodeToString(updatedTarget),
            createdAt = nowMillis,
          ),
        )
      }
    }.onSuccess {
      telemetryLogger.logShopLedgerAction(
        entityType = LedgerEntityType.MEASUREMENT,
        operation = LedgerOperation.UPDATE,
        userRole = actorRole,
      )
    }
  }

  suspend fun softDeleteMeasurement(
    customerId: String,
    measurementId: String,
    deviceId: String,
    nowMillis: Long = System.currentTimeMillis(),
  ): Result<Unit> {
    var actorRole = ShopUserRole.OWNER.name
    var didDelete = false
    return runCatching {
      database.withTransaction {
        val existing = measurementDao.getById(measurementId)
          ?.takeIf { it.customerId == customerId }
          ?: throw IllegalStateException("Measurement record not found.")
        if (existing.isDeleted) return@withTransaction
        actorRole = resolveUserRole()

        val wasCurrent = existing.isCurrent
        val deleted = existing.copy(
          isDeleted = true,
          isCurrent = false,
          updatedAt = nowMillis,
          version = existing.version + 1L,
          lastModifiedByDevice = deviceId,
        )
        measurementDao.insert(deleted)
        outboxDao.enqueue(
          SyncOutboxEntity(
            eventId = UUID.randomUUID().toString(),
            entityType = SyncEntityType.MEASUREMENT,
            entityId = deleted.measurementId,
            operation = SyncOperation.DELETE,
            payloadJson = json.encodeToString(deleted),
            createdAt = nowMillis,
          ),
        )
        didDelete = true

        if (wasCurrent) {
          val fallback = measurementDao.getLatestActiveForCustomer(customerId)
          if (fallback != null && !fallback.isCurrent) {
            val promoted = fallback.copy(
              isCurrent = true,
              updatedAt = nowMillis,
              version = fallback.version + 1L,
              lastModifiedByDevice = deviceId,
            )
            measurementDao.insert(promoted)
            outboxDao.enqueue(
              SyncOutboxEntity(
                eventId = UUID.randomUUID().toString(),
                entityType = SyncEntityType.MEASUREMENT,
                entityId = promoted.measurementId,
                operation = SyncOperation.UPDATE,
                payloadJson = json.encodeToString(promoted),
                createdAt = nowMillis,
              ),
            )
          }
        }
      }
    }.onSuccess {
      if (didDelete) {
        telemetryLogger.logShopLedgerAction(
          entityType = LedgerEntityType.MEASUREMENT,
          operation = LedgerOperation.DELETE,
          userRole = actorRole,
        )
      }
    }
  }
}

class DuplicateCustomerException(val existingCustomer: CustomerEntity) :
  IllegalStateException("Customer already exists with phone ${existingCustomer.phone}")
