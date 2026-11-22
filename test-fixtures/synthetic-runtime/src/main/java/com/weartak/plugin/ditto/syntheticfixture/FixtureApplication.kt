// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.syntheticfixture

import android.app.Application
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Binder
import android.os.IBinder
import com.weartak.plugin.ditto.*
import com.weartak.plugin.ditto.document.DittoPliTransport
import com.weartak.plugin.ditto.document.DittoTrackWriter
import com.weartak.plugin.ditto.document.InvalidPliException
import com.weartak.plugin.ditto.document.TrackWriteReceipt
import com.weartak.plugin.ditto.group.GroupBlobStore
import com.weartak.plugin.ditto.group.PrivateGroups
import javax.crypto.spec.SecretKeySpec
import live.ditto.DittoDocumentId
import live.ditto.DittoWriteTransactionResult

internal const val HOST = "com.aitech.weartak_civ.ditto.diagnostics.fixture"
internal const val PROFILE = "com.weartak.plugin.ditto.pli.profile"
internal const val SESSION = "com.weartak.plugin.ditto.pli.session"
internal const val GENERATION = "com.weartak.plugin.ditto.pli.generation"
internal const val SYNTHETIC_UID = "synthetic-watch"

class FixtureApplication : Application() {
    internal lateinit var fixture: Fixture
    override fun onCreate() {
        super.onCreate()
        check(applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        fixture = Fixture(this)
    }
}

internal class Fixture(
    private val app: Application,
    initiallyClean: Boolean = true,
    private val testTrust: ((Int) -> Boolean)? = null,
) {
    private val fence = SyntheticFence(initiallyClean)
    private val runtime = GuardedRuntime(
        GuardedRuntimeFactory { SyntheticRuntime() },
        RuntimeProvisioning { UnspecifiedRuntimeInputs },
        fence,
    )
    val owner = TrackerDittoOwnership(::trusted, runtime)
    private val lock = Any()
    private var profile: Pair<IBinder, Long>? = null
    val binder = DittoRuntimeBinder(owner, runtime) { session, generation ->
        synchronized(lock) { profile == (session to generation) }
    }

    fun requireHost() {
        if (!trusted(Binder.getCallingUid())) throw SecurityException("Synthetic host not authorized")
    }

    private fun trusted(uid: Int): Boolean {
        testTrust?.let { return it(uid) }
        if (uid == app.applicationInfo.uid) return false
        val pm = app.packageManager
        val packages = pm.getPackagesForUid(uid)?.toSet() ?: return false
        if (HOST !in packages || packages.any { it != HOST && it != "$HOST.test" }) return false
        return try {
            val host = pm.getApplicationInfo(HOST, 0)
            host.uid == uid && host.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0 &&
                pm.checkSignatures(app.packageName, HOST) == PackageManager.SIGNATURE_MATCH
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }

    fun setProfile(session: IBinder?, generation: Long, version: Int) {
        requireHost()
        if (session == null || version != 1) {
            synchronized(lock) { profile = null }
            return
        }
        val accepted = owner.withActiveLease(session, generation) { valid ->
            if (valid()) synchronized(lock) { profile = session to generation }
            valid()
        } == true
        if (!accepted) synchronized(lock) { profile = null }
    }

    fun acknowledged(): Pair<IBinder, Long>? {
        requireHost()
        val candidate = synchronized(lock) { profile } ?: return null
        return if (owner.isActive(candidate.first, candidate.second)) candidate else null
    }
}

private class SyntheticFence(initiallyClean: Boolean) : RecoveryFence {
    private var clean = initiallyClean
    private var dirty = false
    override fun canBegin() = clean && !dirty
    override fun markDirty(): Boolean {
        if (!canBegin()) return false
        clean = false
        dirty = true
        return true
    }
    override fun isCurrentAttemptDirty() = dirty && !clean
    override fun markCleanAfterLocalShutdown(): Boolean {
        if (!isCurrentAttemptDirty()) return false
        dirty = false
        clean = true
        return true
    }
}

private class SyntheticRuntime : GuardedPliRuntimeHandle {
    private val metadata = DittoPliTransport.Metadata("synthetic-peer", "synthetic-sdk", "Tsynthetic")
    private val blob = object : GroupBlobStore {
        private var value: ByteArray? = null
        override fun read() = value?.copyOf()
        override fun write(bytes: ByteArray) { value = bytes.copyOf() }
    }
    private val groups = PrivateGroups.open(blob, SecretKeySpec(ByteArray(32) { 1 }, "AES"))
    private val writer = DittoTrackWriter(groups) { document ->
        val id = DittoDocumentId(checkNotNull(document["_id"]))
        TrackWriteReceipt(id, listOf(DittoWriteTransactionResult.Inserted(id, "track")))
    }
    override fun start() = true
    override fun stopWorkersAndJoin() = true
    override fun close() = true
    override fun publishPli(xml: String, leaseValid: () -> Boolean): Boolean {
        val input = try { DittoPliTransport.parse(xml, metadata) }
        catch (_: IllegalArgumentException) { throw InvalidPliException() }
        if (input.deviceUid != SYNTHETIC_UID || input.latitude != 0.0 || input.longitude != 0.0) {
            throw InvalidPliException()
        }
        writer.publish(xml, metadata, SYNTHETIC_UID, leaseValid)
        return true
    }
}
