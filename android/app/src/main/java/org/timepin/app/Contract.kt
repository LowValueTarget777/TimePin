package org.timepin.app

import android.app.Application
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

class TimePin : Application() {
    private var night = 0

    override fun onConfigurationChanged(config: android.content.res.Configuration) {
        super.onConfigurationChanged(config)
        val mode = config.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK
        if (mode == night) return
        night = mode
        Store.io.execute {
            for ((id,kind) in Widgets.installed(this)) {
                if (Backdrops.resolve(this,id).mode == "system") Widgets.render(this,id,kind == "month")
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        night = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK
        if (Reminders.enabled(this)) Reminders.watch(this)
        Contract.defs =
            assets.open("schema.json").bufferedReader().use {
                JSONObject(it.readText()).getJSONObject("\$defs")
            }
    }
}

object Contract {
    lateinit var defs: JSONObject
    private val patterns = java.util.concurrent.ConcurrentHashMap<String, Regex>()

    fun command(c: JSONObject) = check(defs.getJSONObject("op." + c.getString("op")), c)

    fun check(s: JSONObject, v: Any) {
        if (s.has("\$ref")) {
            check(defs.getJSONObject(s.getString("\$ref").substringAfterLast('/')), v)
        }
        if (v is JSONObject) {
            require(s.array("required").strings().all(v::has))
            s.optJSONObject("dependentRequired")?.let { dependencies ->
                for (property in dependencies.keys()) {
                    if (v.has(property)) require(dependencies.getJSONArray(property).strings().all(v::has))
                }
            }
        }
        fun matches(shape: JSONObject) = runCatching { check(shape, v) }.isSuccess
        s.optJSONArray("oneOf")?.let { alternatives ->
            require(alternatives.objects().count(::matches) == 1)
        }
        s.optJSONArray("anyOf")?.let { alternatives -> require(alternatives.objects().any(::matches)) }
        fun sameValue(choice: Any): Boolean =
            if (choice is Number && v is Number) choice.toDouble() == v.toDouble() else choice == v
        if (s.has("const")) require(sameValue(s.get("const")))
        s.optJSONArray("enum")?.let { options ->
            require((0 until options.length()).any { i -> sameValue(options.get(i)) })
        }
        when (s.optString("type")) {
            "object" -> {
                require(v is JSONObject)
                val props = s.optJSONObject("properties")
                for (k in v.keys()) {
                    val field = props?.optJSONObject(k)
                    if (field != null) check(field, v.get(k))
                    else require(s.optBoolean("additionalProperties", true))
                }
            }
            "array" -> {
                require(
                    v is JSONArray &&
                        v.length() in s.optInt("minItems", 0)..s.optInt("maxItems", Int.MAX_VALUE)
                )
                val seen = mutableSetOf<String>()
                for (i in 0 until v.length()) {
                    val x = v.get(i)
                    check(s.getJSONObject("items"), x)
                    if (s.optBoolean("uniqueItems")) require(seen.add(canonical(x)))
                }
            }
            "string" -> {
                require(
                    v is String &&
                        v.codePointCount(0, v.length) in
                            s.optInt("minLength", 0)..s.optInt("maxLength", Int.MAX_VALUE)
                )
                if (s.has("pattern"))
                    require(
                        patterns
                            .getOrPut(s.getString("pattern")) { Regex(s.getString("pattern")) }
                            .containsMatchIn(v)
                    )
            }
            "integer" -> {
                require(
                    v is Number &&
                        v.toDouble() == v.toLong().toDouble() &&
                        v.toLong() in
                            s.optLong("minimum", Long.MIN_VALUE)..s.optLong(
                                    "maximum",
                                    Long.MAX_VALUE,
                                )
                )
            }
            "boolean" -> require(v is Boolean)
        }
    }
}

fun hash(vararg parts: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(parts.joinToString("\u0000").toByteArray())
        .joinToString("") { "%02x".format(it) }

fun result(code: String = "ok", vararg fields: Pair<String, Any?>) = obj("code" to code, *fields)

fun requireOk(r: JSONObject): JSONObject {
    check(r.optString("code", "ok") == "ok") { r.optString("detail", r.optString("code")) }
    return r
}
