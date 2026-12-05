package ro.iliuta.tesybalcony

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.eclipse.paho.client.mqttv3.MqttClient
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import org.json.JSONObject
import java.util.UUID
import java.util.Properties
import java.util.concurrent.TimeUnit

class TesyCloudException(message: String) : Exception(message)

data class TesyDevice(
    val mac: String,
    val name: String,
    val model: String,
    val modelType: String,
    val token: String,
    val currentTempC: Double?,
    val statusOn: Boolean?,
    val raw: JSONObject
)

/**
 * MyTESY cloud adapter based on the community-described v4 protocol.
 * It is intentionally isolated so the protocol can be changed after testing
 * against the exact CN 052 device. No credentials or device tokens are logged.
 */
class TesyCloudClient(private val credentials: TesyCredentials) {
    private val appId = UUID.randomUUID().toString().replace("-", "").take(16)
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    /** Key names only (never values such as token, MAC or email), safe to paste when debugging. */
    var lastDiagnostics: String = ""
        private set

    suspend fun getDevices(): List<TesyDevice> = withContext(Dispatchers.IO) {
        val url = "https://ad.mytesy.com/rest/get-my-devices".toHttpUrl().newBuilder()
            .addQueryParameter("userID", credentials.userId)
            .addQueryParameter("userEmail", credentials.email)
            .addQueryParameter("userPass", credentials.password)
            .addQueryParameter("lang", "en")
            .build()
        val request = Request.Builder()
            .url(url)
            .header("Origin", "https://v4.mytesy.com")
            .header("Referer", "https://v4.mytesy.com/")
            .header("Accept", "application/json, text/plain, */*")
            .get()
            .build()
        val response = try { http.newCall(request).execute() }
        catch (ignored: Exception) { throw TesyCloudException("Nu pot contacta MyTESY. Verifică internetul.") }
        response.use { r ->
            if (r.code == 401 || r.code == 403) throw TesyCloudException("MyTESY a respins datele contului. Verifică emailul și parola (iar dacă ai completat user ID-ul, și acesta).")
            if (!r.isSuccessful) throw TesyCloudException("MyTESY a returnat eroarea HTTP ${r.code}.")
            val body = r.body?.string() ?: throw TesyCloudException("Răspuns MyTESY gol.")
            val root = try { JSONObject(body) } catch (ignored: Exception) { throw TesyCloudException("Răspuns MyTESY invalid.") }
            if (root.has("error") && root.length() == 1) {
                val detail = root.opt("error")?.toString().orEmpty().take(200)
                throw TesyCloudException("MyTESY a refuzat cererea (error=$detail). Detalii tehnice:\n" + probeLogin())
            }
            if (root.optString("error") == "1") throw TesyCloudException("Datele contului MyTESY nu au fost acceptate.")
            val devices = mutableListOf<TesyDevice>()
            val notes = mutableListOf<String>()
            fun names(o: JSONObject): String {
                val k = o.keys(); val l = mutableListOf<String>()
                while (k.hasNext()) l += k.next()
                return l.joinToString(",")
            }
            notes += "răspuns: " + names(root).take(200)
            val keys = root.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val item = root.optJSONObject(key) ?: continue
                val state = item.optJSONObject("state")
                if (state == null) {
                    notes += "obiect fără state: " + names(item).take(200)
                    continue
                }
                val missing = listOf("status", "temp", "current_temp").filter { !state.has(it) }
                val type = (item.optString("type") + " " + item.optString("device_type")).lowercase()
                if (missing.isNotEmpty() || type.contains("boiler") || type.contains("water")) {
                    notes += "respins: lipsă=" + missing.joinToString(",") + " tip=" + type.trim() +
                        " model_type=" + item.optString("model_type") + " cheiItem=" + names(item).take(200) +
                        " cheiState=" + names(state).take(200)
                    continue
                }
                val mac = item.optString("mac", key).trim()
                val normalMac = normaliseMac(mac)
                if (normalMac.isBlank()) continue
                val model = item.optString("model")
                val token = item.optString("token")
                val temp = state.optString("current_temp").toDoubleOrNull()
                    ?.takeIf { it.isFinite() && it in -40.0..60.0 }
                val status = state.optString("status").lowercase()
                val on = when (status) {
                    "on", "1", "true" -> true
                    "off", "0", "false" -> false
                    else -> null
                }
                val name = item.optString("deviceName").takeIf { it.isNotBlank() }
                    ?: "TESY ${item.optString("model_type", model)}"
                devices += TesyDevice(mac, name, model, item.optString("model_type"), token, temp, on, item)
            }
            lastDiagnostics = notes.joinToString("\n").take(1500)
            devices
        }
    }

    private fun describe(o: JSONObject, depth: Int): String {
        val k = o.keys(); val parts = mutableListOf<String>()
        while (k.hasNext()) {
            val key = k.next()
            val v = o.opt(key)
            parts += when {
                v is JSONObject && depth < 2 -> "$key{" + describe(v, depth + 1) + "}"
                Regex("(?i)user.?id|^uid$").containsMatchIn(key) && v != null && v !is JSONObject -> "$key=" + v.toString().take(40)
                else -> key
            }
        }
        return parts.joinToString(",").take(600)
    }

    /** Debug helper: key names of the old-app login reply (values only for user-id keys). */
    private fun probeLogin(): String = try {
        val json = JSONObject()
            .put("email", credentials.email).put("password", credentials.password)
            .put("userID", credentials.userId)
            .put("userEmail", credentials.email).put("userPass", credentials.password)
            .put("lang", "en")
        val req = Request.Builder()
            .url("https://ad.mytesy.com/rest/old-app-login")
            .header("Origin", "https://v4.mytesy.com")
            .header("Referer", "https://v4.mytesy.com/")
            .post(json.toString().toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).execute().use { r ->
            val text = r.body?.string().orEmpty()
            val parsed = try { JSONObject(text) } catch (ignored: Exception) { null }
            if (parsed == null) "login HTTP ${r.code}, răspuns non-JSON (${text.length} caractere)"
            else "login HTTP ${r.code}: " + describe(parsed, 0)
        }
    } catch (ignored: Exception) { "login: indisponibil" }

    suspend fun setPower(device: TesyDevice, on: Boolean) =
        sendCommand(device, "onOff", JSONObject().put("status", if (on) "on" else "off"))

    /** Target temperature on the heater itself (whole degrees, as the heater's display uses). */
    suspend fun setTemp(device: TesyDevice, celsius: Int) =
        sendCommand(device, "setTemp", JSONObject().put("temp", celsius))

    private suspend fun sendCommand(device: TesyDevice, command: String, body: JSONObject) = withContext(Dispatchers.IO) {
        // The topic must use the MAC exactly as MyTESY reports it (the broker is case-sensitive).
        val topicMac = device.mac.trim()
        if (topicMac.isBlank() || device.model.isBlank() || device.token.isBlank() ||
            listOf(topicMac, device.model, device.token).any { it.any { ch -> ch == '/' || ch == '#' || ch == '+' || ch == '\u0000' || ch.isWhitespace() } }) {
            throw TesyCloudException("Convectorul nu a furnizat datele necesare controlului.")
        }
        val mqtt = MqttClient("wss://mqtt.tesy.com:8083/", "tesy_android_$appId", MemoryPersistence())
        try {
            val options = MqttConnectOptions().apply {
                userName = "client1"
                password = "123".toCharArray()
                isCleanSession = true
                mqttVersion = MqttConnectOptions.MQTT_VERSION_3_1_1
                connectionTimeout = 10
                keepAliveInterval = 20
                isAutomaticReconnect = false
                customWebSocketHeaders = Properties().apply {
                    setProperty("Origin", "https://v4.mytesy.com")
                    setProperty("Referer", "https://v4.mytesy.com/")
                }
            }
            mqtt.connect(options)
            val topic = "v1/$topicMac/request/${device.model}/${device.token}/$command"
            val payload = JSONObject().put("app_id", appId)
            val keys = body.keys()
            while (keys.hasNext()) { val k = keys.next(); payload.put(k, body.get(k)) }
            val message = MqttMessage(payload.toString().toByteArray(Charsets.UTF_8)).apply {
                qos = 0
                isRetained = false
            }
            mqtt.publish(topic, message)
        } catch (ignored: Exception) {
            throw TesyCloudException("Nu am putut trimite comanda către TESY.")
        } finally {
            try { if (mqtt.isConnected) mqtt.disconnect() } catch (ignored: Exception) { }
            try { mqtt.close() } catch (ignored: Exception) { }
        }
    }

    companion object {
        private val SENSITIVE_KEY = Regex("(?i)mac|token|ssid|wifi|pass|mail|user|key|serial|(^|_)ip($|_)|(^|_)id($|_)")

        /** Primitive values of the reported state, without anything identifying (MAC, token, Wi-Fi, account). */
        fun describeState(raw: JSONObject): String {
            val state = raw.optJSONObject("state") ?: return "fără câmpul state"
            val parts = mutableListOf<String>()
            val keys = state.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = state.opt(key)
                if (value == null || value is JSONObject || value is org.json.JSONArray) {
                    parts += key
                } else if (SENSITIVE_KEY.containsMatchIn(key)) {
                    continue
                } else {
                    parts += "$key=" + value.toString().take(16)
                }
            }
            return parts.joinToString(", ").take(500)
        }
        /** Shape of the MAC used in the topic (no values), for the on-device log. */
        fun describeMac(mac: String): String {
            val m = mac.trim()
            val case = when {
                m.none { it.isLetter() } -> "fără litere"
                m == m.lowercase() -> "litere mici"
                m == m.uppercase() -> "litere mari"
                else -> "litere mixte"
            }
            return "${m.length} caractere, $case, ${if (m.contains(':')) "cu" else "fără"} ':'"
        }

        fun normaliseMac(value: String): String {
            val normal = value.replace(":", "").replace("-", "").uppercase()
            return normal.takeIf { it.matches(Regex("[0-9A-F]{12}")) } ?: ""
        }
    }
}
