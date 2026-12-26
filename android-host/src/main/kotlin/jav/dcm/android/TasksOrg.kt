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
        runCatching { return LocalDate.parse(t).atStartOfDay(zone).toInstant().toEpochMilli() to true }
        runCatching { return LocalDateTime.parse(if (t.count { it == ':' } == 1) "$t:00" else t).atZone(zone).toInstant().toEpochMilli() to false }
        throw ActionException("can't read the date \"$s\": use YYYY-MM-DD or YYYY-MM-DDTHH:MM")
    }

    private fun ContentValues.fill(a: JsonObject, creating: Boolean) {
        a.strOrNull("title")?.trim()?.takeIf { it.isNotEmpty() }?.let { put("title", it) }
        // Empty = not given (the brain's grammar always sends every key); "none" clears.
        a.strOrNull("notes")?.trim()?.takeIf { it.isNotEmpty() }?.let { put("notes", if (it == "none") "" else it) }
        a.strOrNull("priority")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.let {
            if (it !in PRIORITIES) throw ActionException("priority is one of high, medium, low, none")
            put("priority", it)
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
    private data class TaskList(val id: Long, val title: String, val writable: Boolean)

    private val LISTS: Uri = Uri.parse("content://org.tasks.api/v0/lists")

    private fun lists(ctx: Context): List<TaskList> {
        val out = mutableListOf<TaskList>()
        ctx.contentResolver.query(LISTS.buildUpon().appendQueryParameter("limit", "1000").build(), null, null, null, null)?.use { c ->
            val id = c.getColumnIndex("_id"); val title = c.getColumnIndex("title"); val access = c.getColumnIndex("access")
            while (c.moveToNext()) out += TaskList(c.getLong(id), if (title >= 0) c.getString(title).orEmpty() else "",
                access < 0 || c.getString(access) != "read_only")
        }
        return out
    }

    /**
     * The list a new task goes to (owner: "it said it succeeded, but I don't see a task": Tasks.org's default list wasn't
     * the one in use): the list named, else the writable list holding most open tasks, else Tasks.org's default.
     */
    private fun listFor(ctx: Context, named: String?): TaskList? {
        val all = lists(ctx).filter { it.writable }
        named?.trim()?.takeIf { it.isNotEmpty() && it != "none" }?.let { n ->
            return all.firstOrNull { norm(it.title) == norm(n) } ?: all.firstOrNull { norm(it.title).contains(norm(n)) }
                ?: throw ActionException("no list called \"$n\" (lists: ${all.joinToString { it.title }})")
        }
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
    private fun resolve(ctx: Context, which: String, nowDone: Boolean? = null): Row {
        val rows = all(ctx)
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
            result("created" to v.getAsString("title"), "id" to uri.lastPathSegment?.toLongOrNull(), "list" to (list?.title ?: "Tasks.org's default list"))
        },
        // search? (words in the title or notes), done? (false = open ones, the default; true = finished; "all"), limit?
        "viewtasks" to act { a ->
            val done = when (a.strOrNull("done")?.trim()?.lowercase()) { null, "", "false" -> false; "true" -> true; else -> null }
            val q = a.strOrNull("search")?.trim().orEmpty()
            val rows = withContext(Dispatchers.IO) { all(ctx) }
            val names = withContext(Dispatchers.IO) { lists(ctx) }.associate { it.id to it.title }
            val hits = rows.filter { (done == null || it.done == done) && (q.isEmpty() || matches(it, q)) }
            result("tasks" to hits.take(a.intOr("limit", 30).coerceIn(1, 100)).map { r -> r.map() + ("list" to names[r.listId]) }, "total" to hits.size,
                "open" to rows.count { !it.done }, "finished" to rows.count { it.done })
        },
        // task (its title, a part of it, or its id), then what changes: title?, notes?, due? ("none" clears), priority?, done?
        "edittask" to act { a ->
            val v = ContentValues().apply { fill(a, creating = false) }
            a.strOrNull("list")?.trim()?.takeIf { it.isNotEmpty() }?.let { n -> withContext(Dispatchers.IO) { listFor(ctx, n) }?.let { v.put("list_id", it.id) } }
            if (v.size() == 0) throw ActionException("nothing to change: give title, notes, due, priority, list or done")
            val row = withContext(Dispatchers.IO) { resolve(ctx, a.str("task")) }
            change(ctx, row, v)
            result("changed" to row.title, "id" to row.id, "fields" to v.keySet().sorted())
        },
        // task (its title or a part of it); done? true (default) = finished, false = open again (owner: by its name)
        "completetask" to act { a ->
            val done = a.strOrNull("done")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.let { it != "false" && it != "no" } ?: true
            val row = withContext(Dispatchers.IO) { resolve(ctx, a.str("task"), nowDone = !done) }
            if (row.done == done) return@act result("task" to row.title, "done" to done, "already" to true)
            change(ctx, row, ContentValues().apply { if (done) put("completed_at", System.currentTimeMillis()) else putNull("completed_at") })
            result("task" to row.title, "done" to done)
        },
    )
}
