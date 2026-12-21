package com.example.navat.service

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.ContactsContract
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.example.navat.navigation.CallAlertState
import com.example.navat.navigation.HudRepository
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Monitors incoming phone call state inside the ForegroundService so ringing alerts
 * work reliably even when the phone screen is locked.
 *
 * Only [TelephonyManager.CALL_STATE_RINGING] activates [HudRepository.callState];
 * [TelephonyManager.CALL_STATE_OFFHOOK] (answered) and [TelephonyManager.CALL_STATE_IDLE]
 * (declined/ended) immediately restore the navigation map.
 */
class CallStateMonitor(context: Context) {

    private val appContext = context.applicationContext
    private val telephonyManager =
        appContext.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
    private val lookupExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val callEpoch = AtomicInteger(0)

    private var isStarted = false
    private var receiverRegistered = false
    private var callbackRegistered = false
    private var api31Callback: Any? = null

    private val phoneStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            if (intent?.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
            val stateStr = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
            val state = when (stateStr) {
                TelephonyManager.EXTRA_STATE_RINGING -> TelephonyManager.CALL_STATE_RINGING
                TelephonyManager.EXTRA_STATE_OFFHOOK -> TelephonyManager.CALL_STATE_OFFHOOK
                TelephonyManager.EXTRA_STATE_IDLE -> TelephonyManager.CALL_STATE_IDLE
                else -> return
            }
            @Suppress("DEPRECATION")
            val incomingNumber = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)
            handleCallStateChange(state, incomingNumber)
        }
    }

    fun start() {
        if (isStarted) return
        isStarted = true

        val filter = IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED)
        runCatching {
            ContextCompat.registerReceiver(
                appContext,
                phoneStateReceiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED
            )
            receiverRegistered = true
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            hasPermission(Manifest.permission.READ_PHONE_STATE) &&
            telephonyManager != null
        ) {
            registerApi31Callback(telephonyManager)
        }
    }

    fun stop() {
        if (!isStarted) return
        isStarted = false
        callEpoch.incrementAndGet()

        if (receiverRegistered) {
            runCatching { appContext.unregisterReceiver(phoneStateReceiver) }
            receiverRegistered = false
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            callbackRegistered &&
            telephonyManager != null
        ) {
            unregisterApi31Callback(telephonyManager)
        }

        if (HudRepository.callState.value.isRinging) {
            HudRepository.callState.value = CallAlertState(isRinging = false)
        }
    }

    /**
     * Releases all listeners and permanently shuts down [lookupExecutor].
     * Call when the owning component is being destroyed.
     */
    fun dispose() {
        stop()
        if (!lookupExecutor.isShutdown) {
            lookupExecutor.shutdownNow()
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun registerApi31Callback(tm: TelephonyManager) {
        val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
            override fun onCallStateChanged(state: Int) {
                handleCallStateChange(state, incomingNumber = null)
            }
        }
        runCatching {
            tm.registerTelephonyCallback(appContext.mainExecutor, cb)
            api31Callback = cb
            callbackRegistered = true
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun unregisterApi31Callback(tm: TelephonyManager) {
        val cb = api31Callback as? TelephonyCallback
        if (cb != null) {
            runCatching { tm.unregisterTelephonyCallback(cb) }
        }
        api31Callback = null
        callbackRegistered = false
    }

    internal fun handleCallStateChange(state: Int, incomingNumber: String?) {
        when (state) {
            TelephonyManager.CALL_STATE_RINGING -> {
                val epoch = if (!HudRepository.callState.value.isRinging) {
                    callEpoch.incrementAndGet()
                } else {
                    callEpoch.get()
                }

                val cleanNumber = incomingNumber?.trim()?.takeIf { it.isNotEmpty() }
                if (cleanNumber == null) {
                    // Preserve an already-resolved label if CallStateListener fires after broadcast.
                    val existing = HudRepository.callState.value
                    if (!existing.isRinging) {
                        HudRepository.callState.value = CallAlertState(
                            isRinging = true,
                            callerLabel = "Incoming Call"
                        )
                    }
                    return
                }

                val formattedNumber = formatPhoneNumber(cleanNumber)
                HudRepository.callState.value = CallAlertState(
                    isRinging = true,
                    callerLabel = formattedNumber
                )

                if (hasPermission(Manifest.permission.READ_CONTACTS)) {
                    lookupExecutor.execute {
                        val contactName = resolveContactDisplayName(cleanNumber)
                        if (contactName != null &&
                            callEpoch.get() == epoch &&
                            HudRepository.callState.value.isRinging
                        ) {
                            HudRepository.callState.value = CallAlertState(
                                isRinging = true,
                                callerLabel = contactName
                            )
                        }
                    }
                }
            }

            TelephonyManager.CALL_STATE_OFFHOOK,
            TelephonyManager.CALL_STATE_IDLE -> {
                callEpoch.incrementAndGet()
                if (HudRepository.callState.value.isRinging) {
                    HudRepository.callState.value = CallAlertState(isRinging = false)
                }
            }
        }
    }

    @SuppressLint("Range")
    private fun resolveContactDisplayName(rawNumber: String): String? {
        if (!hasPermission(Manifest.permission.READ_CONTACTS)) return null
        return runCatching {
            val lookupUri = Uri.withAppendedPath(
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                Uri.encode(rawNumber)
            )
            val projection = arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME)
            appContext.contentResolver.query(lookupUri, projection, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    c.getString(0)?.trim()?.takeIf { it.isNotEmpty() }
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    private fun formatPhoneNumber(rawNumber: String): String {
        val formatted = PhoneNumberUtils.formatNumber(rawNumber, Locale.getDefault().country)
        return formatted?.trim()?.takeIf { it.isNotEmpty() } ?: rawNumber
    }

    private fun hasPermission(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(appContext, permission) ==
            PackageManager.PERMISSION_GRANTED
    }
}
