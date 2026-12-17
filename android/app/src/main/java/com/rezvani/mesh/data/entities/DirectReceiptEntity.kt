package com.rezvani.mesh.data.entities

import androidx.room.Entity

/** Deduplication survives chat deletion; stores no message plaintext. */
@Entity(tableName = "direct_receipts", primaryKeys = ["senderId", "protocolMessageId"])
data class DirectReceiptEntity(
    val senderId: String,
    val protocolMessageId: String,
    val localMessageId: String,
    val createdAtMs: Long,
    val bodyHash: String?
)
