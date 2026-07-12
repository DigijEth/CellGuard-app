package com.seteclabs.cellguard.cells

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.telephony.CellIdentityNr
import android.telephony.CellInfo
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellInfoWcdma
import android.telephony.CellSignalStrengthNr
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import com.seteclabs.cellguard.model.Tower

/**
 * Serving + neighbor towers from the Android telephony framework.
 *
 * Android redacts precise cell identity (CI/PCI/TAC/EARFCN) from any caller
 * without ACCESS_FINE_LOCATION — which is why dumpsys/cgdetect only ever see
 * `[****]`. With location granted, TelephonyManager.getAllCellInfo() returns the
 * REAL identifiers plus all neighbor cells and signal, and requestCellInfoUpdate()
 * additionally makes the modem emit a 0x070F frame (feeding the raw FrameDecoder
 * path as a bonus). This is the standard field-test data source.
 */
object CellSource {

    private fun tm(ctx: Context): TelephonyManager =
        ctx.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager

    fun hasLocation(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    /** Ask the modem for a fresh cell-info scan (also triggers a 0x070F frame). */
    fun requestUpdate(ctx: Context) {
        if (!hasLocation(ctx)) return
        runCatching {
            tm(ctx).requestCellInfoUpdate(
                ctx.mainExecutor,
                object : TelephonyManager.CellInfoCallback() {
                    override fun onCellInfo(cellInfo: MutableList<CellInfo>) {}
                    override fun onError(errorCode: Int, detail: Throwable?) {}
                },
            )
        }
    }

    /** Real serving + neighbor towers (empty if location not granted). */
    fun read(ctx: Context): List<Tower> {
        if (!hasLocation(ctx)) {
            android.util.Log.w("CGCellSource", "no ACCESS_FINE_LOCATION")
            return emptyList()
        }
        val list = runCatching { tm(ctx).allCellInfo }
            .onFailure { android.util.Log.w("CGCellSource", "allCellInfo threw: $it") }
            .getOrNull()
        if (list == null) { android.util.Log.w("CGCellSource", "allCellInfo=null"); return emptyList() }
        val netName = runCatching { tm(ctx).networkOperatorName }.getOrNull().orEmpty()
        val towers = list.mapNotNull { map(it) }.map { t ->
            if (t.op.isNotBlank()) t
            else t.copy(
                op = (if (t.registered) netName else "")
                    .ifBlank { Carriers.name(t.mcc, t.mnc) ?: "" },
            )
        }
        android.util.Log.i("CGCellSource", "allCellInfo n=${list.size} towers=" +
            towers.joinToString { "${it.rat}/${it.mcc}${it.mnc} ci=${it.ci} pci=${it.pci} tac=${it.tac} earfcn=${it.earfcn} reg=${it.registered}" })
        return towers
    }

    private fun str(v: CharSequence?): String = v?.toString().orEmpty()
    private fun ok(v: Int): Int? = if (v == Int.MAX_VALUE || v == Int.MIN_VALUE) null else v

    private fun map(ci: CellInfo): Tower? {
        val reg = ci.isRegistered
        return when (ci) {
            is CellInfoLte -> {
                val id = ci.cellIdentity
                val ss = ci.cellSignalStrength
                Tower("LTE", reg, str(id.mccString), str(id.mncString),
                    (ok(id.ci)?.toLong()) ?: -1L, ok(id.pci) ?: -1, ok(id.tac) ?: -1,
                    ok(id.earfcn) ?: -1, ok(ss.rsrp), ok(ss.rsrq), str(id.operatorAlphaLong))
            }
            is CellInfoNr -> {
                val id = ci.cellIdentity as CellIdentityNr
                val ss = ci.cellSignalStrength as CellSignalStrengthNr
                Tower("NR", reg, str(id.mccString), str(id.mncString),
                    if (id.nci == Long.MAX_VALUE) -1L else id.nci, ok(id.pci) ?: -1, ok(id.tac) ?: -1,
                    ok(id.nrarfcn) ?: -1, ok(ss.ssRsrp), ok(ss.ssRsrq), str(id.operatorAlphaLong))
            }
            is CellInfoWcdma -> {
                val id = ci.cellIdentity
                val ss = ci.cellSignalStrength
                Tower("WCDMA", reg, str(id.mccString), str(id.mncString),
                    (ok(id.cid)?.toLong()) ?: -1L, ok(id.psc) ?: -1, ok(id.lac) ?: -1,
                    ok(id.uarfcn) ?: -1, ok(ss.dbm), null, str(id.operatorAlphaLong))
            }
            is CellInfoGsm -> {
                val id = ci.cellIdentity
                val ss = ci.cellSignalStrength
                Tower("GSM", reg, str(id.mccString), str(id.mncString),
                    (ok(id.cid)?.toLong()) ?: -1L, -1, ok(id.lac) ?: -1,
                    ok(id.arfcn) ?: -1, ok(ss.dbm), null, str(id.operatorAlphaLong))
            }
            else -> null
        }
    }
}
