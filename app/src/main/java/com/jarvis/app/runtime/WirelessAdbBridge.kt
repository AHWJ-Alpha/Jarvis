package com.jarvis.app.runtime

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.security.auth.x500.X500Principal

/**
 * 免 Root / 免 Shizuku 无线调试自配对 ADB 兜底通道（Android 11+ / API 30+）：
 * - 在应用私有目录持久化 RSA-2048 密钥与自签名 X.509 证书，一次配对长期复用；
 * - 通过 NsdManager 自动发现本机 `_adb-tls-pairing._tcp.` 与 `_adb-tls-connect._tcp.` 端口；
 * - 复用 libadb-android 完成 TLSv1.3 + SPAKE2 自配对、连接与 `shell:` 流执行，
 *   并与 RootSystemController 无缝集成作为 uid=2000 兜底特权后端。
 */
object WirelessAdbBridge {
    private const val PREFS_NAME = "jarvis_wireless_adb"
    private const val KEY_PAIRED = "paired"
    private const val KEY_LAST_CONNECT_PORT = "last_connect_port"
    private const val SERVICE_PAIRING = "_adb-tls-pairing._tcp."
    private const val SERVICE_CONNECT = "_adb-tls-connect._tcp."
    private const val LOCALHOST = "127.0.0.1"

    private val lock = Any()
    private val keyLock = Any()
    private val ioExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "jarvis-wireless-adb").apply { isDaemon = true }
    }

    @Volatile private var appContextRef: Context? = null
    @Volatile private var managerRef: JarvisAdbManager? = null
    @Volatile private var cachedIdentity: Pair<PrivateKey, Certificate>? = null
    @Volatile private var discoveredPairingPort: Int = -1
    @Volatile private var discoveredConnectPort: Int = -1
    @Volatile private var discovering: Boolean = false
    @Volatile private var lastError: String = ""
    private var pairingListener: NsdManager.DiscoveryListener? = null
    private var connectListener: NsdManager.DiscoveryListener? = null

    private class JarvisAdbManager(
        private val privKey: PrivateKey,
        private val cert: Certificate,
        apiLevel: Int
    ) : AbsAdbConnectionManager() {
        init {
            setApi(apiLevel)
        }

        override fun getPrivateKey(): PrivateKey = privKey
        override fun getCertificate(): Certificate = cert
        override fun getDeviceName(): String = "JarvisAndroid"
    }

    fun init(context: Context) {
        appContextRef = context.applicationContext
    }

    fun isSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    fun isPaired(context: Context? = appContextRef): Boolean {
        val ctx = context?.applicationContext ?: return false
        return ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_PAIRED, false)
    }

    fun isConnected(): Boolean = runCatching {
        managerRef?.isConnected == true
    }.getOrDefault(false)

    fun discoveredPairingPort(): Int = discoveredPairingPort
    fun discoveredConnectPort(): Int = discoveredConnectPort

    internal fun validatePairingParams(port: Int, pairingCode: String): Pair<Boolean, String> {
        if (port !in 1..65535) return false to "配对端口无效（需在 1~65535 之间）"
        val cleanCode = pairingCode.trim()
        if (!cleanCode.matches(Regex("^\\d{6}$"))) return false to "无线调试配对码必须为 6 位数字"
        return true to cleanCode
    }

    internal fun loadOrCreateIdentity(dir: File): Pair<PrivateKey, Certificate> = synchronized(keyLock) {
        cachedIdentity?.let { return@synchronized it }
        dir.mkdirs()
        val keyFile = File(dir, "adbkey.pk8")
        val certFile = File(dir, "adbkey.crt")
        val pair = if (keyFile.isFile && certFile.isFile) {
            runCatching {
                val key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
                val cert = certFile.inputStream().use { CertificateFactory.getInstance("X.509").generateCertificate(it) }
                key to cert
            }.getOrNull()
        } else null
        if (pair != null) {
            cachedIdentity = pair
            return@synchronized pair
        }

        val generator = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        val keyPair = generator.generateKeyPair()
        val now = System.currentTimeMillis()
        val subject = X500Principal("CN=Jarvis")
        val builder = JcaX509v3CertificateBuilder(
            subject,
            BigInteger.valueOf(now),
            Date(now - 60_000L),
            Date(now + 25L * 365 * 24 * 3600 * 1000),
            subject,
            keyPair.public
        )
        val signer = JcaContentSignerBuilder("SHA256withRSA").build(keyPair.private)
        val cert = JcaX509CertificateConverter().getCertificate(builder.build(signer))
        val tmpKey = File(dir, "adbkey.pk8.tmp")
        val tmpCert = File(dir, "adbkey.crt.tmp")
        tmpKey.writeBytes(PKCS8EncodedKeySpec(keyPair.private.encoded).encoded)
        tmpCert.writeBytes(cert.encoded)
        tmpKey.renameTo(keyFile)
        tmpCert.renameTo(certFile)
        val created = keyPair.private to cert
        cachedIdentity = created
        created
    }

    private fun ensureManager(context: Context): JarvisAdbManager = synchronized(lock) {
        managerRef?.let { return@synchronized it }
        val dir = File(context.applicationContext.filesDir, "jarvis/adb_key")
        val (privKey, cert) = loadOrCreateIdentity(dir)
        val mgr = JarvisAdbManager(privKey, cert, Build.VERSION.SDK_INT)
        managerRef = mgr
        mgr
    }

    fun startDiscovery(context: Context): Boolean {
        appContextRef = context.applicationContext
        if (!isSupported()) {
            lastError = "无线调试自配对需要 Android 11 及以上系统"
            return false
        }
        val nsd = context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return false
        synchronized(lock) {
            if (discovering) return true
            discovering = true
            pairingListener = buildListener(nsd, isPairing = true)
            connectListener = buildListener(nsd, isPairing = false)
            runCatching { nsd.discoverServices(SERVICE_PAIRING, NsdManager.PROTOCOL_DNS_SD, pairingListener) }
            runCatching { nsd.discoverServices(SERVICE_CONNECT, NsdManager.PROTOCOL_DNS_SD, connectListener) }
        }
        return true
    }

    fun stopDiscovery(context: Context? = appContextRef) {
        val nsd = context?.applicationContext?.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        synchronized(lock) {
            if (!discovering) return
            discovering = false
            pairingListener?.let { runCatching { nsd.stopServiceDiscovery(it) } }
            connectListener?.let { runCatching { nsd.stopServiceDiscovery(it) } }
            pairingListener = null
            connectListener = null
        }
    }

    @Suppress("DEPRECATION")
    private fun buildListener(nsd: NsdManager, isPairing: Boolean): NsdManager.DiscoveryListener =
        object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String?) = Unit
            override fun onDiscoveryStopped(serviceType: String?) = Unit
            override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) = Unit
            override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) = Unit
            override fun onServiceLost(service: NsdServiceInfo?) {
                if (isPairing) discoveredPairingPort = -1 else discoveredConnectPort = -1
            }

            override fun onServiceFound(service: NsdServiceInfo?) {
                val info = service ?: return
                runCatching {
                    nsd.resolveService(info, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) = Unit
                        override fun onServiceResolved(resolved: NsdServiceInfo?) {
                            val p = resolved?.port ?: return
                            if (p in 1..65535) {
                                if (isPairing) {
                                    discoveredPairingPort = p
                                } else {
                                    discoveredConnectPort = p
                                    appContextRef?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                                        ?.edit()?.putInt(KEY_LAST_CONNECT_PORT, p)?.apply()
                                }
                            }
                        }
                    })
                }
            }
        }

    fun pair(context: Context, port: Int, pairingCode: String): Pair<Boolean, String> {
        appContextRef = context.applicationContext
        if (!isSupported()) return false to "无线调试自配对需要 Android 11 及以上系统"
        val effectivePort = if (port > 0) port else discoveredPairingPort
        val (valid, cleanOrErr) = validatePairingParams(effectivePort, pairingCode)
        if (!valid) {
            lastError = cleanOrErr
            return false to cleanOrErr
        }
        return runCatching {
            val mgr = ensureManager(context)
            val ok = mgr.pair(LOCALHOST, effectivePort, cleanOrErr)
            if (ok) {
                lastError = ""
                context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit().putBoolean(KEY_PAIRED, true).apply()
                true to "无线调试配对成功（端口 $effectivePort），正在自动连接…"
            } else {
                lastError = "配对失败，请确认配对码与端口仍在系统无线调试界面有效"
                false to lastError
            }
        }.getOrElse { err ->
            lastError = "无线调试配对异常：${err.message ?: err.javaClass.simpleName}"
            false to lastError
        }
    }

    fun connect(context: Context, port: Int = -1): Pair<Boolean, String> {
        appContextRef = context.applicationContext
        if (!isSupported()) return false to "无线调试自配对需要 Android 11 及以上系统"
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val candidatePort = when {
            port in 1..65535 -> port
            discoveredConnectPort in 1..65535 -> discoveredConnectPort
            else -> prefs.getInt(KEY_LAST_CONNECT_PORT, -1)
        }
        if (candidatePort !in 1..65535) {
            lastError = "未发现无线调试连接端口，请开启系统「无线调试」或手动输入端口"
            return false to lastError
        }
        return runCatching {
            val mgr = ensureManager(context)
            val ok = mgr.connect(LOCALHOST, candidatePort)
            if (ok) {
                lastError = ""
                prefs.edit()
                    .putBoolean(KEY_PAIRED, true)
                    .putInt(KEY_LAST_CONNECT_PORT, candidatePort)
                    .apply()
                true to "无线调试 ADB 已连接（$LOCALHOST:$candidatePort，UID=2000）"
            } else {
                lastError = "连接 $LOCALHOST:$candidatePort 失败，请确认已完成配对且无线调试已开启"
                false to lastError
            }
        }.getOrElse { err ->
            lastError = "无线调试连接异常：${err.message ?: err.javaClass.simpleName}"
            false to lastError
        }
    }

    fun disconnectQuietly() {
        synchronized(lock) {
            runCatching { managerRef?.close() }
            managerRef = null
        }
    }

    fun exec(command: String, timeoutMs: Long = 8_000L): Pair<Boolean, String> {
        if (command.isBlank()) return false to "empty command"
        val mgr = managerRef ?: return false to "wireless adb not connected"
        if (!runCatching { mgr.isConnected }.getOrDefault(false)) {
            return false to "wireless adb disconnected"
        }
        val future = ioExecutor.submit(Callable {
            val marker = "__JARVIS_ADB_EXIT__"
            val stream = mgr.openStream("shell:$command; echo ${marker}$?")
            val baos = ByteArrayOutputStream()
            stream.use { s ->
                val input = s.openInputStream()
                val buf = ByteArray(4096)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    baos.write(buf, 0, n)
                    if (baos.size() > 256 * 1024) break
                }
            }
            val raw = baos.toString("UTF-8")
            val idx = raw.lastIndexOf(marker)
            if (idx >= 0) {
                val out = raw.substring(0, idx).trimEnd('\r', '\n')
                val code = raw.substring(idx + marker.length).trim().toIntOrNull() ?: 1
                (code == 0) to out
            } else {
                true to raw.trimEnd('\r', '\n')
            }
        })
        return runCatching {
            future.get(timeoutMs.coerceIn(500L, 30_000L), TimeUnit.MILLISECONDS)
        }.getOrElse { err ->
            future.cancel(true)
            false to "wireless adb exec failed: ${err.message ?: err.javaClass.simpleName}"
        }
    }

    fun execBinary(command: String, timeoutMs: Long = 6_000L): ByteArray? {
        if (command.isBlank()) return null
        val mgr = managerRef ?: return null
        if (!runCatching { mgr.isConnected }.getOrDefault(false)) return null
        val future = ioExecutor.submit(Callable {
            val stream = mgr.openStream("exec:$command")
            val baos = ByteArrayOutputStream()
            stream.use { s ->
                val input = s.openInputStream()
                val buf = ByteArray(8192)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    baos.write(buf, 0, n)
                }
            }
            baos.toByteArray().takeIf { it.isNotEmpty() }
        })
        return runCatching {
            future.get(timeoutMs.coerceIn(1000L, 20_000L), TimeUnit.MILLISECONDS)
        }.getOrElse {
            future.cancel(true)
            null
        }
    }

    fun statusJson(context: Context? = appContextRef): JSONObject {
        val ctx = context?.applicationContext
        val lastPort = ctx?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)?.getInt(KEY_LAST_CONNECT_PORT, -1) ?: -1
        return JSONObject()
            .put("supported", isSupported())
            .put("paired", isPaired(ctx))
            .put("connected", isConnected())
            .put("discovering", discovering)
            .put("pairingPort", discoveredPairingPort)
            .put("connectPort", if (discoveredConnectPort > 0) discoveredConnectPort else lastPort)
            .put("lastError", lastError)
    }
}
