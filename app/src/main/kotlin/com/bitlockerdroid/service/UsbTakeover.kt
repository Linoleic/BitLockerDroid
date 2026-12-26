package com.bitlockerdroid.service

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.provider.Settings
import android.system.Os
import com.bitlockerdroid.usb.UsbMountSnapshot
import com.bitlockerdroid.usb.UsbStorageManager
import com.bitlockerdroid.util.LogFile
import com.bitlockerdroid.util.PreferenceHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** At most one explicit handoff. A restart may recover a disk, never silently claim it. */
internal object UsbTakeover {
    enum class Phase { IDLE, REQUESTING, RELEASING, CLAIMING, ACTIVE, RETURNING, RECOVERY }
    data class State(val name: String = "", val phase: Phase = Phase.IDLE, val error: Boolean = false) {
        fun request(target: String) = if (phase == Phase.IDLE) State(target, Phase.REQUESTING) else null
        fun returning() = when (phase) {
            Phase.ACTIVE, Phase.RECOVERY -> copy(phase = Phase.RETURNING, error = false)
            else -> null
        }
    }

    internal fun handBack(close: () -> Unit, release: () -> Unit, confirmed: () -> Boolean, restore: () -> Unit) {
        close()
        release()
        if (!confirmed()) {
            restore()
            check(confirmed()) { "System volumes not restored" }
        }
    }

    internal fun restored(expected: Collection<String>, observed: List<String?>): Boolean =
        expected.isNotEmpty() && expected.size == expected.toSet().size &&
            expected.size == observed.size && observed.toSet() == expected.toSet()

    private val current = MutableStateFlow(State())
    val state = current.asStateFlow()
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var pending: TakeoverTicket? = null

    private fun persist(context: Context, ticket: TakeoverTicket) {
        check(storage(context).edit().putString("pending", ticket.encode()).commit())
        pending = ticket
    }

    private fun storage(context: Context) = context.getSharedPreferences("usb-takeover", Context.MODE_PRIVATE)
    private fun boot(context: Context) = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT)
    private fun manager(context: Context) = checkNotNull(context.getSystemService(UsbManager::class.java))
    private fun usbInode(address: String): Long {
        val (bus, dev) = address.split('/').takeLast(2).map(String::toInt)
        return Os.lstat("/sys/dev/char/189:${(bus - 1) * 128 + dev - 1}").st_ino
    }

    private fun attached(context: Context, ticket: TakeoverTicket): UsbDevice? =
        manager(context).deviceList[ticket.address]?.takeIf {
            it.deviceId == ticket.id && boot(context) == ticket.boot && usbInode(ticket.address) == ticket.usbInode
        }

    fun owns(disk: String) = pending?.let { disk == "usb://${it.id}" } == true

    fun resume(context: Context) {
        val raw = storage(context).getString("pending", null) ?: return
        runCatching {
            val ticket = TakeoverTicket.decode(raw)
            if (attached(context, ticket) == null) {
                clear(context, ticket)
            } else {
                pending = ticket
                UsbMountSnapshot.hold(context, ticket.address)
                current.value = State(ticket.target.name, Phase.RECOVERY)
                log("Pending return restored, layout=${ticket.layout?.entries?.size ?: 0}")
            }
        }.onFailure { log("Could not resume: ${it.message}") }
    }

    fun detached(context: Context, address: String) {
        worker.execute {
            val ticket = pending ?: return@execute
            if (address == ticket.address && attached(context, ticket) == null) {
                clear(context, ticket)
                current.value = State()
            }
        }
    }

    private fun clear(context: Context, ticket: TakeoverTicket) {
        check(storage(context).edit().remove("pending").commit())
        UsbMountSnapshot.clearHold(context, ticket.address)
        pending = null
    }

    private fun log(text: String) = LogFile.write("app", "USB takeover: $text")
    private fun phase(value: Phase) {
        log(value.name)
        current.value = current.value.copy(phase = value, error = false)
    }

    /** Ask first, while Android still has all its volumes. A denial leaves them untouched. */
    private fun permission(context: Context, device: UsbDevice) {
        val usb = manager(context)
        if (usb.hasPermission(device)) return
        val event = "${context.packageName}.TAKEOVER.${java.util.UUID.randomUUID()}"
        val answer = CompletableFuture<Unit>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) { if (intent.action == event) answer.complete(Unit) }
        }
        val action = PendingIntent.getBroadcast(context, device.deviceId, Intent(event).setPackage(context.packageName),
            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE)
        context.registerReceiver(receiver, IntentFilter(event), Context.RECEIVER_NOT_EXPORTED)
        try {
            usb.requestPermission(device, action)
            answer.get(90, TimeUnit.SECONDS)
            check(usb.hasPermission(device)) { "USB permission denied" }
        } finally {
            context.unregisterReceiver(receiver)
            action.cancel()
        }
    }

    fun start(context: Context, target: ShizukuVolumes.Target) {
        val old = current.value
        if (!current.compareAndSet(old, old.request(target.name) ?: return)) return
        val app = context.applicationContext
        worker.execute {
            try {
                check(!PreferenceHelper.useRootAccess && ShizukuVolumes.access(app) == ShizukuVolumes.Access.GRANTED)
                val snapshot = UsbMountSnapshot.read(app)
                val device = manager(app).deviceList.values.single { snapshot.ownsDisk(it.deviceName, target.disk) }
                UsbStorageManager.checkTakeoverTarget(device)
                val ticket = TakeoverTicket(target, device.deviceName, device.deviceId, usbInode(device.deviceName), boot(app))
                permission(app, device)
                ShizukuVolumes.withService(app) { remote ->
                    ProcessSessionTransition.gate.withAdmissionsPaused {
                        check(!PreferenceHelper.useRootAccess && attached(app, ticket) != null && manager(app).hasPermission(device))
                        check(UsbMountSnapshot.read(app).ownsDisk(ticket.address, target.disk))
                        check(target in ShizukuVolumes.targets(UnlockManager.unencryptedVolumes))
                        UsbStorageManager.checkTakeoverTarget(device)
                        val original = UnlockManager.unencryptedVolumes
                            .filter { it.systemDisk?.path == target.disk }
                            .associate { it.partitionIndex to it.uuid.orEmpty() }
                        val releasing = ticket.copy(original = original)
                        persist(app, releasing)
                        UsbMountSnapshot.hold(app, ticket.address)
                        phase(Phase.RELEASING)
                        val ids = target.volumes.keys.toTypedArray()
                        check(remote.release(target.disk, target.inode, ids, ids.map { target.volumes.getValue(it) }.toTypedArray()) == "OK")
                        phase(Phase.CLAIMING)
                        val claiming = releasing.copy(claimStarted = true)
                        persist(app, claiming)
                        val layout = UsbStorageManager.claimReleasedDisk(app, device) { attached(app, ticket) != null }
                        // Commit before publishing any partition to unlock workers.
                        persist(app, claiming.copy(layout = layout))
                    }
                }
                // Publish only this holder. A full scan can prompt for unrelated USB devices.
                val admitted = ProcessSessionTransition.gate.admit {
                    check(attached(app, ticket) != null)
                    val holder = checkNotNull(UsbStorageManager.findHolderForDevice(device))
                    UnlockManager.updateUnencryptedVolumes(UnlockManager.unencryptedVolumes.filterNot {
                        it.systemDisk?.path == target.disk
                    })
                    for (part in holder.partitions.toList()) {
                        UnlockManager.onDeviceDetected(app, part.devicePath, 0, part.guid, part.recoveryKeyId)
                    }
                    UnlockManager.notifyStateChanged()
                }
                check(admitted is SessionTransitionGate.Admission.Accepted)
                phase(Phase.ACTIVE)
            } catch (e: Exception) {
                log("Start failed: ${e.javaClass.simpleName} ${e.message}")
                if (pending == null) current.value = State(error = true) else finish(app, true)
            }
        }
    }

    fun giveBack(context: Context) {
        val old = current.value
        if (!current.compareAndSet(old, old.returning() ?: return)) return
        worker.execute { finish(context.applicationContext, false) }
    }

    private fun finish(context: Context, rollback: Boolean) {
        val ticket = pending ?: run { current.value = State(error = true); return }
        phase(Phase.RETURNING)
        try {
            ProcessSessionTransition.gate.withAdmissionsPaused {
                val device = checkNotNull(attached(context, ticket))
                val target = ticket.target
                val interrupted = ticket.claimStarted && UsbStorageManager.findHolderForDevice(device) == null
                var attempts = if (rollback) 2 else if (interrupted) 6 else 24
                handBack(
                    close = { UnlockManager.closeForHandoff("usb://${ticket.id}") },
                    release = {
                        check(attached(context, ticket) != null)
                        UsbStorageManager.returnClaimedDisk(context, device)
                    },
                    confirmed = { waitForMounts(context, ticket, attempts) },
                    restore = {
                        // A dead process can leave usbfs unbound. Never detach a kernel
                        // driver to repair it, or silently reopen a volume on startup.
                        val recovered = interrupted && recoverInterface(context, ticket)
                        if (!recovered) ShizukuVolumes.withService(context) { remote ->
                            check(attached(context, ticket) != null)
                            val ids = target.volumes.keys.toTypedArray()
                            check(remote.restore(target.disk, target.inode, ids, ids.map { target.volumes.getValue(it) }.toTypedArray()) == "OK")
                        }
                        attempts = 24
                    }
                )
                clear(context, ticket)
            }
            current.value = State(error = rollback)
            log("Return confirmed, rollback=$rollback")
        } catch (e: Exception) {
            log("Return incomplete: ${e.javaClass.simpleName} ${e.message}")
            current.value = State(ticket.target.name, Phase.RECOVERY, true)
        }
    }

    internal fun needsInterfaceRecovery(
        ownership: UsbMountSnapshot.State, originalNodePresent: Boolean
    ) = ownership == UsbMountSnapshot.State.FREE && !originalNodePresent

    private fun recoverInterface(context: Context, ticket: TakeoverTicket): Boolean {
        val device = checkNotNull(attached(context, ticket))
        fun available(): Boolean {
            val node = "/sys/block/" + ticket.target.disk.substringAfterLast('/')
            val present = try {
                Os.lstat(node).st_ino == ticket.target.inode
            } catch (e: android.system.ErrnoException) {
                if (e.errno != android.system.OsConstants.ENOENT) throw e
                false
            }
            return attached(context, ticket) != null &&
                needsInterfaceRecovery(UsbMountSnapshot.read(context).ownership(ticket.address), present)
        }
        if (!available()) return false
        permission(context, device)
        return UsbStorageManager.recoverReleasedInterface(context, device, ::available)
    }

    private fun waitForMounts(context: Context, ticket: TakeoverTicket, attempts: Int): Boolean {
        repeat(attempts) {
            check(attached(context, ticket) != null)
            val snapshot = UsbMountSnapshot.read(context)
            val volumes = BitLockerDetector.scanUnencryptedVolumes(context)
            val inventory = SystemDiskInventory.attach(context, volumes)
            val owned = inventory.filter { it.systemDisk?.let { disk -> snapshot.ownsDisk(ticket.address, disk.path) } == true }
            if (owned.none { it.readOnly } && restored(ticket.target.volumes.values, owned.map { it.uuid })) {
                check(attached(context, ticket) != null)
                val refreshed = ticket.layout?.let { layout ->
                    runCatching {
                        if (SystemDiskInventory.rememberReturned(context, ticket.address, layout, ticket.original, owned)) {
                            SystemDiskInventory.attach(context, volumes)
                        } else {
                            log("Display layout rejected after return")
                            null
                        }
                    }.onFailure { log("Display layout unavailable: ${it.javaClass.simpleName}") }.getOrNull()
                }
                UnlockManager.updateUnencryptedVolumes(refreshed ?: inventory)
                UnlockManager.notifyStateChanged()
                return true
            }
            Thread.sleep(500)
        }
        return false
    }
}
