package kr.ac.kongju.knupick

import io.ktor.client.HttpClient
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import io.ktor.http.parameters
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.IOException
import java.net.URI
import java.util.Base64

internal class LearningXCredential(val token: String) {
    private val validity = runCatching {
        val payload = Base64.getUrlDecoder().decode(token.split('.')[1]).toString(Charsets.UTF_8)
        val claims = Json.parseToJsonElement(payload).jsonObject
        val expiresAt = claims["exp"]?.jsonPrimitive?.longOrNull ?: return@runCatching null
        expiresAt to claims["iat"]?.jsonPrimitive?.longOrNull
    }.getOrNull()

    fun remainingSeconds(): Long? = validity?.first?.minus(System.currentTimeMillis() / 1000)

    fun lifetimeSeconds(): Long? = validity?.let { (expiresAt, issuedAt) ->
        issuedAt?.let { expiresAt - it }?.takeIf { it > 0 }
    }

    fun isReusable() = (remainingSeconds() ?: 0) > 60
}

internal interface LearningXCredentialStore {
    fun launchLock(courseId: Int): Mutex
    fun read(courseId: Int): LearningXCredential?
    fun save(courseId: Int, credential: LearningXCredential)
    fun discard(courseId: Int, rejected: LearningXCredential)
}

/** Submits the school's own signed LTI form over HTTP, without a browser cookie jar. */
internal suspend fun launchLearningX(client: HttpClient, signedUrl: URI): LearningXCredential {
    val html = try {
        val launch = client.get(signedUrl.toString())
        if (!launch.status.isSuccess()) throw LmsFetchFailed(launch.status.value)
        launch.bodyAsText()
    } catch (_: IOException) {
        // HTTP failures can include the one-time verifier URL in their message.
        throw IllegalArgumentException("학교의 LearningX 실행 페이지에 연결하지 못했습니다.")
    }
    val form = signedLearningXForm(signedUrl, html)
    val response = client.submitForm(form.action.toString(), parameters {
        for ((name, value) in form.fields) append(name, value)
    })
    val token = response.headers.getAll(HttpHeaders.SetCookie).orEmpty()
        .firstNotNullOfOrNull { learningXToken(it.substringBefore(';')) }
    if (token != null && (response.status.isSuccess() || response.status.value in 300..399)) {
        return LearningXCredential(token)
    }
    if (!response.status.isSuccess()) throw LmsFetchFailed(response.status.value)
    throw LmsSessionExpired()
}

private val learningXTokenFormat = Regex("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+")
private fun learningXToken(cookie: String): String? = cookie.trim().takeIf { it.startsWith("xn_api_token=") }
    ?.substringAfter('=')?.trim('"')?.takeIf { it.length <= 8192 && learningXTokenFormat.matches(it) }

private class SignedLearningXForm(val action: URI, val fields: List<Pair<String, String>>)

private val formTag = Regex("""<form\b([^>]*)>(.*?)</form\s*>""",
    setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
private val inputTag = Regex("""<input\b([^>]*)>""", RegexOption.IGNORE_CASE)
private val attribute = Regex("""([\w-]+)\s*=\s*(?:"([^"]*)"|'([^']*)')""")
private val htmlEntity = Regex("""&(?:amp|lt|gt|quot|apos|#[0-9]+|#[xX][0-9a-fA-F]+);""")

private fun signedLearningXForm(launch: URI, html: String): SignedLearningXForm =
    formTag.findAll(html).firstNotNullOfOrNull { form ->
        val attributes = attributes(form.groupValues[1])
        if (!attributes["method"].equals("post", ignoreCase = true)) return@firstNotNullOfOrNull null
        val fields = inputTag.findAll(form.groupValues[2]).mapNotNull { tag ->
            val input = attributes(tag.groupValues[1])
            if (!input["type"].equals("hidden", ignoreCase = true)) return@mapNotNull null
            input["name"]?.takeIf { it.isNotBlank() }?.let { it to input["value"].orEmpty() }
        }.toList()
        if (fields.none { (name, value) -> name == "oauth_signature" && value.isNotEmpty() }) {
            return@firstNotNullOfOrNull null
        }
        val action = attributes["action"]?.let { runCatching { launch.resolve(it).normalize() }.getOrNull() }
        require(action != null && action.scheme == "https" && action.host == launch.host &&
            action.port in listOf(-1, 443) && action.rawUserInfo == null && action.rawFragment == null &&
            action.path.startsWith("/learningx/")) { "학교의 LearningX 실행 주소를 확인하지 못했습니다." }
        SignedLearningXForm(action, fields)
    } ?: throw LmsSessionExpired()

private fun attributes(html: String): Map<String, String> = attribute.findAll(html).associate {
    it.groupValues[1].lowercase() to decodeHtml((it.groups[2] ?: it.groups[3])?.value.orEmpty())
}

private fun decodeHtml(value: String): String = htmlEntity.replace(value) { entity ->
    val name = entity.value.substring(1, entity.value.length - 1)
    when (name) {
        "amp" -> "&"
        "lt" -> "<"
        "gt" -> ">"
        "quot" -> "\""
        "apos" -> "'"
        else -> {
            val code = if (name.startsWith("#x", ignoreCase = true)) name.substring(2).toIntOrNull(16)
                else name.substring(1).toIntOrNull()
            code?.takeIf(Character::isValidCodePoint)?.let { String(Character.toChars(it)) } ?: entity.value
        }
    }
}
