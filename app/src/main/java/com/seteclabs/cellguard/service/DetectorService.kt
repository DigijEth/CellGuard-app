package com.seteclabs.cellguard.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.seteclabs.cellguard.cells.CellSource
import com.seteclabs.cellguard.decode.FrameDecoder
import com.seteclabs.cellguard.model.Alert
import com.seteclabs.cellguard.model.CellGuardState
import com.seteclabs.cellguard.model.Tower
import com.seteclabs.cellguard.root.RootBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Foreground service: the CellGuard on-device monitor.
 *
 * On start it ensures the kernel capture module is loaded ([RootBridge.ensureCapture]),
 * then polls every ~4s: it reads raw CP frames ([RootBridge.readFrames]) and the
 * KSU module's `cgctl.sh status`/`alerts`, decodes serving/neighbor towers on-device
 * via [FrameDecoder], assembles a [CellGuardState], and publishes it through the
 * companion [state] flow. An ongoing notification on channel `cellguard` summarizes
 * the serving RAT and suspect count; it switches to an alert style when the suspect
 * list is non-empty.
 */
class DetectorService : Service() {

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var pollJob: Job? = null
    private val survey by lazy { com.seteclabs.cellguard.data.SurveyDb(this) }
    private val locator by lazy { com.seteclabs.cellguard.data.LocationTracker(this) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        // Show the last-known state immediately so opening the app never starts blank.
        runCatching { loadState() }.getOrNull()?.let { state.value = it }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Enter the foreground immediately with a baseline notification so the
        // start-foreground deadline is met before any root I/O runs.
        startForegroundState(state.value)
        runCatching { locator.start() }

        if (pollJob?.isActive != true) {
            pollJob = scope.launch { pollLoop() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        pollJob?.cancel()
        scope.cancel()
        runCatching { locator.stop() }
        super.onDestroy()
    }

    // ---- polling ----------------------------------------------------------

    private suspend fun pollLoop() {
        runCatching { RootBridge.ensureCapture() }
        while (scope.isActive) {
            val next = runCatching { buildState() }.getOrElse { state.value }
            state.value = next
            runCatching { saveState(next) }
            updateNotification(next)
            handleAlert(next)
            delay(POLL_MS)
        }
    }

    private fun buildState(): CellGuardState {
        val framesText = runCatching { RootBridge.readFrames() }.getOrDefault("")
        val statusJson = runCatching { RootBridge.ctlStatus() }.getOrDefault("")
        val alertsJson = runCatching { RootBridge.ctlAlerts() }.getOrDefault("")

        val status = RootBridge.parseStatus(statusJson)
        // Previous published state — used to carry forward any field the current
        // poll couldn't read (transient root/framework miss), so nothing blanks out.
        val prev = state.value
        val rootOk = statusJson.isNotBlank()

        // Framework cell info (real CI/PCI/TAC/EARFCN + neighbors + signal when
        // ACCESS_FINE_LOCATION is granted) is the primary tower source; also asks
        // the modem for a fresh scan, which emits a 0x070F frame for the raw path.
        CellSource.requestUpdate(this)
        val fwTowers = CellSource.read(this)
        val frameTowers = FrameDecoder.decodeFrames(framesText)
        val towers = if (fwTowers.isNotEmpty()) fwTowers else frameTowers
        val freshServing = towers.firstOrNull { it.registered } ?: towers.firstOrNull()
        val serving = freshServing ?: prev.serving
        val currentNeighbors = towers.filter { it !== freshServing && !it.registered }.distinct()
        val neighbors = mergeNeighbors(currentNeighbors, serving)

        // Location-tagged survey log: record every tower actually seen this poll
        // at the current GPS fix. The DB clusters them into 2.5-mile areas and
        // upserts per identity, so driving around builds a chain of areas.
        val loc = locator.last
        runCatching { survey.log(loc, towers, System.currentTimeMillis()) }
        val areaCount = runCatching { survey.areaCount() }.getOrDefault(prev.areas)
        val loggedTowers = runCatching { survey.towerCount() }.getOrDefault(prev.loggedTowers)

        val servingPlmn = status.plmn.takeIf { it.isNotBlank() && it != "?" }
            ?: FrameDecoder.firstPlmn(framesText)

        val suspect = buildSuspects(towers, servingPlmn, statusJson)
        val alerts = if (alertsJson.isBlank()) prev.alerts else parseAlerts(alertsJson)

        val plmn = servingPlmn
            ?: freshServing?.let { it.mcc + it.mnc }?.takeIf { it.isNotBlank() }
            ?: prev.plmn
        val operator = status.operator.takeIf { it.isNotBlank() && it != "?" }
            ?: freshServing?.op?.takeIf { it.isNotBlank() }
            ?: prev.operator
        val rat = freshServing?.rat
            ?: status.rat.takeIf { it.isNotBlank() && it != "?" }
            ?: prev.rat

        return CellGuardState(
            serving = serving,
            neighbors = neighbors,
            plmn = plmn,
            operator = operator,
            rat = rat,
            frames = parseTotal(framesText) ?: status.frames.takeIf { it > 0 } ?: prev.frames,
            blockEnabled = if (rootOk) status.block else prev.blockEnabled,
            detectEnabled = if (rootOk) status.detect else prev.detectEnabled,
            ratLock = if (rootOk) status.ratLock else prev.ratLock,
            suspect = suspect,
            alerts = alerts,
            traveling = runCatching { locator.traveling }.getOrDefault(false),
            areas = areaCount,
            loggedTowers = loggedTowers,
        )
    }

    private data class SeenTower(val tower: Tower, val lastSeen: Long)
    private val neighborCache = LinkedHashMap<String, SeenTower>()
    private val stateStore by lazy { java.io.File(filesDir, "cgstate.json") }

    private fun towerKey(t: Tower): String =
        "${t.rat}|${t.mcc}${t.mnc}|${t.ci}|${t.pci}|${t.earfcn}"

    /**
     * Neighbor towers arrive per-poll from getAllCellInfo(), which frequently
     * reports only the serving cell on any given scan. Publishing the raw per-poll
     * list makes the table blink empty every 4s, and losing it entirely whenever
     * the app process is killed and reopened. Instead the seen neighbors are kept
     * in a cache keyed by identity: each poll upserts the towers it sees (refreshing
     * their signal) and ages out only those unseen for longer than [NEIGHBOR_TTL_MS].
     * The cache is persisted as part of the whole-state snapshot ([saveState]) and
     * reloaded on service start ([loadState]), so the table survives app restarts.
     */
    private fun mergeNeighbors(current: List<Tower>, serving: Tower?): List<Tower> {
        val now = System.currentTimeMillis()
        current.forEach { neighborCache[towerKey(it)] = SeenTower(it, now) }
        val servingKey = serving?.let { towerKey(it) }
        neighborCache.entries.removeAll { (k, v) ->
            k == servingKey || now - v.lastSeen > NEIGHBOR_TTL_MS
        }
        return neighborCache.values.sortedByDescending { it.lastSeen }.map { it.tower }
    }

    // ---- whole-state persistence -----------------------------------------
    // The published CellGuardState is snapshotted to disk every poll and reloaded
    // on start, so opening the app shows the last-known serving cell, neighbors,
    // PLMN, frame count and alerts immediately instead of an empty screen.

    private fun towerToJson(t: Tower, ls: Long?): org.json.JSONObject =
        org.json.JSONObject().apply {
            put("rat", t.rat); put("reg", t.registered)
            put("mcc", t.mcc); put("mnc", t.mnc)
            put("ci", t.ci); put("pci", t.pci); put("tac", t.tac); put("earfcn", t.earfcn)
            t.rsrp?.let { put("rsrp", it) }; t.rsrq?.let { put("rsrq", it) }
            put("op", t.op)
            ls?.let { put("ls", it) }
        }

    private fun towerFromJson(o: org.json.JSONObject): Tower =
        Tower(
            rat = o.optString("rat"),
            registered = o.optBoolean("reg"),
            mcc = o.optString("mcc"),
            mnc = o.optString("mnc"),
            ci = o.optLong("ci", -1L),
            pci = o.optInt("pci", -1),
            tac = o.optInt("tac", -1),
            earfcn = o.optInt("earfcn", -1),
            rsrp = if (o.has("rsrp")) o.optInt("rsrp") else null,
            rsrq = if (o.has("rsrq")) o.optInt("rsrq") else null,
            op = o.optString("op"),
        )

    private fun saveState(s: CellGuardState) {
        val o = org.json.JSONObject()
        o.put("plmn", s.plmn); o.put("operator", s.operator); o.put("rat", s.rat)
        o.put("frames", s.frames)
        o.put("block", s.blockEnabled); o.put("detect", s.detectEnabled); o.put("ratLock", s.ratLock)
        o.put("suspect", org.json.JSONArray(s.suspect))
        s.serving?.let { o.put("serving", towerToJson(it, null)) }
        val na = org.json.JSONArray()
        neighborCache.values.forEach { na.put(towerToJson(it.tower, it.lastSeen)) }
        o.put("neighbors", na)
        val aa = org.json.JSONArray()
        s.alerts.forEach { a ->
            aa.put(org.json.JSONObject().apply { put("ts", a.ts); put("kind", a.kind); put("detail", a.detail) })
        }
        o.put("alerts", aa)
        runCatching { stateStore.writeText(o.toString()) }
    }

    /** Reload the last snapshot (repopulating [neighborCache], dropping past-TTL neighbors). */
    private fun loadState(): CellGuardState? {
        val txt = runCatching { stateStore.readText() }.getOrNull() ?: return null
        val o = runCatching { org.json.JSONObject(txt) }.getOrNull() ?: return null
        val now = System.currentTimeMillis()
        neighborCache.clear()
        o.optJSONArray("neighbors")?.let { na ->
            for (i in 0 until na.length()) {
                val no = na.optJSONObject(i) ?: continue
                val ls = no.optLong("ls", 0L)
                if (now - ls > NEIGHBOR_TTL_MS) continue
                val t = towerFromJson(no)
                neighborCache[towerKey(t)] = SeenTower(t, ls)
            }
        }
        val suspect = o.optJSONArray("suspect")?.let { a -> (0 until a.length()).map { a.optString(it) } }
            ?: emptyList()
        val alerts = o.optJSONArray("alerts")?.let { a ->
            (0 until a.length()).mapNotNull { i ->
                a.optJSONObject(i)?.let { Alert(it.optLong("ts"), it.optString("kind"), it.optString("detail")) }
            }
        } ?: emptyList()
        return CellGuardState(
            serving = o.optJSONObject("serving")?.let { towerFromJson(it) },
            neighbors = neighborCache.values.sortedByDescending { it.lastSeen }.map { it.tower },
            plmn = o.optString("plmn"),
            operator = o.optString("operator"),
            rat = o.optString("rat"),
            frames = o.optLong("frames", 0L),
            blockEnabled = o.optBoolean("block"),
            detectEnabled = o.optBoolean("detect"),
            ratLock = o.optBoolean("ratLock"),
            suspect = suspect,
            alerts = alerts,
        )
    }

    /** True live capture count from the `# total=N` header line of /proc/cgcap/frames. */
    private fun parseTotal(framesText: String): Long? {
        val line = framesText.lineSequence().firstOrNull { it.startsWith("# total=") } ?: return null
        return Regex("total=(\\d+)").find(line)?.groupValues?.get(1)?.toLongOrNull()
    }

    /** On-device heuristics merged with the shell detector's `suspect` token. */
    private fun buildSuspects(
        towers: List<Tower>,
        servingPlmn: String?,
        statusJson: String,
    ): List<String> {
        val out = LinkedHashSet<String>()
        out.addAll(FrameDecoder.heuristics(towers, servingPlmn))
        val shell = runCatching { JSONObject(statusJson.trim()).optString("suspect", "") }
            .getOrDefault("")
        shell.split(Regex("\\s+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.equals("none", ignoreCase = true) }
            .forEach { out.add(it) }
        return out.toList()
    }

    private fun parseAlerts(json: String): List<Alert> {
        val obj = runCatching { JSONObject(json.trim()) }.getOrNull() ?: return emptyList()
        val arr = obj.optJSONArray("lines") ?: return emptyList()
        val out = ArrayList<Alert>(arr.length())
        for (i in 0 until arr.length()) {
            val line = arr.optString(i).takeIf { it.isNotBlank() } ?: continue
            out.add(parseAlertLine(line))
        }
        return out
    }

    /** Log line form: `[yyyy-MM-dd HH:mm:ss] KIND: detail` (from cgdetect.sh). */
    private fun parseAlertLine(line: String): Alert {
        var ts = System.currentTimeMillis()
        var body = line
        val close = line.indexOf(']')
        if (line.startsWith("[") && close > 0) {
            val stamp = line.substring(1, close)
            runCatching { ALERT_FMT.parse(stamp)?.time }.getOrNull()?.let { ts = it }
            body = line.substring(close + 1).trim()
        }
        val colon = body.indexOf(':')
        val kind: String
        val detail: String
        if (colon > 0) {
            kind = body.substring(0, colon).trim()
            detail = body.substring(colon + 1).trim()
        } else {
            kind = "INFO"
            detail = body
        }
        return Alert(ts = ts, kind = kind, detail = detail)
    }

    // ---- notification -----------------------------------------------------

    private fun createChannel() {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        // A channel's importance is immutable after creation. Earlier builds created
        // "cellguard" at HIGH, so the ongoing status notification heads-up/sounds on
        // every 4s poll (the reported spam). The only fix is to abandon that id:
        // delete the legacy channel and post the silent status on a fresh LOW one.
        runCatching { mgr.deleteNotificationChannel(LEGACY_CHANNEL_ID) }
        // Ongoing status: LOW importance -> silent, no heads-up, no per-poll spam.
        if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
            mgr.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "CellGuard status", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Ongoing serving-cell monitor (silent)"
                    setShowBadge(false)
                },
            )
        }
        // Real CSS alerts: HIGH, fired only when a NEW suspect appears (edge-triggered).
        if (mgr.getNotificationChannel(ALERT_CHANNEL_ID) == null) {
            mgr.createNotificationChannel(
                NotificationChannel(ALERT_CHANNEL_ID, "CellGuard alerts", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "IMSI-catcher / downgrade alerts"
                    setShowBadge(true)
                },
            )
        }
    }

    private fun buildNotification(s: CellGuardState): Notification {
        val alerting = s.suspect.isNotEmpty()
        val rat = s.rat.ifBlank { "—" }
        val plmn = s.plmn.ifBlank { "—" }

        val title: String
        val text: String
        val icon: Int
        if (alerting) {
            title = "CellGuard: ${s.suspect.size} suspect signal(s)"
            text = s.suspect.joinToString(" · ")
            icon = android.R.drawable.stat_sys_warning
        } else {
            title = "CellGuard active — $rat"
            text = "PLMN $plmn · ${s.neighbors.size} neighbors · ${s.frames} frames"
            icon = android.R.drawable.stat_notify_sync
        }

        // The ongoing notification is ALWAYS silent/LOW — it updates every poll,
        // so it must never sound or heads-up. Real alerts go to the separate HIGH
        // channel via handleAlert() (edge-triggered), not this one.
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(icon)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_STATUS)

        contentIntent()?.let { builder.setContentIntent(it) }
        return builder.build()
    }

    private fun contentIntent(): PendingIntent? {
        val launch = packageManager.getLaunchIntentForPackage(packageName) ?: return null
        launch.setPackage(packageName)
        return PendingIntent.getActivity(
            this,
            0,
            launch,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun startForegroundState(s: CellGuardState) {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            var t = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            // Adding the location FGS type without the runtime permission granted
            // makes Android 14+ reject startForeground, so only claim it when held.
            if (hasLocationPermission()) t = t or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            t
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(s), type)
    }

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    private fun updateNotification(s: CellGuardState) {
        if (!hasNotificationPermission()) return
        NotificationManagerCompat.from(this).notify(NOTIF_ID, buildNotification(s))
    }

    private var lastAlertKey: String = ""

    /**
     * Edge-triggered CSS alert. Fires a single HIGH notification only when the
     * suspect set newly appears (or changes); does nothing while it's unchanged,
     * and cancels the alert once the set clears. This is what prevents spam — the
     * ongoing status notification is silent and this fires at most once per event.
     */
    private fun handleAlert(s: CellGuardState) {
        if (!hasNotificationPermission()) return
        val mgr = NotificationManagerCompat.from(this)
        if (s.suspect.isEmpty()) {
            if (lastAlertKey.isNotEmpty()) { mgr.cancel(ALERT_NOTIF_ID); lastAlertKey = "" }
            return
        }
        val key = s.suspect.sorted().joinToString(",")
        if (key == lastAlertKey) return
        lastAlertKey = key
        val n = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("⚠ CellGuard: ${s.suspect.size} suspect signal(s)")
            .setContentText(s.suspect.joinToString(" · "))
            .setStyle(NotificationCompat.BigTextStyle().bigText(s.suspect.joinToString("\n")))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setColorized(true)
            .setColor(0xFFB00020.toInt())
            .setAutoCancel(true)
            .also { b -> contentIntent()?.let { b.setContentIntent(it) } }
            .build()
        mgr.notify(ALERT_NOTIF_ID, n)
    }

    private fun hasNotificationPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    companion object {
        const val CHANNEL_ID = "cellguard_status_v2"
        private const val LEGACY_CHANNEL_ID = "cellguard"
        const val ALERT_CHANNEL_ID = "cellguard_alert"
        private const val NOTIF_ID = 0x0C6D
        private const val ALERT_NOTIF_ID = 0x0C6E
        private const val POLL_MS = 4_000L
        private const val NEIGHBOR_TTL_MS = 120_000L

        private val ALERT_FMT = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

        private val EMPTY = CellGuardState(
            serving = null,
            neighbors = emptyList(),
            plmn = "",
            operator = "",
            rat = "",
            frames = 0L,
            blockEnabled = false,
            detectEnabled = false,
            ratLock = false,
            suspect = emptyList(),
            alerts = emptyList(),
        )

        /** Latest published [CellGuardState]; UI collects this. */
        val state: MutableStateFlow<CellGuardState> = MutableStateFlow(EMPTY)

        /** Read-only view for collectors that should not mutate. */
        fun states(): StateFlow<CellGuardState> = state.asStateFlow()

        /** Start the monitor as a foreground service. */
        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, DetectorService::class.java),
            )
        }

        /** Stop the monitor. */
        fun stop(context: Context) {
            context.stopService(Intent(context, DetectorService::class.java))
        }
    }
}
