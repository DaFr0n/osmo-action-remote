package com.retweakeverything.osmoremote

import android.app.Application
import android.util.Log
import com.retweakeverything.osmoremote.ble.BleSerialLink
import com.retweakeverything.osmoremote.ble.BleCameraScanner
import com.retweakeverything.osmoremote.ble.BleCameraWaker
import com.retweakeverything.osmoremote.ble.PhoneRoute
import com.retweakeverything.osmoremote.ble.PhoneWifi
import com.retweakeverything.osmoremote.ble.BluetoothStateMonitor
import com.retweakeverything.osmoremote.core.CameraConnectionManager
import com.retweakeverything.osmoremote.core.RoutePairingStore
import com.retweakeverything.osmoremote.core.bridge.BridgeClient
import com.retweakeverything.osmoremote.core.bridge.BridgeRoute
import com.retweakeverything.osmoremote.core.bridge.BatteryRoute
import com.retweakeverything.osmoremote.ble.BleCameraTransport
import com.retweakeverything.osmoremote.core.Logger
import com.retweakeverything.osmoremote.core.workflow.WorkflowRunner
import com.retweakeverything.osmoremote.data.PrefsPairingStore
import com.retweakeverything.osmoremote.data.PresetRepository
import com.retweakeverything.osmoremote.data.RouteOption
import com.retweakeverything.osmoremote.data.RouteSelector
import com.retweakeverything.osmoremote.data.Settings
import com.retweakeverything.osmoremote.data.WorkflowRepository
import com.retweakeverything.osmoremote.service.CameraServiceController
import com.retweakeverything.osmoremote.usb.UsbSerialLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Keeps the last couple of thousand log lines in memory for the in-app log view. */
class RingLogger(private val capacity: Int = 2_000) : Logger {
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val _lines = MutableStateFlow<List<String>>(emptyList())
    val lines: StateFlow<List<String>> = _lines

    override fun log(message: String) {
        Log.d("OsmoRemote", message)
        val line = "${fmt.format(Date())}  $message"
        synchronized(this) { _lines.value = (_lines.value + line).takeLast(capacity) }
    }
}

/** Manual dependency wiring; every collaborator is constructed here and injected. */
class AppContainer(app: Application) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val logger = RingLogger()
    val settings = Settings(app)
    val bluetooth = BluetoothStateMonitor(app)
    private val usb = UsbSerialLink(app, logger)
    private val bridge = BridgeClient(usb, scope, logger)
    private val air = BleSerialLink(app, logger)
    private val airBridge = BridgeClient(air, scope, logger)
    val routes = RouteSelector(
        options = listOf(
            RouteOption(
                PhoneRoute(app, logger, BleCameraScanner(app, logger), BleCameraWaker(app, logger), PhoneWifi(app, logger)) {
                    when {
                        usb.findDriver() != null -> BridgeRoute(bridge)
                        air.find() -> BridgeRoute(airBridge)
                        else -> null
                    }
                },
                label = "Phone Bluetooth",
                description = "The phone talks to the camera directly.",
                needsPhoneBluetooth = true,
            ),
            RouteOption(
                BatteryRoute(airBridge, PhoneWifi(app, logger)) { BleCameraTransport(app, logger) },
                label = "ESP32 on battery",
                description = "The app can wake the camera however it went to sleep. Keep the ESP32 powered and near both; its blue light blinks when it is ready. The phone steps in for presets.",
                needsPhoneBluetooth = true,
            ),
            RouteOption(
                BridgeRoute(bridge),
                label = "ESP32 on USB",
                description = "An ESP32 with the osmo-bridge firmware, plugged into the phone, relays every command.",
                needsPhoneBluetooth = false,
            ),
        ),
        settings = settings,
    )
    private val pairings = PrefsPairingStore(app)
    val pairingStore = RoutePairingStore(pairings) { routes.current.value.route }
    val scanner = routes.scanner
    val connection = CameraConnectionManager(
        route = { routes.current.value.route },
        pairingStore = pairingStore,
        scope = scope,
        logger = logger,
        appIdentity = { settings.appIdentity },
        helperPairings = { helper -> RoutePairingStore(pairings) { helper } },
    ).also { it.autoReconnect = settings.autoReconnect }
    /** Workflows run off the main thread so a long or tight loop can never freeze the UI. */
    private val workflowScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val runner = WorkflowRunner(connection, workflowScope, logger = logger)
    val workflows = WorkflowRepository(app, Dispatchers.IO)
    val presets = PresetRepository(app, Dispatchers.IO)
    val announcer = PresetAnnouncer(app, scope, connection.status, presets.presets, { settings.sayPresetNames }, logger)
    val service = CameraServiceController(app, connection, runner, settings, scope)
}

class OsmoApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        container.bluetooth.start()
        container.scope.launch { container.workflows.load() }
        container.scope.launch { container.presets.load() }
        container.service.start()
        container.announcer.start()
    }
}
