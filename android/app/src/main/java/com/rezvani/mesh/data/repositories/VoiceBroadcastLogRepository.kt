package com.rezvani.mesh.data.repositories

import android.content.Context
import com.rezvani.mesh.data.AppDatabase
import com.rezvani.mesh.data.DbKeyProvider
import com.rezvani.mesh.data.entities.VoiceBroadcastLogEntity
import kotlinx.coroutines.flow.Flow

/**
 * Reads the voice broadcast log (received broadcasts persisted by the
 * service from the engine's reassembled audio).
 */
class VoiceBroadcastLogRepository(context: Context, passphrase: ByteArray) {
    private val dao = AppDatabase.getInstance(context, passphrase).voiceBroadcastLogDao()

    fun getAll(): Flow<List<VoiceBroadcastLogEntity>> = dao.getAll()
}
