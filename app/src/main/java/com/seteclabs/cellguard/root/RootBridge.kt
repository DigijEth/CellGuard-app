package com.seteclabs.cellguard.root

import com.topjohnwu.superuser.Shell
import org.json.JSONObject

/**
 * Root-side bridge to the CellGuard KSU module. All calls run through libsu's
 * root shell (Shell.cmd(...).exec()). The kernel capture module exposes raw
 * frames at /proc/cgcap/frames; the module control surface is cgctl.sh.
 */
object RootBridge {

    private const val MODULE_DIR = "/data/adb/modules/cellguard"
    private const val CGCTL = "$MODULE_DIR/cgctl.sh"
    private const val KMOD = "$MODULE_DIR/common/kmod/cgcap.ko"
    private const val FRAMES = "/proc/cgcap/frames"

    /** Parsed view of `cgctl.sh status` mapped onto CellGuardState-relevant fields. */
    data class Status(
        val ok: Boolean,
        val block: Boolean,
        val detect: Boolean,
        val ratLock: Boolean,
        val rat: String,
        val plmn: String,
        val operator: String,
        val frames: Long,
    )

    /** Run a root command and return its combined stdout as a single string. */
    private fun sh(cmd: String): String =
        Shell.cmd(cmd).exec().out.joinToString("\n")

    /**
     * Insert the capture kernel module if it is not already loaded.
     * Idempotent: checks lsmod for `cgcap` first.
     */
    fun ensureCapture() {
        val loaded = Shell.cmd("lsmod | grep -qw cgcap").exec().isSuccess
        if (!loaded) {
            Shell.cmd("insmod $KMOD").exec()
        }
    }

    /** Read the raw capture frames buffer. */
    fun readFrames(): String = sh("cat $FRAMES")

    /** Raw JSON line from `cgctl.sh status`. */
    fun ctlStatus(): String = sh("sh $CGCTL status")

    /** Raw JSON line from `cgctl.sh alerts`. */
    fun ctlAlerts(): String = sh("sh $CGCTL alerts")

    /** Toggle the 2G/3G block enforcement (ratlock). */
    fun setBlock(on: Boolean) {
        sh("sh $CGCTL block ${if (on) "on" else "off"}")
    }

    /** Toggle the IMSI-catcher detection daemon. */
    fun setDetect(on: Boolean) {
        sh("sh $CGCTL detect ${if (on) "on" else "off"}")
    }

    /**
     * Parse a `cgctl.sh status` JSON line into a [Status]. Tolerant of missing
     * keys and of numeric fields emitted as strings (cgctl.sh quotes some).
     */
    fun parseStatus(json: String): Status {
        val obj = try {
            JSONObject(json.trim())
        } catch (e: Exception) {
            JSONObject()
        }
        return Status(
            ok = obj.optBoolean("ok", false),
            block = obj.optBoolean("block", boolLike(obj, "block")),
            detect = obj.optBoolean("detect", boolLike(obj, "detect")),
            ratLock = obj.optBoolean("lock", boolLike(obj, "lock")),
            rat = obj.optString("rat", ""),
            plmn = obj.optString("plmn", ""),
            operator = obj.optString("operator", ""),
            frames = obj.optString("frames", "0").toLongOrNull() ?: 0L,
        )
    }

    /** Interpret a field that may be 0/1, "0"/"1", true/false. */
    private fun boolLike(obj: JSONObject, key: String): Boolean {
        val i = obj.optInt(key, -1)
        if (i >= 0) return i != 0
        return when (obj.optString(key, "").trim().lowercase()) {
            "1", "true", "on", "yes" -> true
            else -> false
        }
    }
}
