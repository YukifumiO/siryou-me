package com.mimamoruca.cardscan.mlkit

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.activity.ComponentActivity
import com.mimamoruca.cardscan.core.CardScanConfig
import com.mimamoruca.cardscan.core.CardScanError
import com.mimamoruca.cardscan.core.CardScanHost
import com.mimamoruca.cardscan.core.CardScanResult
import com.mimamoruca.cardscan.core.CardScanner
import com.mimamoruca.cardscan.core.CardScannerMethod
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal interface MlKitAvailabilityChecker {
    suspend fun isAvailable(): Boolean
}

internal class AndroidCameraAvailabilityChecker(
    private val context: Context,
) : MlKitAvailabilityChecker {
    override suspend fun isAvailable(): Boolean {
        return context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
    }
}

/**
 * Ephemeral in-memory session store so card scan results never travel via Intent extras,
 * Parcelable, Serializable, or SavedStateHandle.
 */
internal object MlKitScanSessionStore {
    internal data class Session(
        val config: CardScanConfig,
        val deferred: CompletableDeferred<CardScanResult> = CompletableDeferred(),
    )

    private val sessions = ConcurrentHashMap<String, Session>()

    fun create(config: CardScanConfig): Pair<String, Session> {
        val id = UUID.randomUUID().toString()
        val session = Session(config = config)
        sessions[id] = session
        return id to session
    }

    fun getConfig(sessionId: String): CardScanConfig? = sessions[sessionId]?.config

    fun complete(sessionId: String, result: CardScanResult) {
        val session = sessions.remove(sessionId) ?: return
        if (!session.deferred.isCompleted) {
            session.deferred.complete(result)
        }
    }

    fun cancelIfPending(sessionId: String) {
        val session = sessions.remove(sessionId) ?: return
        if (!session.deferred.isCompleted) {
            session.deferred.complete(CardScanResult.Cancelled)
        }
    }

    fun remove(sessionId: String) {
        sessions.remove(sessionId)
    }
}

internal class MlKitCardScanner(
    private val config: CardScanConfig,
    private val availabilityChecker: MlKitAvailabilityChecker,
) : CardScanner {

    override val method: CardScannerMethod = CardScannerMethod.ML_KIT

    override val requiresCameraPermission: Boolean = true

    override suspend fun isAvailable(): Boolean {
        return try {
            availabilityChecker.isAvailable()
        } catch (_: Exception) {
            false
        }
    }

    override suspend fun scan(host: CardScanHost): CardScanResult {
        val activity = host.platformHost as? ComponentActivity
            ?: return CardScanResult.Error(CardScanError.INVALID_HOST)

        val (sessionId, session) = MlKitScanSessionStore.create(config)
        return try {
            withContext(Dispatchers.Main.immediate) {
                val intent = Intent(activity, MlKitScanActivity::class.java).apply {
                    putExtra(MlKitScanActivity.EXTRA_SESSION_ID, sessionId)
                }
                activity.startActivity(intent)
            }
            session.deferred.await()
        } finally {
            MlKitScanSessionStore.remove(sessionId)
        }
    }
}
