package com.rezvani.mesh.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.rezvani.mesh.data.dao.ChannelDao
import com.rezvani.mesh.data.dao.ContactDao
import com.rezvani.mesh.data.dao.MessageDao
import com.rezvani.mesh.data.entities.ChannelEntity
import com.rezvani.mesh.data.entities.ContactEntity
import com.rezvani.mesh.data.entities.MessageEntity
import com.rezvani.mesh.data.entities.DirectReceiptEntity
import com.rezvani.mesh.data.entities.VoiceBroadcastLogEntity
import com.rezvani.mesh.data.dao.VoiceBroadcastLogDao
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import java.io.File
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Main Room database for Rezvan Mesh.
 * Encrypted using SQLCipher with a passphrase derived from Android Keystore.
 */
@Database(
    entities = [
        MessageEntity::class,
        ContactEntity::class,
        ChannelEntity::class,
        DirectReceiptEntity::class,
        VoiceBroadcastLogEntity::class
    ],
    version = 6,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun messageDao(): MessageDao
    abstract fun contactDao(): ContactDao
    abstract fun channelDao(): ChannelDao
    abstract fun voiceBroadcastLogDao(): VoiceBroadcastLogDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null
        private var recoveryMode = false
        private var everOpenedSuccessfully = false

        private const val DATABASE_NAME = "rezvan_mesh.db"
        private const val KEY_ALIAS = "rezvan_db_key"

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN protocolMessageId TEXT")
                db.execSQL("ALTER TABLE messages ADD COLUMN recipientNodeId TEXT")
                db.execSQL("ALTER TABLE messages ADD COLUMN remoteReceivedAtMs INTEGER")
                db.execSQL("ALTER TABLE messages ADD COLUMN remoteAckSenderId TEXT")
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS index_messages_senderId_protocolMessageId " +
                        "ON messages(senderId, protocolMessageId)"
                )
            }
        }

        /**
         * Adds the per-channel sender key to `channels`.
         *
         * The shared sender key previously existed only in the native engine's
         * in-memory map, so a joined channel's row outlived its ability to send
         * or receive: after a restart the channel still appeared in the UI and
         * was silently dead. Storing the key beside the membership flag makes
         * "joined" and "can decrypt" the same fact, and lets the service
         * re-install keys into the engine on start.
         *
         * Nullable with no backfill, deliberately. Existing rows describe
         * channels the user has not been given a key for, and inventing one
         * would produce a key that disagrees with every other member's -- the
         * worst possible value, since it fails as "messages are encrypted
         * wrong" rather than "you are not a member". A null key is the honest
         * state and the join-with-key flow fills it in.
         */
        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE channels ADD COLUMN senderKey BLOB")
            }
        }

        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN deliveryManaged INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE messages ADD COLUMN deliveryAttempts INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE messages ADD COLUMN nextAttemptAtMs INTEGER NOT NULL DEFAULT 0")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_messages_deliveryManaged_senderId_status_nextAttemptAtMs ON messages(deliveryManaged, senderId, status, nextAttemptAtMs)")
                db.execSQL("CREATE TABLE IF NOT EXISTS direct_receipts (senderId TEXT NOT NULL, protocolMessageId TEXT NOT NULL, localMessageId TEXT NOT NULL, createdAtMs INTEGER NOT NULL, bodyHash TEXT, PRIMARY KEY(senderId, protocolMessageId))")
                db.execSQL("INSERT INTO direct_receipts (senderId, protocolMessageId, localMessageId, createdAtMs, bodyHash) SELECT senderId, protocolMessageId, id, timestamp, NULL FROM messages WHERE isOutgoing = 0 AND type = 0 AND protocolMessageId IS NOT NULL")
                // Hash one row at a time; historical receipts remain verifiable
                // after a user deletes the visible chat history.
                db.query("SELECT senderId, protocolMessageId, content FROM messages WHERE isOutgoing = 0 AND type = 0 AND protocolMessageId IS NOT NULL").use { cursor ->
                    while (cursor.moveToNext()) {
                        val digest = java.security.MessageDigest.getInstance("SHA-256")
                            .digest(cursor.getString(2).toByteArray(Charsets.UTF_8))
                            .joinToString("") { "%02x".format(it) }
                        db.execSQL("UPDATE direct_receipts SET bodyHash = ? WHERE senderId = ? AND protocolMessageId = ?",
                            arrayOf(digest, cursor.getString(0), cursor.getString(1)))
                    }
                }
                // Pre-upgrade transport acceptance may have used legacy frames.
                // Do not automatically replay ambiguous historical rows.
                db.execSQL("UPDATE messages SET status = 4 WHERE isOutgoing = 1 AND type = 0 AND status = 0 AND protocolMessageId IS NOT NULL")
            }
        }

        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN retryStartedAtMs INTEGER NOT NULL DEFAULT 0")
                // Existing queued rows receive a fresh retry window on worker startup.
                // Keep the original creation timestamp and wire ID unchanged.
            }
        }

        /**
         * Adds the voice broadcast log table. The entity declares the same
         * columns, so this is the schema for fresh installs too.
         */
        private val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS voice_broadcast_logs (" +
                        "id TEXT NOT NULL PRIMARY KEY, " +
                        "timestamp INTEGER NOT NULL, " +
                        "senderNodeId TEXT NOT NULL, " +
                        "severity INTEGER NOT NULL, " +
                        "codec INTEGER NOT NULL, " +
                        "rssi INTEGER NOT NULL, " +
                        "audioFilePath TEXT NOT NULL, " +
                        "durationMs INTEGER NOT NULL, " +
                        "isIncoming INTEGER NOT NULL)"
                )
            }
        }

        private val ALL_MIGRATIONS = arrayOf(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6)
        /**
         * Gets the database instance.
         *
         * @param context Application context.
         * @param passphrase Database encryption passphrase (derived from Keystore).
         */
        fun getInstance(context: Context, passphrase: ByteArray): AppDatabase {
            return synchronized(this) {
                check(!recoveryMode) { "Database recovery mode; writes disabled" }
                val db = INSTANCE ?: buildDatabase(context, passphrase)
                INSTANCE = db
                db
            }
        }

        internal fun recoveryFiles(context: Context): List<File> {
            val database = context.getDatabasePath(DATABASE_NAME)
            return listOf(database, File(database.path + "-wal"), File(database.path + "-journal"))
        }

        /** Force an authenticated open/migration on an IO thread before
         * starting normal UI or radio delivery. Recovery and export share
         * the monitor so no new handle can open during the rescue copy.
         */
        @Synchronized
        fun checkStorage(context: Context, retry: Boolean = false) {
            check(!recoveryMode || retry) { "Database recovery mode; explicit retry required" }
            recoveryMode = false
            try {
                val key = DbKeyProvider.getOrCreateKey(context)
                getInstance(context, key).openHelper.writableDatabase
                everOpenedSuccessfully = true
            } catch (error: Throwable) {
                if (error !is Exception && error !is LinkageError) throw error
                recoveryMode = true
                // Do not export if the connection could not be closed.
                if (runCatching { INSTANCE?.close() }.isSuccess) INSTANCE = null
                throw IllegalStateException("Authenticated database open failed", error)
            }
        }

        /** Device-bound forensic rescue: no seed, passphrase or decrypted
         * rows are exported. WAL/journal are copied only with Room closed.
         * This is not a portable backup or an automatic restore mechanism.
         */
        @Synchronized
        fun exportRecoveryArchive(context: Context, output: OutputStream) {
            check(recoveryMode && INSTANCE == null && !everOpenedSuccessfully) {
                "Restart the application before rescue export so no prior Room clients remain"
            }
            val files = recoveryFiles(context).filter { it.isFile }
            check(files.isNotEmpty()) { "No database files available" }
            ZipOutputStream(output).use { zip ->
                for (file in files) {
                    zip.putNextEntry(ZipEntry(file.name))
                    file.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
        }

        /** Legacy diagnostic flag. Automatic database replacement is disabled. */
        val wasWiped: Boolean = false

        /**
         * Whether `System.loadLibrary("sqlcipher")` has been called yet.
         * Bug fix: the sqlcipher-android 4.x artifact (migrated to from the
         * deprecated android-database-sqlcipher package -- see the
         * dependency comment in app/build.gradle.kts) does NOT auto-load
         * its native library the way the old package did via
         * SQLiteDatabase.loadLibs(). Per Zetetic's own docs and the
         * library's README, `System.loadLibrary("sqlcipher")` must be
         * called explicitly before ANY database operation -- and nothing
         * in this codebase was doing that, so every attempt to open the
         * database (Contacts, Messages, Chat Detail -- anything going
         * through AppDatabase) crashed with:
         *   UnsatisfiedLinkError: No implementation found for long
         *   net.zetetic.database.sqlcipher.SQLiteConnection.nativeOpen(...)
         * The crash surfaces asynchronously on a background thread (Room's
         * connection pool opens lazily on first real use, not inside
         * `.build()` itself), which is why it appeared as an unhandled
         * exception on tapping into Contacts/Messages rather than at
         * service startup.
         */
        @Volatile
        private var sqlCipherLoaded = false

        @Synchronized
        private fun ensureSqlCipherLoaded() {
            if (sqlCipherLoaded) return
            System.loadLibrary("sqlcipher")
            sqlCipherLoaded = true
        }

        private fun buildDatabase(context: Context, passphrase: ByteArray): AppDatabase {
            ensureSqlCipherLoaded()
            val factory = SupportOpenHelperFactory(passphrase)
            return Room.databaseBuilder(
                context.applicationContext,
                AppDatabase::class.java,
                DATABASE_NAME
            )
                .openHelperFactory(factory)
                .addMigrations(*ALL_MIGRATIONS)
                .build()
        }

        /**
         * Closes and clears the database instance (for testing or reset).
         */
        @Synchronized
        fun destroyInstance() {
            INSTANCE?.close()
            INSTANCE = null
        }
    }
}
