package com.xiaozhu.zftransfer

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Pure rules for Bluetooth wake-up and SnapBridge-mode hotspots, kept separate from Android framework calls so
 * they can be unit-tested directly.
 */
object BleWakeRules {
    const val SNAPBRIDGE_SUFFIX = "_SnapBridge"
    const val SNAPBRIDGE_PTP_NAME = "Android Device"
    const val DEFAULT_PTP_NAME = "ZfTransfer"
    const val NIKON_MANUFACTURER_ID = 0x0399

    fun isSnapBridgeSsid(ssid: String?): Boolean {
        val clean = ssid.orEmpty().trim('"').trim()
        return clean.contains("SnapBridge", ignoreCase = true)
    }

    fun ptpClientNameFor(ssid: String?): String =
        if (isSnapBridgeSsid(ssid)) SNAPBRIDGE_PTP_NAME else DEFAULT_PTP_NAME

    fun baseCameraName(name: String?): String? =
        name.orEmpty().trim('"').trim().removeSuffix(SNAPBRIDGE_SUFFIX).takeIf { it.isNotBlank() }

    /**
     * Picks a woken camera hotspot from nearby Wi-Fi scan results:
     * names containing "SnapBridge" or starting with a saved camera name (case-insensitive), strongest RSSI first.
     */
    fun matchHotspotSsid(scanCandidates: List<Pair<String, Int>>, savedCameraNames: Set<String>): String? {
        val prefixes = savedCameraNames.mapNotNull(::baseCameraName)
        return scanCandidates.asSequence()
            .map { (ssid, level) -> ssid.trim('"').trim() to level }
            .filter { (ssid, _) ->
                ssid.isNotBlank() && ssid != "<unknown ssid>" && (
                    ssid.contains("SnapBridge", ignoreCase = true) ||
                        prefixes.any { prefix -> ssid.startsWith(prefix, ignoreCase = true) }
                    )
            }
            .sortedByDescending { it.second }
            .map { it.first }
            .firstOrNull()
    }

    /**
     * Whether [ssid] is "<Bluetooth name>_SnapBridge", the wrong guess earlier builds prefilled (the Bluetooth name,
     * e.g. Z_f_8008408, differs from the Wi-Fi one, e.g. NIKON_Z_f_08408_SnapBridge).
     */
    fun isGuessedFromBluetoothName(ssid: String?, bluetoothName: String?): Boolean {
        val base = baseCameraName(ssid) ?: return false
        val bt = bluetoothName.orEmpty().trim()
        return bt.isNotEmpty() && base.equals(bt, ignoreCase = true)
    }

    /** Fallback target SSID when Wi-Fi scan results are empty or throttled by the OS. */
    fun fallbackWakeSsid(savedSsid: String?, pairedCameraName: String?): String? {
        val base = baseCameraName(savedSsid) ?: baseCameraName(pairedCameraName) ?: return null
        return base + SNAPBRIDGE_SUFFIX
    }

    /** Matches our paired camera's BLE advertisement: manufacturer 0x0399 carrying the first 4 bytes of our identity. */
    fun matchesIdentityPrefix(manufacturerData: ByteArray?, identity: ByteArray): Boolean =
        manufacturerData != null && manufacturerData.size >= 4 && identity.size >= 4 &&
            manufacturerData[0] == identity[0] &&
            manufacturerData[1] == identity[1] &&
            manufacturerData[2] == identity[2] &&
            manufacturerData[3] == identity[3]

    /** Recognizes a Nikon camera in Bluetooth pairing mode or classic discovery. */
    fun looksLikeNikonCamera(name: String?, hasNikonManufacturer: Boolean = false, hasNikonService: Boolean = false): Boolean {
        val n = name.orEmpty().trim()
        return hasNikonManufacturer || hasNikonService ||
            n.startsWith("Z_", ignoreCase = true) ||
            n.startsWith("Z ", ignoreCase = true) ||
            n.contains("NIKON", ignoreCase = true)
    }

    /** Major class "Imaging" (cameras, printers, scanners) in the Bluetooth Class of Device. */
    const val MAJOR_CLASS_IMAGING = 0x0600

    /**
     * Whether a classic (BR/EDR) discovery result is the camera we are pairing with. Classic discovery often reports
     * the device before its name is known, so an Imaging device class also counts; when the LE advertisement gave a
     * name, a classic name must match it exactly.
     */
    fun isPairingCameraClassic(classicName: String?, majorDeviceClass: Int?, leName: String?): Boolean {
        val name = classicName.orEmpty().trim()
        val le = leName.orEmpty().trim()
        if (name.isNotEmpty()) {
            if (le.isNotEmpty() && looksLikeNikonCamera(le)) return name.equals(le, ignoreCase = true)
            return looksLikeNikonCamera(name)
        }
        return majorDeviceClass == MAJOR_CLASS_IMAGING
    }

    /** Prefers a classic address different from the LE one; falls back to an equal one only if nothing else matched. */
    fun preferClassicAddress(candidates: List<String>, leAddress: String): String? =
        candidates.firstOrNull { !it.equals(leAddress, ignoreCase = true) } ?: candidates.firstOrNull()

    /** HCI 0x13 "remote user terminated": the camera itself refused (e.g. parked on its Wi-Fi waiting screen). */
    const val GATT_STATUS_CAMERA_REFUSED = 19

    /**
     * Whether a failed GATT connect is worth retrying. 133 (GATT_ERROR) and timeouts are Android-side and usually
     * transient right after a scan or a bond; the camera refusing (19) will not change by retrying.
     */
    fun isRetryableGattStatus(status: Int): Boolean = status != GATT_STATUS_CAMERA_REFUSED

    fun parseIdentityHex(hex: String?): ByteArray? {
        val clean = hex?.trim()?.lowercase() ?: return null
        if (clean.length != 16 || !clean.all { it in '0'..'9' || it in 'a'..'f' }) return null
        return ByteArray(8) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }

    fun formatIdentityHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }
}

/**
 * Persists the controller identity in the same `ble_experiment` / `identity` preference used during the spike
 * so an already-paired camera stays paired without re-pairing.
 */
class BleWakeStore(private val prefs: SharedPreferences) {
    constructor(context: Context) : this(context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))

    companion object {
        const val PREFS_NAME = "ble_experiment"
        private const val KEY_IDENTITY = "identity"
        private const val KEY_PAIRED = "paired"
        private const val KEY_CAMERA_NAME = "camera_name"
        private const val KEY_CLASSIC = "classic"
    }

    val identityHex: String?
        get() = prefs.getString(KEY_IDENTITY, null)?.takeIf { BleWakeRules.parseIdentityHex(it) != null }

    val identityBytes: ByteArray?
        get() = BleWakeRules.parseIdentityHex(identityHex)

    /**
     * Paired only after a real pairing succeeded ([markPaired]). An identity left by the experiment alone does not
     * count: the camera may never have accepted it, and waking would then fail with a vague "camera not found".
     */
    val isPaired: Boolean
        get() = identityBytes != null && prefs.getBoolean(KEY_PAIRED, false)

    val cameraName: String?
        get() = prefs.getString(KEY_CAMERA_NAME, null)?.takeIf { it.isNotBlank() }

    val classicAddress: String?
        get() = prefs.getString(KEY_CLASSIC, null)?.takeIf { it.isNotBlank() }

    fun getOrCreateIdentityHex(): String {
        identityHex?.let { return it }
        val bytes = ByteArray(8).also { SecureRandom().nextBytes(it) }
        val hex = BleWakeRules.formatIdentityHex(bytes)
        prefs.edit().putString(KEY_IDENTITY, hex).commit()
        return hex
    }

    fun markPaired(cameraName: String?, classicAddress: String?) {
        prefs.edit().apply {
            putBoolean(KEY_PAIRED, true)
            if (!cameraName.isNullOrBlank()) putString(KEY_CAMERA_NAME, cameraName.trim())
            if (!classicAddress.isNullOrBlank()) putString(KEY_CLASSIC, classicAddress.trim())
        }.commit()
    }

    /** Clears the paired state in the app while keeping or clearing the stored camera metadata. */
    fun unpair() {
        prefs.edit()
            .putBoolean(KEY_PAIRED, false)
            .remove(KEY_CAMERA_NAME)
            .remove(KEY_CLASSIC)
            .commit()
    }
}

sealed class BleWakeOutcome {
    /** [hotspot] is the camera's own SSID and password from 0x2004, or null when it could not be decoded. */
    data class Woken(val hotspot: CameraHotspot? = null) : BleWakeOutcome()
    data object Cancelled : BleWakeOutcome()
    data class Failed(val issue: UserIssue) : BleWakeOutcome()
}

sealed class BlePairOutcome {
    data class Paired(val cameraName: String) : BlePairOutcome()
    data class ExistingBond(val bondedName: String) : BlePairOutcome()
    data object Cancelled : BlePairOutcome()
    data class Failed(val title: String, val message: String, val recovery: Recovery = Recovery.NONE) : BlePairOutcome()
}

/** Polls [queue] in short slices so a long Bluetooth wait stops soon after [cancelled] turns true. */
private fun <T> LinkedBlockingQueue<T>.pollUnless(seconds: Long, cancelled: () -> Boolean): T? {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
    while (!cancelled()) {
        val left = deadline - System.nanoTime()
        if (left <= 0) return null
        poll(minOf(left, TimeUnit.MILLISECONDS.toNanos(300)), TimeUnit.NANOSECONDS)?.let { return it }
    }
    return null
}

/**
 * Bluetooth Low Energy wake-up and pairing for Nikon smart-device mode.
 */
@SuppressLint("MissingPermission")
class CameraBluetooth(private val context: Context, private val store: BleWakeStore, private val log: (String) -> Unit) {
    companion object {
        private const val CONTROLLER_NAME = "ZfTransfer"
        fun requiredPermissions(): Array<String> =
            if (Build.VERSION.SDK_INT >= 31) {
                arrayOf("android.permission.BLUETOOTH_SCAN", "android.permission.BLUETOOTH_CONNECT")
            } else {
                arrayOf("android.permission.ACCESS_FINE_LOCATION")
            }

        fun hasPermissions(context: Context): Boolean =
            requiredPermissions().all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    }

    private fun adapter(): BluetoothAdapter? =
        context.getSystemService(BluetoothManager::class.java)?.adapter

    /** Checks if the phone already holds a classic Bluetooth bond to a Nikon camera in system settings. */
    fun findExistingNikonBond(): BluetoothDevice? {
        if (!hasPermissions(context)) return null
        val adapter = adapter() ?: return null
        if (!adapter.isEnabled) return null
        return runCatching {
            adapter.bondedDevices?.firstOrNull { device ->
                BleWakeRules.looksLikeNikonCamera(device.name)
            }
        }.getOrNull()
    }

    /**
     * Pairs our controller identity with a camera in "配对（Bluetooth）" mode, in the order the camera expects.
     * Nikon smart-device mode needs a Bluetooth Classic bond, and the camera's classic side is only discoverable
     * after our identity has been written over GATT (nsg's protocol notes; order follows its Android flow):
     * 1) Asks the user to forget an existing system bond first, if any.
     * 2) LE scan for the camera's pairing advertisement (temporary LE address).
     * 3) 4-step GATT handshake, controller name, device info reads; GATT is then closed.
     * 4) After a short pause, classic discovery for the camera's BR/EDR address.
     * 5) Classic bond; when the found address equals the LE one, BR/EDR is requested explicitly so Android does not
     *    pick LE (which only times out with SMP_RSP_TIMEOUT). The user compares the code on phone and camera.
     */
    fun pair(status: (String) -> Unit, cancelled: () -> Boolean = { false }): BlePairOutcome {
        if (!hasPermissions(context)) {
            return BlePairOutcome.Failed("需要附近设备权限", "请在应用权限里允许「附近设备」，再开始配对。", Recovery.APP_SETTINGS)
        }
        val adapter = adapter()
        if (adapter == null || !adapter.isEnabled) {
            return BlePairOutcome.Failed("手机蓝牙未打开", "请先打开手机蓝牙，再开始配对。", Recovery.BLUETOOTH_SETTINGS)
        }
        findExistingNikonBond()?.let { bonded ->
            val label = bonded.name ?: bonded.address
            log("BlePair: existing bond found ($label); asking user to forget first")
            return BlePairOutcome.ExistingBond(label)
        }

        val identityHex = store.getOrCreateIdentityHex()
        val identity = BleWakeRules.parseIdentityHex(identityHex)!!
        status("正在搜索相机…\n请让相机停在「配对（Bluetooth）」等待画面。")

        val found = findPairingCameraLe(adapter, cancelled)
        if (cancelled()) return BlePairOutcome.Cancelled
        if (found == null) return BlePairOutcome.Failed(
            "没有找到等待配对的相机",
            "请让相机停在「网络 → 连接至智能设备 → 配对（Bluetooth）」的等待画面，手机靠近相机后重试。手机后台开着 SnapBridge 时，先把它强行停止。"
        )
        val (leDevice, leName) = found
        // Connecting the instant the scan stops often fails with GATT_ERROR 133; give the stack a moment.
        if (sleepUnless(400, cancelled)) return BlePairOutcome.Cancelled
        log("BlePair: connecting GATT to …${leDevice.address.takeLast(5)}")
        status("已找到相机，正在建立蓝牙连接…")

        val cameraName = try {
            GattSession(context, identity, CONTROLLER_NAME, wake = false, pairing = true, device = leDevice, log = log).run()
                .ifBlank { leName ?: "Nikon 相机" }
        } catch (e: Exception) {
            log("BlePair GATT failed: ${e.javaClass.simpleName}: ${e.message}")
            if (cancelled()) return BlePairOutcome.Cancelled
            return BlePairOutcome.Failed(
                "蓝牙连接中断",
                "相机没有完成蓝牙握手。请确认相机还停在「配对（Bluetooth）」画面，然后重试。"
            )
        }
        if (cancelled()) return BlePairOutcome.Cancelled

        // The camera opens its classic side once our identity is written; give it a moment after GATT closes.
        status("蓝牙握手完成，正在查找相机的配对信息…")
        if (sleepUnless(1500, cancelled)) return BlePairOutcome.Cancelled
        val classic = discoverClassicCamera(adapter, leName ?: cameraName, leDevice.address, cancelled)
            ?: store.classicAddress?.let { runCatching { adapter.getRemoteDevice(it) }.getOrNull() }
        if (cancelled()) return BlePairOutcome.Cancelled
        if (classic == null) {
            log("BlePair: classic address not found after handshake; not bonding the temporary LE address")
            return BlePairOutcome.Failed(
                "没找到相机的经典蓝牙",
                "蓝牙握手已完成，但手机没搜到相机用于配对的蓝牙地址。请让相机继续停在「配对（Bluetooth）」等待画面，手机靠近相机后再点一次「开始配对」。",
                Recovery.NONE
            )
        }
        val sameAsLe = classic.address.equals(leDevice.address, ignoreCase = true)
        log("BlePair: classic=…${classic.address.takeLast(5)} sameAsLe=$sameAsLe")

        status("请核对手机和相机上的认证码\n一致时手机点「配对」，相机按 OK。")
        val bondedOk = performClassicBond(classic, forceClassic = sameAsLe, status = status, cancelled = cancelled)
        if (cancelled()) return BlePairOutcome.Cancelled
        if (!bondedOk) {
            return BlePairOutcome.Failed(
                "配对没有完成",
                "手机或相机上的配对确认没有通过。请在两边都出现认证码后尽快确认；如果手机蓝牙列表里还有这台相机的旧记录，先在蓝牙设置里忽略它，再重新配对。",
                Recovery.BLUETOOTH_SETTINGS
            )
        }

        store.markPaired(cameraName, classic.address)
        log("BlePair: paired camera=$cameraName classic=…${classic.address.takeLast(5)}")
        return BlePairOutcome.Paired(cameraName)
    }

    /** Sleeps in short slices; returns true if [cancelled] turned true meanwhile. */
    private fun sleepUnless(millis: Long, cancelled: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis)
        while (System.nanoTime() < deadline) {
            if (cancelled()) return true
            Thread.sleep(100)
        }
        return cancelled()
    }

    private fun deviceExtra(intent: Intent): BluetoothDevice? =
        if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION") intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }

    /** LE scan for a camera in pairing mode; returns the device and the name it advertised. */
    private fun findPairingCameraLe(adapter: BluetoothAdapter, cancelled: () -> Boolean): Pair<BluetoothDevice, String?>? {
        val scanner = adapter.bluetoothLeScanner ?: return null
        val found = LinkedBlockingQueue<Pair<BluetoothDevice, String?>>()
        val callback = object : ScanCallback() {
            override fun onScanResult(type: Int, r: ScanResult) {
                val rec = r.scanRecord ?: return
                val m = rec.getManufacturerSpecificData(BleWakeRules.NIKON_MANUFACTURER_ID)
                val name = (rec.deviceName ?: runCatching { r.device.name }.getOrNull())?.trimEnd('\u0000')?.trim()
                val nikonService = rec.serviceUuids?.any { it.uuid.toString().startsWith("0000de00", ignoreCase = true) } == true
                if (BleWakeRules.looksLikeNikonCamera(name, m != null, nikonService) && r.rssi > -85) {
                    log("BlePair LE found: name=$name rssi=${r.rssi} nikonSvc=$nikonService addr=…${r.device.address.takeLast(5)}")
                    found.offer(r.device to name?.takeIf { it.isNotBlank() })
                }
            }
            override fun onScanFailed(code: Int) {
                log("BlePair LE scan failed code=$code")
            }
        }
        runCatching { if (adapter.isDiscovering) adapter.cancelDiscovery() }
        scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
        return try {
            found.pollUnless(35, cancelled)
        } finally {
            runCatching { scanner.stopScan(callback) }
        }
    }

    /**
     * Classic (BR/EDR) discovery for the camera after the GATT handshake. Names often arrive after the device, so
     * ACTION_NAME_CHANGED is watched and an Imaging class with no name counts. An address different from the LE one
     * is returned at once; one equal to it is kept only as a fallback. Discovery restarts when a round ends.
     */
    private fun discoverClassicCamera(adapter: BluetoothAdapter, cameraName: String?, leAddress: String, cancelled: () -> Boolean): BluetoothDevice? {
        val candidates = java.util.concurrent.CopyOnWriteArrayList<String>()
        val distinct = LinkedBlockingQueue<String>()
        val discoveryFinished = LinkedBlockingQueue<Unit>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                when (intent.action) {
                    BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> { discoveryFinished.offer(Unit); return }
                    BluetoothDevice.ACTION_FOUND, BluetoothDevice.ACTION_NAME_CHANGED -> Unit
                    else -> return
                }
                val d = deviceExtra(intent) ?: return
                if (d.type == BluetoothDevice.DEVICE_TYPE_LE) return
                val name = intent.getStringExtra(BluetoothDevice.EXTRA_NAME) ?: runCatching { d.name }.getOrNull()
                val cls = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_CLASS, BluetoothClass::class.java)
                } else {
                    @Suppress("DEPRECATION") intent.getParcelableExtra(BluetoothDevice.EXTRA_CLASS)
                } ?: runCatching { d.bluetoothClass }.getOrNull()
                val major = cls?.majorDeviceClass
                if (!BleWakeRules.isPairingCameraClassic(name, major, cameraName)) return
                if (candidates.any { it.equals(d.address, ignoreCase = true) }) return
                val same = d.address.equals(leAddress, ignoreCase = true)
                log("BlePair classic found: name=$name class=${major?.let { "%04x".format(it) }} type=${d.type} sameAsLe=$same addr=…${d.address.takeLast(5)}")
                candidates.add(d.address)
                if (!same) distinct.offer(d.address)
            }
        }
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothDevice.ACTION_NAME_CHANGED)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
        }
        context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        fun restartDiscovery() = runCatching {
            if (adapter.isDiscovering) adapter.cancelDiscovery()
            adapter.startDiscovery()
        }.getOrDefault(false)
        try {
            log("BlePair classic discovery (after handshake) started=${restartDiscovery()}")
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            while (!cancelled()) {
                val left = TimeUnit.NANOSECONDS.toSeconds(deadline - System.nanoTime())
                if (left <= 0) break
                distinct.pollUnless(minOf(left, 1), cancelled)?.let { return adapter.getRemoteDevice(it) }
                if (discoveryFinished.poll() != null) {
                    log("BlePair classic discovery round ended (${candidates.size} candidate(s)); restarting=${restartDiscovery()}")
                }
            }
            val picked = BleWakeRules.preferClassicAddress(candidates, leAddress)
            if (picked == null) log("BlePair classic address not found within 20 s")
            return picked?.let { runCatching { adapter.getRemoteDevice(it) }.getOrNull() }
        } finally {
            runCatching { if (adapter.isDiscovering) adapter.cancelDiscovery() }
            runCatching { context.unregisterReceiver(receiver) }
        }
    }

    /**
     * Starts the bond. With [forceClassic], tries the hidden `createBond(int transport)` (public only from API 37)
     * with BR/EDR first, and falls back to the plain call. The system log line `btm_sec_bond_by_transport:
     * Transport used N` shows what Android actually used (1 = BR/EDR, 2 = LE).
     */
    private fun startBond(target: BluetoothDevice, forceClassic: Boolean): Boolean {
        if (forceClassic) {
            val viaTransport = runCatching {
                BluetoothDevice::class.java.getMethod("createBond", Int::class.javaPrimitiveType)
                    .invoke(target, BluetoothDevice.TRANSPORT_BREDR) as Boolean
            }
            viaTransport.onSuccess {
                log("BlePair createBond(…${target.address.takeLast(5)}, BR/EDR) -> $it")
                return it
            }
            log("BlePair createBond with transport unavailable (${viaTransport.exceptionOrNull()?.javaClass?.simpleName}); falling back to AUTO")
        }
        val started = target.createBond()
        log("BlePair createBond(…${target.address.takeLast(5)}) -> $started")
        return started
    }

    private fun performClassicBond(target: BluetoothDevice, forceClassic: Boolean, status: (String) -> Unit, cancelled: () -> Boolean): Boolean {
        if (target.bondState == BluetoothDevice.BOND_BONDED) {
            log("BlePair: already bonded with …${target.address.takeLast(5)}")
            return true
        }
        val outcomes = LinkedBlockingQueue<Int>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                val dev = deviceExtra(i)
                if (dev != null && !dev.address.equals(target.address, ignoreCase = true)) return
                when (i.action) {
                    BluetoothDevice.ACTION_PAIRING_REQUEST -> {
                        // Leave the system dialog alone (no abort, no auto-confirm); just tell the user what to compare.
                        val variant = i.getIntExtra(BluetoothDevice.EXTRA_PAIRING_VARIANT, -1)
                        val key = i.getIntExtra(BluetoothDevice.EXTRA_PAIRING_KEY, -1)
                        log("BlePair pairing request variant=$variant hasKey=${key >= 0}")
                        status(
                            if (key >= 0) "请核对认证码 %06d\n手机和相机显示一致时，手机点「配对」，相机按 OK。".format(key)
                            else "请在手机和相机上确认配对\n手机点「配对」，相机按 OK。"
                        )
                    }
                    BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                        val state = i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)
                        log("BlePair bond state -> $state")
                        if (state == BluetoothDevice.BOND_BONDED || state == BluetoothDevice.BOND_NONE) outcomes.offer(state)
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_PAIRING_REQUEST)
        }
        context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        return try {
            val started = startBond(target, forceClassic)
            if (!started) return target.bondState == BluetoothDevice.BOND_BONDED
            val finalState = outcomes.pollUnless(60, cancelled)
            finalState == BluetoothDevice.BOND_BONDED
        } finally {
            runCatching { context.unregisterReceiver(receiver) }
        }
    }

    /**
     * Wakes the camera's Wi-Fi hotspot over BLE using our paired identity:
     * scans for the camera's advertisement carrying the first 4 bytes of our identity, runs the 4-step handshake,
     * reads 0x2004, and writes 0x01 to 0x2005.
     */
    fun wakeHotspot(status: (String) -> Unit, cancelled: () -> Boolean = { false }): BleWakeOutcome {
        val identity = store.identityBytes?.takeIf { store.isPaired }
            ?: return BleWakeOutcome.Failed(UserIssue("还没有配对蓝牙", "请先在「更多 → 蓝牙唤醒相机」里配对，或在相机上手动开启 Wi-Fi。", Recovery.NONE))
        if (!hasPermissions(context)) {
            return BleWakeOutcome.Failed(UserIssue("需要附近设备权限", "蓝牙唤醒相机需要「附近设备」权限。也可以在相机上手动开启 Wi-Fi。", Recovery.APP_SETTINGS))
        }
        val adapter = adapter()
        if (adapter == null || !adapter.isEnabled) {
            return BleWakeOutcome.Failed(UserIssue("手机蓝牙未打开", "打开蓝牙后再点「连接相机」，应用会自动唤醒相机 Wi-Fi。也可以在相机上手动开启 Wi-Fi。", Recovery.BLUETOOTH_SETTINGS))
        }

        status("正在通过蓝牙寻找相机…")
        val camera = findPairedCameraAdvertising(adapter, identity, cancelled)
        if (cancelled()) return BleWakeOutcome.Cancelled
        if (camera == null) return BleWakeOutcome.Failed(
            UserIssue(
                "蓝牙没找到相机",
                "请确认相机已开机、没有进入休眠（半按快门可唤醒），并靠近手机。\n" +
                    "手机后台开着 SnapBridge 时，它会占用相机蓝牙，先把它强行停止。\n" +
                    "也可以在相机上手动开启 Wi-Fi。",
                Recovery.WIFI_SETTINGS
            )
        )

        status("已找到相机，正在开启相机 Wi-Fi…")
        // Connecting the instant the scan stops often fails with GATT_ERROR 133; give the stack a moment.
        if (sleepUnless(400, cancelled)) return BleWakeOutcome.Cancelled
        return try {
            val session = GattSession(context, identity, "Android_ZfTransfer", wake = true, pairing = false, device = camera, log = log, cancelled = cancelled)
            val name = session.run()
            if (cancelled()) return BleWakeOutcome.Cancelled
            if (name.isNotBlank() && store.cameraName.isNullOrBlank()) {
                store.markPaired(name, null)
            }
            BleWakeOutcome.Woken(session.hotspot)
        } catch (e: GattDisconnectedException) {
            log("BleWake disconnected (status=${e.status}): ${e.message}")
            if (cancelled()) return BleWakeOutcome.Cancelled
            BleWakeOutcome.Failed(
                if (e.status == BleWakeRules.GATT_STATUS_CAMERA_REFUSED) UserIssue(
                    "相机断开了蓝牙",
                    "相机停在 Wi-Fi 等待画面时会拒绝唤醒，请在相机上按 MENU 退出后重试。\n" +
                        "如果在 SnapBridge 里重新配对过，相机会忘记本应用，需要在「更多 → 蓝牙唤醒相机」里重新配对。",
                    Recovery.WIFI_SETTINGS
                ) else UserIssue(
                    "蓝牙连接没建立",
                    "手机找到了相机，但蓝牙连接没有建立，通常是暂时的。请稍等几秒再点「连接相机」；也可以在相机上手动开启 Wi-Fi。",
                    Recovery.WIFI_SETTINGS
                )
            )
        } catch (e: Exception) {
            log("BleWake failed: ${e.javaClass.simpleName}: ${e.message}")
            BleWakeOutcome.Failed(
                UserIssue(
                    "没能唤醒相机 Wi-Fi",
                    "蓝牙连接中途断开。请确认 SnapBridge 没在后台运行、相机没停在等待画面，然后重试；也可以在相机上手动开启 Wi-Fi。",
                    Recovery.WIFI_SETTINGS
                )
            )
        }
    }

    private fun findPairedCameraAdvertising(adapter: BluetoothAdapter, identity: ByteArray, cancelled: () -> Boolean): BluetoothDevice? {
        val scanner = adapter.bluetoothLeScanner ?: return null
        val found = LinkedBlockingQueue<BluetoothDevice>()
        val callback = object : ScanCallback() {
            override fun onScanResult(type: Int, r: ScanResult) {
                val m = r.scanRecord?.getManufacturerSpecificData(BleWakeRules.NIKON_MANUFACTURER_ID) ?: return
                if (BleWakeRules.matchesIdentityPrefix(m, identity)) {
                    log("BleWake scan matched camera rssi=${r.rssi}")
                    found.offer(r.device)
                }
            }
            override fun onScanFailed(code: Int) {
                log("BleWake scan failed code=$code")
            }
        }
        scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
        return try {
            found.pollUnless(12, cancelled)
        } finally {
            runCatching { scanner.stopScan(callback) }
        }
    }

    /**
     * Scans nearby Wi-Fi networks for up to [timeoutSeconds] to find the hotspot opened by the wake command.
     */
    fun scanForWokenHotspot(savedCameraNames: Set<String>, timeoutSeconds: Int = 12, cancelled: () -> Boolean = { false }): String? {
        // Android still gates Wi-Fi scan results behind location; NEARBY_WIFI_DEVICES (neverForLocation) is not
        // enough, and the manifest only declares location up to API 32. Without it every scan is empty and the
        // system logs a permission violation per call, so skip it instead of waiting for nothing.
        if (context.checkSelfPermission("android.permission.ACCESS_FINE_LOCATION") != PackageManager.PERMISSION_GRANTED) {
            log("Wi-Fi scan skipped: no location permission, scan results would be empty")
            return null
        }
        val wm = context.applicationContext.getSystemService(WifiManager::class.java) ?: return null
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds.toLong())
        while (System.nanoTime() < deadline && !cancelled()) {
            runCatching { @Suppress("DEPRECATION") wm.startScan() }
            val results = runCatching {
                wm.scanResults.orEmpty().mapNotNull { r ->
                    @Suppress("DEPRECATION")
                    val ssid = r.SSID?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    ssid to r.level
                }
            }.getOrDefault(emptyList())
            val matched = BleWakeRules.matchHotspotSsid(results, savedCameraNames)
            if (matched != null) {
                log("BleWake matched Wi-Fi scan SSID: $matched")
                return matched
            }
            Thread.sleep(1500)
        }
        return null
    }
}

private class GattDisconnectedException(val status: Int, message: String) : Exception(message)

@SuppressLint("MissingPermission")
private class GattSession(
    private val context: Context,
    private val identity: ByteArray,
    private val controllerName: String,
    private val wake: Boolean,
    private val pairing: Boolean,
    private val device: BluetoothDevice,
    private val log: (String) -> Unit,
    /** Checked before the wake command, so a connection the user stopped mid-handshake does not open the hotspot. */
    private val cancelled: () -> Boolean = { false },
) {
    private fun uuid(short: String) = UUID.fromString("0000$short-3dd4-4255-8d62-6dc7b9bd5561")
    private val service = uuid("de00")
    private val events = LinkedBlockingQueue<Pair<String, Any?>>()
    private var gatt: BluetoothGatt? = null
    private val early = ArrayDeque<Any?>()
    private fun hex(b: ByteArray?) = b?.joinToString("") { "%02x".format(it) } ?: "-"

    /** The camera's hotspot decoded from 0x2004 during a wake run, or null. */
    var hotspot: CameraHotspot? = null
        private set

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            events.add("conn" to (status to newState))
        }
        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            events.add("mtu" to mtu)
        }
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            events.add("services" to status)
        }
        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            events.add("descw" to status)
        }
        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            events.add("write" to status)
        }
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            events.add("read" to (status to value))
        }
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            events.add("changed" to (c.uuid to value))
        }
    }

    private fun await(kind: String, seconds: Long = 8): Any? {
        if (kind == "changed" && early.isNotEmpty()) return early.removeFirst()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        while (true) {
            val left = deadline - System.nanoTime()
            if (left <= 0) error("等待蓝牙响应超时 ($kind)")
            val e = events.poll(left, TimeUnit.NANOSECONDS) ?: error("等待蓝牙响应超时 ($kind)")
            if (e.first == kind) return e.second
            if (e.first == "changed") {
                early.addLast(e.second)
                continue
            }
            if (e.first == "conn") {
                val (st, state) = e.second as Pair<*, *>
                if (state == BluetoothProfile.STATE_DISCONNECTED) {
                    throw GattDisconnectedException(st as Int, "蓝牙连接已断开 (status=$st)")
                }
            }
        }
    }

    private fun chr(short: String) =
        gatt!!.getService(service)?.getCharacteristic(uuid(short)) ?: error("相机未提供特征值 $short")

    private fun write(short: String, value: ByteArray) {
        check(gatt!!.writeCharacteristic(chr(short), value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS) {
            "蓝牙写入 $short 被拒绝"
        }
        val status = await("write") as Int
        check(status == 0) { "蓝牙写入 $short 失败 (status=$status)" }
    }

    private fun read(short: String): ByteArray {
        check(gatt!!.readCharacteristic(chr(short))) { "蓝牙读取 $short 被拒绝" }
        val (status, value) = await("read") as Pair<*, *>
        check(status == 0) { "蓝牙读取 $short 失败 (status=$status)" }
        return value as ByteArray
    }

    private fun subscribe(short: String, indicate: Boolean) {
        val c = chr(short)
        gatt!!.setCharacteristicNotification(c, true)
        val d = c.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"))
        val value = if (indicate) BluetoothGattDescriptor.ENABLE_INDICATION_VALUE else BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        check(gatt!!.writeDescriptor(d, value) == BluetoothStatusCodes.SUCCESS) { "订阅 $short 被拒绝" }
        check(await("descw") as Int == 0) { "订阅 $short 失败" }
    }

    private fun nextIndication(short: String): ByteArray {
        while (true) {
            val (u, v) = await("changed", 8) as Pair<*, *>
            if ((u as UUID) == uuid(short)) return v as ByteArray
        }
    }

    /** Waits up to [millis] for a "01 00" notification on a characteristic other than 0x2000; returns its short UUID. */
    private fun awaitReadyNotification(millis: Long): String? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis)
        while (true) {
            val e: Pair<String, Any?> = if (early.isNotEmpty()) "changed" to early.removeFirst() else {
                val left = deadline - System.nanoTime()
                if (left <= 0) return null
                events.poll(left, TimeUnit.NANOSECONDS) ?: return null
            }
            when (e.first) {
                "changed" -> {
                    val (u, v) = e.second as Pair<*, *>
                    val bytes = v as ByteArray
                    if ((u as UUID) != uuid("2000") && bytes.size >= 2 && bytes[0].toInt() == 1 && bytes[1].toInt() == 0) {
                        return u.toString().substring(4, 8)
                    }
                }
                "conn" -> {
                    val (st, state) = e.second as Pair<*, *>
                    if (state == BluetoothProfile.STATE_DISCONNECTED) throw GattDisconnectedException(st as Int, "蓝牙连接已断开 (status=$st)")
                }
            }
        }
    }

    /**
     * Opens the LE connection, retrying Android-side failures (GATT_ERROR 133, timeouts) up to [attempts] times
     * with a full close and a 1 s pause in between. A refusal by the camera (status 19) is not retried.
     */
    private fun connectWithRetry(attempts: Int = 3) {
        var lastStatus = -1
        for (attempt in 1..attempts) {
            if (cancelled()) error("已停止连接")
            events.clear(); early.clear()
            gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            val result = try { await("conn", 15) as Pair<*, *> } catch (e: IllegalStateException) { null }
            if (result?.second == BluetoothProfile.STATE_CONNECTED) {
                if (attempt > 1) log("BleGatt connected on attempt $attempt")
                return
            }
            lastStatus = (result?.first as? Int) ?: -1
            log("BleGatt connect attempt $attempt/$attempts failed (status=$lastStatus)")
            runCatching { gatt?.disconnect(); gatt?.close() }
            gatt = null
            if (!BleWakeRules.isRetryableGattStatus(lastStatus) || attempt == attempts) break
            Thread.sleep(1000)
        }
        throw GattDisconnectedException(lastStatus, "无法建立蓝牙连接 (status=$lastStatus)")
    }

    /**
     * Debug builds only: appends this session's handshake and 0x2004 to the app's external files directory, so the
     * key reading can be worked out offline. These values together reveal the hotspot password, so release builds
     * never write them; pull the file with adb and delete it after use.
     */
    private fun dumpForOfflineCheck(s1: ByteArray, s2: ByteArray, s4: ByteArray, saltIndex: Int?, blob: ByteArray) {
        val debuggable = (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!debuggable) return
        runCatching {
            val dir = context.getExternalFilesDir(null) ?: return
            java.io.File(dir, "ble-2004-dump.txt").appendText(
                "time=${System.currentTimeMillis()} salt=$saltIndex\ns1=${hex(s1)}\ns2=${hex(s2)}\ns4=${hex(s4)}\nblob=${hex(blob)}\n\n"
            )
            log("BleGatt debug dump appended (debug build only)")
        }.onFailure { log("BleGatt debug dump failed: ${it.javaClass.simpleName}") }
    }

    /** Returns the camera's reported name if read, or empty string. */
    fun run(): String {
        val started = System.nanoTime()
        fun elapsedMs() = "${(System.nanoTime() - started) / 1_000_000} ms"
        try {
            connectWithRetry()
            gatt!!.requestMtu(517)
            runCatching { await("mtu", 4) }
            check(gatt!!.discoverServices()) { "无法发现蓝牙服务" }
            check(await("services", 10) as Int == 0) { "蓝牙服务发现失败" }
            check(gatt!!.getService(service) != null) { "未找到尼康蓝牙服务" }

            subscribe("2008", false)
            subscribe("200a", false)
            subscribe("2000", true)
            subscribe("2020", true)
            subscribe("2021", true)

            val ts = ByteArray(8).also { SecureRandom().nextBytes(it) }
            val s1 = NikonHandshake.stage1(ts, identity)
            write("2000", s1)
            val s2 = nextIndication("2000")
            val s3 = NikonHandshake.stage3(s1, s2) ?: error("相机未接受蓝牙握手凭证")
            write("2000", s3)
            val s4 = nextIndication("2000")
            check(s4.isNotEmpty() && s4[0].toInt() == 4) { "蓝牙握手第 4 步异常" }

            if (pairing) {
                // nsg's Android flow waits for a "01 00" notification after stage 4 before writing the name.
                // Wait briefly for it, but never fail on its absence.
                val ready = awaitReadyNotification(3000)
                log(if (ready != null) "BleGatt camera ready notification on 0x$ready" else "BleGatt no ready notification within 3 s; continuing")
            }
            write("2002", controllerName.toByteArray(Charsets.US_ASCII).copyOf(32))
            if (pairing) {
                val cameraName = runCatching { String(read("2003"), Charsets.UTF_8).trimEnd('\u0000').trim() }.getOrDefault("")
                read("2009")
                for (short in listOf("2a24", "2a26")) {
                    val u = UUID.fromString("0000$short-0000-1000-8000-00805f9b34fb")
                    val c = gatt!!.services.firstNotNullOfOrNull { it.getCharacteristic(u) } ?: continue
                    if (gatt!!.readCharacteristic(c)) runCatching { await("read") }
                }
                read("2009")
                log("BleGatt pairing handshake done in ${elapsedMs()}, cameraName=$cameraName")
                return cameraName
            }

            val cameraName = runCatching { String(read("2003"), Charsets.UTF_8).trimEnd('\u0000').trim() }.getOrDefault("")
            read("2009")
            read("2008")
            write("2008", byteArrayOf(0, 0))
            read("2001")
            val blob = read("2004")
            log("BleGatt read 0x2004 (${blob.size} bytes) at ${elapsedMs()}")
            val saltIndex = NikonHandshake.saltIndex(s1, s2)
            dumpForOfflineCheck(s1, s2, s4, saltIndex, blob)
            hotspot = if (saltIndex == null || s4.size != 17) null else runCatching {
                NikonConnectionConfig.decode(blob, s1, s2, s4, saltIndex, log)
            }.onFailure { log("BleGatt 0x2004 decode failed: ${it.javaClass.simpleName}") }.getOrNull()
            if (wake) {
                if (cancelled()) { log("BleGatt wake skipped: stopped by user"); return cameraName }
                write("2005", byteArrayOf(1))
                log("BleGatt wake command (0x2005=0x01) sent at ${elapsedMs()}")
                Thread.sleep(1500)
            }
            return cameraName
        } finally {
            runCatching { gatt?.disconnect(); gatt?.close() }
        }
    }
}

