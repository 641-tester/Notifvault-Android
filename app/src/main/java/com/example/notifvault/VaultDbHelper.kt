package com.example.notifvault

import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

class VaultDbHelper(context: Context) : SQLiteOpenHelper(context, "notif_vault_fast.db", null, 1) {

    companion object {
        // Asynchronous single-thread I/O executor so UI startup never blocks
        val ioExecutor = Executors.newSingleThreadExecutor()

        // In-memory cache so PackageManager isn't queried on every notification
        private val appNameCache = ConcurrentHashMap<String, String>()

        fun getCachedAppName(pm: PackageManager, pkg: String): String {
            return appNameCache.getOrPut(pkg) {
                try {
                    pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                } catch (_: Exception) {
                    pkg
                }
            }
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE notifications (
                id INTEGER PRIMARY KEY,
                app_name TEXT NOT NULL,
                title TEXT NOT NULL,
                message TEXT NOT NULL,
                timestamp TEXT NOT NULL,
                was_deleted INTEGER DEFAULT 0,
                is_pinned INTEGER DEFAULT 0,
                epoch_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
        // Indexes for instant filtering, sorting, and cleanup
        db.execSQL("CREATE INDEX idx_epoch ON notifications(epoch_ms DESC)")
        db.execSQL("CREATE INDEX idx_pinned ON notifications(is_pinned DESC)")
        db.execSQL("CREATE INDEX idx_app ON notifications(app_name)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS notifications")
        onCreate(db)
    }

    fun insertAsync(notif: SavedNotif) {
        ioExecutor.execute {
            val cv = ContentValues().apply {
                put("id", notif.id)
                put("app_name", notif.appName)
                put("title", notif.title)
                put("message", notif.message)
                put("timestamp", notif.timestamp)
                put("was_deleted", if (notif.wasDeleted) 1 else 0)
                put("is_pinned", if (notif.isPinned) 1 else 0)
                put("epoch_ms", notif.epochMs)
            }
            writableDatabase.insertWithOnConflict("notifications", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    fun updateFlagsAsync(id: Long, wasDeleted: Boolean, isPinned: Boolean) {
        ioExecutor.execute {
            val cv = ContentValues().apply {
                put("was_deleted", if (wasDeleted) 1 else 0)
                put("is_pinned", if (isPinned) 1 else 0)
            }
            writableDatabase.update("notifications", cv, "id = ?", arrayOf(id.toString()))
        }
    }

    fun deleteByIdAsync(id: Long) {
        ioExecutor.execute {
            writableDatabase.delete("notifications", "id = ?", arrayOf(id.toString()))
        }
    }

    fun deleteUnpinnedAsync() {
        ioExecutor.execute {
            writableDatabase.delete("notifications", "is_pinned = 0", null)
        }
    }

    fun loadAllFast(retentionDays: Int): MutableList<SavedNotif> {
        val db = readableDatabase
        if (retentionDays > 0) {
            val cutoff = System.currentTimeMillis() - (retentionDays * 24L * 60L * 60L * 1000L)
            writableDatabase.delete("notifications", "is_pinned = 0 AND epoch_ms < ?", arrayOf(cutoff.toString()))
        }

        val list = mutableListOf<SavedNotif>()
        db.rawQuery(
            "SELECT id, app_name, title, message, timestamp, was_deleted, is_pinned, epoch_ms FROM notifications ORDER BY is_pinned DESC, epoch_ms DESC LIMIT 500",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                list.add(
                    SavedNotif(
                        id = cursor.getLong(0),
                        appName = cursor.getString(1),
                        title = cursor.getString(2),
                        message = cursor.getString(3),
                        timestamp = cursor.getString(4),
                        wasDeleted = cursor.getInt(5) == 1,
                        isPinned = cursor.getInt(6) == 1,
                        epochMs = cursor.getLong(7)
                    )
                )
            }
        }
        return list
    }
}
