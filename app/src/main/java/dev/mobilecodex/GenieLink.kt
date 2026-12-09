package dev.mobilecodex

import android.content.Context
import android.os.Build
import android.util.Log
import computer.iroh.Endpoint
import computer.iroh.EndpointOptions
import computer.iroh.presetN0
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * The phone's end of the Genie Link (Tami AC29D6A8: "you need to be able to see the logs errors and
 * everything, to help catch these and fix them on the spot"). Transport copied from Storage Genie's
 * proven Link.kt; only the ALPN and the verb table differ.
 *
 * READ-ONLY in this version: ping, status, install_log, app_log. No verb starts, stops, installs,
 * deletes, writes config or reads keys. Frames: u32 BE length + JSON; replies u32 + 0x00 + JSON.
 */
object GenieLink {
    private const val TAG = "McGenieLink"
    val ALPN: ByteArray = "mobilecodex/1".toByteArray(Charsets.UTF_8)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var running = false
    @Volatile var online = false
        private set
    @Volatile var lastHeardAt = 0L
        private set
    @Volatile var onChange: (() -> Unit)? = null
    @Volatile private var endpoint: Endpoint? = null

    fun start(ctx: Context) {
        if (running) return
        running = true
        val app = ctx.applicationContext
        scope.launch {
            while (running) {
                try {
                    val ep = Endpoint.bind(
                        EndpointOptions(preset = presetN0(), secretKey = GenieBinding.secretKey(app).toBytes(), alpns = listOf(ALPN)),
                    )
                    endpoint = ep
                    online = true; onChange?.invoke()
                    acceptLoop(app, ep)
                    endpoint = null
                    try { ep.close() } catch (_: Throwable) {}
                } catch (t: Throwable) {
                    Log.w(TAG, "bind/accept failed: ${t.javaClass.simpleName}")
                }
                online = false; onChange?.invoke()
                delay(3000)
            }
        }
    }

    /** The person pressed Stop: close the endpoint so the genie can no longer reach the phone. */
    fun stop() {
        running = false
        val ep = endpoint; endpoint = null
        scope.launch { try { ep?.close() } catch (_: Throwable) {} }
        online = false
        onChange?.invoke()
    }

    private suspend fun acceptLoop(ctx: Context, ep: Endpoint) {
        while (running) {
            val inc = try { ep.acceptNext() } catch (_: Throwable) { delay(200); continue }
            if (inc == null) { delay(200); continue }
            scope.launch {
                try {
                    val accepting = inc.accept()
                    if (!accepting.alpn().contentEquals(ALPN)) return@launch
                    val conn = accepting.connect()
                    val bi = conn.acceptBi()
                    val recv = bi.recv()
                    val send = bi.send()

                    suspend fun readFrame(): ByteArray {
                        val h = recv.readExact(4u)
                        val n = ((h[0].toInt() and 0xff) shl 24) or ((h[1].toInt() and 0xff) shl 16) or
                            ((h[2].toInt() and 0xff) shl 8) or (h[3].toInt() and 0xff)
                        if (n > 1_000_000) throw IllegalStateException("frame too big")
                        return if (n <= 0) ByteArray(0) else recv.readExact(n.toUInt())
                    }
                    suspend fun writeJson(o: JSONObject) {
                        val payload = byteArrayOf(0) + o.toString().toByteArray()
                        val n = payload.size
                        send.writeAll(byteArrayOf((n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte()) + payload)
                    }

                    val hello = try { JSONObject(String(readFrame())) } catch (_: Throwable) { JSONObject() }
                    when (val a = GenieBinding.authenticate(ctx, hello.optString("auth"), hello.optString("genie"))) {
                        is GenieBinding.Auth.Refused -> {
                            writeJson(JSONObject().put("error", a.error))
                            delay(300); return@launch
                        }
                        is GenieBinding.Auth.Ok -> {
                            val r = JSONObject().put("ok", true).put("app", "mobilecodex")
                                .put("version", version(ctx)).put("genie", a.genie)
                            if (a.newToken != null) r.put("paired", true).put("token", a.newToken)
                            writeJson(r)
                            onChange?.invoke()
                        }
                    }
                    lastHeardAt = System.currentTimeMillis()
                    while (running) {
                        val cmd = try { JSONObject(String(readFrame())) } catch (e: Throwable) {
                            if (e is org.json.JSONException) { writeJson(JSONObject().put("error", "bad json")); continue }
                            throw e
                        }
                        lastHeardAt = System.currentTimeMillis()
                        // A forget in the app ends every session on the next command.
                        if (!GenieBinding.isBound(ctx)) { writeJson(JSONObject().put("error", "unpaired")); break }
                        writeJson(run(ctx, cmd))
                        onChange?.invoke()
                    }
                } catch (t: Throwable) {
                    Log.d(TAG, "session ended: ${t.javaClass.simpleName}")
                }
            }
        }
    }

    private fun version(ctx: Context): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "unknown"
    } catch (_: Throwable) { "unknown" }

    /** Every verb is read-only. Keys, config and raw secrets are never returned. */
    private fun run(ctx: Context, cmd: JSONObject): JSONObject = try {
        when (cmd.optString("cmd")) {
            "ping" -> JSONObject().put("ok", true).put("app", "mobilecodex").put("version", version(ctx))
                .put("genie", GenieBinding.genie(ctx)).put("sdk", Build.VERSION.SDK_INT)
                .put("device", "${Build.MANUFACTURER} ${Build.MODEL}").put("abis", JSONArray(Build.SUPPORTED_ABIS.toList()))
                .put("verbs", JSONArray(listOf("ping", "status", "install_log", "app_log", "core_log")))
            "status" -> GenieDiagnostics.status(ctx)
            "install_log" -> GenieDiagnostics.installLog(ctx, cmd.optInt("account", 1), cmd.optInt("lines", 200))
            "app_log" -> GenieDiagnostics.appLog(cmd.optInt("lines", 300))
            "core_log" -> GenieDiagnostics.coreLog(ctx, cmd.optInt("account", 1), cmd.optInt("run", 0),
                cmd.optInt("lines", 400), cmd.optBoolean("head", false))
            else -> JSONObject().put("error", "unknown cmd").put("verbs", JSONArray(listOf("ping", "status", "install_log", "app_log", "core_log")))
        }
    } catch (t: Throwable) {
        JSONObject().put("error", t.javaClass.simpleName)
    }
}
