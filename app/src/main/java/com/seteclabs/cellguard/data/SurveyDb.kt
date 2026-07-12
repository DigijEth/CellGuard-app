package com.seteclabs.cellguard.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.location.Location
import com.seteclabs.cellguard.model.Tower

/** One 2.5-mile survey area (a cluster of tower sightings sharing a location). */
data class AreaRow(
    val id: Long,
    val lat: Double,
    val lon: Double,
    val firstMs: Long,
    val lastMs: Long,
    val towerCount: Int,
)

/** One tower logged within an area, with its last-seen signal and position. */
data class TowerRow(
    val id: Long,
    val areaId: Long,
    val rat: String,
    val mcc: String,
    val mnc: String,
    val ci: Long,
    val pci: Int,
    val tac: Int,
    val earfcn: Int,
    val op: String,
    val registered: Boolean,
    val firstMs: Long,
    val lastMs: Long,
    val count: Int,
    val rsrp: Int?,
    val rsrq: Int?,
    val lat: Double,
    val lon: Double,
)

/**
 * Location-tagged tower survey log, backed by framework SQLite (no Room/KSP,
 * no Google Play Services).
 *
 * Model (the user's spec): every tower sighting is stored with GPS + timestamp
 * + signal. Sightings are grouped into **areas** — a new sighting joins the
 * nearest existing area whose center is within [RADIUS_M] (2.5 mi); if none is
 * that close (the user has traveled out of every known area), a new area is
 * created at the current position. Within an area a tower is stored once per
 * identity and upserted (count++, last-seen time + signal refreshed) rather
 * than duplicated on every 4s poll, so the log stays compact while a drive
 * across town naturally produces a chain of areas.
 */
class SurveyDb(context: Context) :
    SQLiteOpenHelper(context.applicationContext, NAME, null, VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE areas(
                 id INTEGER PRIMARY KEY AUTOINCREMENT,
                 lat REAL NOT NULL, lon REAL NOT NULL,
                 first_ms INTEGER NOT NULL, last_ms INTEGER NOT NULL)""",
        )
        db.execSQL(
            """CREATE TABLE towers(
                 id INTEGER PRIMARY KEY AUTOINCREMENT,
                 area_id INTEGER NOT NULL,
                 rat TEXT, mcc TEXT, mnc TEXT,
                 ci INTEGER, pci INTEGER, tac INTEGER, earfcn INTEGER,
                 op TEXT, registered INTEGER,
                 first_ms INTEGER, last_ms INTEGER, count INTEGER,
                 rsrp INTEGER, rsrq INTEGER, lat REAL, lon REAL)""",
        )
        db.execSQL(
            """CREATE UNIQUE INDEX idx_tower_identity
                 ON towers(area_id, rat, mcc, mnc, ci, pci, earfcn)""",
        )
        db.execSQL("CREATE INDEX idx_tower_area ON towers(area_id)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldV: Int, newV: Int) {
        db.execSQL("DROP TABLE IF EXISTS towers")
        db.execSQL("DROP TABLE IF EXISTS areas")
        onCreate(db)
    }

    /**
     * Log a poll's observed towers at [loc]. Returns the area id used, or -1 if
     * there is no location fix yet (sightings can't be area-tagged without one).
     */
    fun log(loc: Location?, towers: List<Tower>, nowMs: Long): Long {
        if (loc == null || towers.isEmpty()) return -1
        val db = writableDatabase
        val areaId = findOrCreateArea(db, loc.latitude, loc.longitude, nowMs)
        db.beginTransaction()
        try {
            for (t in towers) upsertTower(db, areaId, t, loc, nowMs)
            db.execSQL("UPDATE areas SET last_ms=? WHERE id=?", arrayOf<Any?>(nowMs, areaId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return areaId
    }

    private fun findOrCreateArea(db: SQLiteDatabase, lat: Double, lon: Double, nowMs: Long): Long {
        var bestId = -1L
        var bestDist = RADIUS_M
        db.rawQuery("SELECT id, lat, lon FROM areas", null).use { c ->
            val out = FloatArray(1)
            while (c.moveToNext()) {
                Location.distanceBetween(lat, lon, c.getDouble(1), c.getDouble(2), out)
                if (out[0] <= bestDist) { bestDist = out[0]; bestId = c.getLong(0) }
            }
        }
        if (bestId >= 0) return bestId
        val v = ContentValues().apply {
            put("lat", lat); put("lon", lon); put("first_ms", nowMs); put("last_ms", nowMs)
        }
        return db.insert("areas", null, v)
    }

    private fun upsertTower(db: SQLiteDatabase, areaId: Long, t: Tower, loc: Location, nowMs: Long) {
        val where = "area_id=? AND rat=? AND mcc=? AND mnc=? AND ci=? AND pci=? AND earfcn=?"
        val keyArgs = arrayOf<Any?>(areaId, t.rat, t.mcc, t.mnc, t.ci, t.pci, t.earfcn)
        // Update the existing sighting for this identity in this area: bump the
        // count, refresh last-seen time/signal/position, and latch registered once
        // the tower has ever served us. COALESCE keeps the prior signal if this
        // poll had none. changes() then tells us whether a row actually matched.
        db.execSQL(
            """UPDATE towers SET
                 last_ms=?, count=count+1, tac=?, op=?,
                 rsrp=COALESCE(?, rsrp), rsrq=COALESCE(?, rsrq),
                 lat=?, lon=?, registered=MAX(registered, ?)
               WHERE $where""",
            arrayOf(
                nowMs, t.tac, t.op, t.rsrp, t.rsrq,
                loc.latitude, loc.longitude, if (t.registered) 1 else 0,
                *keyArgs,
            ),
        )
        val changed = db.rawQuery("SELECT changes()", null).use {
            if (it.moveToFirst()) it.getInt(0) else 0
        }
        if (changed > 0) return
        db.insert(
            "towers",
            null,
            ContentValues().apply {
                put("area_id", areaId)
                put("rat", t.rat); put("mcc", t.mcc); put("mnc", t.mnc)
                put("ci", t.ci); put("pci", t.pci); put("tac", t.tac); put("earfcn", t.earfcn)
                put("op", t.op); put("registered", if (t.registered) 1 else 0)
                put("first_ms", nowMs); put("last_ms", nowMs); put("count", 1)
                t.rsrp?.let { put("rsrp", it) }; t.rsrq?.let { put("rsrq", it) }
                put("lat", loc.latitude); put("lon", loc.longitude)
            },
        )
    }

    /** Areas newest-first, each with its distinct tower count. */
    fun areas(): List<AreaRow> {
        val out = ArrayList<AreaRow>()
        readableDatabase.rawQuery(
            """SELECT a.id, a.lat, a.lon, a.first_ms, a.last_ms,
                      (SELECT COUNT(*) FROM towers t WHERE t.area_id=a.id)
               FROM areas a ORDER BY a.last_ms DESC""",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    AreaRow(c.getLong(0), c.getDouble(1), c.getDouble(2), c.getLong(3), c.getLong(4), c.getInt(5)),
                )
            }
        }
        return out
    }

    /** Towers logged within one area, serving first then strongest signal. */
    fun towers(areaId: Long): List<TowerRow> {
        val out = ArrayList<TowerRow>()
        readableDatabase.rawQuery(
            "SELECT * FROM towers WHERE area_id=? ORDER BY registered DESC, rsrp DESC",
            arrayOf(areaId.toString()),
        ).use { c ->
            fun i(n: String) = c.getColumnIndexOrThrow(n)
            while (c.moveToNext()) {
                out.add(
                    TowerRow(
                        id = c.getLong(i("id")),
                        areaId = c.getLong(i("area_id")),
                        rat = c.getString(i("rat")) ?: "",
                        mcc = c.getString(i("mcc")) ?: "",
                        mnc = c.getString(i("mnc")) ?: "",
                        ci = c.getLong(i("ci")),
                        pci = c.getInt(i("pci")),
                        tac = c.getInt(i("tac")),
                        earfcn = c.getInt(i("earfcn")),
                        op = c.getString(i("op")) ?: "",
                        registered = c.getInt(i("registered")) != 0,
                        firstMs = c.getLong(i("first_ms")),
                        lastMs = c.getLong(i("last_ms")),
                        count = c.getInt(i("count")),
                        rsrp = c.getInt(i("rsrp")).takeIf { !c.isNull(i("rsrp")) },
                        rsrq = c.getInt(i("rsrq")).takeIf { !c.isNull(i("rsrq")) },
                        lat = c.getDouble(i("lat")),
                        lon = c.getDouble(i("lon")),
                    ),
                )
            }
        }
        return out
    }

    fun areaCount(): Int =
        readableDatabase.rawQuery("SELECT COUNT(*) FROM areas", null).use {
            if (it.moveToFirst()) it.getInt(0) else 0
        }

    fun towerCount(): Int =
        readableDatabase.rawQuery("SELECT COUNT(*) FROM towers", null).use {
            if (it.moveToFirst()) it.getInt(0) else 0
        }

    companion object {
        private const val NAME = "cellguard-survey.db"
        private const val VERSION = 1

        /** 2.5 miles in meters — the area clustering / travel radius. */
        const val RADIUS_M = 4023.36f
    }
}
