package jav.dcm.android

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import jav.dcm.ActionException
import jav.dcm.act
import jav.dcm.boolOr
import jav.dcm.intOr
import jav.dcm.result
import jav.dcm.str
import jav.dcm.strOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Tasks.org's own API (owner: a permission like Shizuku's, then android.createtask / viewtasks / edittask): the content
 * provider `content://org.tasks.api/v0/tasks`, behind Tasks.org's READ_TASKS / WRITE_TASKS runtime permissions.
 * Dates are epoch ms there; here they're local "YYYY-MM-DD" (all day) or "YYYY-MM-DDTHH:MM".
 */
object TasksOrg {
    const val PACKAGE = "org.tasks"
    const val READ = "org.tasks.permission.READ_TASKS"
    const val WRITE = "org.tasks.permission.WRITE_TASKS"
    private val TASKS: Uri = Uri.parse("content://org.tasks.api/v0/tasks")
    private val PRIORITIES = setOf("high", "medium", "low", "none")

    fun installed(ctx: Context) = runCatching { ctx.packageManager.getPackageInfo(PACKAGE, 0) }.isSuccess
    /** The installed Tasks.org has the API (newer versions only). */
    fun hasApi(ctx: Context) = ctx.packageManager.resolveContentProvider("org.tasks.api", 0) != null

    private val zone get() = ZoneId.systemDefault()

    private fun fmt(ms: Long, allDay: Boolean): String {
        val t = Instant.ofEpochMilli(ms).atZone(zone)
        return if (allDay) t.toLocalDate().toString() else t.toLocalDateTime().format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm"))
    }

    /** "2026-12-27" (all day) or "2026-12-27T17:00" / "2026-12-27 17:00" → (epoch ms, all day). */
    private fun parseDate(s: String): Pair<Long, Boolean> {
        val t = s.trim().replace(' ', 'T')
        // Lenient (owner's log: a brain asked for 2026-12-33): days past the month's end roll over.
        runCatching { return LocalDate.parse(t, java.time.format.DateTimeFormatter.ISO_LOCAL_DATE.withResolverStyle(java.time.format.ResolverStyle.LENIENT)).atStartOfDay(zone).toInstant().toEpochMilli() to true }
        runCatching { return LocalDateTime.parse(if (t.count { it == ':' } == 1) "$t:00" else t, java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME.withResolverStyle(java.time.format.ResolverStyle.LENIENT)).atZone(zone).toInstant().toEpochMilli() to false }
        throw ActionException("can't read the date \"$s\": use YYYY-MM-DD or YYYY-MM-DDTHH:MM")
    }

    private fun ContentValues.fill(a: JsonObject, creating: Boolean) {
        a.strOrNull("title")?.trim()?.takeIf { it.isNotEmpty() }?.let { put("title", it) }
        // Empty = not given (the brain's grammar always sends every key); "none" clears.
        a.strOrNull("notes")?.trim()?.takeIf { it.isNotEmpty() }?.let { put("notes", if (it == "none") "" else it) }
        // Words people say for them (owner: "normal" became low, "maximum" had to be guessed).
        a.strOrNull("priority")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.let {
            val p = when (it) {
                "max", "maximum", "highest", "top", "urgent", "important", "critical" -> "high"
                "normal", "default", "medium", "mid", "middle", "regular", "average" -> "medium"
                "min", "minimum", "lowest", "minor" -> "low"
                "no", "zero", "nothing" -> "none"
                else -> it
            }
            if (p !in PRIORITIES) throw ActionException("priority is one of high, medium, low, none")
            put("priority", p)
        }
        a.strOrNull("due")?.trim()?.let {
            if (it.isEmpty()) Unit
            else if (it == "none") { if (!creating) putNull("due_date") }
            else { val (ms, allDay) = parseDate(it); put("due_date", ms); put("due_all_day", allDay) }
        }
        if (!creating) a.strOrNull("done")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.let { d ->
            if (d.toBooleanStrictOrNull() ?: throw ActionException("done is true or false")) put("completed_at", System.currentTimeMillis())
            else putNull("completed_at")
        }
    }

    private data class Row(val id: Long, val title: String, val notes: String?, val due: String?, val priority: String, val done: Boolean,
                           val listId: Long = 0)
    data class TaskList(val id: Long, val title: String, val writable: Boolean)

    /** The list new tasks go to (owner: picked in Javy's Settings next to the Tasks.org switch); 0 = not picked. */
    fun defaultList(ctx: Context): Long = ctx.getSharedPreferences("dcm_tasks", Context.MODE_PRIVATE).getLong("default_list", 0L)
    fun setDefaultList(ctx: Context, id: Long) = ctx.getSharedPreferences("dcm_tasks", Context.MODE_PRIVATE).edit().putLong("default_list", id).apply()
    /** Tasks.org's lists, for the picker; empty when it can't be read (no permission yet). */
    fun writableLists(ctx: Context): List<TaskList> = runCatching { lists(ctx).filter { it.writable } }.getOrDefault(emptyList())

    private val LISTS: Uri = Uri.parse("content://org.tasks.api/v0/lists")
    private val REMINDERS: Uri = Uri.parse("content://org.tasks.api/v0/reminders")

    /** The task's time reminders (type date_time): (id, trigger ms). */
    private fun timeReminders(ctx: Context, task: Long): List<Pair<Long, Long>> {
        val out = mutableListOf<Pair<Long, Long>>()
        ctx.contentResolver.query(REMINDERS.buildUpon().appendQueryParameter("task_id", task.toString())
            .appendQueryParameter("type", "date_time").build(), null, null, null, null)?.use { c ->
            val id = c.getColumnIndex("_id"); val at = c.getColumnIndex("trigger_at")
            while (c.moveToNext()) out += c.getLong(id) to (if (at < 0 || c.isNull(at)) 0L else c.getLong(at))
        }
        return out
    }

    /** Replaces the task's time reminders with one at [ms] (0 = none). Owner: "change the reminder date". */
    private fun setReminder(ctx: Context, task: Long, ms: Long) {
        timeReminders(ctx, task).forEach { (id, _) -> ctx.contentResolver.delete(Uri.withAppendedPath(REMINDERS, id.toString()), null, null) }
        if (ms > 0) ctx.contentResolver.insert(REMINDERS, ContentValues().apply {
            put("task_id", task); put("type", "date_time"); put("trigger_at", ms)
        }) ?: throw ActionException("Tasks.org didn't save the reminder")
    }

    /**
     * The "when due" reminder (owner: a reminder when due, by default): Tasks.org's relative_due type with no offset, so it
     * follows the due date when that moves, and a day-only task reminds at Tasks.org's own due-day time.
     */
    private fun ensureDueReminder(ctx: Context, task: Long) {
        var has = false
        ctx.contentResolver.query(REMINDERS.buildUpon().appendQueryParameter("task_id", task.toString())
            .appendQueryParameter("type", "relative_due").build(), null, null, null, null)?.use { has = it.count > 0 }
        if (!has) ctx.contentResolver.insert(REMINDERS, ContentValues().apply {
            put("task_id", task); put("type", "relative_due"); put("offset_ms", 0L)
        })
    }

    /** "YYYY-MM-DDTHH:MM" (a day alone = 9:00) → ms; empty = not given (null); "none" = 0. */
    private fun reminderMs(s: String?): Long? {
        val t = s?.trim().orEmpty()
        if (t.isEmpty()) return null
        if (t.lowercase() == "none") return 0L
        val (ms, allDay) = parseDate(t)
        return if (allDay) ms + 9 * 3_600_000L else ms
    }

    private fun lists(ctx: Context): List<TaskList> {
        val out = mutableListOf<TaskList>()
        ctx.contentResolver.query(LISTS.buildUpon().appendQueryParameter("limit", "1000").build(), null, null, null, null)?.use { c ->
            val id = c.getColumnIndex("_id"); val title = c.getColumnIndex("title"); val access = c.getColumnIndex("access")
            while (c.moveToNext()) out += TaskList(c.getLong(id), if (title >= 0) c.getString(title).orEmpty() else "",
                access < 0 || c.getString(access) != "read_only")
        }
        return out
    }

    /** A list by the name said (exact, else a part of it). */
    private fun namedList(ctx: Context, n: String, writable: Boolean): TaskList {
        val all = lists(ctx).filter { !writable || it.writable }
        return all.firstOrNull { norm(it.title) == norm(n) } ?: all.firstOrNull { norm(it.title).contains(norm(n)) }
            ?: throw ActionException("no list called \"$n\" (lists: ${all.joinToString { it.title }})")
    }

    private fun given(s: String?) = s?.trim()?.takeIf { it.isNotEmpty() && it.lowercase() !in setOf("none", "all", "any") }

    /**
     * The list a new task goes to (owner: "it saved my tasks in a different calendar"): the list named, else the one
     * picked in Settings, else the writable list holding most open tasks, else Tasks.org's default.
     */
    private fun listFor(ctx: Context, named: String?): TaskList? {
        given(named)?.let { return namedList(ctx, it, writable = true) }
        val all = lists(ctx).filter { it.writable }
        defaultList(ctx).takeIf { it != 0L }?.let { id -> all.firstOrNull { it.id == id }?.let { return it } }
        val open = all(ctx).filter { !it.done }.groupingBy { it.listId }.eachCount()
        return all.filter { (open[it.id] ?: 0) > 0 }.maxByOrNull { open[it.id] ?: 0 }
    }

    /**
     * Every task (up to 1000), read by column name. Tasks.org gives 0, not null, for "no due date" / "not completed"
     * (owner: all 16 tasks read as done, due 1970). Searching is done here: its own search is a regular expression.
     */
    private fun all(ctx: Context): List<Row> {
        val uri = TASKS.buildUpon().appendQueryParameter("sort", "due").appendQueryParameter("limit", "1000").build()
        val rows = mutableListOf<Row>()
        ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
            fun col(n: String) = c.getColumnIndex(n)
            val id = col("_id"); val title = col("title"); val notes = col("notes"); val due = col("due_date")
            val allDay = col("due_all_day"); val prio = col("priority"); val done = col("completed_at"); val list = col("list_id")
            fun long(i: Int) = if (i < 0 || c.isNull(i)) 0L else c.getLong(i)
            while (c.moveToNext()) {
                val d = long(due)
                rows += Row(long(id), if (title >= 0) c.getString(title).orEmpty() else "",
                    if (notes >= 0) c.getString(notes)?.takeIf { it.isNotBlank() } else null,
                    if (d > 0) fmt(d, allDay >= 0 && long(allDay) != 0L) else null,
                    if (prio >= 0) c.getString(prio) ?: "none" else "none", long(done) > 0, long(list))
            }
        } ?: throw ActionException("Tasks.org didn't answer (is it installed and up to date?)")
        return rows
    }

    private fun norm(s: String) = s.lowercase().filter { it.isLetterOrDigit() || it == ' ' }.replace(Regex(" +"), " ").trim()

    private fun matches(r: Row, q: String): Boolean {
        val words = norm(q).split(' ').filter { it.isNotEmpty() }
        val hay = norm(r.title + " " + (r.notes ?: ""))
        return words.all { it in hay }
    }

    private fun Row.map() = buildMap<String, Any?> {
        put("id", id); put("title", title)
        notes?.let { put("notes", it.take(300)) }
        due?.let { put("due", it) }
        if (priority != "none") put("priority", priority)
        put("done", done)
    }

    /** A task by its id or by its title (a part of it); several matches → which one ([nowDone]: prefer tasks in that state). */
    private fun resolve(ctx: Context, which: String, nowDone: Boolean? = null, list: String? = null): Row {
        // Every list unless one is named (owner: search and edit in all lists by default).
        val rows = given(list)?.let { n -> val l = namedList(ctx, n, writable = false); all(ctx).filter { it.listId == l.id } } ?: all(ctx)
        which.trim().toLongOrNull()?.let { id -> rows.firstOrNull { it.id == id }?.let { return it } }
        val exact = rows.filter { norm(it.title) == norm(which) }
        var pool = exact.ifEmpty { rows.filter { matches(it, which) } }
        if (pool.size > 1 && nowDone != null) pool = pool.filter { it.done == nowDone }.ifEmpty { pool }
        if (pool.size > 1) pool.filter { !it.done }.takeIf { it.size == 1 }?.let { pool = it }
        return when {
            pool.isEmpty() -> throw ActionException("no task matches \"$which\"")
            pool.size == 1 -> pool[0]
            else -> throw ActionException("several tasks match \"$which\": ${pool.take(6).joinToString { "\"${it.title}\"" }}. Which one?")
        }
    }

    private suspend fun change(ctx: Context, row: Row, v: ContentValues) = withContext(Dispatchers.IO) {
        val n = ctx.contentResolver.update(Uri.withAppendedPath(TASKS, row.id.toString()), v, null, null)
        if (n == 0) throw ActionException("Tasks.org didn't change \"${row.title}\" (a read-only list?)")
    }

    fun actions(ctx: Context) = mapOf(
        // title, notes?, due? ("YYYY-MM-DD" all day, or "YYYY-MM-DDTHH:MM"), priority? (high / medium / low / none)
        "createtask" to act { a ->
            val v = ContentValues().apply { fill(a, creating = true) }
            if (!v.containsKey("title")) throw ActionException("missing argument \"title\"")
            val list = withContext(Dispatchers.IO) { listFor(ctx, a.strOrNull("list")) }
            list?.let { v.put("list_id", it.id) }
            val uri = withContext(Dispatchers.IO) { ctx.contentResolver.insert(TASKS, v) } ?: throw ActionException("Tasks.org didn't save it")
            val id = uri.lastPathSegment?.toLongOrNull()
            // A reminder when due (owner: by default), plus one at another time if that was said.
            val remind = reminderMs(a.strOrNull("reminder"))
            if (id != null) withContext(Dispatchers.IO) {
                if (v.containsKey("due_date")) ensureDueReminder(ctx, id)
                if (remind != null && remind > 0) setReminder(ctx, id, remind)
            }
            result("created" to v.getAsString("title"), "id" to id, "list" to (list?.title ?: "Tasks.org's default list"),
                "reminder" to remind?.takeIf { it > 0 }?.let { fmt(it, false) })
        },
        // task (its title or a part of it), list? (owner: "it cannot delete"; "if I call it by name, delete it": no popup).
        "deletetask" to act { a ->
            val row = withContext(Dispatchers.IO) { resolve(ctx, a.str("task"), list = a.strOrNull("list")) }
            val n = withContext(Dispatchers.IO) { ctx.contentResolver.delete(Uri.withAppendedPath(TASKS, row.id.toString()), null, null) }
            if (n == 0) throw ActionException("Tasks.org didn't delete \"${row.title}\" (a read-only list?)")
            result("deleted" to row.title)
        },
        // The lists (owner: "can it check which lists are available?"), with their open tasks and where new ones go.
        "viewlists" to act { _ ->
            val (lists, rows) = withContext(Dispatchers.IO) { lists(ctx) to all(ctx) }
            val target = withContext(Dispatchers.IO) { listFor(ctx, null) }
            result("lists" to lists.map { l -> buildMap<String, Any?> {
                put("name", l.title); put("open", rows.count { it.listId == l.id && !it.done })
                if (!l.writable) put("read_only", true)
                if (l.id == target?.id) put("new_tasks_go_here", true)
            } })
        },
        // search? (words in the title or notes), done? (false = open ones, the default; true = finished; "all"), limit?
        "viewtasks" to act { a ->
            val done = when (a.strOrNull("done")?.trim()?.lowercase()) { null, "", "false" -> false; "true" -> true; else -> null }
            val q = a.strOrNull("search")?.trim().orEmpty()
            val only = withContext(Dispatchers.IO) { given(a.strOrNull("list"))?.let { namedList(ctx, it, writable = false) } }
            val rows = withContext(Dispatchers.IO) { all(ctx) }.filter { only == null || it.listId == only.id }
            val names = withContext(Dispatchers.IO) { lists(ctx) }.associate { it.id to it.title }
            val hits = rows.filter { (done == null || it.done == done) && (q.isEmpty() || matches(it, q)) }
            result("tasks" to hits.take(a.intOr("limit", 30).coerceIn(1, 100)).map { r -> r.map() + ("list" to names[r.listId]) }, "total" to hits.size,
                "open" to rows.count { !it.done }, "finished" to rows.count { it.done })
        },
        // task (its title, a part of it, or its id), list? (only that list), then what changes: title?, notes?, due? ("none" clears),
        // priority?, move_to? (another list), done?
        "edittask" to act { a ->
            val v = ContentValues().apply { fill(a, creating = false) }
            given(a.strOrNull("move_to"))?.let { n -> v.put("list_id", withContext(Dispatchers.IO) { namedList(ctx, n, writable = true) }.id) }
            val remind = reminderMs(a.strOrNull("reminder"))
            if (v.size() == 0 && remind == null) throw ActionException("nothing to change: give title, notes, due, reminder, priority, move_to or done")
            val row = withContext(Dispatchers.IO) { resolve(ctx, a.str("task"), list = a.strOrNull("list")) }
            if (v.size() > 0) change(ctx, row, v)
            // A due date set → the "when due" reminder too (it follows the date); a reminder time said replaces the timed ones.
            if (v.getAsLong("due_date") != null) withContext(Dispatchers.IO) { ensureDueReminder(ctx, row.id) }
            val moved = remind
            if (moved != null) withContext(Dispatchers.IO) { setReminder(ctx, row.id, moved) }
            result("changed" to row.title, "id" to row.id, "fields" to (v.keySet().sorted() + listOfNotNull(if (moved != null) "reminder" else null)),
                "reminder" to moved?.takeIf { it > 0 }?.let { fmt(it, false) })
        },
        // task (its title or a part of it); done? true (default) = finished, false = open again (owner: by its name)
        "completetask" to act { a ->
            val done = a.strOrNull("done")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.let { it != "false" && it != "no" } ?: true
            val row = withContext(Dispatchers.IO) { resolve(ctx, a.str("task"), nowDone = !done, list = a.strOrNull("list")) }
            if (row.done == done) return@act result("task" to row.title, "done" to done, "already" to true)
            change(ctx, row, ContentValues().apply { if (done) put("completed_at", System.currentTimeMillis()) else putNull("completed_at") })
            result("task" to row.title, "done" to done)
        },
    )
}
