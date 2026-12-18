package com.printmonitor.ui.viewmodel

import android.content.Context
import android.net.ConnectivityManager
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.printmonitor.R
import com.printmonitor.model.Brands
import com.printmonitor.model.Device
import com.printmonitor.model.DeviceRegistry
import com.printmonitor.model.DiscoveredDevice
import com.printmonitor.model.DiscoveryService
import com.printmonitor.model.MonitorService
import com.printmonitor.model.PrinterStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.net.Inet4Address
import java.util.Locale

/**
 * 添加设备 ViewModel：扫描添加 + 手动添加。
 *
 * 只依赖 model 接口：[DiscoveryService] 负责扫描 / ARP 解析 MAC，[DeviceRegistry] 读取已有设备
 * （保留用户改过的显示名、判断「已添加」），[MonitorService.addOrUpdateDevice] 负责持久化清单与凭证
 * 并启动/重启该设备的监控（与 Windows 版 MonitorService 语义一致）。
 *
 * 约定：只调 monitor.addOrUpdateDevice(device, secret)；secret 为 null 表示不修改已有凭证。
 * 设备主键必须是 MAC（大写带冒号）；Android 10+ 读取 ARP 可能失败，所以允许用户手动填 MAC。
 */
class AddDeviceViewModel(
    private val context: Context,
    private val discovery: DiscoveryService,
    private val registry: DeviceRegistry,
    private val monitor: MonitorService,
    /** PC 同步模式判定（PC 在线且已配对）：为 true 时拓竹访问码由 PC 快照下发，不再强制手填。 */
    private val pcModeProvider: () -> Boolean = { false },
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        AddDeviceUiState(
            scanStatusText = context.getString(R.string.add_scan_never),
            pcMode = pcModeProvider(),
        )
    )
    val uiState: StateFlow<AddDeviceUiState> = _uiState.asStateFlow()

    /**
     * 添加成功后界面已经拿到 [AddDeviceUiState.addedCount] 并完成返回；
     * 清零避免配置变更（如旋转屏幕）时重复触发「已添加」提示与重复返回。
     */
    fun consumeAdded() {
        if (_uiState.value.addedCount != 0) {
            _uiState.update { it.copy(addedCount = 0) }
        }
    }

    // ---------- 模式切换 ----------

    fun setMode(mode: AddDeviceMode) {
        _uiState.update {
            it.copy(
                mode = mode,
                pcMode = pcModeProvider(),
                scanError = null,
                scanErrorText = null,
                manualError = null,
                manualTest = null,
            )
        }
    }

    // ---------- 扫描添加 ----------

    fun scan() {
        if (_uiState.value.isScanning) return
        val pcMode = pcModeProvider()

        _uiState.update {
            it.copy(
                isScanning = true,
                scanAttempted = true,
                pcMode = pcMode,
                scanError = null,
                scanErrorText = null,
                scanStatusText = context.getString(R.string.add_scanning),
                discovered = emptyList(),
            )
        }

        viewModelScope.launch {
            try {
                val existing = registry.load()
                // 同时做 SSDP 与本地 /24 网段端口扫描（8883 拓竹 / 9999 创想 / 7125 快造），
                // 手机热点或路由器禁组播时端口扫描能兜底；取不到本机网段时退回仅 SSDP。
                val found = discovery.scan(cidr = localIpv4Cidr(), ssdpTimeoutMs = SSDP_TIMEOUT_MS)
                val codes: Map<String, String> = try {
                    discovery.readBambuStudioAccessCodes()
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    emptyMap()
                }

                val rows = buildDiscoveredRows(found, existing, codes, pcMode)
                val alreadyCount = rows.count { it.alreadyAdded }
                _uiState.update {
                    it.copy(
                        isScanning = false,
                        discovered = rows,
                        scanStatusText = if (rows.isEmpty()) {
                            context.getString(R.string.add_scan_done_none)
                        } else {
                            context.getString(R.string.add_scan_done, rows.size, alreadyCount)
                        },
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                val reason = t.message?.takeIf { it.isNotBlank() }
                    ?: context.getString(R.string.msg_unknown_error)
                _uiState.update {
                    it.copy(
                        isScanning = false,
                        discovered = emptyList(),
                        scanStatusText = context.getString(R.string.add_scan_failed),
                        scanError = context.getString(R.string.add_scan_failed_msg, reason),
                    )
                }
            }
        }
    }

    private fun buildDiscoveredRows(
        found: List<DiscoveredDevice>,
        existing: List<Device>,
        codes: Map<String, String>,
        pcMode: Boolean,
    ): List<DiscoveredDeviceUiModel> {
        val usedKeys = HashSet<String>()
        return found.mapIndexed { index, discovered ->
            val alreadyAdded = existing.any { isSameDevice(it, discovered) }
            val baseKey = discovered.mac?.takeIf { it.isNotBlank() }?.uppercase(Locale.US)
                ?: discovered.ip?.takeIf { it.isNotBlank() }
                ?: discovered.serial?.takeIf { it.isNotBlank() }
                ?: "discovered-$index"
            var key = baseKey
            if (!usedKeys.add(key)) {
                key = "$baseKey-$index"
                usedKeys.add(key)
            }

            // 拓竹访问码：序列号 -> 访问码（Android 上没有 Bambu Studio 配置，通常为空）。
            val serial = discovered.serial
            val autoCode = if (!alreadyAdded && discovered.brand.equals(Brands.BAMBU, ignoreCase = true) &&
                !serial.isNullOrBlank()
            ) {
                codes[serial]?.takeIf { it.isNotBlank() }
            } else {
                null
            }

            DiscoveredDeviceUiModel(
                key = key,
                ip = discovered.ip,
                mac = discovered.mac,
                serial = discovered.serial,
                brand = discovered.brand,
                model = discovered.model,
                hostname = discovered.hostname,
                port = discovered.port,
                source = discovered.source,
                alreadyAdded = alreadyAdded,
                selected = false,
                accessCode = autoCode.orEmpty(),
                autoCodeMatched = autoCode != null,
                manualMac = "",
                pcMode = pcMode,
            )
        }
    }

    private fun isSameDevice(existing: Device, found: DiscoveredDevice): Boolean {
        val mac = normalizeMac(found.mac)
        if (mac.isNotBlank() && existing.id.equals(mac, ignoreCase = true)) return true
        val serial = found.serial?.takeIf { it.isNotBlank() }
        if (serial != null && existing.serial.equals(serial, ignoreCase = true)) return true
        return false
    }

    fun toggleDiscovered(key: String) {
        if (_uiState.value.isScanning || _uiState.value.isSubmittingScan) return
        _uiState.update { state ->
            state.copy(
                scanErrorText = null,
                discovered = state.discovered.map {
                    if (it.key == key) it.copy(selected = !it.selected) else it
                },
            )
        }
    }

    fun setAllSelected(selected: Boolean) {
        if (_uiState.value.isScanning || _uiState.value.isSubmittingScan) return
        _uiState.update { state ->
            state.copy(
                scanErrorText = null,
                discovered = state.discovered.map { it.copy(selected = selected) },
            )
        }
    }

    fun updateAccessCode(key: String, value: String) {
        _uiState.update { state ->
            state.copy(
                scanErrorText = null,
                discovered = state.discovered.map {
                    if (it.key == key) it.copy(accessCode = value) else it
                },
            )
        }
    }

    fun updateRowMac(key: String, value: String) {
        _uiState.update { state ->
            state.copy(
                scanErrorText = null,
                discovered = state.discovered.map {
                    if (it.key == key) it.copy(manualMac = value) else it
                },
            )
        }
    }

    fun confirmScanSelection() {
        val state = _uiState.value
        if (state.isScanning || state.isSubmittingScan) return

        // PC 模式（PC 在线且已配对）：拓竹访问码由 PC 快照下发，不再强制手填。
        val pcMode = pcModeProvider()
        val selected = state.discovered.filter { it.selected }
        if (selected.isEmpty()) {
            _uiState.update { it.copy(scanErrorText = context.getString(R.string.add_need_select), pcMode = pcMode) }
            return
        }

        val invalidManualMac = selected.firstOrNull {
            normalizeMac(it.manualMac).isNotBlank() && !isValidMac(normalizeMac(it.manualMac))
        }
        if (invalidManualMac != null) {
            _uiState.update { it.copy(scanErrorText = context.getString(R.string.add_manual_mac_error), pcMode = pcMode) }
            return
        }

        val missingCredential = selected.filter {
            it.needsCredential && !it.alreadyAdded && !pcMode && it.accessCode.isBlank()
        }
        if (missingCredential.isNotEmpty()) {
            _uiState.update {
                it.copy(
                    scanErrorText = context.getString(
                        R.string.add_missing_credential,
                        missingCredential.joinToString("、") { row -> row.displayIp },
                    )
                )
            }
            return
        }

        _uiState.update { it.copy(isSubmittingScan = true, scanErrorText = null, pcMode = pcMode) }

        viewModelScope.launch {
            try {
                val existingList = registry.load().toMutableList()

                // 1) 解析设备主键（MAC）：手填 MAC > 扫描到的 MAC > ARP 解析。
                val resolvedIds = HashMap<String, String>()
                val missingMac = ArrayList<String>()
                for (row in selected) {
                    val id = resolveDeviceId(row, existingList)
                    if (id == null) missingMac.add(row.displayIp) else resolvedIds[row.key] = id
                }
                if (missingMac.isNotEmpty()) {
                    _uiState.update {
                        it.copy(
                            isSubmittingScan = false,
                            scanErrorText = context.getString(
                                R.string.add_missing_mac,
                                missingMac.joinToString("、"),
                            ),
                        )
                    }
                    return@launch
                }

                // 2) 校验品牌。
                val missingBrand = ArrayList<String>()
                for (row in selected) {
                    val id = resolvedIds[row.key]
                    val existing = existingList.firstOrNull { it.id.equals(id, ignoreCase = true) }
                    val brand = row.brand?.takeIf { it.isNotBlank() } ?: existing?.brand?.takeIf { it.isNotBlank() }
                    if (brand == null) missingBrand.add(row.displayIp)
                }
                if (missingBrand.isNotEmpty()) {
                    _uiState.update {
                        it.copy(
                            isSubmittingScan = false,
                            scanErrorText = context.getString(
                                R.string.add_missing_brand,
                                missingBrand.joinToString("、"),
                            ),
                        )
                    }
                    return@launch
                }

                // 3) 逐台添加 / 更新：监控层持久化清单与凭证（secret != null 时）。
                val errors = ArrayList<String>()
                var added = 0
                for (row in selected) {
                    val id = resolvedIds.getValue(row.key)
                    val existingIndex = existingList.indexOfFirst { it.id.equals(id, ignoreCase = true) }
                    val existingDevice = if (existingIndex >= 0) existingList[existingIndex] else null
                    val brand = row.brand?.takeIf { it.isNotBlank() } ?: existingDevice?.brand ?: ""
                    val secret = if (row.needsCredential && row.accessCode.isNotBlank()) row.accessCode.trim() else null

                    val device = Device(
                        id = id,
                        brand = brand,
                        model = row.model ?: existingDevice?.model,
                        serial = row.serial ?: existingDevice?.serial,
                        hostname = row.hostname ?: existingDevice?.hostname,
                        // 用户改过的名字要保留，不能被扫描结果覆盖。
                        displayName = existingDevice?.displayName ?: row.model ?: row.hostname ?: id,
                        host = row.ip ?: existingDevice?.host,
                        port = row.port ?: existingDevice?.port,
                        enabled = existingDevice?.enabled ?: true,
                        notes = existingDevice?.notes,
                    )

                    try {
                        monitor.addOrUpdateDevice(device, secret)
                        if (existingIndex >= 0) existingList[existingIndex] = device else existingList.add(device)
                        added++
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        val reason = t.message?.takeIf { it.isNotBlank() }
                            ?: context.getString(R.string.msg_unknown_error)
                        errors.add("${row.displayIp}：$reason")
                    }
                }

                if (errors.isEmpty()) {
                    _uiState.update { it.copy(isSubmittingScan = false, addedCount = added) }
                } else {
                    _uiState.update {
                        it.copy(
                            isSubmittingScan = false,
                            scanErrorText = context.getString(
                                R.string.add_partial_failed,
                                errors.joinToString("；"),
                            ),
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                val reason = t.message?.takeIf { it.isNotBlank() }
                    ?: context.getString(R.string.msg_unknown_error)
                _uiState.update {
                    it.copy(
                        isSubmittingScan = false,
                        scanErrorText = context.getString(R.string.msg_generic_failure, reason),
                    )
                }
            }
        }
    }

    /**
     * 取当前活动网络的 IPv4 网段（如 `192.168.88.0/24`），用于端口扫描兜底。
     * 只接受 /8–/30 的常规网段；取不到（无网络、VPN /32、移动数据 /8 等）返回 null，
     * 由 DiscoveryService 退化为仅 SSDP。Discovery 侧对超过 4096 主机的网段会自行忽略。
     */
    private fun localIpv4Cidr(): String? {
        return try {
            val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return null
            val network = manager.activeNetwork ?: return null
            val properties = manager.getLinkProperties(network) ?: return null
            val chosen = properties.linkAddresses.firstOrNull {
                it.address is Inet4Address && !it.address.isLoopbackAddress && it.prefixLength in 8..30
            } ?: return null
            val bytes = chosen.address.address
            if (bytes.size != 4) return null
            val value = ((bytes[0].toLong() and 0xFF) shl 24) or
                ((bytes[1].toLong() and 0xFF) shl 16) or
                ((bytes[2].toLong() and 0xFF) shl 8) or
                (bytes[3].toLong() and 0xFF)
            val mask = (0xFFFFFFFFL shl (32 - chosen.prefixLength)) and 0xFFFFFFFFL
            val networkValue = value and mask
            val a = (networkValue ushr 24) and 0xFF
            val b = (networkValue ushr 16) and 0xFF
            val c = (networkValue ushr 8) and 0xFF
            val d = networkValue and 0xFF
            "$a.$b.$c.$d/${chosen.prefixLength}"
        } catch (t: Throwable) {
            null
        }
    }

    /**
     * 解析设备主键（MAC）：
     * 手填 MAC（合法时）> 扫描到的 MAC（合法时）> ARP 解析 IP > 已添加设备按序列号复用原主键。
     * 最后一条兜底让 Android 10+ 读不到 ARP 时，仍能把已添加的设备更新 IP / 访问码；
     * 全新设备若既没有 MAC 也解析不到，则要求用户手填 MAC（绝不拿 IP 当主键）。
     */
    private suspend fun resolveDeviceId(
        row: DiscoveredDeviceUiModel,
        existing: List<Device>,
    ): String? {
        val manual = normalizeMac(row.manualMac)
        if (manual.isNotBlank()) return manual.takeIf { isValidMac(it) }
        val scanned = normalizeMac(row.mac)
        if (scanned.isNotBlank()) return scanned.takeIf { isValidMac(it) }
        val ip = row.ip?.takeIf { it.isNotBlank() }
        if (ip != null) {
            val resolved = try {
                discovery.resolveMac(ip)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                null
            }
            val mac = normalizeMac(resolved)
            if (isValidMac(mac)) return mac
        }
        val serial = row.serial?.takeIf { it.isNotBlank() }
        if (serial != null) {
            val matched = existing.firstOrNull { it.serial.equals(serial, ignoreCase = true) }
            if (matched != null) return matched.id
        }
        return null
    }

    // ---------- 手动添加 ----------

    fun setManualBrand(brand: String) {
        _uiState.update { state ->
            val oldDefault = defaultPortForBrand(state.manual.brand).toString()
            val newDefault = defaultPortForBrand(brand).toString()
            val port = if (state.manual.port.isBlank() || state.manual.port == oldDefault) newDefault else state.manual.port
            state.copy(
                manual = state.manual.copy(brand = brand, port = port),
                manualError = null,
                manualTest = null,
            )
        }
    }

    fun setManualHost(value: String) {
        _uiState.update { state ->
            state.copy(manual = state.manual.copy(host = value), manualError = null, manualTest = null)
        }
    }

    fun setManualPort(value: String) {
        _uiState.update { state ->
            state.copy(manual = state.manual.copy(port = value), manualError = null, manualTest = null)
        }
    }

    fun setManualMac(value: String) {
        _uiState.update { state ->
            state.copy(manual = state.manual.copy(mac = value), manualError = null, manualTest = null)
        }
    }

    fun setManualAccessCode(value: String) {
        _uiState.update { state ->
            state.copy(manual = state.manual.copy(accessCode = value), manualError = null, manualTest = null)
        }
    }

    fun setManualDisplayName(value: String) {
        _uiState.update { state ->
            state.copy(manual = state.manual.copy(displayName = value), manualError = null)
        }
    }

    /** 校验手动表单；返回错误文案，合法返回 null。PC 模式下拓竹无需填写访问码（快照下发）。 */
    private fun manualValidationError(form: ManualDeviceForm, pcMode: Boolean): String? {
        val host = form.host.trim()
        if (host.isBlank() || host.any { it.isWhitespace() }) {
            return context.getString(R.string.add_manual_host_error)
        }
        val port = form.port.trim().toIntOrNull()
        if (port == null || port !in 1..65535) {
            return context.getString(R.string.add_manual_port_error)
        }
        val mac = normalizeMac(form.mac)
        if (mac.isNotBlank() && !isValidMac(mac)) {
            return context.getString(R.string.add_manual_mac_error)
        }
        if (!pcMode && form.needsCredential && form.accessCode.isBlank()) {
            return context.getString(R.string.add_manual_access_error)
        }
        return null
    }

    fun testManualConnection() {
        val state = _uiState.value
        if (state.manualTesting || state.manualSubmitting) return

        val pcMode = pcModeProvider()
        val form = state.manual
        val host = form.host.trim()
        val port = form.port.trim().toIntOrNull()
        if (host.isBlank() || host.any { it.isWhitespace() }) {
            _uiState.update {
                it.copy(
                    pcMode = pcMode,
                    manualError = context.getString(R.string.add_manual_host_error),
                    manualTest = null,
                )
            }
            return
        }
        if (port == null || port !in 1..65535) {
            _uiState.update {
                it.copy(
                    pcMode = pcMode,
                    manualError = context.getString(R.string.add_manual_port_error),
                    manualTest = null,
                )
            }
            return
        }
        if (pcMode && form.needsCredential && form.accessCode.isBlank()) {
            // PC 在线时无需测试直连：添加后由 PC 快照同步访问码并负责监控。
            _uiState.update {
                it.copy(
                    pcMode = pcMode,
                    manualError = null,
                    manualTest = ManualTestResult(context.getString(R.string.add_manual_test_pc_skip), ok = true),
                )
            }
            return
        }
        if (!pcMode && form.needsCredential && form.accessCode.isBlank()) {
            _uiState.update {
                it.copy(
                    pcMode = pcMode,
                    manualError = context.getString(R.string.add_manual_access_error),
                    manualTest = null,
                )
            }
            return
        }

        val secret = if (form.needsCredential && form.accessCode.isNotBlank()) form.accessCode.trim() else null
        val displayName = form.displayName.trim().takeIf { it.isNotEmpty() } ?: host
        // 临时探测设备：不落盘，只用于 MonitorService.testDevice 建一次适配器。
        val probe = Device(
            id = "manual-probe-$host-$port",
            brand = form.brand,
            host = host,
            port = port,
            displayName = displayName,
            enabled = true,
        )

        _uiState.update { it.copy(manualTesting = true, manualError = null, manualTest = null) }
        viewModelScope.launch {
            try {
                val status: PrinterStatus? = monitor.testDevice(probe, secret, TEST_CONNECTION_TIMEOUT_MS)
                val result = if (status == null) {
                    ManualTestResult(context.getString(R.string.add_manual_test_timeout), ok = false)
                } else {
                    ManualTestResult(
                        context.getString(R.string.add_manual_test_ok, describeStatus(status)),
                        ok = true,
                    )
                }
                _uiState.update { it.copy(manualTesting = false, manualTest = result) }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                val reason = t.message?.takeIf { it.isNotBlank() }
                    ?: context.getString(R.string.msg_unknown_error)
                _uiState.update {
                    it.copy(
                        manualTesting = false,
                        manualTest = ManualTestResult(
                            context.getString(R.string.add_manual_test_failed, reason),
                            ok = false,
                        ),
                    )
                }
            }
        }
    }

    fun submitManual() {
        val state = _uiState.value
        if (state.manualSubmitting || state.manualTesting) return

        val pcMode = pcModeProvider()
        val form = state.manual
        val validationError = manualValidationError(form, pcMode)
        if (validationError != null) {
            _uiState.update { it.copy(manualError = validationError, pcMode = pcMode) }
            return
        }

        val host = form.host.trim()
        val port = form.port.trim().toInt()
        val manualMac = normalizeMac(form.mac)
        // PC 模式下拓竹访问码可留空（由 PC 快照写入 Keystore）；填了也照常保存。
        val secret = if (form.needsCredential && form.accessCode.isNotBlank()) form.accessCode.trim() else null

        _uiState.update { it.copy(manualSubmitting = true, manualError = null, pcMode = pcMode) }

        viewModelScope.launch {
            try {
                var id = manualMac
                if (id.isBlank()) {
                    val resolved = try {
                        discovery.resolveMac(host)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        null
                    }
                    id = normalizeMac(resolved)
                }
                if (!isValidMac(id)) {
                    _uiState.update {
                        it.copy(
                            manualSubmitting = false,
                            manualError = context.getString(R.string.add_manual_mac_resolve_failed),
                        )
                    }
                    return@launch
                }

                val existing = registry.load().firstOrNull { it.id.equals(id, ignoreCase = true) }
                val displayName = form.displayName.trim().takeIf { it.isNotEmpty() }
                    ?: existing?.displayName
                    ?: host

                val device = Device(
                    id = id,
                    brand = form.brand,
                    model = existing?.model,
                    serial = existing?.serial,
                    hostname = existing?.hostname,
                    displayName = displayName,
                    host = host,
                    port = port,
                    enabled = existing?.enabled ?: true,
                    notes = existing?.notes,
                )

                monitor.addOrUpdateDevice(device, secret)
                _uiState.update { it.copy(manualSubmitting = false, addedCount = 1) }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                val reason = t.message?.takeIf { it.isNotBlank() }
                    ?: context.getString(R.string.msg_unknown_error)
                _uiState.update {
                    it.copy(
                        manualSubmitting = false,
                        manualError = context.getString(R.string.msg_generic_failure, reason),
                    )
                }
            }
        }
    }

    private fun describeStatus(status: PrinterStatus): String {
        val file = status.fileName?.takeIf { it.isNotBlank() }
        val stateText = jobStateText(status.state)
        return if (file != null) "$stateText · $file" else stateText
    }

    companion object {
        private const val SSDP_TIMEOUT_MS = 5000L
        private const val TEST_CONNECTION_TIMEOUT_MS = 8000L

        fun factory(
            context: Context,
            discovery: DiscoveryService,
            registry: DeviceRegistry,
            monitor: MonitorService,
            pcModeProvider: () -> Boolean = { false },
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                AddDeviceViewModel(
                    context = context.applicationContext,
                    discovery = discovery,
                    registry = registry,
                    monitor = monitor,
                    pcModeProvider = pcModeProvider,
                )
            }
        }
    }
}
