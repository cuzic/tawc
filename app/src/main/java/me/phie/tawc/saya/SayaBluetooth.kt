package me.phie.tawc.saya

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import me.phie.tawc.notify.DBusConnection
import me.phie.tawc.notify.DBusMessage
import me.phie.tawc.notify.Variant
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Web Bluetooth: Chrome on Linux talks to BlueZ over the system bus (saya-chrome points it at
 * [SayaPortal]'s bus), so this answers as org.bluez with what Chrome uses of it, on Android's BLE:
 * one adapter, discovery as a scan, and for a connected device its GATT services, characteristics
 * and descriptors, with read, write and notify. Chrome's own chooser picks the device.
 * The scan and connect permissions are asked for when Chrome first starts a discovery.
 * shortcut: no pairing (Pair, agents) and no turning Bluetooth on from Chrome; Android asks to bond
 * itself when a characteristic needs it. Upgrade if a device needs Chrome's pairing prompts.
 */
@SuppressLint("MissingPermission") // each use is after [granted]; a revoked permission throws, caught where called
internal object SayaBluetooth {
    private const val TAG = "saya"
    const val NAME = "org.bluez"
    const val ADAPTER = "/org/bluez/hci0"
    private const val OM = "org.freedesktop.DBus.ObjectManager"
    private const val PROPS = "org.freedesktop.DBus.Properties"
    private const val ADAPTER1 = "org.bluez.Adapter1"
    private const val DEVICE1 = "org.bluez.Device1"
    private const val SERVICE1 = "org.bluez.GattService1"
    private const val CHAR1 = "org.bluez.GattCharacteristic1"
    private const val DESC1 = "org.bluez.GattDescriptor1"
    private const val AGENTS = "org.bluez.AgentManager1"
    private val CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    private lateinit var app: Context
    @Volatile private var conn: DBusConnection? = null
    // everything below is touched on this thread only
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "saya-bt") }
    private var scanning = false
    private val devices = LinkedHashMap<String, Dev>() // by path
    /** path → interface → properties, for the GATT objects of connected devices */
    private val gattObjects = LinkedHashMap<String, Pair<String, MutableMap<String, Variant>>>()

    private class Op(val call: DBusMessage, val start: () -> Boolean)

    private class Dev(val path: String, val device: BluetoothDevice, val props: MutableMap<String, Variant>) {
        var gatt: BluetoothGatt? = null
        var connecting: DBusMessage? = null
        val queue = ArrayDeque<Op>()
        var current: Op? = null
        val chars = HashMap<String, BluetoothGattCharacteristic>()
        val descs = HashMap<String, BluetoothGattDescriptor>()
    }

    fun init(context: Context) {
        app = context.applicationContext
        app.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = executor.execute {
                emit(ADAPTER, ADAPTER1, mapOf("Powered" to Variant("b", powered())))
                if (!powered()) { stopScan(); devices.values.toList().forEach { gone(it) } }
            }
        }, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
    }

    /** Chrome's bus is up and this connection answers for it. */
    fun attach(c: DBusConnection) = executor.execute {
        reset()
        conn = c
        val r = runCatching { c.call(DBusConnection.BUS, DBusConnection.BUS_PATH, DBusConnection.BUS, "RequestName", "su", listOf(NAME, 4L))[0] }
        if (r.getOrNull() != 1L && r.getOrNull() != 4L) Log.w(TAG, "bt: no $NAME: ${r.exceptionOrNull()?.message ?: r.getOrNull()}")
    }

    /** The bus is gone (Chrome ended): let go of the radio. */
    fun detach(c: DBusConnection) = executor.execute { if (conn === c) { reset(); conn = null } }

    /** A call to org.bluez: answers it (perhaps later) and is true. */
    fun handle(c: DBusConnection, msg: DBusMessage): Boolean {
        if (msg.type != DBusMessage.METHOD_CALL || msg.destination != NAME) return false
        executor.execute {
            try {
                serve(c, msg)
            } catch (e: RuntimeException) {
                Log.w(TAG, "bt: ${msg.member} failed", e)
                c.error(msg, "org.bluez.Error.Failed", e.message ?: "failed")
            }
        }
        return true
    }

    private fun reset() {
        stopScan()
        devices.values.toList().forEach { gone(it) }
    }

    private fun serve(c: DBusConnection, msg: DBusMessage) {
        val path = msg.path ?: ""
        when (msg.iface to msg.member) {
            OM to "GetManagedObjects" -> c.reply(msg, "a{oa{sa{sv}}}", listOf(managed()))
            PROPS to "GetAll" -> c.reply(msg, "a{sv}", listOf(props(path, msg.body[0] as String) ?: emptyMap()))
            PROPS to "Get" -> props(path, msg.body[0] as String)?.get(msg.body[1])?.let { c.reply(msg, "v", listOf(it)) }
                ?: c.error(msg, "org.freedesktop.DBus.Error.UnknownProperty", "no property ${msg.body[1]}")
            // Chrome sets Powered when the chooser's "turn on" is pressed; Android doesn't let an app switch it
            PROPS to "Set" -> c.error(msg, "org.bluez.Error.NotSupported", "turn Bluetooth on in Android's settings")
            AGENTS to "RegisterAgent", AGENTS to "UnregisterAgent", AGENTS to "RequestDefaultAgent" -> c.reply(msg)
            ADAPTER1 to "SetDiscoveryFilter" -> c.reply(msg) // Chrome filters what it is given itself
            ADAPTER1 to "GetDiscoveryFilters" -> c.reply(msg, "as", listOf(listOf("UUIDs", "RSSI", "Transport", "DuplicateData")))
            ADAPTER1 to "StartDiscovery" -> { c.reply(msg); startScan() }
            ADAPTER1 to "StopDiscovery" -> { c.reply(msg); stopScan() }
            ADAPTER1 to "RemoveDevice" -> { c.reply(msg); devices[msg.body[0] as String]?.let { gone(it) } }
            DEVICE1 to "Connect" -> connect(c, msg, devices[path] ?: return unknown(c, msg))
            // closed at once: a closed BluetoothGatt calls back no more
            DEVICE1 to "Disconnect" -> { c.reply(msg); devices[path]?.let { dropGatt(it) } }
            CHAR1 to "ReadValue", CHAR1 to "WriteValue", CHAR1 to "StartNotify", CHAR1 to "StopNotify",
            DESC1 to "ReadValue", DESC1 to "WriteValue" -> gattOp(c, msg)
            else -> c.error(msg, "org.freedesktop.DBus.Error.UnknownMethod", "no ${msg.iface}.${msg.member} at $path")
        }
    }

    private fun unknown(c: DBusConnection, msg: DBusMessage) = c.error(msg, "org.freedesktop.DBus.Error.UnknownObject", "no ${msg.path}")

    private fun adapterProps() = mapOf(
        // Android keeps the real address from apps
        "Address" to Variant("s", "00:00:00:00:5A:7A"), "AddressType" to Variant("s", "public"),
        "Name" to Variant("s", "saya"), "Alias" to Variant("s", "saya"), "Class" to Variant("u", 0L),
        "Powered" to Variant("b", powered()), "Discoverable" to Variant("b", false), "Pairable" to Variant("b", false),
        "Discovering" to Variant("b", scanning), "DiscoverableTimeout" to Variant("u", 0L), "PairableTimeout" to Variant("u", 0L),
        "UUIDs" to Variant("as", emptyList<String>()),
    )

    private fun managed(): Map<String, Map<String, Map<String, Variant>>> {
        val out = LinkedHashMap<String, Map<String, Map<String, Variant>>>()
        out["/org/bluez"] = mapOf(AGENTS to emptyMap())
        out[ADAPTER] = mapOf(ADAPTER1 to adapterProps())
        for (d in devices.values) out[d.path] = mapOf(DEVICE1 to d.props)
        for ((p, o) in gattObjects) out[p] = mapOf(o.first to o.second)
        return out
    }

    private fun props(path: String, iface: String): Map<String, Variant>? = when {
        path == ADAPTER && iface == ADAPTER1 -> adapterProps()
        iface == DEVICE1 -> devices[path]?.props
        else -> gattObjects[path]?.takeIf { it.first == iface }?.second
    }

    private fun emit(path: String, iface: String, changed: Map<String, Variant>) {
        if (changed.isEmpty()) return
        val c = conn?.takeIf { it.isOpen } ?: return
        runCatching { c.signal(path, PROPS, "PropertiesChanged", "sa{sv}as", listOf(iface, changed, emptyList<String>())) }
    }

    private fun added(path: String, iface: String, p: Map<String, Variant>) {
        val c = conn?.takeIf { it.isOpen } ?: return
        runCatching { c.signal("/", OM, "InterfacesAdded", "oa{sa{sv}}", listOf(path, mapOf(iface to p))) }
    }

    private fun removed(path: String, iface: String) {
        val c = conn?.takeIf { it.isOpen } ?: return
        runCatching { c.signal("/", OM, "InterfacesRemoved", "oas", listOf(path, listOf(iface))) }
    }

    private fun adapter(): BluetoothAdapter? = app.getSystemService(BluetoothManager::class.java)?.adapter

    private fun powered() = runCatching { adapter()?.isEnabled == true }.getOrDefault(false)

    private fun needed(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun granted() = needed().all { app.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    // ---- discovery ----

    private val scan = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) = executor.execute { seen(result) }
        override fun onScanFailed(errorCode: Int) = executor.execute {
            Log.w(TAG, "bt: scan failed: $errorCode")
            scanning = false
            emit(ADAPTER, ADAPTER1, mapOf("Discovering" to Variant("b", false)))
        }
    }

    private fun startScan() {
        if (scanning) return
        scanning = true
        emit(ADAPTER, ADAPTER1, mapOf("Discovering" to Variant("b", true)))
        // devices not connected are stale from an earlier chooser
        devices.values.filter { it.gatt == null }.forEach { gone(it) }
        if (granted()) return scanNow()
        SayaPickActivity.permit(app, needed()) { executor.execute { if (scanning) scanNow() } }
    }

    private fun scanNow() {
        val scanner = runCatching { adapter()?.bluetoothLeScanner }.getOrNull()
        val ok = scanner != null && granted() && runCatching {
            scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scan)
        }.onFailure { Log.w(TAG, "bt: startScan", it) }.isSuccess
        if (!ok) {
            scanning = false
            emit(ADAPTER, ADAPTER1, mapOf("Discovering" to Variant("b", false)))
        }
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        runCatching { adapter()?.bluetoothLeScanner?.stopScan(scan) }
        emit(ADAPTER, ADAPTER1, mapOf("Discovering" to Variant("b", false)))
    }

    private fun seen(r: ScanResult) {
        if (!scanning) return
        val path = devicePath(r.device.address)
        val now = advertised(r)
        val d = devices[path]
        if (d == null) {
            val props = (now + mapOf(
                "Address" to Variant("s", r.device.address),
                "AddressType" to Variant("s", "random"),
                "Adapter" to Variant("o", ADAPTER),
                "Paired" to Variant("b", false), "Trusted" to Variant("b", false), "Blocked" to Variant("b", false),
                "LegacyPairing" to Variant("b", false),
                "Connected" to Variant("b", false), "ServicesResolved" to Variant("b", false),
            )).toMutableMap()
            devices[path] = Dev(path, r.device, props)
            added(path, DEVICE1, props)
        } else {
            val changed = now.filter { (k, v) -> d.props[k] != v }
            d.props.putAll(changed)
            emit(path, DEVICE1, changed)
        }
    }

    private fun advertised(r: ScanResult): Map<String, Variant> {
        val rec = r.scanRecord
        val out = LinkedHashMap<String, Variant>()
        out["RSSI"] = Variant("n", r.rssi)
        rec?.txPowerLevel?.takeIf { it != Int.MIN_VALUE }?.let { out["TxPower"] = Variant("n", it) }
        rec?.deviceName?.let { out["Name"] = Variant("s", it); out["Alias"] = Variant("s", it) }
        out["UUIDs"] = Variant("as", rec?.serviceUuids.orEmpty().map { it.uuid.toString() })
        val mfr = rec?.manufacturerSpecificData
        if (mfr != null && mfr.size() > 0) out["ManufacturerData"] = Variant("a{qv}", (0 until mfr.size()).associate { mfr.keyAt(it) to Variant("ay", mfr.valueAt(it)) })
        rec?.serviceData?.takeIf { it.isNotEmpty() }?.let { sd -> out["ServiceData"] = Variant("a{sv}", sd.entries.associate { it.key.uuid.toString() to Variant("ay", it.value) }) }
        return out
    }

    /** The device leaves: its GATT objects, then itself. */
    private fun gone(d: Dev) {
        dropGatt(d)
        if (devices.remove(d.path) != null) removed(d.path, DEVICE1)
    }

    // ---- connection ----

    private fun connect(c: DBusConnection, msg: DBusMessage, d: Dev) {
        if (d.gatt != null && d.props["Connected"]?.value == true) return c.reply(msg)
        if (d.connecting != null) return c.error(msg, "org.bluez.Error.InProgress", "connecting")
        if (!granted()) return c.error(msg, "org.bluez.Error.NotAuthorized", "no Bluetooth permission")
        d.connecting = msg
        d.gatt = runCatching { d.device.connectGatt(app, false, callback(d), BluetoothDevice.TRANSPORT_LE) }.getOrNull()
        if (d.gatt == null) { d.connecting = null; c.error(msg, "org.bluez.Error.Failed", "connectGatt failed") }
    }

    private fun dropGatt(d: Dev) {
        d.gatt?.let { g -> runCatching { g.disconnect() }; runCatching { g.close() } }
        d.gatt = null
        val c = conn
        d.connecting?.let { if (c != null) runCatching { c.error(it, "org.bluez.Error.Failed", "disconnected") } }
        d.connecting = null
        (listOfNotNull(d.current) + d.queue).forEach { if (c != null) runCatching { c.error(it.call, "org.bluez.Error.Failed", "disconnected") } }
        d.current = null
        d.queue.clear()
        // children before parents, as BlueZ does
        for (p in gattObjects.keys.filter { it.startsWith(d.path + "/") }.sortedDescending()) {
            removed(p, gattObjects.remove(p)!!.first)
        }
        d.chars.clear()
        d.descs.clear()
        val changed = mapOf("Connected" to Variant("b", false), "ServicesResolved" to Variant("b", false)).filter { (k, v) -> d.props[k] != v }
        d.props.putAll(changed)
        emit(d.path, DEVICE1, changed)
    }

    private fun callback(d: Dev) = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) = executor.execute {
            if (d.gatt !== gatt) return@execute runCatching { gatt.close() }.let { }
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                d.props["Connected"] = Variant("b", true)
                emit(d.path, DEVICE1, mapOf("Connected" to Variant("b", true)))
                d.connecting?.let { m -> conn?.let { runCatching { it.reply(m) } } }
                d.connecting = null
                if (!runCatching { gatt.discoverServices() }.getOrDefault(false)) gatt.disconnect()
            } else {
                Log.i(TAG, "bt: ${d.path} disconnected ($status)")
                dropGatt(d)
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) = executor.execute {
            if (d.gatt !== gatt) return@execute
            if (status != BluetoothGatt.GATT_SUCCESS) { gatt.disconnect(); return@execute }
            publish(d, gatt)
        }

        override fun onCharacteristicRead(gatt: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray, status: Int) = done(status, value)
        @Deprecated("before API 33") @Suppress("DEPRECATION")
        override fun onCharacteristicRead(gatt: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) = done(status, ch.value ?: ByteArray(0))
        override fun onCharacteristicWrite(gatt: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) = done(status, null)
        override fun onDescriptorRead(gatt: BluetoothGatt, desc: BluetoothGattDescriptor, status: Int, value: ByteArray) = done(status, value)
        @Deprecated("before API 33") @Suppress("DEPRECATION")
        override fun onDescriptorRead(gatt: BluetoothGatt, desc: BluetoothGattDescriptor, status: Int) = done(status, desc.value ?: ByteArray(0))
        override fun onDescriptorWrite(gatt: BluetoothGatt, desc: BluetoothGattDescriptor, status: Int) = done(status, null)
        override fun onCharacteristicChanged(gatt: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) = changed(ch, value)
        @Deprecated("before API 33") @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, ch: BluetoothGattCharacteristic) = changed(ch, ch.value ?: ByteArray(0))

        private fun changed(ch: BluetoothGattCharacteristic, value: ByteArray) {
            val copy = value.copyOf()
            executor.execute {
                val path = d.chars.entries.firstOrNull { it.value === ch }?.key ?: return@execute
                gattObjects[path]?.second?.put("Value", Variant("ay", copy))
                emit(path, CHAR1, mapOf("Value" to Variant("ay", copy)))
            }
        }

        /** The running operation ended: answer its call and start the next. */
        private fun done(status: Int, value: ByteArray?) {
            val copy = value?.copyOf()
            executor.execute {
                val op = d.current ?: return@execute
                d.current = null
                finish(op, status, copy)
                next(d)
            }
        }
    }

    /** The discovered services as BlueZ's objects; then ServicesResolved, which Chrome waits for. */
    private fun publish(d: Dev, gatt: BluetoothGatt) {
        val c = conn ?: return
        gatt.services.forEachIndexed { si, s ->
            val sp = "${d.path}/service%04x".format(si + 1)
            put(sp, SERVICE1, mapOf("UUID" to Variant("s", s.uuid.toString()), "Device" to Variant("o", d.path),
                "Primary" to Variant("b", s.type == android.bluetooth.BluetoothGattService.SERVICE_TYPE_PRIMARY), "Includes" to Variant("ao", emptyList<String>())))
            s.characteristics.forEachIndexed { ci, ch ->
                val cp = "$sp/char%04x".format(ci + 1)
                d.chars[cp] = ch
                put(cp, CHAR1, mapOf("UUID" to Variant("s", ch.uuid.toString()), "Service" to Variant("o", sp),
                    "Value" to Variant("ay", ByteArray(0)), "Notifying" to Variant("b", false), "Flags" to Variant("as", flags(ch.properties))))
                ch.descriptors.forEachIndexed { di, desc ->
                    val dp = "$cp/desc%04x".format(di + 1)
                    d.descs[dp] = desc
                    put(dp, DESC1, mapOf("UUID" to Variant("s", desc.uuid.toString()), "Characteristic" to Variant("o", cp), "Value" to Variant("ay", ByteArray(0))))
                }
            }
        }
        d.props["ServicesResolved"] = Variant("b", true)
        if (c.isOpen) emit(d.path, DEVICE1, mapOf("ServicesResolved" to Variant("b", true)))
    }

    private fun put(path: String, iface: String, p: Map<String, Variant>) {
        gattObjects[path] = iface to p.toMutableMap()
        added(path, iface, p)
    }

    // ---- GATT operations, one at a time per device (Android runs only one) ----

    private fun gattOp(c: DBusConnection, msg: DBusMessage) {
        val path = msg.path ?: ""
        val d = devices.values.firstOrNull { path.startsWith(it.path + "/") }
        val g = d?.gatt ?: return c.error(msg, "org.bluez.Error.NotConnected", "not connected")
        val ch = d.chars[path]
        val desc = d.descs[path]
        if (ch == null && desc == null) return unknown(c, msg)
        val start: () -> Boolean = when (msg.member) {
            "ReadValue" -> if (ch != null) { { g.readCharacteristic(ch) } } else { { g.readDescriptor(desc) } }
            "WriteValue" -> {
                val value = msg.body[0] as ByteArray
                val type = ((msg.body.getOrNull(1) as? Map<*, *>)?.get("type") as? Variant)?.value as? String
                if (ch != null) {
                    val wt = when (type) {
                        "command" -> BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                        "request", "reliable" -> BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                        else -> if (ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE == 0 &&
                            ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                            else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    }
                    { writeChar(g, ch, value, wt) }
                } else {
                    { writeDesc(g, desc!!, value) }
                }
            }
            "StartNotify", "StopNotify" -> {
                val on = msg.member == "StartNotify"
                val cccd = ch!!.getDescriptor(CCCD) ?: return c.error(msg, "org.bluez.Error.NotSupported", "no CCCD")
                val v = when {
                    !on -> BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
                    ch.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0 -> BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    else -> BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                }
                { g.setCharacteristicNotification(ch, on) && writeDesc(g, cccd, v) }
            }
            else -> return unknown(c, msg)
        }
        d.queue.addLast(Op(msg, start))
        if (d.current == null) next(d)
    }

    private fun next(d: Dev) {
        while (d.current == null) {
            val op = d.queue.removeFirstOrNull() ?: return
            d.current = op
            if (!runCatching(op.start).getOrDefault(false)) {
                d.current = null
                conn?.let { runCatching { it.error(op.call, "org.bluez.Error.Failed", "Android refused the operation") } }
            }
        }
    }

    private fun finish(op: Op, status: Int, value: ByteArray?) {
        val c = conn ?: return
        val m = op.call
        if (status != BluetoothGatt.GATT_SUCCESS) return runCatching { c.error(m, errorName(status), "GATT status $status") }.let { }
        val path = m.path ?: ""
        runCatching {
            when (m.member) {
                "ReadValue" -> {
                    gattObjects[path]?.second?.put("Value", Variant("ay", value ?: ByteArray(0)))
                    c.reply(m, "ay", listOf(value ?: ByteArray(0)))
                }
                "StartNotify", "StopNotify" -> {
                    gattObjects[path]?.second?.put("Notifying", Variant("b", m.member == "StartNotify"))
                    emit(path, CHAR1, mapOf("Notifying" to Variant("b", m.member == "StartNotify")))
                    c.reply(m)
                }
                else -> c.reply(m)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun writeChar(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray, type: Int): Boolean =
        if (Build.VERSION.SDK_INT >= 33) g.writeCharacteristic(ch, value, type) == BluetoothGatt.GATT_SUCCESS
        else run { ch.writeType = type; ch.value = value; g.writeCharacteristic(ch) }

    @Suppress("DEPRECATION")
    private fun writeDesc(g: BluetoothGatt, desc: BluetoothGattDescriptor, value: ByteArray): Boolean =
        if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(desc, value) == BluetoothGatt.GATT_SUCCESS
        else run { desc.value = value; g.writeDescriptor(desc) }

    // ---- pure mappings ----

    /** BlueZ's object path for a device address. */
    fun devicePath(address: String) = "$ADAPTER/dev_" + address.uppercase().replace(':', '_')

    /** BlueZ's flag names for GATT characteristic properties. */
    fun flags(p: Int): List<String> = listOf(
        0x01 to "broadcast", 0x02 to "read", 0x04 to "write-without-response", 0x08 to "write",
        0x10 to "notify", 0x20 to "indicate", 0x40 to "authenticated-signed-writes", 0x80 to "extended-properties",
    ).filter { p and it.first != 0 }.map { it.second }

    /** The BlueZ error Chrome turns into the right DOMException, for an ATT status. */
    fun errorName(status: Int) = when (status) {
        BluetoothGatt.GATT_READ_NOT_PERMITTED, BluetoothGatt.GATT_WRITE_NOT_PERMITTED -> "org.bluez.Error.NotPermitted"
        BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION, BluetoothGatt.GATT_INSUFFICIENT_ENCRYPTION, 0x08 -> "org.bluez.Error.NotAuthorized"
        BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED -> "org.bluez.Error.NotSupported"
        BluetoothGatt.GATT_INVALID_OFFSET -> "org.bluez.Error.InvalidOffset"
        BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH -> "org.bluez.Error.InvalidValueLength"
        else -> "org.bluez.Error.Failed"
    }
}
