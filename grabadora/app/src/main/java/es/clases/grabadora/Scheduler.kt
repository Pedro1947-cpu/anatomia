package es.clases.grabadora

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import java.util.Calendar

/** Programa las alarmas de inicio y fin de grabación. */
object Scheduler {
    const val ACTION_START = "es.clases.grabadora.START"
    const val ACTION_STOP = "es.clases.grabadora.STOP"
    const val ACTION_FALLBACK = "es.clases.grabadora.FALLBACK"

    private fun am(c: Context) = c.getSystemService(AlarmManager::class.java)

    private fun pi(c: Context, action: String, code: Int) = PendingIntent.getBroadcast(
        c, code, Intent(c, AlarmReceiver::class.java).setAction(action),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    fun canExact(c: Context) =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am(c).canScheduleExactAlarms()

    /** Próximo inicio con el horario fijo a partir de [from], o null si no hay días marcados. */
    private fun nextFixed(c: Context, from: Long): ClassEvent? {
        val p = Prefs(c)
        if (p.days.isEmpty()) return null
        val cal = Calendar.getInstance().apply {
            timeInMillis = from
            set(Calendar.HOUR_OF_DAY, p.startHour)
            set(Calendar.MINUTE, p.startMinute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        repeat(8) {
            if (cal.timeInMillis > from && cal.get(Calendar.DAY_OF_WEEK) in p.days) {
                val begin = cal.timeInMillis
                return ClassEvent("", begin, begin + p.durationMinutes * 60_000L)
            }
            cal.add(Calendar.DAY_OF_YEAR, 1)
        }
        return null
    }

    /** La próxima clase según el modo elegido (horario fijo o calendario). */
    fun next(c: Context, from: Long = System.currentTimeMillis()): ClassEvent? =
        if (Prefs(c).useCalendar) CalendarSource.nextEvent(c, from) else nextFixed(c, from)

    /** Vuelve a calcular y programar la siguiente grabación automática. */
    fun reschedule(c: Context, from: Long = System.currentTimeMillis()) {
        val p = Prefs(c)
        val start = pi(c, ACTION_START, 1)
        am(c).cancel(start)
        CalendarWatchJob.arm(c)
        val ev = if (p.scheduleEnabled) next(c, from) else null
        p.nextTitle = ev?.title ?: ""
        p.nextBegin = ev?.begin ?: 0L
        p.nextEnd = ev?.end ?: 0L
        RecorderService.refresh()
        if (ev == null) { Log.add("Programar: no hay próxima clase"); CalendarSource.requestSync(c); return }
        Log.add("Programada: " + ev.title + " " + java.text.SimpleDateFormat("dd/MM HH:mm", java.util.Locale("es", "ES")).format(java.util.Date(ev.begin)) +
            " · exacta=" + canExact(c))
        val show = PendingIntent.getActivity(
            c, 0, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        try {
            // setAlarmClock es lo más fiable: el sistema no la retrasa por ahorro de batería
            // y permite a la app arrancar el micrófono aunque esté en segundo plano.
            am(c).setAlarmClock(AlarmManager.AlarmClockInfo(ev.begin, show), start)
        } catch (e: SecurityException) {
            am(c).setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, ev.begin, start)
        }
    }

    /** Plan B: si a los 20 s no se ha empezado a grabar, se arranca directamente. */
    fun scheduleFallback(c: Context, title: String, minutes: Int) {
        val i = Intent(c, AlarmReceiver::class.java).setAction(ACTION_FALLBACK)
            .putExtra("title", title).putExtra("minutes", minutes)
        val fb = PendingIntent.getBroadcast(c, 3, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val at = System.currentTimeMillis() + 20_000L
        try {
            am(c).setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, fb)
        } catch (e: SecurityException) {
            am(c).setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, fb)
        }
    }

    fun scheduleStop(c: Context, at: Long) {
        // Lleva la hora de fin: así una parada atrasada de la clase anterior no corta la siguiente.
        val stop = PendingIntent.getBroadcast(
            c, 2, Intent(c, AlarmReceiver::class.java).setAction(ACTION_STOP).putExtra("at", at),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        try {
            am(c).setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, stop)
        } catch (e: SecurityException) {
            am(c).setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, stop)
        }
    }

    fun cancelStop(c: Context) = am(c).cancel(pi(c, ACTION_STOP, 2))
}
