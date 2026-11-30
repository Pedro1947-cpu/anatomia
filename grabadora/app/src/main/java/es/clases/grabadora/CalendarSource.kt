package es.clases.grabadora

import android.Manifest
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract

data class ClassEvent(val title: String, val begin: Long, val end: Long)

/** Lee las clases del calendario del móvil (el de Google Calendar se sincroniza aquí). */
object CalendarSource {

    fun hasPermission(c: Context) =
        c.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    /** Calendarios del móvil: id → nombre (cuenta). */
    fun calendars(c: Context): List<Pair<Long, String>> {
        if (!hasPermission(c)) return emptyList()
        val out = mutableListOf<Pair<Long, String>>()
        c.contentResolver.query(
            CalendarContract.Calendars.CONTENT_URI,
            arrayOf(
                CalendarContract.Calendars._ID,
                CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
                CalendarContract.Calendars.ACCOUNT_NAME,
            ),
            "${CalendarContract.Calendars.VISIBLE} = 1", null,
            CalendarContract.Calendars.CALENDAR_DISPLAY_NAME + " ASC"
        )?.use { cur ->
            while (cur.moveToNext()) {
                val name = cur.getString(1) ?: "(sin nombre)"
                val account = cur.getString(2) ?: ""
                out += cur.getLong(0) to (if (account.isNotEmpty() && account != name) "$name · $account" else name)
            }
        }
        return out
    }

    @Volatile private var lastSync = 0L

    /**
     * Le pide al móvil que descargue ya los cambios de Google Calendar (clases nuevas).
     * Sin esto, el móvil a veces tarda días en enterarse de las clases que añades.
     */
    fun requestSync(c: Context, force: Boolean = false) {
        if (!hasPermission(c)) return
        val now = System.currentTimeMillis()
        if (!force && now - lastSync < 20 * 60_000L) return
        lastSync = now
        try {
            val accounts = mutableSetOf<Pair<String, String>>()
            c.contentResolver.query(
                CalendarContract.Calendars.CONTENT_URI,
                arrayOf(CalendarContract.Calendars.ACCOUNT_NAME, CalendarContract.Calendars.ACCOUNT_TYPE),
                null, null, null
            )?.use { cur ->
                while (cur.moveToNext()) {
                    val n = cur.getString(0) ?: continue
                    val t = cur.getString(1) ?: continue
                    if (t == "com.google") accounts += n to t
                }
            }
            for ((n, t) in accounts) {
                val extras = android.os.Bundle().apply {
                    putBoolean(android.content.ContentResolver.SYNC_EXTRAS_MANUAL, true)
                    putBoolean(android.content.ContentResolver.SYNC_EXTRAS_EXPEDITED, true)
                }
                android.content.ContentResolver.requestSync(android.accounts.Account(n, t), CalendarContract.AUTHORITY, extras)
            }
            Log.add("Pedida sincronización del calendario (" + accounts.size + " cuenta/s)")
        } catch (e: Exception) {
            Log.add("No se pudo pedir sincronizar el calendario: " + e)
        }
    }

    /** Primera clase que empieza después de [after] (busca 8 días hacia delante). */
    /**
     * Las clases acaban siempre 10 minutos antes de la hora (a las :50).
     * Si en el calendario termina en punto, paramos a menos diez.
     */
    private fun realEnd(begin: Long, end: Long): Long {
        val cal = java.util.Calendar.getInstance().apply { timeInMillis = end }
        val onTheHour = cal.get(java.util.Calendar.MINUTE) == 0
        return if (onTheHour && end - 10 * 60_000L - begin >= 20 * 60_000L) end - 10 * 60_000L else end
    }

    /** La clase que está en curso ahora mismo (si la hay). */
    fun currentEvent(c: Context, now: Long = System.currentTimeMillis()): ClassEvent? {
        var from = now - 5L * 3600 * 1000
        repeat(15) {
            val ev = nextEvent(c, from) ?: return null
            if (ev.begin > now) return null
            if (ev.end > now + 60_000L) return ev
            from = ev.begin
        }
        return null
    }

    fun nextEvent(c: Context, after: Long): ClassEvent? {
        val p = Prefs(c)
        val ids = p.calendarIds
        if (!hasPermission(c)) return null
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().also {
            ContentUris.appendId(it, after)
            ContentUris.appendId(it, after + 8L * 24 * 3600 * 1000)
        }.build()
        val sel = "${CalendarContract.Instances.ALL_DAY} = 0 AND ${CalendarContract.Instances.VISIBLE} = 1" +
            (if (ids.isEmpty()) "" else " AND ${CalendarContract.Instances.CALENDAR_ID} IN (${ids.joinToString(",")})")
        val filter = p.calendarFilter.lowercase()
        // "Grupo T02", "Grupo GA2.1"…: palabra entera seguida de un código (así no cuenta "grupos 01/02").
        val filterRe = if (filter.isEmpty()) null else Regex("\\b" + Regex.escape(filter) + "\\s+\\S", RegexOption.IGNORE_CASE)
        return try {
            c.contentResolver.query(
                uri,
                arrayOf(
                    CalendarContract.Instances.TITLE,
                    CalendarContract.Instances.BEGIN,
                    CalendarContract.Instances.END,
                    CalendarContract.Instances.STATUS,
                    CalendarContract.Instances.DESCRIPTION,
                ),
                sel, null, CalendarContract.Instances.BEGIN + " ASC"
            )?.use { cur ->
                while (cur.moveToNext()) {
                    val title = cur.getString(0)?.trim().orEmpty()
                    val begin = cur.getLong(1)
                    val end = cur.getLong(2)
                    val cancelled = !cur.isNull(3) && cur.getInt(3) == CalendarContract.Events.STATUS_CANCELED
                    if (begin <= after || end <= begin || cancelled) continue
                    val desc = cur.getString(4).orEmpty()
                    if (filterRe != null && !filterRe.containsMatchIn(title + " " + desc)) continue
                    return ClassEvent(title.ifEmpty { "Clase" }, begin, realEnd(begin, end))
                }
                null
            }
        } catch (e: SecurityException) {
            null
        }
    }
}

/** Explica qué hay en los calendarios elegidos cuando no sale ninguna clase. */
fun CalendarSource.diagnose(c: Context): String {
    val p = Prefs(c)
    val now = System.currentTimeMillis()
    val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().also {
        ContentUris.appendId(it, now)
        ContentUris.appendId(it, now + 8L * 24 * 3600 * 1000)
    }.build()
    var total = 0
    var allDay = 0
    var matches = 0
    val samples = mutableListOf<String>()
    try {
        c.contentResolver.query(
            uri,
            arrayOf(
                CalendarContract.Instances.TITLE,
                CalendarContract.Instances.DESCRIPTION,
                CalendarContract.Instances.ALL_DAY,
                CalendarContract.Instances.CALENDAR_ID,
            ),
            null, null, CalendarContract.Instances.BEGIN + " ASC"
        )?.use { cur ->
            while (cur.moveToNext()) {
                if (p.calendarIds.isNotEmpty() && cur.getLong(3) !in p.calendarIds) continue
                total++
                if (cur.getInt(2) == 1) { allDay++; continue }
                val t = cur.getString(0).orEmpty()
                val d = cur.getString(1).orEmpty()
                val f = p.calendarFilter.lowercase()
                if (f.isEmpty() || (t + " " + d).lowercase().contains(f)) matches++
                if (samples.size < 3) samples += t
            }
        }
    } catch (e: Exception) {
        return "No pude leer el calendario: ${e.message}"
    }
    return when {
        total == 0 -> "El móvil no tiene ningún evento en los próximos 8 días. " +
            "Abre Google Calendar para que se sincronice."
        matches == 0 && p.calendarFilter.isNotEmpty() ->
            "Hay $total eventos en los próximos 8 días, pero ninguno contiene «${p.calendarFilter}». " +
                "Ejemplos: ${samples.joinToString(" · ")}"
        else -> "Hay $total eventos ($allDay de día entero, que no se graban). Ejemplos: ${samples.joinToString(" · ")}"
    }
}

/** Se despierta cuando cambia el calendario y vuelve a programar la próxima clase. */
class CalendarWatchJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        Scheduler.reschedule(this) // vuelve a programar la alarma y este mismo vigilante
        return false
    }

    override fun onStopJob(params: JobParameters) = false

    companion object {
        private const val JOB_ID = 43

        fun arm(c: Context) {
            val js = c.getSystemService(JobScheduler::class.java)
            val p = Prefs(c)
            if (!p.scheduleEnabled || !p.useCalendar || !CalendarSource.hasPermission(c)) {
                js.cancel(JOB_ID); return
            }
            val job = JobInfo.Builder(JOB_ID, ComponentName(c, CalendarWatchJob::class.java))
                .addTriggerContentUri(
                    JobInfo.TriggerContentUri(
                        CalendarContract.CONTENT_URI,
                        JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS
                    )
                )
                .setTriggerContentUpdateDelay(10_000)
                .setTriggerContentMaxDelay(120_000)
                .build()
            js.schedule(job)
        }
    }
}
