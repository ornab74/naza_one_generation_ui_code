package com.qroadscan.nazacam

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONObject
import java.util.UUID

internal const val MILEAGE_DB = "naza_mileage.sqlite3"

internal fun JSONObject.fields(): Map<String, Any> =
    keys().asSequence().associateWith { key ->
        val value = get(key)
        if (value is JSONObject) value.fields() else value
    }

// Only opaque IDs, relationships, nonces and ciphertext reach SQLite, including its journal.
internal class MileageStore(context: Context) : SQLiteOpenHelper(context, MILEAGE_DB, null, 1) {
    private val vault = HardenedKeyVault(context, "naza_mileage_v1", MILEAGE_DB, "mileage")

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE records(id TEXT PRIMARY KEY, nonce BLOB NOT NULL, payload BLOB NOT NULL)")
        db.execSQL("CREATE TABLE fixes(id TEXT PRIMARY KEY, trip TEXT NOT NULL, session TEXT NOT NULL, nonce BLOB NOT NULL, payload BLOB NOT NULL)")
        db.execSQL("CREATE INDEX fixes_by_session ON fixes(session)")
        db.execSQL("CREATE INDEX fixes_by_trip ON fixes(trip)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        error("Mileage database migration required")
    }

    private fun encrypted(id: String, aad: String, json: JSONObject): ContentValues {
        val bytes = json.toString().toByteArray()
        try {
            val box = vault.encrypt(aad, bytes)
            return ContentValues().apply {
                put("id", id)
                put("nonce", box.nonce)
                put("payload", box.ciphertext)
            }
        } finally { bytes.fill(0) }
    }

    private fun decrypt(aad: String, nonce: ByteArray, payload: ByteArray): JSONObject {
        val bytes = vault.decrypt(aad, nonce, payload)
        return try { JSONObject(String(bytes, Charsets.UTF_8)) } finally { bytes.fill(0) }
    }

    fun save(trip: JSONObject, session: String? = null, point: JSONObject? = null) {
        val id = trip.getString("id")
        val values = encrypted(id, "trip|$id", trip)
        val fix = if (session != null && point != null) {
            val key = UUID.randomUUID().toString()
            encrypted(key, "fix|$key|$id|$session", point).apply {
                put("trip", id)
                put("session", session)
            }
        } else null
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (db.update("records", values, "id = ?", arrayOf(id)) == 0) {
                db.insertOrThrow("records", null, values)
            }
            if (fix != null) db.insertOrThrow("fixes", null, fix)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun trips(id: String? = null): List<JSONObject> {
        val result = ArrayList<JSONObject>()
        readableDatabase.query("records", arrayOf("id", "nonce", "payload"),
            if (id == null) null else "id = ?", id?.let { arrayOf(it) },
            null, null, "rowid DESC").use { cursor ->
            while (cursor.moveToNext()) {
                val key = cursor.getString(0)
                val row = decrypt("trip|$key", cursor.getBlob(1), cursor.getBlob(2))
                check(row.getString("id") == key) { "Mileage identity mismatch" }
                result.add(row)
            }
        }
        return result
    }

    fun fixes(session: String, from: Long, to: Long, consume: (JSONObject) -> Unit) {
        require(session.isNotBlank() && from <= to)
        readableDatabase.query("fixes", arrayOf("id", "trip", "nonce", "payload"),
            "session = ?", arrayOf(session), null, null, "rowid ASC").use { cursor ->
            while (cursor.moveToNext()) {
                val key = cursor.getString(0)
                val trip = cursor.getString(1)
                val fix = decrypt("fix|$key|$trip|$session", cursor.getBlob(2), cursor.getBlob(3))
                if (fix.getLong("time") in from..to) consume(fix)
            }
        }
    }

    fun delete(id: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("fixes", "trip = ?", arrayOf(id))
            check(db.delete("records", "id = ?", arrayOf(id)) == 1) { "Trip no longer available" }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun edit(id: String, args: Map<*, *>) {
        val trip = trips(id).single()
        for (field in listOf("platform", "purpose", "destination", "vehicle", "category", "odoStart", "odoEnd")) {
            val value = args[field]?.toString()?.trim().orEmpty()
            require(value.length <= 100)
            if (field == "category") require(value in listOf("Review", "Business", "Personal"))
            trip.put(field, value)
        }
        val start = trip.getString("odoStart")
        val end = trip.getString("odoEnd")
        if (start.isNotEmpty() || end.isNotEmpty()) {
            val a = start.toDoubleOrNull()
            val b = end.toDoubleOrNull()
            require(a != null && b != null && a >= 0 && b >= a && b.isFinite()) {
                "Check both odometer readings"
            }
        }
        save(trip)
    }
}
