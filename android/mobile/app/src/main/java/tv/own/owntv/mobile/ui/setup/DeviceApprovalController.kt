package tv.own.owntv.mobile.ui.setup

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
 * Only temporary network failures may use the seven-day offline grace.
 * Explicit non-active panel responses always deny access.
 */
class DeviceApprovalController(
    private val panel: PanelServerRepository,
) {
    private val lock = Mutex()
    private val expiryScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var expiryJob: Job? = null
    private val mutableState =
        MutableStateFlow<DeviceApprovalState>(DeviceApprovalState.Checking)

    val state: StateFlow<DeviceApprovalState> = mutableState.asStateFlow()

    private var lastCheckElapsed = 0L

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
            mutableState.value = DeviceApprovalState.Checking

            try {
                val registration = panel.registerDevice()
                expiryJob?.cancel()
                mutableState.value = when (registration.status) {
                    PanelDeviceStatus.ACTIVE -> DeviceApprovalState.Active
                    PanelDeviceStatus.PENDING -> DeviceApprovalState.Pending
                    PanelDeviceStatus.BLOCKED -> DeviceApprovalState.Blocked
                    PanelDeviceStatus.REVOKED -> DeviceApprovalState.Revoked
                    PanelDeviceStatus.CONFLICT -> DeviceApprovalState.Conflict
                    PanelDeviceStatus.UNKNOWN,
                    PanelDeviceStatus.CHECKING -> DeviceApprovalState.Unverified
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val decision = offlineDecision(error)
                mutableState.value = decision
                if (decision is DeviceApprovalState.OfflineGrace) {
                    scheduleExpiry(decision.expiresAtMillis)
                } else {
                    expiryJob?.cancel()
                    expiryJob = null
                }
            }
        }
    }

    private fun scheduleExpiry(expiresAtMillis: Long) {
        expiryJob?.cancel()
        expiryJob = expiryScope.launch {
            val remaining = (expiresAtMillis - System.currentTimeMillis()).coerceAtLeast(0L)
            delay(remaining)
            lock.withLock {
                val current = mutableState.value
                if (current is DeviceApprovalState.OfflineGrace &&
                    current.expiresAtMillis == expiresAtMillis
                ) {
                    mutableState.value = DeviceApprovalState.OfflineExpired
                }
            }
        }
    }

    private suspend fun offlineDecision(error: Exception): DeviceApprovalState {
        if (!isTemporaryNetworkFailure(error)) {
            return DeviceApprovalState.Unverified
        }

        val lastApproval = runCatching {
            panel.lastActiveApprovalAtMillis()
        }.getOrDefault(0L)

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
            DeviceApprovalState.OfflineExpired
        }
    }

    private fun isTemporaryNetworkFailure(error: Exception): Boolean =
        when (error) {
            is IOException -> true
            is PanelApiException ->
                error.httpStatus == 408 || error.httpStatus in 500..599
            else -> false
        }

    private companion object {
        const val MIN_CHECK_INTERVAL_MS = 13_000L
        const val OFFLINE_GRACE_MS = 7L * 24L * 60L * 60L * 1000L
    }
}
