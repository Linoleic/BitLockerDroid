package com.bitlockerdroid.service

import android.content.Context
import android.content.pm.PackageManager
import android.util.AtomicFile
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/** A package update may keep its grant. A reinstall or signer change requires a fresh selection. */
internal data class MountAppIdentity(val firstInstall: Long, val signers: String) {
    init {
        require(firstInstall > 0 && signers.matches(Regex("[0-9a-f]{64}(,[0-9a-f]{64})*")))
    }
}

internal data class MountApp(val uid: Int, val identity: MountAppIdentity)

internal data class MountSelection(
    val permissions: Map<String, VirtualMountPermission>,
    val identities: Map<String, MountAppIdentity>
) {
    init {
        require(permissions.size in 1..64 && permissions.keys == identities.keys)
        require(permissions.keys.all { it.matches(Regex("[a-zA-Z0-9_.]+")) })
    }

    /** Editing another row must never renew a stale grant. */
    fun staleApps(current: Map<String, MountAppIdentity>): Set<String> =
        identities.keys.filterTo(mutableSetOf()) { identities[it] != current[it] }

    fun resolve(lookup: (String) -> MountApp): String =
        checkNotNull(VirtualMountAccess.option(permissions) { name ->
            val current = lookup(name)
            require(current.identity == identities.getValue(name)) { "Application identity changed: $name" }
            current.uid
        })

    fun encode(): String = permissions.toSortedMap().entries.joinToString("\n") { (name, permission) ->
        val app = identities.getValue(name)
        "$name|$permission|${app.firstInstall}|${app.signers}"
    }

    companion object {
        fun decode(value: String): MountSelection {
            val permissions = mutableMapOf<String, VirtualMountPermission>()
            val identities = mutableMapOf<String, MountAppIdentity>()
            for (line in value.lines()) {
                val fields = line.split('|')
                require(fields.size == 4)
                val (name, mode, installed, signers) = fields
                require(permissions.put(name, VirtualMountPermission.valueOf(mode)) == null)
                identities[name] = MountAppIdentity(installed.toLong(), signers)
            }
            return MountSelection(permissions, identities)
        }
    }
}

/** Never infer global sharing from a failed lookup or an inconsistent active mount. */
internal sealed interface MountAccessStatus {
    data object Global : MountAccessStatus
    data class Restricted(val count: Int) : MountAccessStatus
    data object Invalid : MountAccessStatus

    companion object {
        fun check(
            mounted: Boolean,
            activeOption: String?,
            load: () -> MountSelection?,
            lookup: (String) -> MountApp
        ): MountAccessStatus = try {
            val selection = load()
            val option = selection?.resolve(lookup)
            when {
                mounted && activeOption != option -> Invalid
                selection == null -> Global
                else -> Restricted(selection.permissions.size)
            }
        } catch (_: Exception) {
            Invalid
        }
    }
}

internal object VirtualMountIdentity {
    private fun directory(context: Context) = File(context.noBackupFilesDir, "mount-access-v1")

    fun volumeKey(guid: String): String {
        val key = UUID.fromString(guid).toString()
        require(key.equals(guid, ignoreCase = true) && key != UUID(0, 0).toString() &&
            key != BitLockerDetector.STATIC_BDE_GUID_FIXED && key != BitLockerDetector.STATIC_BDE_GUID_TOGO)
        return key
    }

    fun lookup(context: Context, name: String): MountApp {
        val pm = context.packageManager
        val pkg = pm.getPackageInfo(name, PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()))
        @Suppress("DEPRECATION")
        require(pkg.packageName == name && pkg.sharedUserId == null) { "Unsupported package identity" }
        val app = requireNotNull(pkg.applicationInfo)
        require(app.enabled && app.uid / 100000 == android.os.Process.myUid() / 100000)
        val digest = MessageDigest.getInstance("SHA-256")
        val signers = requireNotNull(pkg.signingInfo).apkContentsSigners.map { signer ->
            digest.digest(signer.toByteArray()).joinToString("") { "%02x".format(it) }
        }.sorted().joinToString(",")
        return MountApp(app.uid, MountAppIdentity(pkg.firstInstallTime, signers))
    }

    fun capture(context: Context, grants: Map<String, VirtualMountPermission>): MountSelection {
        val snapshot = grants.toMap()
        val apps = snapshot.keys.associateWith { lookup(context, it) }
        return MountSelection(snapshot, apps.mapValues { it.value.identity }).also { selection ->
            selection.resolve { apps.getValue(it) }
        }
    }

    fun load(context: Context, guid: String): MountSelection? {
        val dir = directory(context)
        if (!dir.exists()) return null
        val entries = checkNotNull(dir.list())
        if (entries.isEmpty()) return null
        // A transient block path cannot tell us whether this is a protected volume.
        val key = volumeKey(guid)
        if (entries.none { it == key || it.startsWith("$key.") }) return null
        return MountSelection.decode(AtomicFile(File(dir, key)).readFully().decodeToString())
    }

    fun save(context: Context, guid: String, selection: MountSelection?) {
        val file = AtomicFile(File(directory(context), volumeKey(guid)))
        if (selection == null) {
            file.delete()
        } else {
            val output = file.startWrite()
            try {
                output.write(selection.encode().encodeToByteArray())
                output.fd.sync()
                file.finishWrite(output)
            } catch (e: Throwable) {
                file.failWrite(output)
                throw e
            }
        }
        check(load(context, guid) == selection) { "Could not save virtual mount access" }
    }
}
