package jav.dcm.android

import android.content.ContentProviderOperation
import android.content.ContentUris
import android.content.Context
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Event
import android.provider.ContactsContract.CommonDataKinds.Im
import android.provider.ContactsContract.CommonDataKinds.Nickname
import android.provider.ContactsContract.CommonDataKinds.Note
import android.provider.ContactsContract.CommonDataKinds.Organization
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.Relation
import android.provider.ContactsContract.CommonDataKinds.StructuredPostal
import android.provider.ContactsContract.CommonDataKinds.Website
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

    /** Names compared the forgiving way (owner: case, spaces, symbols, accents, "&" / "and" don't matter): jav.dcm.SearchText. */
    private fun norm(s: String) = jav.dcm.SearchText.key(s)
    private fun given(s: String?) = s?.trim()?.takeIf { it.isNotEmpty() && it.lowercase() !in setOf("all", "any") }

    private fun namedList(ctx: Context, n: String): Book {
        val all = lists(ctx).map { it.first }
        val w = norm(n)
        if (w in setOf("phone", "thisphone", "device", "local")) return all.firstOrNull { it.name == null } ?: Book(null, null)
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

    /** One data row: [v] = DATA1 (the number, address, name …), [type] = DATA2, [label] = DATA3 (a custom type's name), [d4] = DATA4 (job title). */
    private data class Field(val v: String, val type: Int, val label: String?, val d4: String?)

    /** mimetype → one contact's rows (all its raw contacts). */
    private fun details(ctx: Context, contact: Long): Map<String, List<Field>> =
        rows(ctx, Data.CONTENT_URI, "${Data.CONTACT_ID} = ?", arrayOf(contact.toString()))

    private fun rows(ctx: Context, uri: android.net.Uri, where: String?, args: Array<String>?): Map<String, List<Field>> {
        val out = mutableMapOf<String, MutableList<Field>>()
        ctx.contentResolver.query(uri, arrayOf(Data.MIMETYPE, Data.DATA1, Data.DATA2, Data.DATA3, Data.DATA4), where, args, null)?.use { c ->
            while (c.moveToNext()) {
                val v = c.getString(1)?.trim().orEmpty()
                if (v.isNotEmpty()) out.getOrPut(c.getString(0) ?: continue) { mutableListOf() } +=
                    Field(v, if (c.isNull(2)) 0 else c.getInt(2), c.getString(3)?.trim()?.takeIf { it.isNotEmpty() }, c.getString(4)?.trim()?.takeIf { it.isNotEmpty() })
            }
        }
        return out
    }

    /**
     * Everything a contact holds (owner: "info like email, multiple phones, birthdays, relations between each other and
     * such"): phones and emails with their labels, company and job title, nickname, birthday and other dates, addresses,
     * relations ("mother: Maria Pop"), websites, chat handles, notes. Empty fields are left out.
     */
    private fun Person.map(ctx: Context): Map<String, Any?> = buildMap {
        val d = details(ctx, id)
        fun list(key: String, mime: String, f: (Field) -> String?) =
            d[mime]?.mapNotNull(f)?.distinct()?.takeIf { it.isNotEmpty() }?.let { put(key, it) }
        put("name", name)
        d[Nickname.CONTENT_ITEM_TYPE]?.firstOrNull()?.let { put("nickname", it.v) }
        d[Phone.CONTENT_ITEM_TYPE]?.distinctBy { digits(it.v) }?.map { "${it.v} (${phoneType(it)})" }?.let { put("phones", it) }
        list("emails", Email.CONTENT_ITEM_TYPE) { f -> emailType(f)?.let { "${f.v} ($it)" } ?: f.v }
        d[Organization.CONTENT_ITEM_TYPE]?.firstOrNull()?.let { o -> put("organization", o.v); o.d4?.let { put("job_title", it) } }
            ?: d[Organization.CONTENT_ITEM_TYPE]?.firstNotNullOfOrNull { it.d4 }?.let { put("job_title", it) }
        d[Event.CONTENT_ITEM_TYPE]?.firstOrNull { it.type == Event.TYPE_BIRTHDAY }?.let { put("birthday", it.v) }
        list("dates", Event.CONTENT_ITEM_TYPE) { f -> if (f.type == Event.TYPE_BIRTHDAY) null else "${eventType(f)}: ${f.v}" }
        list("addresses", StructuredPostal.CONTENT_ITEM_TYPE) { f -> "${postalType(f)}: ${f.v.replace('\n', ',').replace(Regex(",\\s*"), ", ")}" }
        list("relations", Relation.CONTENT_ITEM_TYPE) { f -> "${relationType(f)}: ${f.v}" }
        list("websites", Website.CONTENT_ITEM_TYPE) { it.v }
        list("chat", Im.CONTENT_ITEM_TYPE) { it.v }
        d[Note.CONTENT_ITEM_TYPE]?.firstOrNull()?.let { put("notes", it.v.take(300)) }
        put("lists", raws.map { it.second.label }.distinct())
    }

    private fun phoneType(f: Field) = when (f.type) {
        Phone.TYPE_MOBILE -> "mobile"; Phone.TYPE_HOME -> "home"; Phone.TYPE_WORK -> "work"; Phone.TYPE_WORK_MOBILE -> "work mobile"
        Phone.TYPE_MAIN -> "main"; Phone.TYPE_COMPANY_MAIN -> "company"; Phone.TYPE_FAX_WORK, Phone.TYPE_FAX_HOME, Phone.TYPE_OTHER_FAX -> "fax"
        Phone.TYPE_PAGER, Phone.TYPE_WORK_PAGER -> "pager"; Phone.TYPE_CAR -> "car"; Phone.TYPE_ASSISTANT -> "assistant"
        Phone.TYPE_CUSTOM -> f.label ?: "other"; else -> "other"
    }
    private fun emailType(f: Field) = when (f.type) {
        Email.TYPE_HOME -> "home"; Email.TYPE_WORK -> "work"; Email.TYPE_MOBILE -> "mobile"; Email.TYPE_CUSTOM -> f.label; else -> null
    }
    private fun eventType(f: Field) = when (f.type) { Event.TYPE_ANNIVERSARY -> "anniversary"; Event.TYPE_CUSTOM -> f.label ?: "date"; else -> f.label ?: "date" }
    private fun postalType(f: Field) = when (f.type) { StructuredPostal.TYPE_HOME -> "home"; StructuredPostal.TYPE_WORK -> "work"; StructuredPostal.TYPE_CUSTOM -> f.label ?: "other"; else -> "other" }
    private fun relationType(f: Field) = when (f.type) {
        Relation.TYPE_ASSISTANT -> "assistant"; Relation.TYPE_BROTHER -> "brother"; Relation.TYPE_CHILD -> "child"
        Relation.TYPE_DOMESTIC_PARTNER -> "domestic partner"; Relation.TYPE_FATHER -> "father"; Relation.TYPE_FRIEND -> "friend"
        Relation.TYPE_MANAGER -> "manager"; Relation.TYPE_MOTHER -> "mother"; Relation.TYPE_PARENT -> "parent"; Relation.TYPE_PARTNER -> "partner"
        Relation.TYPE_REFERRED_BY -> "referred by"; Relation.TYPE_RELATIVE -> "relative"; Relation.TYPE_SISTER -> "sister"; Relation.TYPE_SPOUSE -> "spouse"
        else -> f.label?.let { jav.dcm.Relations.label(it) } ?: "related"
    }

    /**
     * The people [phrase] means when it's a relation ("my mom", "my wife", "boss"; null when it isn't one): the relations
     * on the owner's own card (the phone's "Me" profile) that fit, else contacts whose nickname or name is that word ("Mom").
     */
    private fun byRelation(ctx: Context, phrase: String): List<Person>? {
        if (jav.dcm.Relations.kinds(phrase) == null) return null
        val all = people(ctx)
        val mine = runCatching {
            rows(ctx, android.net.Uri.withAppendedPath(ContactsContract.Profile.CONTENT_URI, ContactsContract.Contacts.Data.CONTENT_DIRECTORY), null, null)
        }.getOrNull()?.get(Relation.CONTENT_ITEM_TYPE).orEmpty()
            .filter { jav.dcm.Relations.fits(phrase, relationType(it)) || (it.label != null && jav.dcm.Relations.fits(phrase, it.label)) }
        val named = mine.flatMap { r -> all.filter { jav.dcm.SearchText.same(it.name, r.v) }.ifEmpty { all.filter { jav.dcm.SearchText.matches(it.name, r.v) } } }
        if (named.isNotEmpty()) return named.distinctBy { it.id }
        val word = jav.dcm.SearchText.words(phrase).filter { it != "my" }.joinToString(" ")
        return all.filter { p -> jav.dcm.SearchText.same(p.name, word) ||
            details(ctx, p.id)[Nickname.CONTENT_ITEM_TYPE].orEmpty().any { jav.dcm.SearchText.same(it.v, word) || jav.dcm.Relations.fits(phrase, it.v) } }
    }

    /** Names of the people a relation phrase means ("my mom" → ["Maria Pop"]); null when [phrase] isn't a relation. */
    fun relationNames(ctx: Context, phrase: String): List<String>? = byRelation(ctx, phrase)?.map { it.name }
    private fun digits(s: String) = s.filter { it.isDigit() || it == '+' }
    private fun many(s: String?) = s?.split(Regex("[,;]| and ")).orEmpty().map { it.trim() }.filter { it.isNotEmpty() && it.lowercase() != "none" }

    private fun matches(ctx: Context, p: Person, q: String): Boolean {
        if (jav.dcm.SearchText.matches(p.name, q)) return true
        val d = details(ctx, p.id).values.flatten().joinToString(" ") { it.v + (it.d4?.let { t -> " $t" } ?: "") }
        val qd = digits(q)
        return jav.dcm.SearchText.matches(d, q) || (qd.length >= 4 && d.split(' ').any { digits(it).contains(qd) })
    }

    /** A contact by name (or a part of it): an exact name wins, else the only one that matches. */
    private fun resolve(ctx: Context, who: String, list: String?): Person {
        val only = given(list)?.let { namedList(ctx, it) }
        val all = people(ctx).filter { only == null || it.raws.any { r -> r.second == only } }
        val w = norm(who)
        val exact = all.filter { norm(it.name) == w }
        val pool = exact.ifEmpty { byRelation(ctx, who)?.filter { r -> all.any { it.id == r.id } }.orEmpty() }
            .ifEmpty { all.filter { p -> jav.dcm.SearchText.matches(p.name, who) } }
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
                // "my mom", "my boss": the people the owner's own card names (else ones nicknamed so), before plain words.
                val related = q.takeIf { it.isNotEmpty() }?.let { byRelation(ctx, it) }?.takeIf { it.isNotEmpty() }
                val hits = (related ?: people(ctx).filter { q.isEmpty() || matches(ctx, it, q) }).filter { only == null || it.raws.any { r -> r.second == only } }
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
                        if (key == "phone") details(ctx, p.id)[mime].orEmpty().filter { digits(it.v) == digits(v) && it.v != v }
                            .forEach { f -> p.raws.forEach { r -> ops += deleteRows(r.first, mime, "$col = ?", f.v) } }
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
