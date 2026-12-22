package io.hiki.server.accounts

import io.hiki.core.access.UserId
import io.hiki.core.model.newUuidV7
import io.hiki.server.crypto.Base32
import io.hiki.server.crypto.Totp
import io.hiki.server.crypto.XChaCha20Poly1305
import io.hiki.server.crypto.secureRandomBytes
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Instant

/** A user's second-factor state, as `/account`, `GET /api/v1/me` and the admin panel show it (A2). */
@Serializable
data class TwoFactorStatus(
    /** TOTP is enrolled and confirmed: sign-in asks for a code. */
    val enabled: Boolean,
    /** Unused recovery codes (0–10); the account page says "7 of 10 left", sign-in warns at 3 or fewer. */
    val recoveryCodesLeft: Int,
)

/** An enrolment in progress: what the enrolment page shows (A2). The secret is shown here and never again. */
data class TotpEnrolment(
    /** The base32 secret, for typing into an authenticator app ("setup key"); group by 4 for display. */
    val secretBase32: String,
    /** The `otpauth://totp/…` URI the QR code encodes (issuer "Hiki <server name>", account = username). */
    val keyUri: String,
)

/** The result of confirming an enrolment with a code from the app. */
sealed interface TotpConfirmation {
    /** 2FA is on. [recoveryCodes] (ten, `XXXX-XXXX-XXXX-XXXX`) are shown once and never again. */
    data class Enabled(val recoveryCodes: List<String>) : TotpConfirmation

    /** [AuthRefusal.WrongCode] (try the newest code), [AuthRefusal.NotPossible] (no enrolment pending: start again). */
    data class Failed(val refused: Refused) : TotpConfirmation
}

/** What a second-factor entry matched. */
internal sealed interface SecondFactorMatch {
    data object Totp : SecondFactorMatch

    /** A recovery code, now used; [left] are still unused (the sign-in warns at 3 or fewer). */
    data class Recovery(val left: Int) : SecondFactorMatch

    data object None : SecondFactorMatch
}

/**
 * Optional TOTP (A2): enrolment with a confirmation code, ten single-use recovery codes, disable, new codes, and the
 * check used by sign-in and re-authentication. Secrets are encrypted at rest with XChaCha20-Poly1305 under a key
 * derived from `server-secret.key` (never inside `accounts.db`), bound to their credential id; a leaked database or
 * backup does not leak second factors. Replay protection: the last accepted step is stored per credential and a code
 * for that step or an earlier one is refused.
 */
class TwoFactorService internal constructor(private val accounts: Accounts) {
    private val database get() = accounts.database
    private val clock get() = accounts.clock

    @Serializable
    private class TotpData(val sealed: String, val lastStep: Long? = null)

    private val json = Json { ignoreUnknownKeys = true }

    suspend fun status(userId: UserId): TwoFactorStatus = database.transaction { statusIn(userId) }

    internal fun AccountsSql.statusIn(userId: UserId): TwoFactorStatus = TwoFactorStatus(
        enabled = hasTotp(userId),
        recoveryCodesLeft = count(
            "SELECT COUNT(*) FROM credentials WHERE user_id = ? AND kind = ? AND used_at IS NULL", userId.value, CredentialKind.RECOVERY,
        ).toInt(),
    )

    /**
     * Starts (or continues) enrolment for [user]: a pending secret, reused until confirmed so a reload shows the same QR
     * code. The route requires a recent password entry first (A2: "re-authenticate").
     */
    suspend fun beginEnrolment(user: User): TotpEnrolment {
        val serverName = accounts.admin.serverName()
        val secret = database.transaction {
            val pending = queryOne(
                "SELECT id, data FROM credentials WHERE user_id = ? AND kind = ?", user.id.value, CredentialKind.TOTP_PENDING,
            ) { it.text(0) to it.text(1) }
            pending?.let { (credentialId, data) -> openSecret(credentialId, data) } ?: run {
                execute("DELETE FROM credentials WHERE user_id = ? AND kind = ?", user.id.value, CredentialKind.TOTP_PENDING)
                val fresh = secureRandomBytes(Totp.SECRET_BYTES)
                val credentialId = newUuidV7()
                execute(
                    "INSERT INTO credentials(id, user_id, kind, data, created_at) VALUES (?, ?, ?, ?, ?)",
                    credentialId, user.id.value, CredentialKind.TOTP_PENDING, sealSecret(credentialId, fresh, lastStep = null), clock.now().millis(),
                )
                fresh
            }
        }
        return TotpEnrolment(Base32.encode(secret), Totp.keyUri(secret, "Hiki $serverName", user.username))
    }

    /** Confirms enrolment with a current [code]; then 2FA is on and ten new recovery codes replace any old ones. */
    suspend fun confirmEnrolment(user: User, code: String, actor: Actor, client: ClientAddress): TotpConfirmation {
        accounts.loginLimiter.tryAcquire(client.limitKey)?.let { wait ->
            return TotpConfirmation.Failed(Refused(AuthRefusal.RateLimited, wait))
        }
        val now = clock.now()
        val codes = newRecoveryCodes()
        return database.transaction {
            val pending = queryOne(
                "SELECT id, data FROM credentials WHERE user_id = ? AND kind = ?", user.id.value, CredentialKind.TOTP_PENDING,
            ) { it.text(0) to it.text(1) } ?: return@transaction TotpConfirmation.Failed(Refused(AuthRefusal.NotPossible))
            val (credentialId, data) = pending
            val secret = openSecret(credentialId, data) ?: return@transaction TotpConfirmation.Failed(Refused(AuthRefusal.NotPossible))
            val step = Totp.verify(secret, code, now.epochSeconds, lastAcceptedStep = null)
                ?: return@transaction TotpConfirmation.Failed(Refused(AuthRefusal.WrongCode))
            execute(
                "DELETE FROM credentials WHERE user_id = ? AND kind IN (?, ?)", user.id.value, CredentialKind.TOTP, CredentialKind.RECOVERY,
            )
            execute(
                "UPDATE credentials SET kind = ?, data = ?, last_used_at = ? WHERE id = ?",
                CredentialKind.TOTP, sealSecret(credentialId, secret, step), now.millis(), credentialId,
            )
            insertRecoveryCodes(user.id, codes, now)
            audit(actor, "twoFactor.enabled", now, "user", user.id.value, client.coarse)
            TotpConfirmation.Enabled(codes)
        }
    }

    /** Turns 2FA off for [userId]: the secret, a pending enrolment and the recovery codes are deleted. */
    suspend fun disable(userId: UserId, actor: Actor, action: String = "twoFactor.disabled") {
        val now = clock.now()
        database.transaction {
            deleteSecondFactors(userId)
            audit(actor, action, now, "user", userId.value)
        }
    }

    internal fun AccountsSql.deleteSecondFactors(userId: UserId) {
        execute(
            "DELETE FROM credentials WHERE user_id = ? AND kind IN (?, ?, ?)",
            userId.value, CredentialKind.TOTP, CredentialKind.TOTP_PENDING, CredentialKind.RECOVERY,
        )
    }

    /** Ten new recovery codes for [userId] (the old ones stop working); null if 2FA is off. Shown once. */
    suspend fun regenerateRecoveryCodes(userId: UserId, actor: Actor): List<String>? {
        val now = clock.now()
        val codes = newRecoveryCodes()
        return database.transaction {
            if (!hasTotp(userId)) return@transaction null
            execute("DELETE FROM credentials WHERE user_id = ? AND kind = ?", userId.value, CredentialKind.RECOVERY)
            insertRecoveryCodes(userId, codes, now)
            audit(actor, "twoFactor.recoveryCodesRegenerated", now, "user", userId.value)
            codes
        }
    }

    /**
     * Checks a second-factor entry in the caller's transaction: a TOTP code (window ±1 step, never a step at or before the
     * last accepted one) or an unused recovery code (spaces, dashes and case ignored). A match is recorded at once.
     */
    internal fun AccountsSql.matchSecondFactor(userId: UserId, entry: String, now: Instant): SecondFactorMatch {
        val totp = queryOne("SELECT id, data FROM credentials WHERE user_id = ? AND kind = ?", userId.value, CredentialKind.TOTP) {
            it.text(0) to it.text(1)
        }
        if (totp != null) {
            val (credentialId, data) = totp
            val stored = json.decodeFromString(TotpData.serializer(), data)
            val secret = openSecret(credentialId, data)
            val step = secret?.let { Totp.verify(it, entry, now.epochSeconds, stored.lastStep) }
            if (step != null) {
                execute(
                    "UPDATE credentials SET data = ?, last_used_at = ? WHERE id = ?",
                    sealSecret(credentialId, secret, step), now.millis(), credentialId,
                )
                return SecondFactorMatch.Totp
            }
        }
        val normalized = normalizeRecoveryCode(entry) ?: return SecondFactorMatch.None
        val used = update(
            "UPDATE credentials SET used_at = ? WHERE user_id = ? AND kind = ? AND data = ? AND used_at IS NULL",
            now.millis(), userId.value, CredentialKind.RECOVERY, hashSecret(normalized),
        )
        if (used == 0L) return SecondFactorMatch.None
        val left = count(
            "SELECT COUNT(*) FROM credentials WHERE user_id = ? AND kind = ? AND used_at IS NULL", userId.value, CredentialKind.RECOVERY,
        )
        return SecondFactorMatch.Recovery(left.toInt())
    }

    private fun sealSecret(credentialId: String, secret: ByteArray, lastStep: Long?): String {
        val sealed = XChaCha20Poly1305.seal(accounts.keys.totpSecrets, secret, associatedData(credentialId))
        return json.encodeToString(TotpData.serializer(), TotpData(base64Url.encode(sealed), lastStep))
    }

    private fun openSecret(credentialId: String, data: String): ByteArray? {
        val stored = json.decodeFromString(TotpData.serializer(), data)
        val sealed = try { base64Url.decode(stored.sealed) } catch (failure: IllegalArgumentException) { return null }
        return XChaCha20Poly1305.open(accounts.keys.totpSecrets, sealed, associatedData(credentialId))
    }

    private fun associatedData(credentialId: String) = "hiki totp $credentialId".encodeToByteArray()

    private fun AccountsSql.insertRecoveryCodes(userId: UserId, codes: List<String>, now: Instant) {
        for (code in codes) {
            execute(
                "INSERT INTO credentials(id, user_id, kind, data, created_at) VALUES (?, ?, ?, ?, ?)",
                newUuidV7(), userId.value, CredentialKind.RECOVERY, hashSecret(normalizeRecoveryCode(code)!!), now.millis(),
            )
        }
    }

    private fun newRecoveryCodes(): List<String> = List(AccountLimits.RECOVERY_CODES) {
        Base32.encode(secureRandomBytes(RECOVERY_CODE_BYTES)).chunked(4).joinToString("-")
    }

    companion object {
        /** 10 bytes = 80 bits = 16 base32 characters (A2). */
        private const val RECOVERY_CODE_BYTES = 10

        /** A recovery code as stored (uppercase, no spaces or dashes), or null if [entry] can't be one. */
        internal fun normalizeRecoveryCode(entry: String): String? {
            val compact = entry.filter { it != '-' && !it.isWhitespace() }.uppercase()
            if (compact.length != 16 || Base32.decode(compact) == null) return null
            return compact
        }
    }
}
