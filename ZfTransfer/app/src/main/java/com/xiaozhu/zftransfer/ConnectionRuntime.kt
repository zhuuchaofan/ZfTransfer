package com.xiaozhu.zftransfer

import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Network
import io.github.noisetta.nikonpull.ptp.*

/** Application-scoped state; the service owns connection lifetime, never a screen. */
class ConnectionRuntime(private val context: android.content.Context) {
    private companion object {
        const val HEARTBEAT_SECONDS = 15L
        const val NEW_PHOTO_CHECK_SECONDS = 5L
        const val AUTO_IMPORT_WAIT_MS = 1000L
        const val EVENT_REFRESH_DELAY_MS = 1500L // let the camera finish writing the file before listing it
        const val FOREGROUND_SETTLE_MS = 1800L // Let the system finish joining the camera Wi-Fi before probing.
        const val WIFI_REQUEST_RETRY_MS = 60_000L
        const val THUMB_CACHE_BYTES = 16 * 1024 * 1024
        const val MEDIUM_PREVIEW_CACHE_BYTES = 48L * 1024 * 1024
    }
    val session = CameraSession()
    val lifetime = ConnectionLifetime()
    val autoGate = AutoConnectGate()
    private val preparation = ConnectionPreparation()
    @Volatile private var readyClient: PtpIpClient? = null
    val connectionReady get() = readyClient != null && readyClient === client
    val connectionHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val pendingConnect = PendingConnect(connectionHandler)
    val connectionPending get() = pendingConnect.active
    private val wifiRetry = WifiProfileRetry(WIFI_REQUEST_RETRY_MS)
    @Volatile var foreground = false
    var resumedAt = 0L
    @Volatile var userStopped = false
    var profileAttempted by wifiRetry::attempted
    var serviceActive = false
    private val prefs = context.getSharedPreferences("transfers", 0)
    private val wifiStore = WifiProfileStore(context)
    val bleStore = BleWakeStore(context)
    val bluetooth by lazy { CameraBluetooth(context, bleStore, ::log) }
    @Volatile var pendingWakeSsid: String? = null
    private val locator by lazy { CameraEndpointLocator(context, prefs, wifiStore) { cameraWifi.requestedNetwork } }
    val imports = ImportRepository(context.contentResolver, prefs, ::log)
    val transfers = TransferCoordinator(imports, TransferQueueStore(context.getSharedPreferences("transfer_queue", 0)))
    val cacheDir get() = context.cacheDir
    val worker get() = session.worker
    val busy get() = session.busy
    var client: PtpIpClient?
        get() = session.client
        set(value) { session.client = value }
    var sessionNetwork: Network?
        get() = session.network
        set(value) { session.network = value }
    var cameraIdentity: String?
        get() = imports.identity
        set(value) { imports.identity = value }
    @Volatile var cameraName = "相机"
    val gallery = GalleryState()
    val thumbs = object : android.util.LruCache<Long, Bitmap>(THUMB_CACHE_BYTES) {
        override fun sizeOf(key: Long, value: Bitmap) = value.byteCount
    }
    var message = ""
    var taskState = TaskState()
        private set
    val progress get() = taskState.percentage
    @Volatile var revision = 0L
    private var issue: Pair<UserIssue, Boolean>? = null
    private val listeners = linkedSetOf<() -> Unit>()
    val cameraWifi = CameraWifi(context, ::maybeAutoConnect, ::wifiLost, ::report) { issue, interactive ->
        if (!connectionReady) presentIssue(if (bleStore.isPaired && issue == UserIssues.wifiUnavailable()) UserIssues.wakeWifiUnavailable() else issue, interactive)
        else log("Ignoring obsolete Wi-Fi request failure; verified camera session is connected")
    }
    private fun now() = android.os.SystemClock.elapsedRealtime()
    fun attach(listener: () -> Unit) { listeners.add(listener) }
    fun detach(listener: () -> Unit) { listeners.remove(listener) }
    fun takeIssue(): Pair<UserIssue, Boolean>? = issue.also { issue = null }
    private fun changed() { ui { listeners.toList().forEach { it() } } }
    private fun ui(action: () -> Unit) { connectionHandler.post(action) }
    fun report(text: String) { ui { message = text; changed() } }
    fun presentIssue(value: UserIssue, interactive: Boolean = true) {
        ui { issue = value to interactive; message = value.title + "\n" + value.message; changed() }
    }
    fun log(message: String) { android.util.Log.i("ZfTransfer", message) }
    fun thumbnailFile(handle: Long, session: String = gallery.imageSession) = java.io.File(cacheDir, "thumb_${session}_$handle.jpg")
    private fun savedExists(obj: CameraObject) = imports.verifiedUri(obj) != null
    private fun wifiPermission() = if (android.os.Build.VERSION.SDK_INT >= 33) "android.permission.NEARBY_WIFI_DEVICES" else "android.permission.ACCESS_FINE_LOCATION"
    fun serviceStarted() { serviceActive = true; watch(); revision++; changed() }
    fun watch() { runCatching { cameraWifi.watch() }.onFailure { report("无法监听 Wi-Fi 状态，可手动重试连接。") } }
    fun ensureService(): Boolean {
        if (serviceActive) { lifetime.request(); return true }
        return try {
            context.startForegroundService(Intent(context, CameraConnectionService::class.java))
            lifetime.request(); true
        } catch (e: Exception) { presentIssue(UserIssue("无法启动连接服务", "请返回应用前台后重新连接相机。", Recovery.APP_SETTINGS)); false }
    }
    fun requestWifi(profile: WifiProfile, automatic: Boolean) {
        if (!ensureService()) return
        userStopped = false
        pendingConnect.cancel(); preparation.reset()
        session.disconnect()
        wifiRetry.requested(now())
        cameraWifi.request(profile, !automatic)
    }
    fun stop() {
        userStopped = true; pendingConnect.cancel(); preparation.reset(); lifetime.stop(); autoGate.stop(sessionNetwork?.networkHandle)
        session.disconnect(); cameraWifi.close(); revision++
        report(if (bleStore.isPaired) "已断开连接。下次点「连接相机」会通过蓝牙重新唤醒相机 Wi-Fi。已取回的照片仍保留，未完成的可稍后继续。"
            else "已断开连接。相机会随之关闭 Wi-Fi，下次连接前请先在相机上重新开启。已取回的照片仍保留，未完成的可稍后继续。")
        changed()
    }
    init {
        worker.scheduleWithFixedDelay({
            if (lifetime.desired && !busy.get()) {
                val c = client
                if (c != null) try { c.ping(); log("Connection heartbeat OK") } catch (e: Exception) {
                    c.abort(); if (client === c) client = null
                    lifetime.failed(now()); report("相机暂时无响应，正在等待连接恢复…")
                    ui { revision++; changed() }
                }
                else ui {
                    if (lifetime.canReconnect(now())) { autoGate.reset(); maybeAutoConnect() }
                }
            }
        }, HEARTBEAT_SECONDS, HEARTBEAT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
        worker.scheduleWithFixedDelay({ pollForNewPhotos() }, NEW_PHOTO_CHECK_SECONDS, NEW_PHOTO_CHECK_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
    }
    private fun maybeAutoConnect() {
        if (cameraWifi.requestedNetwork != null) wifiRetry.networkAvailable()
        if ((!foreground && !lifetime.desired) || busy.get() || client != null || userStopped) return
        val settling = if (foreground) FOREGROUND_SETTLE_MS - (android.os.SystemClock.elapsedRealtime() - resumedAt) else 0L
        if (settling > 0) { connectionHandler.postDelayed({ if (!userStopped) cameraWifi.schedule() }, settling); return }
        if (!lifetime.desired && !prefs.getBoolean("auto_connect", true) && cameraWifi.requestedNetwork == null) return
        if (lifetime.desired && !lifetime.canReconnect(now())) return
        val manual = prefs.getString("host", "").orEmpty().trim()
        if (manual.isNotEmpty() && !CameraAddress.isUsable(manual)) return
        val endpoint = locator.find(manual)
        if (endpoint != null) {
            if (autoGate.take(endpoint.network.networkHandle, endpoint.address)) {
                connectCamera(endpoint.network, automatic = true)

            }
        } else if (!bleStore.isPaired && wifiRetry.due(now()) && !cameraWifi.hasActiveRequest) {
            // With Bluetooth wake paired, the hotspot is off until "连接相机" wakes it: a background request for the
            // saved hotspot would only hold the button for its 45-second timeout and then report a stale failure.
            val saved = wifiStore.load()
            if (saved != null && context.checkSelfPermission(wifiPermission()) == PackageManager.PERMISSION_GRANTED) {
                profileAttempted = true; requestWifi(saved, true)
            }
        }
    }
    private fun wifiLost(network: Network) {
        if (userStopped) return
        autoGate.lost(network.networkHandle)
        if (pendingConnect.network == network) { pendingConnect.cancel(); preparation.resetNetwork() }
        if (sessionNetwork == network) {
            session.disconnect()
            report(if (bleStore.isPaired) "相机 Wi-Fi 已断开。点「连接相机」可通过蓝牙重新唤醒；已取回的照片仍保留。"
                else "相机 Wi-Fi 已断开。请在相机上重新开启 Wi-Fi，应用会自动识别；已取回的照片仍保留。")
            revision++; changed()
        }
    }
    fun task(operation: UserOperation = UserOperation.READ_PHOTOS, silentErrors: Boolean = false, onComplete: () -> Unit = {}, action: () -> Unit) {
        if (!busy.compareAndSet(false, true)) return
        taskState = TaskState(operation)
        changed()
        worker.execute {
            try { action() }
            catch (e: Exception) {
                log("FAIL ${e.stackTraceToString()}")
                if (operation == UserOperation.CONNECT) session.disconnect() else session.recoverAfterFailure()
                if (e is UnsupportedCameraException) {
                    // Retrying cannot help: stay off this network until it drops or the user connects again.
                    lifetime.stop(); preparation.reset(); autoGate.stop(sessionNetwork?.networkHandle)
                    presentIssue(UserIssues.from(e, operation))
                    return@execute
                }
                if (!userStopped && client == null) lifetime.failed(now())
                if (userStopped) report("已停止。已成功导入的照片仍保留，未完成文件不会标记为已导入。")
                else if (operation == UserOperation.CONNECT && lifetime.desired && preparation.retryQuietly(e)) {
                    ui { issue = null }
                    report("正在连接相机，请保持手机连接相机 Wi-Fi。")
                } else presentIssue(UserIssues.from(e, operation), !silentErrors)
            } finally {
                ui { busy.set(false); taskState = TaskState(); revision++; changed(); onComplete() }
            }
        }
    }
    /** The user may stop, or the network may drop, at any blocking step of the connect task. */
    private fun ensureConnecting(c: PtpIpClient) {
        if (userStopped || !lifetime.desired || client !== c) { c.abort(); error("已停止连接") }
    }
    fun connectCamera(networkOverride: Network? = null, automatic: Boolean = false) {
        if (busy.get()) return
        userStopped = false
        watch()
        val manual = prefs.getString("host", "").orEmpty().trim()
        if (manual.isNotEmpty() && !CameraAddress.isUsable(manual)) {
            report("请填写正确的 IPv4 地址，或清空后自动识别。")
            return
        }
        val selectedEndpoint = locator.find(manual, networkOverride)
        if (selectedEndpoint == null) {
            log("No camera Wi-Fi candidate; ordinary Wi-Fi was not probed")
            if (cameraWifi.requesting) {
                report("正在请求连接相机 Wi-Fi，请在系统弹窗中确认，或手动连接后返回应用。")
                return
            }
            val profile = wifiStore.load()
            if (bleStore.isPaired) {
                wakeOrJoinHotspot(profile, automatic)
                return
            }
            if (!automatic && profile != null && context.checkSelfPermission(wifiPermission()) == PackageManager.PERMISSION_GRANTED) {
                profileAttempted = true; requestWifi(profile, false)
            } else if (!automatic) {
                presentIssue(UserIssue("手机尚未连接相机 Wi-Fi", "请在手机 Wi-Fi 设置中连接相机屏幕显示的热点，再返回应用。请保持手机连接该热点。", Recovery.WIFI_SETTINGS))
            }
            return
        }
        if (!ensureService()) return
        val wait = preparation.waitMillis(selectedEndpoint.network.networkHandle, selectedEndpoint.address, now())
        pendingConnect.cancel()
        if (wait > 0) {
            report("已识别相机 Wi-Fi，正在连接…")
            pendingConnect.schedule(selectedEndpoint.network, wait) {
                if (lifetime.desired && !userStopped) connectCamera(selectedEndpoint.network, automatic)
            }
            revision++; changed()
            return
        }
        cacheDir.listFiles()?.filter { it.name.startsWith("thumb_") && it.name.endsWith(".jpg") }?.forEach { it.delete() }
        gallery.reset(); thumbs.evictAll(); revision++; changed()
        task(operation = UserOperation.CONNECT, silentErrors = automatic) {
            val (c, info) = openSession(manual, selectedEndpoint.network)
            announceCamera(c, info)
            loadCatalog(c)
        }
    }
    /**
     * When the phone is not yet on the camera's Wi-Fi and Bluetooth pairing is configured:
     * checks nearby Wi-Fi first; if no camera hotspot is on, wakes the camera over BLE, scans for the woken
     * hotspot (containing "SnapBridge" or starting with the saved camera name), and joins it using the saved
     * password (or asks the user once and saves it).
     */
    private fun wakeOrJoinHotspot(profile: WifiProfile?, automatic: Boolean) {
        if (!ensureService()) return
        val savedNames = setOfNotNull(profile?.ssid, prefs.getString("last_camera_ssid", null), bleStore.cameraName)
        var readySsid: String? = null
        // Credentials the camera itself reported over Bluetooth (0x2004); preferred over anything saved or guessed.
        var wokenProfile: WifiProfile? = null
        var wakeIssue: UserIssue? = null
        task(operation = UserOperation.WIFI, silentErrors = automatic, onComplete = {
            val ssid = readySsid
            val failed = wakeIssue
            if (userStopped) return@task
            if (failed != null) {
                presentIssue(failed, !automatic)
                return@task
            }
            if (ssid != null && ssid.isBlank()) {
                // The camera's hotspot is on but its name is unknown: ask for name and password, never guess.
                report("相机 Wi-Fi 已开启，请填写它的名称和密码。名称可在手机 Wi-Fi 列表里看到，通常形如 NIKON_Z_f_xxxxx_SnapBridge。")
                pendingWakeSsid = ""
                changed()
                return@task
            }
            if (ssid != null) {
                val latestProfile = wokenProfile ?: wifiStore.load() ?: profile
                if (latestProfile != null && context.checkSelfPermission(wifiPermission()) == PackageManager.PERMISSION_GRANTED) {
                    profileAttempted = true
                    requestWifi(WifiProfile(ssid, latestProfile.password), automatic)
                } else if (latestProfile == null) {
                    report("相机 Wi-Fi 已开启（$ssid），请输入一次 Wi-Fi 密码。")
                    pendingWakeSsid = ssid
                    changed()
                } else {
                    presentIssue(UserIssue("需要附近设备权限", "加入相机 Wi-Fi 需要「附近设备」权限。也可以在手机 Wi-Fi 设置里手动连接 $ssid。", Recovery.APP_SETTINGS), !automatic)
                }
            }
        }) {
            val stopped = { userStopped }
            report("正在查找相机…")
            val existing = bluetooth.scanForWokenHotspot(savedNames, timeoutSeconds = 2, cancelled = stopped)
            if (userStopped) return@task
            if (existing != null) {
                log("Camera hotspot already on nearby: $existing; skipping BLE wake")
                readySsid = existing
                return@task
            }
            when (val outcome = bluetooth.wakeHotspot(::report, stopped)) {
                BleWakeOutcome.Cancelled -> return@task
                is BleWakeOutcome.Failed -> {
                    wakeIssue = outcome.issue
                    return@task
                }
                is BleWakeOutcome.Woken -> {
                    val decoded = outcome.hotspot?.toWifiProfile()?.takeIf { it.valid() }
                    if (decoded != null) {
                        log("Hotspot from Bluetooth 0x2004: ${decoded.ssid}")
                        // Save when nothing is saved yet, or when the saved one is a woken (_SnapBridge) hotspot that may
                        // have been typed wrong; a profile for the ordinary hotspot the user set up is left alone.
                        val saved = wifiStore.load()
                        if (saved == null || (BleWakeRules.isSnapBridgeSsid(saved.ssid) && saved != decoded)) {
                            runCatching { wifiStore.save(decoded) }.onFailure { log("Could not save hotspot from Bluetooth") }
                        }
                        wokenProfile = decoded
                        readySsid = decoded.ssid
                        return@task
                    }
                    log("Hotspot not decoded from Bluetooth; falling back to saved or scanned name")
                    // The system request finds the hotspot itself; scanning first only helps when its name is unknown
                    // (scans are throttled, so on the phone it found nothing and cost the full 15 seconds).
                    // Only a saved hotspot name is trusted for this; the Bluetooth name may not match the Wi-Fi one.
                    // Earlier builds guessed "<Bluetooth name>_SnapBridge" and could save that wrong name with the
                    // user's password; a saved name built from the Bluetooth name is not trusted.
                    val savedSsid = (profile?.ssid ?: prefs.getString("last_camera_ssid", null))
                        ?.takeUnless { BleWakeRules.isGuessedFromBluetoothName(it, bleStore.cameraName) }
                    val known = savedSsid?.let { BleWakeRules.fallbackWakeSsid(it, null) }
                    val target = known ?: run {
                        report("相机 Wi-Fi 正在开启…")
                        val refreshedNames = setOfNotNull(profile?.ssid, prefs.getString("last_camera_ssid", null), bleStore.cameraName)
                        // The Bluetooth name (e.g. Z_f_8008408) differs from the Wi-Fi one (NIKON_Z_f_08408_SnapBridge),
                        // so it is not used to guess; an unknown name is asked from the user instead.
                        bluetooth.scanForWokenHotspot(refreshedNames, timeoutSeconds = 15, cancelled = stopped)
                    }
                    if (userStopped) return@task
                    if (target == null) log("Woken hotspot name unknown; asking the user for it")
                    readySsid = target ?: ""
                }
            }
        }
    }
    /** Dials the camera and verifies it answers; any stop request along the way aborts with "已停止连接". */
    private fun openSession(manual: String, preferred: Network): Pair<PtpIpClient, CameraDeviceInfo> {
        session.disconnect()
        val candidate = locator.find(manual, preferred)
            ?: error("Wi-Fi 尚未就绪：请保持连接相机热点，等待获取 IPv4 地址后重试")
        val network = candidate.network
        val address = candidate.address
        sessionNetwork = network
        // Android reports "<unknown ssid>" rather than null when it hides the name; fall back to the requested hotspot.
        val candidateSsid = locator.ssidOf(candidate.caps)?.takeUnless { it.isBlank() || it.trim('"') == "<unknown ssid>" }
            ?: if (cameraWifi.requestedNetwork == network) cameraWifi.requestedSsid else null
        val ptpName = BleWakeRules.ptpClientNameFor(candidateSsid ?: cameraWifi.requestedSsid)
        log("Using physical Wi-Fi network=${network.networkHandle}; endpoint=$address; ssid=${candidateSsid ?: "unknown"}; ptpName=$ptpName; mode=${if (cameraWifi.requestedNetwork == network) "app-request" else "system-wifi"}")
        report("正在连接相机…")
        val c = PtpIpClient(host = address, clientName = ptpName, socketFactory = network.socketFactory,
            zfMode = true, log = ::log)
        c.onEvent = { event -> handleCameraEvent(c, event) }
        client = c
        ensureConnecting(c)
        c.connect()
        ensureConnecting(c)
        val info = c.getDeviceInfo()
        ensureConnecting(c)
        log("Camera manufacturer=${info.manufacturer}; model=${info.model}; firmware=${info.deviceVersion}; " +
            "extension=${info.vendorExtensionDescription}; advertised ops=${info.operationsSupported.size}; support=${CameraSupport.levelOf(info)}")
        if (CameraSupport.levelOf(info) == CameraSupport.Level.NOT_NIKON) {
            session.disconnect()
            throw UnsupportedCameraException(CameraSupport.refusal(info))
        }
        rememberCamera(address, candidate)
        readyClient = c
        return c to info
    }
    private fun rememberCamera(address: String, candidate: WifiEndpoint) {
        val learnedSsid = locator.ssidOf(candidate.caps)?.trim('"')
        prefs.edit().putString("last_camera_address", address).apply {
            if (!learnedSsid.isNullOrBlank() && learnedSsid != "<unknown ssid>") putString("last_camera_ssid", learnedSsid)
        }.apply()
    }
    /** Publishes identity and the first handle list once the session is verified. */
    private fun announceCamera(c: PtpIpClient, info: CameraDeviceInfo) {
        ui {
            // A user-selected system network already works: cancel a different, unfulfilled request.
            if (client === c && cameraWifi.requesting && cameraWifi.requestedNetwork == null) cameraWifi.releaseRequest()
        }
        cameraName = info.displayName
        cameraIdentity = info.serialNumber.takeIf { it.isNotBlank() }?.let { "${info.manufacturer}|${info.model}|$it" }
        if (cameraIdentity == null) {
            log("No stable serial: duplicate skipping disabled")
            presentIssue(UserIssue("无法确认历史导入", "相机未提供稳定标识，本次不会显示已导入或自动跳过照片。", Recovery.NONE))
        }
        report("已连接 ${info.displayName}，正在读取照片…" +
            if (CameraSupport.levelOf(info) == CameraSupport.Level.OTHER_NIKON) "\n${CameraSupport.OTHER_NIKON_NOTE}" else "")
        lifetime.connected(); preparation.reset(); ui { issue = null }; revision++
    }
    /** The whole camera catalog in one go, sorted newest first across every card; thumbnails follow in the background. */
    private fun loadCatalog(c: PtpIpClient) {
        report("正在读取相机文件列表…")
        readAndPublish(c, first = true)
    }
    /** Reads the whole catalog and shows it. The first read starts the session; later reads pick up new or deleted files. */
    private fun readAndPublish(c: PtpIpClient, first: Boolean) {
        val catalogSession = gallery.imageSession
        val started = now()
        val listed = readObjects(c)
        log("Catalog ${if (first) "read" else "refreshed"} in ${now() - started} ms")
        check(client === c) { "已停止读取" }
        val catalog = CameraCatalog.arrange(listed)
        val verified = CopyGroups.importedWithCopies(catalog) { it.canImport && savedExists(it) }
        log("Catalog: ${listed.size} objects, ${catalog.size} photos and videos, ${verified.size} already imported")
        if (first) {
            val formats = listed.groupingBy { "0x" + it.format.toString(16) }.eachCount().entries.joinToString(" ") { "${it.key}=${it.value}" }
            log("Object formats: $formats")
            val extensions = listed.groupingBy { it.filename.substringAfterLast('.', "").lowercase() }.eachCount().entries.joinToString(" ") { "${it.key}=${it.value}" }
            log("File extensions: $extensions")
            listed.filter { MediaFormat.of(it) == null }.take(10).forEach { log("Not shown: ${it.filename} format=0x${it.format.toString(16)} size=${it.size} card=${it.storageId}") }
        }
        val nearMisses = CopyGroups.nearMisses(catalog)
        if (nearMisses.isNotEmpty()) {
            log("Same name on two cards but not identical: ${nearMisses.size} files")
            nearMisses.take(5).forEach { copies -> log("  " + copies.joinToString(" | ") { "${it.filename} card=${it.storageId} handle=${it.handle} size=${it.size} date=${it.captureDate}" }) }
        }
        knownObjects = listed.map { it.handle }.toSet()
        if (first && (autoImportBaseline == null || cameraIdentity == null || autoImportBaselineCamera != cameraIdentity)) {
            autoImportBaseline = AutoImport.baselineOf(catalog); autoImportBaselineCamera = cameraIdentity
        }
        ui {
            val before = gallery.photos.map { it.handle }.toSet()
            if (!gallery.setCatalog(catalogSession, catalog, verified)) return@ui
            // With backup recording each shot lands on both cards; it is still one new photo.
            val added = CopyGroups.unique(catalog.filter { it.handle !in before }).size
            message = if (first) "已读取 ${CopyGroups.unique(catalog).size} 个文件" else if (added > 0) "相机有 $added 张新照片，已更新" else "相机文件已更新"
            revision++; changed()
            thumbnailFeeder.start(c, catalog.map { it.handle }, catalogSession)
            importNewPhotos()
        }
    }
    private var autoImportWaiting = false
    private val autoImportAgain = Runnable { autoImportWaiting = false; importNewPhotos() }
    /**
     * Downloads photos taken since the app first saw the camera, when the setting is on. Runs on the main thread.
     * The first read after a reconnection happens inside the connect task, which still counts as busy: wait for
     * the camera to be free rather than skip. Photos that failed come back on the next refresh.
     */
    private fun importNewPhotos() {
        if (!autoImport || userStopped || client == null) return
        if (busy.get()) {
            if (!autoImportWaiting) { autoImportWaiting = true; connectionHandler.postDelayed(autoImportAgain, AUTO_IMPORT_WAIT_MS) }
            return
        }
        val baseline = autoImportBaseline ?: return
        val items = AutoImport.pending(gallery.photos.toList(), baseline) { it.handle in gallery.imported }
        if (items.isEmpty()) return
        if (items.size > AutoImport.CATCH_UP_LIMIT) {
            log("Auto import: ${items.size} new photos exceed the limit")
            report("相机里有 ${items.size} 张未导入的新照片，超过自动导入上限 ${AutoImport.CATCH_UP_LIMIT} 张，请手动选择导入。")
            return
        }
        log("Auto import: ${items.size} new photos")
        startImport(items, skipExisting = true)
    }

    /** Every object the camera listed when the catalog was last read. */
    @Volatile private var knownObjects: Set<Long> = emptySet()
    /** What the camera held when the app first saw it; kept across reconnections while the app runs. */
    @Volatile private var autoImportBaseline: Set<AutoImport.Key>? = null
    private var autoImportBaselineCamera: String? = null
    var autoImport: Boolean
        get() = prefs.getBoolean("auto_import", false)
        set(value) { prefs.edit().putBoolean("auto_import", value).apply() }
    private val refreshSoon = Runnable { worker.execute { pollForNewPhotos() } }
    private fun handleCameraEvent(c: PtpIpClient, event: CameraEvent) {
        log("Camera event 0x${event.code.toString(16)} params=${event.params}")
        // A burst of events (several shots in a row) becomes a single refresh.
        if (client === c && CameraEvents.changesCatalog(event.code)) {
            connectionHandler.removeCallbacks(refreshSoon)
            connectionHandler.postDelayed(refreshSoon, EVENT_REFRESH_DELAY_MS)
        }
    }
    /** Called when the screen comes back, so photos taken meanwhile show up at once. */
    fun checkForNewPhotos() { worker.execute { pollForNewPhotos() } }
    /**
     * A cheap listing of the camera's object handles every few seconds while the screen is open and
     * nothing else is using the camera; a changed list triggers a refresh. This also covers cameras
     * that send no events. Never throws: an exception would stop the periodic task.
     */
    private fun pollForNewPhotos() {
        try {
            val c = client ?: return
            if (userStopped || busy.get() || !foreground || !gallery.ready || !connectionReady) return
            val listed = try { c.listObjectHandles().toSet() } catch (e: Exception) { return } // a broken link is the heartbeat's job
            if (listed == knownObjects) return
            log("Camera objects changed: ${knownObjects.size} -> ${listed.size}")
            readAndPublish(c, first = false)
        } catch (e: Throwable) {
            log("New photo check failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }
    /** One request per property for all objects; the Zf answers it although it does not advertise it. */
    private fun readObjects(c: PtpIpClient): List<CameraObject> {
        try {
            return c.listObjectsByProperties()
        } catch (e: PtpException) {
            log("Property list unavailable (${e.message}); reading objects one by one")
        }
        val handles = c.listObjectHandles()
        return handles.mapIndexedNotNull { index, handle ->
            check(client === c) { "已停止读取" }
            if (index % 50 == 0) report("正在读取相机文件信息 $index/${handles.size}…")
            try { c.getObjectInfo(handle) } catch (e: PtpResponseException) { null }
        }
    }
    private val thumbnailFeeder by lazy {
        ThumbnailFeeder(session, thumbs, ::thumbnailFile, { gallery.imageSession }, { fetched ->
            // Thumbnails change no catalog state: a revision bump here re-planned the whole grid for every batch.
            if (fetched.isNotEmpty()) ui { fetched.forEach { (handle, bitmap) -> thumbs.put(handle, bitmap) }; thumbnailsChanged() }
        }, ::log)
    }
    /** Handles near the viewport are read first. */
    fun focusThumbnails(handles: List<Long>) { thumbnailFeeder.focus = handles }
    /** Set by the visible screen; called on the main thread when camera thumbnails land in [thumbs]. */
    var thumbnailsChanged: () -> Unit = {}
    private val mediumFetcher by lazy {
        // Older builds cached previews without turning them upright; those are dropped rather than shown sideways.
        java.io.File(cacheDir, "medium_previews").deleteRecursively()
        MediumPreviewFetcher(OriginalPreviewCache(java.io.File(cacheDir, "upright_previews"), MEDIUM_PREVIEW_CACHE_BYTES), session, ::log,
            onSessionLost = { if (client == null && !userStopped) lifetime.failed(now()) }, ui = ::ui)
    }
    val mediumPreviews get() = mediumFetcher.cache
    fun requestMediumPreview(photo: CameraObject, key: String, current: () -> Boolean, ready: (java.io.File?) -> Unit) =
        mediumFetcher.request(photo, key, current, ready)
    /** Evidence ownership stays here; screens never rewrite the shared imported set. */
    fun refreshImportEvidence() {
        if (busy.get()) return
        val snapshot = gallery.photos.toList()
        val identity = cameraIdentity
        val session = gallery.imageSession
        worker.execute {
            val verified = CopyGroups.importedWithCopies(snapshot) { it.canImport && savedExists(it) }
            ui {
                if (!busy.get() && identity == cameraIdentity && session == gallery.imageSession) {
                    gallery.replaceEvidence(snapshot.map { it.handle }, verified); revision++; changed()
                }
            }
        }
    }
    fun checkImported(items: List<CameraObject>, ready: (Set<Long>) -> Unit) {
        val session = gallery.imageSession
        val everything = gallery.photos.toList()
        var duplicates: Set<Long>? = null
        task(operation = UserOperation.IMPORT, onComplete = {
            val checked = duplicates
            if (checked != null && client != null && session == gallery.imageSession) {
                items.forEach { gallery.markImported(it.handle, it.handle in checked) }
                revision++; changed()
                ready(checked)
            }
        }) {
            val relatedHandles = items.flatMapTo(HashSet()) { CopyGroups.copiesOf(everything, it.handle) }
            val relevant = everything.filter { it.handle in relatedHandles }
            val imported = CopyGroups.importedWithCopies(relevant) { savedExists(it) }
            duplicates = items.filter { it.handle in imported }.map { it.handle }.toSet()
        }
    }
    fun startImport(requested: List<CameraObject>, skipExisting: Boolean, retry: Boolean = false) {
        val importable = requested.filter { it.canImport }
        // A photo already imported from the other card's copy is skipped too.
        val deduped = if (skipExisting && !retry) CopyGroups.unique(importable) { it.handle in gallery.imported } else importable
        val items = if (skipExisting) deduped.filter { it.handle !in gallery.imported } else deduped
        val skippedEarlier = importable.size - items.size
        if (importable.isEmpty() || busy.get()) return
        gallery.completions.beginBatch()
        task(operation = UserOperation.IMPORT) {
            if (items.isEmpty()) { report("已取回 0 张，跳过 $skippedEarlier 张。"); return@task }
            val c = client ?: error("请先连接相机")
            val (done, skipped) = transfers.run(c, items, skipExisting, retry,
                checkActive = { check(client === c) { "已停止传输" } },
                progress = { index, obj, percentage ->
                    val clamped = percentage.coerceIn(0, 100)
                    ui {
                        message = "正在下载 ${index + 1}/${items.size}：${obj.filename} · $clamped%"
                        taskState = TaskState(UserOperation.IMPORT, ImportProgress(obj.handle, clamped, index, items.size, obj.filename, obj.size))
                        changed()
                    }
                }, completed = { obj, verified -> ui {
                    gallery.completions.record(obj.handle)
                    gallery.markImported(obj.handle, verified)
                    revision++; changed()
                } })
            report("已取回 $done 张，跳过 ${skipped + skippedEarlier} 张，已保存到手机相册。")
        }
    }
}
