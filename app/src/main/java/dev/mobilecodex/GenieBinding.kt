package dev.mobilecodex

import android.content.Context
import android.util.Base64
import computer.iroh.SecretKey
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Genie Link identity + binding (copied from Storage Genie's proven Binding.kt; renamed only).
 *
 * One phone, one genie: the 6-char code is good for exactly one successful pairing, within 30 min
 * of being shown; 5 wrong tries rotate it. It is traded for a 43-char token that only that genie
 * holds (stored here only as its sha256), and the code dies. While bound, every other genie gets
 * "bound". Only the person tapping "Forget my genie" in the app unbinds; no link command can.
 */
object GenieBinding {
    private const val PREFS = "mobilecodex.binding"
    private const val CODE_TTL_MS = 30L * 60 * 1000
    private const val ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
    private val rng = SecureRandom()

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun secretKey(ctx: Context): SecretKey {
        val p = prefs(ctx)
        p.getString("sk", null)?.let {
            try { return SecretKey.fromBytes(Base64.decode(it, Base64.NO_WRAP)) } catch (_: Throwable) {}
        }
        val k = SecretKey.generate()
        p.edit().putString("sk", Base64.encodeToString(k.toBytes(), Base64.NO_WRAP)).commit()
        return k
    }

    fun nodeId(ctx: Context): String = secretKey(ctx).public().toString()

    @Synchronized
    fun code(ctx: Context): String = prefs(ctx).getString("code", null) ?: newCode(ctx)

    @Synchronized
    private fun newCode(ctx: Context): String {
        val c = (1..6).map { ALPHABET[rng.nextInt(ALPHABET.length)] }.joinToString("")
        prefs(ctx).edit().putString("code", c).putInt("fails", 0).putLong("codeAt", System.currentTimeMillis()).commit()
        return c
    }

    /** Called when the screen shows the code, so the 30-min clock starts when the person sees it. */
    @Synchronized
    fun freshCodeIfStale(ctx: Context) {
        if (!isBound(ctx) && System.currentTimeMillis() - prefs(ctx).getLong("codeAt", 0L) > CODE_TTL_MS) newCode(ctx)
    }

    fun pairingLine(ctx: Context) = "MOBILE-CODEX ${nodeId(ctx)}:${code(ctx)}"

    fun genie(ctx: Context): String? = prefs(ctx).getString("genie", null)
    fun isBound(ctx: Context) = prefs(ctx).getString("tokenHash", null) != null

    sealed class Auth {
        data class Ok(val genie: String, val newToken: String?) : Auth()
        data class Refused(val error: String) : Auth()
    }

    /** Decide the first frame of a connection. Constant-time compares; never logs secrets. */
    @Synchronized
    fun authenticate(ctx: Context, given: String, genie: String): Auth {
        val p = prefs(ctx)
        val bound = p.getString("tokenHash", null)
        if (bound != null) {
            return if (eq(hash(given), bound)) Auth.Ok(p.getString("genie", "") ?: "", null) else Auth.Refused("bound")
        }
        if (System.currentTimeMillis() - p.getLong("codeAt", 0L) > CODE_TTL_MS) newCode(ctx)
        if (given.isNotEmpty() && eq(given.trim().uppercase(), code(ctx))) {
            val tok = ByteArray(32).also { rng.nextBytes(it) }
            val token = Base64.encodeToString(tok, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
            p.edit().putString("tokenHash", hash(token)).putString("genie", genie.take(80))
                .remove("code").putInt("fails", 0).putLong("pairedAt", System.currentTimeMillis()).commit()
            return Auth.Ok(genie, token)
        }
        val fails = p.getInt("fails", 0) + 1
        if (fails >= 5) newCode(ctx) else p.edit().putInt("fails", fails).commit()
        return Auth.Refused("auth")
    }

    @Synchronized
    fun forget(ctx: Context) {
        prefs(ctx).edit().remove("tokenHash").remove("genie").remove("pairedAt").commit()
        newCode(ctx)
    }

    private fun hash(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
        .joinToString("") { "%02x".format(it) }

    private fun eq(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
}
