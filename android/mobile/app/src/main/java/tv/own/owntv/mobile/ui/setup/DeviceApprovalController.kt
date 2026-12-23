package tv.own.owntv.mobile.ui.setup

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

sealed interface DeviceApprovalState {
    val canUseApp: Boolean

    data object Checking : DeviceApprovalState {
        override val canUseApp = false
    }

    data object Active : DeviceApprovalState {
        override val canUseApp = true
    }

    data class OfflineGrace(val expiresAtMillis: Long) : DeviceApprovalState {
        override val canUseApp = true
    }

    data object Pending : DeviceApprovalState {
        override val canUseApp = false
    }

    data object Blocked : DeviceApprovalState {
        override val canUseApp = false
    }

    data object Revoked : DeviceApprovalState {
        override val canUseApp = false
    }

    data object Conflict : DeviceApprovalState {
        override val canUseApp = false
    }

    data object OfflineExpired : DeviceApprovalState {
        override val canUseApp = false
    }

    data object Unverified : DeviceApprovalState {
        override val canUseApp = false
    }
}

/**
 * Owns the single app-wide device approval decision.
 *
 * A previously approved installation is restored from its encrypted local timestamp before
 * the UI is shown. Server checks then run without closing the app while that approval is valid.
 * Only temporary network failures may use the seven-day offline grace. Explicit non-active
 * panel responses always deny access immediately.
 */
class DeviceApprovalController(
    private val panel: PanelServerRepository,
) {
    private val lock = Mutex()
    private val expiryScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var expiryJob: Job? = null

    // Read the saved approval before the first UI state is exposed. This does not renew it.
    private val initialApprovalAtMillis = runCatching {
        panel.cachedLastActiveApprovalAtMillis()
    }.getOrDefault(0L)

    private val mutableState =
        MutableStateFlow(initialState(initialApprovalAtMillis))

    val state: StateFlow<DeviceApprovalState> = mutableState.asStateFlow()

    private var lastCheckElapsed = 0L

    init {
        (mutableState.value as? DeviceApprovalState.OfflineGrace)?.let {
            scheduleExpiry(it.expiresAtMillis)
        }
    }

    suspend fun refresh(force: Boolean = false) = withContext(Dispatchers.IO) {
        lock.withLock {
            val elapsed = SystemClock.elapsedRealtime()

            // Avoid duplicate requests from startup and closely-spaced lifecycle callbacks.
            if (!force && lastCheckElapsed != 0L &&
                elapsed - lastCheckElapsed < MIN_CHECK_INTERVAL_MS
            ) {
                return@withLock
            }

            lastCheckElapsed = elapsed

            // Never replace a usable cached approval with a loading/gate state during a check.
            if (!mutableState.value.canUseApp) {
                setState(DeviceApprovalState.Checking)
            }

            var lastFailure: Exception? = null
            var allFailuresTemporary = true

            for (attempt in 0 until MAX_CHECK_ATTEMPTS) {
                val registration = try {
                    panel.registerDevice()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    lastFailure = error
                    if (!isTemporaryNetworkFailure(error)) {
                        allFailuresTemporary = false
                    }

                    if (attempt < MAX_CHECK_ATTEMPTS - 1) {
                        delay(RETRY_DELAY_MS)
                        continue
                    }

                    null
                } ?: continue

                when (registration.status) {
                    PanelDeviceStatus.ACTIVE -> {
                        setState(DeviceApprovalState.Active)
                        return@withLock
                    }

                    PanelDeviceStatus.PENDING -> {
                        setState(DeviceApprovalState.Pending)
                        return@withLock
                    }

                    PanelDeviceStatus.BLOCKED -> {
                        setState(DeviceApprovalState.Blocked)
                        return@withLock
                    }

                    PanelDeviceStatus.REVOKED -> {
                        setState(DeviceApprovalState.Revoked)
                        return@withLock
                    }

                    PanelDeviceStatus.CONFLICT -> {
                        setState(DeviceApprovalState.Conflict)
                        return@withLock
                    }

                    PanelDeviceStatus.UNKNOWN,
                    PanelDeviceStatus.CHECKING -> {
                        if (attempt < MAX_CHECK_ATTEMPTS - 1) {
                            delay(RETRY_DELAY_MS)
                        } else {
                            setState(DeviceApprovalState.Unverified)
                            return@withLock
                        }
                    }
                }
            }

            val failure = lastFailure
            val decision = if (failure != null && allFailuresTemporary) {
                offlineDecision(failure)
            } else {
                DeviceApprovalState.Unverified
            }
            setState(decision)
        }
    }

    private fun setState(next: DeviceApprovalState) {
        if (next is DeviceApprovalState.OfflineGrace) {
            scheduleExpiry(next.expiresAtMillis)
        } else {
            expiryJob?.cancel()
            expiryJob = null
        }
        mutableState.value = next
    }

    private fun scheduleExpiry(expiresAtMillis: Long) {
        expiryJob?.cancel()
        expiryJob = expiryScope.launch {
            val remaining =
                (expiresAtMillis - System.currentTimeMillis()).coerceAtLeast(0L)
            delay(remaining)

            if (mutableState.value == DeviceApprovalState.OfflineGrace(expiresAtMillis)) {
                mutableState.value = DeviceApprovalState.OfflineExpired
            }
        }
    }

    private suspend fun offlineDecision(error: Exception): DeviceApprovalState {
        if (!isTemporaryNetworkFailure(error)) {
            return DeviceApprovalState.Unverified
        }

        val lastApproval = try {
            panel.lastActiveApprovalAtMillis()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            0L
        }

        if (lastApproval <= 0L) {
            return DeviceApprovalState.Unverified
        }

        val now = System.currentTimeMillis()

        // A clock moved backwards must never extend an offline lease.
        if (now < lastApproval) {
            return DeviceApprovalState.OfflineExpired
        }

        val expiresAt = lastApproval + OFFLINE_GRACE_MS
        return if (now <= expiresAt) {
            DeviceApprovalState.OfflineGrace(expiresAt)
        } else {
            DeviceApprovalState.Unverified
        }
    }

    private fun isTemporaryNetworkFailure(error: Exception): Boolean =
        when (error) {
            is IOException -> true
            is PanelApiException ->
                error.httpStatus == 408 ||
                    error.httpStatus == 429 ||
                    error.httpStatus in 500..599
            else -> false
        }

    private companion object {
        const val MIN_CHECK_INTERVAL_MS = 13_000L
        const val RETRY_DELAY_MS = 5_000L
        const val MAX_CHECK_ATTEMPTS = 2
        const val OFFLINE_GRACE_MS = 7L * 24L * 60L * 60L * 1000L

        fun initialState(lastApprovalAtMillis: Long): DeviceApprovalState {
            if (lastApprovalAtMillis <= 0L) {
                return DeviceApprovalState.Checking
            }

            val now = System.currentTimeMillis()
            if (now < lastApprovalAtMillis) {
                return DeviceApprovalState.OfflineExpired
            }

            val expiresAt = lastApprovalAtMillis + OFFLINE_GRACE_MS
            return if (now <= expiresAt) {
                DeviceApprovalState.OfflineGrace(expiresAt)
            } else {
                // Let the two quiet server attempts run before showing an unverified state.
                DeviceApprovalState.Checking
            }
        }
    }
}
