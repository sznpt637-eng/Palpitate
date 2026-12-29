package cn.seventzs.agent

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import dev.xiaoman.api.*
import dev.xiaoman.llm.OpenAiCompatibleClient
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.io.InterruptedIOException
import java.io.IOException
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

const val OFFICIAL = "https://api.openai.com/v1"
const val BUPT_URL = "https://myai.bupt.edu.cn/llm-gw/v1"
const val BUPT_MODEL = "deepseek-v4-flash"
val network = OkHttpClient.Builder().callTimeout(15, TimeUnit.SECONDS)
    .readTimeout(15, TimeUnit.SECONDS).retryOnConnectionFailure(false)
    .followRedirects(false).followSslRedirects(false).build()

enum class Source(val title: String) {
    AUTO("优先小米，失败后用 Open-Meteo"), LOCAL("仅小米天气"), OPEN("Open-Meteo"), AMAP("高德天气")
}

data class Settings(
    val url: String = BUPT_URL, val model: String = BUPT_MODEL,
    val token: String = "", val amapKey: String = "",
    val weather: Boolean = true, val alarm: Boolean = true, val douyin: Boolean = true,
    val source: Source = Source.AUTO,
    val visionUrl: String = OFFICIAL, val visionModel: String = "gpt-5.4-mini",
    val visionToken: String = "", val chatMemory:Boolean=false
) {
    override fun toString() = "Settings(已隐藏)"
    val isBupt get() = url.trimEnd('/') == BUPT_URL
    val usesBuptDeepSeek get() = isBupt && model == BUPT_MODEL
    fun withEndpoint(address: String): Settings {
        val target = address.trim()
        return copy(url=target, token=if (url.trimEnd('/') == target.trimEnd('/')) token else "")
    }
    fun useBupt() = withEndpoint(BUPT_URL).copy(model=BUPT_MODEL)
    fun withVisionEndpoint(address:String) = copy(visionUrl=address.trim(),
        visionToken=if(visionUrl.trimEnd('/')==address.trim().trimEnd('/')) visionToken else "")
    fun containsKey(input:String) = listOf(token,amapKey,visionToken).any { it.isNotBlank() && it in input }
    fun validate(): String? {
        val base = url.toHttpUrlOrNull()
        return when {
            base == null || !base.isHttps || base.query != null || base.fragment != null ||
                base.username.isNotEmpty() || base.password.isNotEmpty() -> "请填写 HTTPS 服务地址，例如 $BUPT_URL"
            model.isBlank() -> "请填写模型名"
            token.any { it.code !in 33..126 } -> "请检查模型密钥是否有空格或换行"
            visionToken.isNotEmpty() && (visionModel.isBlank() || visionToken.any { it.code !in 33..126 } ||
                visionUrl.toHttpUrlOrNull()?.let { it.isHttps && it.query==null && it.fragment==null &&
                    it.username.isEmpty() && it.password.isEmpty() } != true) -> "请检查视觉模型、密钥与 HTTPS 地址"
            else -> null
        }
    }
    fun client(route: Boolean = false) = OpenAiCompatibleClient(
        ModelConfig(ModelRole.CHAT, url, model, token, timeoutSeconds = modelTimeoutSeconds(route)), network,
        gatewayTools = usesBuptDeepSeek
    )
}

class Vault(context: Context) {
    private val prefs = context.getSharedPreferences("private", Context.MODE_PRIVATE)
    private val alias = "agent.settings.v1"
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }
    fun read(): Settings {
        val raw = prefs.getString("state", null) ?: return Settings()
        val bytes = Base64.decode(raw, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
        val j = JSONObject(String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8))
        return Settings(j.getString("url"), j.getString("model"), j.getString("token"),
            j.getString("amap"), j.getBoolean("weather"), j.getBoolean("alarm"),
            j.getBoolean("douyin"), Source.valueOf(j.getString("source")),
            j.optString("visionUrl",OFFICIAL),j.optString("visionModel","gpt-5.4-mini"),
            j.optString("visionToken",""),j.optBoolean("chatMemory",false))
    }
    private fun persist(editor: android.content.SharedPreferences.Editor) = editor.commit()
    fun save(s: Settings) {
        val payload = JSONObject().put("url", s.url).put("model", s.model).put("token", s.token)
            .put("amap", s.amapKey).put("weather", s.weather).put("alarm", s.alarm)
            .put("douyin", s.douyin).put("source", s.source.name)
            .put("visionUrl",s.visionUrl).put("visionModel",s.visionModel)
            .put("visionToken",s.visionToken).put("chatMemory",s.chatMemory).toString()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val value = Base64.encodeToString(cipher.iv + cipher.doFinal(payload.toByteArray()), Base64.NO_WRAP)
        // Keep commit's Boolean result so a failed save is reported to the user.
        val editor = prefs.edit()
        check(persist(editor.putString("state", value)))
    }
}

class Problem(val hint: String, val interruptedRead: Boolean = false) : Exception()
internal fun modelTimeoutSeconds(route: Boolean) = if (route) 45L else 15L

internal fun Throwable.isRequestTimeout() = this is InterruptedIOException ||
    cause is InterruptedIOException || this is kotlinx.coroutines.TimeoutCancellationException

fun failure(e: Throwable): String = when {
    e is Problem -> e.hint
    e.isRequestTimeout() -> "请求超时，请检查网络后重试。"
    e is LlmException -> when (e.statusCode) {
        200 -> when (e.responseIssue) {
            LlmException.ResponseIssue.MULTIPLE_TOOL_CALLS ->
                "模型同时请求了多个工具，本轮均未执行。助手每次只能核对一项操作。可手动重试或换用支持逐项调用的模型。"
            LlmException.ResponseIssue.MALFORMED_TOOL_CALL ->
                "模型返回的工具请求格式不完整，本轮未执行。请核对模型是否支持工具调用。"
            null -> "无法读取模型返回的聊天内容。请核对模型和接口是否匹配。"
        }
        401 -> "模型密钥无效，请到设置中修改。"
        403 -> "当前账号或网络无权使用这个模型。"
        404 -> "找不到服务或模型，请检查地址和模型名。"
        429 -> "请求受限，请检查 API 额度或稍后重试。"
        400 -> "模型拒绝了请求，请检查是否支持工具调用。"
        null -> "无法连接模型服务，请检查网络与服务地址。"
        else -> "模型响应异常（HTTP ${e.statusCode}）。"
    }
    e is IOException -> "无法连接天气服务，请检查网络或切换来源。"
    else -> "数据格式异常，无法继续，请重试。"
}
