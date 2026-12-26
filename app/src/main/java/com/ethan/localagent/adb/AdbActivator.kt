package com.ethan.localagent.adb

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import com.ethan.localagent.R
import com.ethan.localagent.app
import com.ethan.localagent.util.Notifications
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.android.AdbMdns
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.math.BigInteger
import java.net.InetAddress
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date

sealed interface ActivationStep {
    data object Pair : ActivationStep
    /** Pairing service found, waiting for the code from the notification. */
    data object WaitingForCode : ActivationStep
    data class Applying(val done: Int, val total: Int, val current: String) : ActivationStep
    data class Failed(val message: String, val fixIndex: Int?) : ActivationStep
    data object Done : ActivationStep
}

data class Fix(val title: String, val command: String, val ok: Boolean? = null)

/**
 * Shizuku-style self activation: pair with the phone's own wireless-debugging service, then use
 * the resulting shell-level access to switch off the battery and background limits that would
 * otherwise kill long agent runs.
 */
class AdbActivator(private val context: Context, private val scope: CoroutineScope) {
    private val pkg = context.packageName
    private val _step = MutableStateFlow<ActivationStep>(ActivationStep.Pair)
    val step: StateFlow<ActivationStep> = _step.asStateFlow()
    private val _fixes = MutableStateFlow(defaultFixes())
    val fixes: StateFlow<List<Fix>> = _fixes.asStateFlow()
    private val _log = MutableStateFlow<List<String>>(emptyList())
    val log: StateFlow<List<String>> = _log.asStateFlow()

    private var mdns: AdbMdns? = null
    private var pairingHost: InetAddress? = null
    private var pairingPort: Int = -1
    private val manager by lazy { Manager(context) }

    private fun defaultFixes() = listOf(
        Fix("Battery: Unrestricted", "dumpsys deviceidle whitelist +$pkg && cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow && cmd appops set $pkg RUN_IN_BACKGROUND allow"),
        Fix("Background process limit off", "device_config set_sync_disabled_for_tests persistent; device_config put activity_manager max_phantom_processes 2147483647 && settings put global settings_enable_monitor_phantom_procs false"),
        Fix("Standby bucket: Active", "am set-standby-bucket $pkg active"),
        Fix("Never paused when unused", "cmd appops set $pkg AUTO_REVOKE_PERMISSIONS_IF_UNUSED ignore"),
        Fix("All files access for Code mode", "cmd appops set $pkg MANAGE_EXTERNAL_STORAGE allow"),
        Fix("Notifications allowed", "pm grant $pkg android.permission.POST_NOTIFICATIONS"),
    )

    private fun log(line: String) {
        Log.i(TAG, line)
        _log.value = (_log.value + line).takeLast(300)
    }

    /** Tries an existing pairing first; otherwise waits for the pairing dialog and asks for the code. */
    fun start() {
        _log.value = emptyList()
        _fixes.value = defaultFixes()
        scope.launch(Dispatchers.IO) {
            if (tryConnect(4_000)) { applyFixes(0); return@launch }
            _step.value = ActivationStep.Pair
            log("Waiting for the pairing service… open Wireless debugging › Pair device with pairing code")
            startDiscovery()
            notifyPairing(found = false)
        }
    }

    private fun startDiscovery() {
        mdns?.stop()
        mdns = AdbMdns(context, AdbMdns.SERVICE_TYPE_TLS_PAIRING) { host, port ->
            if (port > 0 && host != null) {
                pairingHost = host; pairingPort = port
                log("Pairing service at ${host.hostAddress}:$port")
                _step.value = ActivationStep.WaitingForCode
                notifyPairing(found = true)
            }
        }.also { it.start() }
    }

    fun submitCode(code: String) {
        scope.launch(Dispatchers.IO) {
            val host = pairingHost; val port = pairingPort
            if (host == null || port <= 0) { log("No pairing service yet"); notifyPairing(found = false); return@launch }
            notify("Pairing…", "Checking the code", input = false)
            try {
                val ok = manager.pair(host.hostAddress, port, code.filter { it.isDigit() })
                if (!ok) error("Pairing was refused. Check the code and try again.")
                log("$ adb pair ${host.hostAddress}:$port\nSuccessfully paired")
                mdns?.stop()
                if (!tryConnect(15_000)) error("Paired, but couldn't connect to wireless debugging")
                cancelNotification()
                applyFixes(0)
            } catch (e: Exception) {
                Log.w(TAG, "pair failed", e)
                log("pairing failed: ${e.message}")
                _step.value = ActivationStep.Failed("Pairing didn't work: ${e.message}. Open the pairing dialog again and retry.", null)
                notifyPairing(found = pairingHost != null)
            }
        }
    }

    /**
     * The single guarded entry point for the connection. Everything that touches the ADB link —
     * tool calls and the keepalive — goes through methods locked on `this`, so the keepalive can
     * never close a connection a tool call is mid-stream on (that caused the on/off flapping).
     */
    @Synchronized
    private fun ensureAlive(timeoutMs: Long = 6_000): Boolean {
        if (manager.isConnected && (System.currentTimeMillis() - lastGood < 5_000 || probe())) return true
        runCatching { manager.close() }
        return runCatching { manager.connectTls(context, timeoutMs) }
            .onFailure { log("connect: ${it.message}") }
            .getOrDefault(false)
            .also { if (it) { lastGood = System.currentTimeMillis(); log("Connected to wireless debugging") } }
    }

    /** When the link last carried a complete reply, so back-to-back taps don't each pay for a probe. */
    @Volatile private var lastGood = 0L

    /** Raw liveness check: a trivial command over the current connection. */
    private fun probe(): Boolean = runCatching { guarded(4_000) { exchange("true") } }.isSuccess

    private suspend fun tryConnect(timeoutMs: Long): Boolean = withContext(Dispatchers.IO) { ensureAlive(timeoutMs) }

    private var keepAlive: Job? = null

    /** Hold the wireless-debugging link open while phone control is in use, so a tool call never
     *  has to cold-connect mid-action. Verifies every 12s, under the shared lock. */
    fun keepConnected() {
        if (keepAlive?.isActive == true) return
        keepAlive = scope.launch(Dispatchers.IO) {
            while (isActive) { ensureAlive(); delay(12_000) }
        }
    }

    fun releaseConnection() { keepAlive?.cancel(); keepAlive = null }

    /** Runs the fixes from [from]; stops at the first failure so the user can retry or skip it. */
    fun applyFixes(from: Int) {
        scope.launch(Dispatchers.IO) {
            val list = _fixes.value
            for (i in from until list.size) {
                val fix = list[i]
                _step.value = ActivationStep.Applying(i, list.size, fix.title + "…")
                log("$ ${fix.command}")
                val (ok, out) = runCatching { shell(fix.command) }.getOrElse { false to (it.message ?: "error") }
                out.lines().filter { it.isNotBlank() }.forEach { log(it) }
                _fixes.value = _fixes.value.mapIndexed { j, f -> if (j == i) f.copy(ok = ok) else f }
                if (!ok) {
                    _step.value = ActivationStep.Failed("Couldn't do “${fix.title}”. Your phone blocked it. Everything before it worked.", i)
                    return@launch
                }
            }
            context.app.prefs.update { it.copy(onboardingDone = true) }
            _step.value = ActivationStep.Done
        }
    }

    fun retry() {
        val s = _step.value
        if (s is ActivationStep.Failed && s.fixIndex != null) applyFixes(s.fixIndex) else start()
    }

    fun skip() {
        val s = _step.value as? ActivationStep.Failed ?: return
        val i = s.fixIndex ?: return
        _fixes.value = _fixes.value.mapIndexed { j, f -> if (j == i) f.copy(ok = false) else f }
        applyFixes(i + 1)
    }

    /** True when a link is already open; never waits for one. */
    val linked: Boolean get() = runCatching { manager.isConnected }.getOrDefault(false)

    /** True once we hold a wireless-debugging connection (paired earlier). */
    suspend fun ensureConnected(): Boolean = tryConnect(5_000)

    /** Runs a shell command with ADB (shell-user) rights. Returns whether it exited 0, and its output. */
    @Synchronized
    fun runShell(command: String, timeoutMs: Long = 60_000): Pair<Boolean, String> {
        val (code, out) = command(command, timeoutMs)
        return (code == 0) to out.trim()
    }

    /**
     * A PNG screenshot of the main display. Sent base64-encoded because binary exec: streams close
     * early on some ROMs.
     */
    @Synchronized
    fun screenshot(timeoutMs: Long = 15_000): ByteArray {
        val (code, out) = command("screencap -p | base64", timeoutMs)
        require(code == 0) { "screencap failed: ${out.take(200)}" }
        val b64 = out.lineSequence().map { it.trim() }.filter { l -> l.isNotEmpty() && l.all { it.isLetterOrDigit() || it in "+/=" } }.joinToString("")
        val raw = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
        // Foldables (e.g. this razr) print "[Warning] Multiple displays..." to stdout before the
        // PNG, corrupting it. Trim anything before the PNG signature.
        val start = indexOfPng(raw)
        require(start >= 0 && raw.size - start > 100) { "screencap did not produce a PNG" }
        return if (start == 0) raw else raw.copyOfRange(start, raw.size)
    }

    private fun indexOfPng(b: ByteArray): Int {
        val sig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        outer@ for (i in 0..b.size - sig.size) {
            for (j in sig.indices) if (b[i + j] != sig[j]) continue@outer
            return i
        }
        return -1
    }

    private fun shell(command: String): Pair<Boolean, String> {
        val (code, out) = command(command, 30_000)
        val clean = out.trim()
        val bad = clean.contains("Exception", true) || clean.contains("Permission denial", true) || clean.contains("Unknown", false)
        return (code == 0 && !bad) to clean
    }

    /** Runs [command], reconnecting first if the link has dropped. Never runs it twice. */
    @Synchronized
    private fun command(command: String, timeoutMs: Long): Pair<Int, String> {
        if (!ensureAlive()) error("Not connected to wireless debugging")
        return try {
            guarded(timeoutMs) { exchange(command) }.also { lastGood = System.currentTimeMillis() }
        } catch (e: Exception) {
            log("adb '${command.take(24)}': ${e.message}")
            lastGood = 0
            throw e
        }
    }

    /**
     * One command, one reply. We never wait for the stream to end: AdbStream.read() either throws
     * "Stream closed" on a perfectly normal end, or, if the phone closed the stream while data was
     * still queued, waits forever. So the command prints an end marker and we stop reading there.
     */
    private fun exchange(command: String): Pair<Int, String> =
        manager.openStream("shell:$command\necho $MARK\$?__").use { stream ->
            val input = stream.openInputStream()
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(1 shl 16)
            var tail = ""
            while (true) {
                val n = try { input.read(buf) } catch (e: java.io.IOException) { if (stream.isClosed) -1 else throw e }
                if (n < 0) break
                out.write(buf, 0, n)
                tail = (tail + String(buf, maxOf(0, n - 8), minOf(8, n), Charsets.ISO_8859_1)).takeLast(8)
                if ("__" in tail) {
                    AdbReply.parse(out.toString("UTF-8"), MARK)?.let { return@use it }
                }
            }
            AdbReply.parse(out.toString("UTF-8"), MARK) ?: throw java.io.IOException("The wireless-debugging link dropped")
        }

    /** Stream reads have no timeout of their own; closing the connection is what unblocks them. */
    private fun <T> guarded(timeoutMs: Long, body: () -> T): T {
        val expired = java.util.concurrent.atomic.AtomicBoolean(false)
        val timer = watchdog.schedule({ expired.set(true); runCatching { manager.close() } }, timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        try {
            return body()
        } catch (e: Exception) {
            throw if (expired.get()) IllegalStateException("Timed out. The wireless-debugging link is too slow or the command didn't finish.") else e
        } finally {
            timer.cancel(false)
        }
    }

    private val watchdog = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "adb-watchdog").apply { isDaemon = true } }

    fun openWirelessDebugging() {
        val fragment = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
            .putExtra(":settings:fragment_args_key", "toggle_adb_wireless")
            .putExtra(":settings:show_fragment_args", Bundle().apply { putString(":settings:fragment_args_key", "toggle_adb_wireless") })
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(fragment) }
    }

    private fun notifyPairing(found: Boolean) = if (found) {
        notify("Pairing service found", "Enter the 6-digit code shown in Wireless debugging", input = true)
    } else {
        notify("Ready to pair", "In Wireless debugging, tap Pair device with pairing code", input = false)
    }

    private fun notify(title: String, text: String, input: Boolean) {
        val b = NotificationCompat.Builder(context, Notifications.SETUP)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(!input)
            .setContentIntent(Notifications.openApp(context, "activation"))
        if (input) {
            val remote = RemoteInput.Builder(PairingCodeReceiver.KEY_CODE).setLabel("Pairing code").build()
            val pi = PendingIntent.getBroadcast(
                context, 7, Intent(context, PairingCodeReceiver::class.java),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            b.addAction(NotificationCompat.Action.Builder(0, "Enter code", pi).addRemoteInput(remote).build())
        }
        context.getSystemService(NotificationManager::class.java).notify(Notifications.ID_PAIRING, b.build())
    }

    private fun cancelNotification() = context.getSystemService(NotificationManager::class.java).cancel(Notifications.ID_PAIRING)

    /** Our ADB identity: an RSA key and self-signed certificate kept in app storage. */
    private class Manager(context: Context) : AbsAdbConnectionManager() {
        private val dir = File(context.filesDir, "adb").apply { mkdirs() }
        private val key: PrivateKey
        private val cert: Certificate

        init {
            api = Build.VERSION.SDK_INT
            val keyFile = File(dir, "key.pk8")
            val certFile = File(dir, "cert.der")
            if (keyFile.exists() && certFile.exists()) {
                key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
                cert = CertificateFactory.getInstance("X.509").generateCertificate(certFile.inputStream())
            } else {
                val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
                val name = X500Name("CN=Chattifier")
                val now = System.currentTimeMillis()
                val holder = JcaX509v3CertificateBuilder(
                    name, BigInteger.valueOf(now), Date(now - 86_400_000), Date(now + 10L * 365 * 86_400_000), name, kp.public,
                ).build(JcaContentSignerBuilder("SHA256withRSA").build(kp.private))
                key = kp.private
                cert = JcaX509CertificateConverter().getCertificate(holder)
                keyFile.writeBytes(key.encoded)
                certFile.writeBytes(cert.encoded)
            }
        }

        override fun getPrivateKey(): PrivateKey = key
        override fun getCertificate(): Certificate = cert
        override fun getDeviceName(): String = "Chattifier"
    }

    companion object {
        private const val TAG = "AdbActivator"
        private const val MARK = "__EXIT="
    }
}

internal object AdbReply {
    /** Splits "output…__EXIT=0__" into exit code and output, or null while the end marker is missing. */
    fun parse(raw: String, mark: String): Pair<Int, String>? {
        val at = raw.lastIndexOf(mark)
        if (at < 0) return null
        val rest = raw.substring(at + mark.length)
        val end = rest.indexOf("__")
        val code = if (end < 0) null else rest.substring(0, end).toIntOrNull()
        return code?.let { it to raw.substring(0, at).replace("\r\n", "\n") }
    }
}
