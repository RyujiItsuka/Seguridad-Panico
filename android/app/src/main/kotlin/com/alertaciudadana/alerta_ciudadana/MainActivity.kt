package com.alertaciudadana.alerta_ciudadana

import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import io.flutter.embedding.android.FlutterFragmentActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel

class MainActivity : FlutterFragmentActivity() {
    private val CHANNEL = "com.alertaciudadana/hardware_trigger"
    private var methodChannel: MethodChannel? = null
    private var pendingTriggerEmergency: Boolean = false
    private var pendingStopTrackingPin: Boolean = false
    private var pendingSource: String = "power_button_3x"
    private var pendingAlertType: String = "ROBO"

    companion object {
        const val EXTRA_TRIGGER_EMERGENCY = "EXTRA_TRIGGER_EMERGENCY"
        /** Momento (ms) en que el servicio inició la emergencia que abrió la app. */
        const val EXTRA_TRIGGER_TIME = "EXTRA_TRIGGER_TIME"
        /** Más allá de este tiempo, un aviso de emergencia en el Intent se considera viejo. */
        private const val TRIGGER_INTENT_MAX_AGE_MS = 60_000L
        const val EXTRA_STOP_TRACKING_PIN = "EXTRA_STOP_TRACKING_PIN"
        var instance: MainActivity? = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        instance = this
        applyLockScreenFlags(false)

        // Solo iniciar el servicio en primer plano si el usuario ha iniciado sesión
        try {
            if (EmergencyForegroundService.isUserLoggedIn(this)) {
                EmergencyForegroundService.startService(applicationContext)
            }
        } catch (e: Exception) {
            android.util.Log.e("MainActivity", "Error iniciando servicio: ${e.message}")
        }

        checkIntentExtras(intent)
    }

    private fun applyLockScreenFlags(isEmergency: Boolean) {
        if (isEmergency) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                setShowWhenLocked(true)
                setTurnScreenOn(true)
            }
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            )
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                setShowWhenLocked(false)
                setTurnScreenOn(false)
            }
            @Suppress("DEPRECATION")
            window.clearFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            )
        }
    }

    override fun onResume() {
        super.onResume()
        if (!pendingTriggerEmergency) {
            applyLockScreenFlags(false)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        checkIntentExtras(intent)
    }

    private fun checkIntentExtras(intent: Intent?) {
        if (intent == null) return

        // Si se abre por emergencia, cancelar la notificación de alarma
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        notificationManager?.cancel(EmergencyForegroundService.PANIC_NOTIFICATION_ID)

        // Si el usuario NO está autenticado, ignorar cualquier llamada a emergencias
        if (!EmergencyForegroundService.isUserLoggedIn(this)) {
            intent.removeExtra(EXTRA_TRIGGER_EMERGENCY)
            intent.removeExtra("source")
            intent.removeExtra("alert_type")
            pendingTriggerEmergency = false
            return
        }

        if (intent.getBooleanExtra(EXTRA_TRIGGER_EMERGENCY, false)) {
            val src = intent.getStringExtra("source") ?: "power_button_3x"
            val alertType = intent.getStringExtra("alert_type") ?: "ROBO"
            val triggerTime = intent.getLongExtra(EXTRA_TRIGGER_TIME, 0L)
            intent.removeExtra(EXTRA_TRIGGER_EMERGENCY)
            intent.removeExtra(EXTRA_TRIGGER_TIME)
            intent.removeExtra("source")
            intent.removeExtra("alert_type")

            // Android vuelve a entregar el Intent original al abrir la app desde
            // "Recientes" o al recrearla tras cerrar el proceso. Ese aviso es viejo:
            // la alerta ya se envió y no debe mostrarse otra vez "enviando alerta".
            val fromHistory = (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0
            val isStale = triggerTime > 0L && System.currentTimeMillis() - triggerTime > TRIGGER_INTENT_MAX_AGE_MS
            val countdownRunning = EmergencyForegroundService.isEmergencyActive &&
                !EmergencyForegroundService.isEmergencyDispatched
            if (fromHistory || isStale || !countdownRunning ||
                EmergencyForegroundService.isLiveTrackingAlertActive(this)) {
                android.util.Log.i("MainActivity", "Aviso de emergencia antiguo ignorado (historial=$fromHistory, viejo=$isStale, cuentaActiva=$countdownRunning)")
                pendingTriggerEmergency = false
                return
            }

            applyLockScreenFlags(true)
            pendingTriggerEmergency = true
            pendingSource = src
            pendingAlertType = alertType
            triggerPanicFromNative(src, alertType)
        }

        if (intent.getBooleanExtra(EXTRA_STOP_TRACKING_PIN, false)) {
            intent.removeExtra(EXTRA_STOP_TRACKING_PIN)
            pendingStopTrackingPin = true
            runOnUiThread {
                methodChannel?.invokeMethod("onOpenStopTrackingDialog", null)
            }
        }
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        methodChannel = MethodChannel(flutterEngine.dartExecutor.binaryMessenger, CHANNEL)

        methodChannel?.setMethodCallHandler { call, result ->
            when (call.method) {
                "startBackgroundService" -> {
                    if (EmergencyForegroundService.isUserLoggedIn(this)) {
                        EmergencyForegroundService.startService(applicationContext)
                        result.success(true)
                    } else {
                        result.success(false)
                    }
                }
                "startEmergencyFlow" -> {
                    // Ruta única de despacho desde la UI: el servicio nativo hace GPS,
                    // cuenta regresiva, despacho y rastreo. Evita el doble envío.
                    if (EmergencyForegroundService.isUserLoggedIn(this)) {
                        val alertType = call.argument<String>("alertType") ?: "ROBO"
                        val source = call.argument<String>("source") ?: "ui_button"
                        EmergencyForegroundService.triggerEmergency(applicationContext, alertType, source)
                        result.success(true)
                    } else {
                        result.success(false)
                    }
                }
                "dispatchNow" -> {
                    // "ENVIAR AHORA": salta la cuenta regresiva nativa y despacha de inmediato.
                    EmergencyForegroundService.dispatchNow(applicationContext)
                    result.success(true)
                }
                "isIgnoringBatteryOptimizations" -> {
                    val pm = getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
                    result.success(pm?.isIgnoringBatteryOptimizations(packageName) ?: true)
                }
                "requestIgnoreBatteryOptimizations" -> {
                    // Abre el diálogo del sistema "¿Permitir que la app se ejecute siempre
                    // en segundo plano?". Necesario para que el rastreo no se pause con
                    // la pantalla apagada (Doze / ahorro de batería del fabricante).
                    val pm = getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
                    if (pm != null && !pm.isIgnoringBatteryOptimizations(packageName)) {
                        try {
                            startActivity(
                                Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                                    .setData(android.net.Uri.parse("package:$packageName"))
                            )
                            result.success(true)
                        } catch (_: Exception) {
                            try {
                                startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                            } catch (_: Exception) {}
                            result.success(false)
                        }
                    } else {
                        result.success(true)
                    }
                }
                "stopBackgroundService" -> {
                    EmergencyForegroundService.stopService(applicationContext)
                    result.success(true)
                }
                "updateLiveTrackingNotification" -> {
                    val isTracking = call.argument<Boolean>("isTracking") ?: false
                    EmergencyForegroundService.updateTrackingStatus(applicationContext, isTracking)
                    result.success(true)
                }
                "simulatePowerPress3x" -> {
                    if (EmergencyForegroundService.isUserLoggedIn(this)) {
                        triggerPanicFromNative("simulated_power_press_3x", "ROBO")
                        result.success(true)
                    } else {
                        result.success(false)
                    }
                }
                "checkPendingTrigger" -> {
                    if (!EmergencyForegroundService.isUserLoggedIn(this)) {
                        val prefs = getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
                        prefs.edit()
                            .putBoolean("flutter.pending_emergency_dispatched", false)
                            .putBoolean("flutter.pending_emergency_active", false)
                            .putBoolean("flutter.native_dispatched_success", false)
                            .apply()
                        EmergencyForegroundService.isEmergencyDispatched = false
                        EmergencyForegroundService.isEmergencyActive = false
                        pendingTriggerEmergency = false
                        result.success(mapOf("hasPending" to false))
                        return@setMethodCallHandler
                    }
                    val prefs = getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
                    val isDispatched = prefs.getBoolean("flutter.pending_emergency_dispatched", false) || EmergencyForegroundService.isEmergencyDispatched
                    val nativeSuccess = prefs.getBoolean("flutter.native_dispatched_success", false)
                    val isActive = prefs.getBoolean("flutter.pending_emergency_active", false) || EmergencyForegroundService.isEmergencyActive
                    val source = prefs.getString("flutter.pending_emergency_source", pendingSource) ?: pendingSource
                    val alertType = prefs.getString("flutter.pending_emergency_alert_type", pendingAlertType) ?: pendingAlertType

                    if (isDispatched) {
                        prefs.edit()
                            .putBoolean("flutter.pending_emergency_dispatched", false)
                            .putBoolean("flutter.pending_emergency_active", false)
                            .putBoolean("flutter.native_dispatched_success", false)
                            .apply()
                        EmergencyForegroundService.isEmergencyDispatched = false
                        EmergencyForegroundService.isEmergencyActive = false
                        pendingTriggerEmergency = false

                        result.success(mapOf(
                            "hasPending" to true,
                            "isDispatched" to true,
                            "nativeSuccess" to nativeSuccess,
                            "source" to source,
                            "alertType" to alertType
                        ))
                    } else if (EmergencyForegroundService.isLiveTrackingAlertActive(this)) {
                        // La alerta ya salió y su rastreo sigue activo: nada pendiente que mostrar.
                        prefs.edit().putBoolean("flutter.pending_emergency_active", false).apply()
                        pendingTriggerEmergency = false
                        result.success(mapOf("hasPending" to false))
                    } else if (isActive || pendingTriggerEmergency) {
                        prefs.edit()
                            .putBoolean("flutter.pending_emergency_active", false)
                            .apply()
                        EmergencyForegroundService.isEmergencyActive = false
                        pendingTriggerEmergency = false

                        result.success(mapOf(
                            "hasPending" to true,
                            "isDispatched" to false,
                            "source" to source,
                            "alertType" to alertType
                        ))
                    } else {
                        result.success(mapOf("hasPending" to false))
                    }
                }
                "cancelEmergency" -> {
                    EmergencyForegroundService.cancelEmergency(applicationContext)
                    lastPanicTriggerTime = 0L
                    pendingTriggerEmergency = false
                    result.success(true)
                }
                "resetEmergencyState" -> {
                    EmergencyForegroundService.isEmergencyActive = false
                    EmergencyForegroundService.activeCountdownTimer?.cancel()
                    EmergencyForegroundService.activeCountdownTimer = null
                    lastPanicTriggerTime = 0L
                    pendingTriggerEmergency = false
                    result.success(true)
                }
                "checkPendingStopTracking" -> {
                    if (pendingStopTrackingPin) {
                        pendingStopTrackingPin = false
                        result.success(true)
                    } else {
                        result.success(false)
                    }
                }
                "isNativeActive" -> {
                    result.success(true)
                }
                "getDeviceManufacturer" -> {
                    result.success(Build.MANUFACTURER ?: "")
                }
                "openSystemSettings" -> {
                    try {
                        startActivity(Intent(android.provider.Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        result.success(true)
                    } catch (_: Exception) {
                        result.success(false)
                    }
                }
                // Estado de la alerta con rastreo en vivo (para no mostrar otra cuenta
                // regresiva y para restaurar el banner de rastreo al reabrir la app).
                "getActiveAlertState" -> {
                    val active = EmergencyForegroundService.isLiveTrackingAlertActive(this)
                    val reportId = if (active) EmergencyForegroundService.activeAlertReportId(this) else null
                    result.success(mapOf(
                        "liveTrackingActive" to active,
                        "reportId" to reportId
                    ))
                }
                // Token del ciudadano para el servicio nativo (cifrado con Keystore).
                "setSessionToken" -> {
                    val token = call.argument<String>("token")?.trim().orEmpty()
                    if (token.isEmpty()) {
                        SecureSessionStore.clear(applicationContext)
                        result.success(false)
                    } else {
                        result.success(SecureSessionStore.saveToken(applicationContext, token))
                    }
                }
                "clearSessionToken" -> {
                    SecureSessionStore.clear(applicationContext)
                    result.success(true)
                }
                else -> result.notImplemented()
            }
        }

        // Si había llamadas pendientes antes de que Flutter terminara de inicializar
        if (pendingTriggerEmergency) {
            triggerPanicFromNative(pendingSource, pendingAlertType)
        }

        if (pendingStopTrackingPin) {
            runOnUiThread {
                methodChannel?.invokeMethod("onOpenStopTrackingDialog", null)
            }
        }
    }

    private var lastPanicTriggerTime: Long = 0

    fun triggerPanicFromNative(source: String, alertType: String = "ROBO"): Boolean {
        // Bloqueo total si el usuario no ha iniciado sesión
        if (!EmergencyForegroundService.isUserLoggedIn(this)) {
            pendingTriggerEmergency = false
            return false
        }

        // Con una alerta ya despachada y rastreo en vivo activo no se abre otra cuenta regresiva.
        if (EmergencyForegroundService.isLiveTrackingAlertActive(this)) {
            android.util.Log.i("MainActivity", "⛔ Ya hay una alerta activa con rastreo en vivo: no se muestra otra ($source)")
            pendingTriggerEmergency = false
            return false
        }

        pendingSource = source
        pendingAlertType = alertType
        if (methodChannel == null) {
            pendingTriggerEmergency = true
            return false
        }
        val now = System.currentTimeMillis()
        if (now - lastPanicTriggerTime < 2500) {
            // Ignorar disparos duplicados dentro de 2.5 segundos
            return true
        }
        lastPanicTriggerTime = now
        pendingTriggerEmergency = false
        runOnUiThread {
            methodChannel?.invokeMethod("onPanicTriggered", mapOf("source" to source, "alertType" to alertType))
        }
        return true
    }

    fun onEmergencyDispatchedFromNative(alertType: String, source: String, nativeSuccess: Boolean = true, reportId: Long? = null) {
        runOnUiThread {
            methodChannel?.invokeMethod(
                "onEmergencyDispatched",
                mapOf(
                    "alertType" to alertType,
                    "source" to source,
                    "nativeSuccess" to nativeSuccess,
                    "reportId" to reportId,
                ),
            )
        }
    }

    private val physicalKeyTimestamps = mutableListOf<Long>()
    private var lastKeyTime: Long = 0

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val keyCode = event.keyCode
            // Solo volumen: la pulsación de ENCENDIDO ya es contada por el receptor de
            // pantalla del servicio (SCREEN_ON/SCREEN_OFF). Contarla aquí también la
            // duplicaba y hacía vibrar a la 1ª pulsación.
            if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN ||
                keyCode == KeyEvent.KEYCODE_VOLUME_UP) {

                val now = System.currentTimeMillis()
                if (now - lastKeyTime > 60L) {
                    lastKeyTime = now

                    // Misma regla que el servicio: 5 pulsaciones rápidas y seguidas.
                    val reached = EmergencyForegroundService.registerRapidPowerPress(physicalKeyTimestamps, now)
                    val count = physicalKeyTimestamps.size
                    android.util.Log.i("MainActivity", "🔘 Tecla física pulsada (código $keyCode). Acumuladas: $count")

                    if (reached) {
                        physicalKeyTimestamps.clear()
                        android.util.Log.i("MainActivity", "⚡ DISPARO CONFIRMADO POR BOTONES FÍSICOS: 5 pulsaciones rápidas")
                        EmergencyForegroundService.triggerConfirmedHaptic(this)
                        applyLockScreenFlags(true)
                        triggerPanicFromNative("physical_button_rapid", "ROBO")
                        return true
                    }
                    // Sin háptico intermedio: NO vibrar de la 1ª a la 4ª pulsación para no
                    // confundir a las personas. Solo vibra al completar el gesto (5).
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        if (instance == this) {
            instance = null
        }
        super.onDestroy()
    }
}
