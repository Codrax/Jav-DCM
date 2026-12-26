package jav.dcm.android

import android.content.ContentProviderOperation
import android.content.ContentUris
import android.content.Context
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Event
import android.provider.ContactsContract.CommonDataKinds.Note
import android.provider.ContactsContract.CommonDataKinds.Organization
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.ContactsContract.Data
import android.provider.ContactsContract.RawContacts
import jav.dcm.ActionException
import jav.dcm.act
import jav.dcm.intOr
import jav.dcm.result
import jav.dcm.str
import jav.dcm.strOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

/**
 * The phone's contacts (owner: "like calendar": lists to pick where new ones go, find / search, create, edit, delete).
 * Capability `contacts`: viewlists, viewcontacts, createcontact (Ask), editcontact (Ask), deletecontact (off by default).
 * A list is an account the phone syncs contacts with (Google, Samsung, DAVx5…) or "Phone" (on this phone only).
 * Several values (phones, emails) are given as "a, b"; "none" clears a field.
 */
object PhoneContacts {
    data class Book(val name: String?, val type: String?) {
        val label get() = name?.takeIf { it.isNotBlank() } ?: "Phone"
        val key get() = "${name.orEmpty()}|${type.orEmpty()}"
    }
    private data class Person(val id: Long, val name: String, val raws: List<Pair<Long, Book>>)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("dcm_contacts", Context.MODE_PRIVATE)
    /** The list new contacts go to (owner: picked in Javy's Settings); "" = the one with the most contacts. */
    fun defaultList(ctx: Context): String = prefs(ctx).getString("default", "").orEmpty()
    fun setDefaultList(ctx: Context, key: String) = prefs(ctx).edit().putString("default", key).apply()

    /** Every list (account) with how many contacts it holds, the biggest first. */
    fun lists(ctx: Context): List<Pair<Book, Int>> {
        val n = linkedMapOf<Book, Int>()
        ctx.contentResolver.query(RawContacts.CONTENT_URI, arrayOf(RawContacts.ACCOUNT_NAME, RawContacts.ACCOUNT_TYPE),
            "${RawContacts.DELETED} = 0", null, null)?.use { c ->
            while (c.moveToNext()) { val b = Book(c.getString(0), c.getString(1)); n[b] = (n[b] ?: 0) + 1 }
        }
        // Accounts with nothing in them yet can still take contacts.
        runCatching {
            android.accounts.AccountManager.get(ctx).accounts.forEach { a ->
                val b = Book(a.name, a.type)
                if (b !in n && ctx.contentResolver.query(ContactsContract.Settings.CONTENT_URI, arrayOf(ContactsContract.Settings.ACCOUNT_NAME),
                        "${ContactsContract.Settings.ACCOUNT_NAME} = ? AND ${ContactsContract.Settings.ACCOUNT_TYPE} = ?", arrayOf(a.name, a.type), null)
                        ?.use { it.count > 0 } == true) n[b] = 0
            }
        }
        if (n.keys.none { it.name == null }) n[Book(null, null)] = 0
        return n.entries.sortedByDescending { it.value }.map { it.key to it.value }
    }

    private fun norm(s: String) = s.lowercase().filter { it.isLetterOrDigit() || it == ' ' }.replace(Regex(" +"), " ").trim()
    private fun given(s: String?) = s?.trim()?.takeIf { it.isNotEmpty() && it.lowercase() !in setOf("all", "any") }

    private fun namedList(ctx: Context, n: String): Book {
        val all = lists(ctx).map { it.first }
        val w = norm(n)
        if (w in setOf("phone", "this phone", "device", "local")) return all.firstOrNull { it.name == null } ?: Book(null, null)
        return all.firstOrNull { norm(it.label) == w } ?: all.firstOrNull { norm(it.label).contains(w) }
            ?: all.firstOrNull { norm(it.type.orEmpty()).contains(w) }
            ?: throw ActionException("no contacts list called \"$n\" (lists: ${all.joinToString { it.label }})")
    }

    /** Where a new contact goes: the one named, else the one picked in Settings, else the biggest list. */
    private fun listFor(ctx: Context, named: String?): Book {
        given(named)?.let { return namedList(ctx, it) }
        val all = lists(ctx)
        defaultList(ctx).takeIf { it.isNotEmpty() }?.let { k -> all.firstOrNull { it.first.key == k }?.let { return it.first } }
        return all.firstOrNull()?.first ?: Book(null, null)
    }

    private fun people(ctx: Context): List<Person> {
        val raws = mutableMapOf<Long, MutableList<Pair<Long, Book>>>()
        ctx.contentResolver.query(RawContacts.CONTENT_URI, arrayOf(RawContacts._ID, RawContacts.CONTACT_ID, RawContacts.ACCOUNT_NAME, RawContacts.ACCOUNT_TYPE),
            "${RawContacts.DELETED} = 0", null, null)?.use { c ->
            while (c.moveToNext()) raws.getOrPut(c.getLong(1)) { mutableListOf() } += c.getLong(0) to Book(c.getString(2), c.getString(3))
        }
        val out = mutableListOf<Person>()
        ctx.contentResolver.query(ContactsContract.Contacts.CONTENT_URI, arrayOf(ContactsContract.Contacts._ID, ContactsContract.Contacts.DISPLAY_NAME_PRIMARY),
            null, null, "${ContactsContract.Contacts.DISPLAY_NAME_PRIMARY} COLLATE NOCASE ASC")?.use { c ->
            while (c.moveToNext()) out += Person(c.getLong(0), c.getString(1).orEmpty(), raws[c.getLong(0)].orEmpty())
        } ?: throw ActionException("the contacts didn't answer")
        return out
    }

    /** mimetype → values of one contact's rows (all its raw contacts). */
    private fun details(ctx: Context, contact: Long): Map<String, List<Pair<String, Int>>> {
        val out = mutableMapOf<String, MutableList<Pair<String, Int>>>()
        ctx.contentResolver.query(Data.CONTENT_URI, arrayOf(Data.MIMETYPE, Data.DATA1, Data.DATA2), "${Data.CONTACT_ID} = ?", arrayOf(contact.toString()), null)?.use { c ->
            while (c.moveToNext()) { val v = c.getString(1)?.trim().orEmpty(); if (v.isNotEmpty()) out.getOrPut(c.getString(0)) { mutableListOf() } += v to (if (c.isNull(2)) 0 else c.getInt(2)) }
        }
        return out
    }

    private fun Person.map(ctx: Context): Map<String, Any?> = buildMap {
        val d = details(ctx, id)
        put("name", name)
        d[Phone.CONTENT_ITEM_TYPE]?.distinctBy { digits(it.first) }?.map { (n, t) -> "$n (${phoneType(t)})" }?.let { put("phones", it) }
        d[Email.CONTENT_ITEM_TYPE]?.map { it.first }?.distinct()?.let { put("emails", it) }
        d[Organization.CONTENT_ITEM_TYPE]?.firstOrNull()?.let { put("organization", it.first) }
        d[Event.CONTENT_ITEM_TYPE]?.firstOrNull { it.second == Event.TYPE_BIRTHDAY }?.let { put("birthday", it.first) }
        d[Note.CONTENT_ITEM_TYPE]?.firstOrNull()?.let { put("notes", it.first.take(300)) }
        put("lists", raws.map { it.second.label }.distinct())
    }

    private fun phoneType(t: Int) = when (t) { Phone.TYPE_MOBILE -> "mobile"; Phone.TYPE_HOME -> "home"; Phone.TYPE_WORK -> "work"; else -> "other" }
    private fun digits(s: String) = s.filter { it.isDigit() || it == '+' }
    private fun many(s: String?) = s?.split(Regex("[,;]| and ")).orEmpty().map { it.trim() }.filter { it.isNotEmpty() && it.lowercase() != "none" }

    private fun matches(ctx: Context, p: Person, q: String): Boolean {
        val words = norm(q).split(' ').filter { it.isNotEmpty() }
        if (words.all { it in norm(p.name) }) return true
        val d = details(ctx, p.id).values.flatten().joinToString(" ") { it.first }
        val qd = digits(q)
        return words.all { it in norm(d) } || (qd.length >= 4 && d.split(' ').any { digits(it).contains(qd) })
    }

    /** A contact by name (or a part of it): an exact name wins, else the only one that matches. */
    private fun resolve(ctx: Context, who: String, list: String?): Person {
        val only = given(list)?.let { namedList(ctx, it) }
        val all = people(ctx).filter { only == null || it.raws.any { r -> r.second == only } }
        val w = norm(who)
        val exact = all.filter { norm(it.name) == w }
        val pool = exact.ifEmpty { all.filter { p -> w.split(' ').all { it in norm(p.name) } } }
        return when {
            pool.isEmpty() -> throw ActionException("no contact called \"$who\"")
            pool.size > 1 && exact.size != 1 -> throw ActionException("several contacts match \"$who\": ${pool.take(6).joinToString { it.name }}. Which one?")
            else -> pool.first()
        }
    }

    private fun row(raw: Long?, back: Int?, mime: String) = ContentProviderOperation.newInsert(Data.CONTENT_URI).apply {
        if (raw != null) withValue(Data.RAW_CONTACT_ID, raw) else withValueBackReference(Data.RAW_CONTACT_ID, back!!)
        withValue(Data.MIMETYPE, mime)
    }

    /** Insert rows for the fields given in [a] (create, or edit adding). */
    private fun ArrayList<ContentProviderOperation>.fields(a: JsonObject, raw: Long?, back: Int?, phones: List<String>, emails: List<String>) {
        phones.forEach { add(row(raw, back, Phone.CONTENT_ITEM_TYPE).withValue(Phone.NUMBER, it).withValue(Phone.TYPE, Phone.TYPE_MOBILE).build()) }
        emails.forEach { add(row(raw, back, Email.CONTENT_ITEM_TYPE).withValue(Email.ADDRESS, it).withValue(Email.TYPE, Email.TYPE_HOME).build()) }
        a.strOrNull("organization")?.trim()?.takeIf { it.isNotEmpty() && it != "none" }?.let { add(row(raw, back, Organization.CONTENT_ITEM_TYPE).withValue(Organization.COMPANY, it).build()) }
        a.strOrNull("notes")?.trim()?.takeIf { it.isNotEmpty() && it != "none" }?.let { add(row(raw, back, Note.CONTENT_ITEM_TYPE).withValue(Note.NOTE, it).build()) }
        a.strOrNull("birthday")?.trim()?.takeIf { it.isNotEmpty() && it != "none" }?.let {
            add(row(raw, back, Event.CONTENT_ITEM_TYPE).withValue(Event.START_DATE, it).withValue(Event.TYPE, Event.TYPE_BIRTHDAY).build())
        }
    }

    private fun deleteRows(raw: Long, mime: String, where: String? = null, arg: String? = null) =
        ContentProviderOperation.newDelete(Data.CONTENT_URI).withSelection("${Data.RAW_CONTACT_ID} = ? AND ${Data.MIMETYPE} = ?" + (where?.let { " AND $it" } ?: ""),
            listOfNotNull(raw.toString(), mime, arg).toTypedArray()).build()

    fun actions(ctx: Context) = mapOf(
        "viewlists" to act { _ ->
            val (all, target) = withContext(Dispatchers.IO) { lists(ctx) to listFor(ctx, null) }
            result("lists" to all.map { (b, n) -> buildMap<String, Any?> {
                put("name", b.label); b.type?.let { put("kind", it.substringAfterLast('.')) }; put("contacts", n)
                if (b == target) put("new_contacts_go_here", true)
            } })
        },
        // search? (a name, number, email or company; empty = everyone), list?, limit?
        "viewcontacts" to act { a ->
            val q = a.strOrNull("search")?.trim().orEmpty()
            val out = withContext(Dispatchers.IO) {
                val only = given(a.strOrNull("list"))?.let { namedList(ctx, it) }
                val hits = people(ctx).filter { (only == null || it.raws.any { r -> r.second == only }) && (q.isEmpty() || matches(ctx, it, q)) }
                hits.size to hits.take(a.intOr("limit", if (q.isEmpty()) 30 else 15).coerceIn(1, 200)).map { it.map(ctx) }
            }
            result("contacts" to out.second, "total" to out.first)
        },
        // name, phone? ("a, b"), email?, organization?, notes?, birthday? (YYYY-MM-DD), list?
        "createcontact" to act { a ->
            val name = a.str("name").trim().ifEmpty { throw ActionException("missing argument \"name\"") }
            val book = withContext(Dispatchers.IO) { listFor(ctx, a.strOrNull("list")) }
            val ops = arrayListOf(ContentProviderOperation.newInsert(RawContacts.CONTENT_URI)
                .withValue(RawContacts.ACCOUNT_NAME, book.name).withValue(RawContacts.ACCOUNT_TYPE, book.type).build())
            ops += row(null, 0, StructuredName.CONTENT_ITEM_TYPE).withValue(StructuredName.DISPLAY_NAME, name).build()
            val phones = many(a.strOrNull("phone")); val emails = many(a.strOrNull("email"))
            ops.fields(a, null, 0, phones, emails)
            withContext(Dispatchers.IO) { ctx.contentResolver.applyBatch(ContactsContract.AUTHORITY, ops) }
            result("created" to name, "list" to book.label, "phones" to phones, "emails" to emails)
        },
        // contact (the name), list? (only there), then what changes: name?, phone? / email? (replace all; "none" clears),
        // add_phone?, remove_phone?, add_email?, remove_email?, organization?, notes?, birthday?
        "editcontact" to act { a ->
            val (p, changed) = withContext(Dispatchers.IO) {
                val p = resolve(ctx, a.str("contact"), a.strOrNull("list"))
                val only = given(a.strOrNull("list"))?.let { namedList(ctx, it) }
                val raw = (p.raws.firstOrNull { only == null || it.second == only } ?: p.raws.firstOrNull())?.first
                    ?: throw ActionException("\"${p.name}\" can't be changed here")
                val ops = arrayListOf<ContentProviderOperation>()
                val changed = mutableListOf<String>()
                fun has(k: String) = a.strOrNull(k)?.trim()?.isNotEmpty() == true
                if (has("name")) { ops += deleteRows(raw, StructuredName.CONTENT_ITEM_TYPE)
                    ops += row(raw, null, StructuredName.CONTENT_ITEM_TYPE).withValue(StructuredName.DISPLAY_NAME, a.str("name").trim()).build(); changed += "name" }
                for ((key, mime, col) in listOf(Triple("phone", Phone.CONTENT_ITEM_TYPE, Phone.NUMBER), Triple("email", Email.CONTENT_ITEM_TYPE, Email.ADDRESS))) {
                    if (has(key)) { p.raws.forEach { ops += deleteRows(it.first, mime) }; changed += "${key}s" }
                    many(a.strOrNull("remove_$key")).forEach { v ->
                        p.raws.forEach { r -> ops += deleteRows(r.first, mime, "$col = ?", v) }
                        if (key == "phone") details(ctx, p.id)[mime].orEmpty().filter { digits(it.first) == digits(v) && it.first != v }
                            .forEach { (n, _) -> p.raws.forEach { r -> ops += deleteRows(r.first, mime, "$col = ?", n) } }
                        changed += "removed $v"
                    }
                }
                for ((key, mime) in listOf("organization" to Organization.CONTENT_ITEM_TYPE, "notes" to Note.CONTENT_ITEM_TYPE, "birthday" to Event.CONTENT_ITEM_TYPE))
                    if (has(key)) { p.raws.forEach { ops += deleteRows(it.first, mime) }; changed += key }
                val addPhones = many(a.strOrNull("phone")) + many(a.strOrNull("add_phone"))
                val addEmails = many(a.strOrNull("email")) + many(a.strOrNull("add_email"))
                ops.fields(a, raw, null, addPhones, addEmails)
                if (addPhones.isNotEmpty() && !has("phone")) changed += "added ${addPhones.joinToString()}"
                if (addEmails.isNotEmpty() && !has("email")) changed += "added ${addEmails.joinToString()}"
                if (ops.isEmpty()) throw ActionException("nothing to change: give name, phone, email, add_/remove_phone, add_/remove_email, organization, notes or birthday")
                ctx.contentResolver.applyBatch(ContactsContract.AUTHORITY, ops)
                p to changed
            }
            result("changed" to p.name, "what" to changed)
        },
        // contact (the name), list? (only from there; else the whole contact everywhere)
        "deletecontact" to act { a ->
            val name = withContext(Dispatchers.IO) {
                val p = resolve(ctx, a.str("contact"), a.strOrNull("list"))
                val only = given(a.strOrNull("list"))?.let { namedList(ctx, it) }
                val n = if (only == null) ctx.contentResolver.delete(ContentUris.withAppendedId(ContactsContract.Contacts.CONTENT_URI, p.id), null, null)
                    else p.raws.filter { it.second == only }.sumOf { ctx.contentResolver.delete(ContentUris.withAppendedId(RawContacts.CONTENT_URI, it.first), null, null) }
                if (n == 0) throw ActionException("the contacts didn't delete \"${p.name}\"")
                p.name
            }
            result("deleted" to name)
        },
    )
}
