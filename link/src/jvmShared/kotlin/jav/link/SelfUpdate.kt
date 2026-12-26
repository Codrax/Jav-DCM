package jav.link

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * `--update` for the packaged CLI programs (the proxy, the knowledge server; owner): the latest GitHub release of
 * [repo] ("Codrax/Jav-CAP"), if newer than [current], replaces the app folder (the one holding bin/ and lib/).
 * Private repos need a token: GH_TOKEN / GITHUB_TOKEN, else `gh auth token`. Returns what to print; throws on failure.
 */
object SelfUpdate {
    fun run(repo: String, current: String, say: (String) -> Unit = ::println) {
        val launcher = System.getProperty("jpackage.app-path")
            ?: throw IllegalStateException("only the packaged release updates itself (run from a checkout: git pull)")
        val app = File(launcher).canonicalFile.parentFile.parentFile   // <app>/bin/<launcher>
        val token = System.getenv("GH_TOKEN")?.takeIf { it.isNotBlank() } ?: System.getenv("GITHUB_TOKEN")?.takeIf { it.isNotBlank() }
            ?: runCatching {
                val p = ProcessBuilder("gh", "auth", "token").redirectErrorStream(true).start()
                p.inputStream.bufferedReader().readText().trim().takeIf { p.waitFor() == 0 && it.isNotEmpty() }
            }.getOrNull()

        say("Checking $repo for a newer release (this is $current)…")
        val (code, body) = get("https://api.github.com/repos/$repo/releases/latest", token)
        if (code == 404) throw IllegalStateException(
            if (token == null) "no release found: $repo is private, so set GH_TOKEN (a token that can read it) or sign in with gh"
            else "no release found in $repo (or the token can't read it)")
        if (code != 200) throw IllegalStateException("GitHub answered $code: ${body.take(200)}")
        val rel = Json.parseToJsonElement(body).jsonObject
        val tag = rel["tag_name"]?.jsonPrimitive?.content.orEmpty()
        if (!newer(tag, current)) { say("Up to date ($current; latest is ${tag.ifEmpty { "?" }})."); return }

        val os = System.getProperty("os.name").lowercase().let { if ("win" in it) "windows" else if ("mac" in it) "mac" else "linux" }
        val asset = rel["assets"]?.jsonArray?.map { it.jsonObject }?.firstOrNull {
            val n = it.str("name"); os in n && n.endsWith(".tar.gz")
        } ?: throw IllegalStateException("release $tag has no $os .tar.gz")
        say("Downloading ${asset.str("name")} (${asset.str("size").toLongOrNull()?.div(1_048_576) ?: "?"} MB)…")

        val stage = File(app.parentFile, ".${app.name}-update").also { it.deleteRecursively(); it.mkdirs() }
        try {
            val tgz = File(stage, "release.tar.gz")
            download(asset.str("url"), token, tgz)
            val tar = ProcessBuilder("tar", "-xzf", tgz.path, "-C", stage.path).redirectErrorStream(true).start()
            val out = tar.inputStream.bufferedReader().readText()
            if (tar.waitFor() != 0) throw IllegalStateException("unpacking failed: ${out.take(300)}")
            val fresh = stage.listFiles()?.firstOrNull { File(it, "bin").isDirectory && File(it, "lib").isDirectory }
                ?: throw IllegalStateException("the download has no app folder in it")
            val old = File(app.parentFile, ".${app.name}-old").also { it.deleteRecursively() }
            if (!app.renameTo(old)) throw IllegalStateException("can't move ${app.path} aside (permissions?)")
            if (!fresh.renameTo(app)) { old.renameTo(app); throw IllegalStateException("can't put the new version in ${app.path}") }
            old.deleteRecursively()   // the running program keeps its open files; it's only gone from disk
            File(app, "bin").listFiles()?.forEach { it.setExecutable(true) }
            say("Updated $current → ${tag.removePrefix("v")} in ${app.path}. Restart it to run the new version.")
        } finally {
            stage.deleteRecursively()
        }
    }

    /** "v0.1.10" vs "0.1.9": numeric parts compared in order. */
    fun newer(tag: String, current: String): Boolean {
        fun parts(v: String) = v.removePrefix("v").split('.', '-').map { it.toIntOrNull() ?: 0 }
        val a = parts(tag); val b = parts(current)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }; val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.content.orEmpty()

    private fun open(url: String, token: String?, accept: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false   // the asset redirects to storage that refuses our Authorization header
            connectTimeout = 15_000; readTimeout = 60_000
            setRequestProperty("Accept", accept)
            setRequestProperty("User-Agent", "Jav-updater")
            if (token != null && URL(url).host == "api.github.com") setRequestProperty("Authorization", "Bearer $token")
        }

    private fun get(url: String, token: String?): Pair<Int, String> {
        val c = open(url, token, "application/vnd.github+json")
        val code = c.responseCode
        val text = (if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.readText().orEmpty()
        return code to text
    }

    private fun download(url: String, token: String?, to: File) {
        var u = url
        repeat(5) {
            val c = open(u, token, "application/octet-stream")
            when (val code = c.responseCode) {
                in 300..399 -> { u = c.getHeaderField("Location") ?: throw IllegalStateException("redirect without a location"); c.disconnect() }
                200 -> { c.inputStream.use { i -> to.outputStream().use { i.copyTo(it, 1 shl 16) } }; return }
                else -> throw IllegalStateException("download failed: HTTP $code")
            }
        }
        throw IllegalStateException("too many redirects")
    }
}
