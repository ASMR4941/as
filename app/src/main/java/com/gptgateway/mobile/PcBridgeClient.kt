package com.gptgateway.mobile

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class PcBridgeStatus(val status:String,val pairedDevices:Int,val pendingApprovals:Int)

object PcBridgeStore {
    private const val PREFS="pc_bridge"
    private const val BASE_URL="base_url"
    private const val TOKEN="pc_bridge_bearer"

    fun baseUrl(context:Context)=context.getSharedPreferences(PREFS,Context.MODE_PRIVATE)
        .getString(BASE_URL,"").orEmpty()
    fun token(context:Context)=SecretStore.getSecret(context,TOKEN).orEmpty()
    fun save(context:Context,url:String,token:String) {
        context.getSharedPreferences(PREFS,Context.MODE_PRIVATE).edit().putString(BASE_URL,url.trim().trimEnd('/')).apply()
        SecretStore.putSecret(context,TOKEN,token)
    }
    fun disconnect(context:Context) {
        SecretStore.removeSecret(context,TOKEN)
    }

    suspend fun pair(context:Context,baseUrl:String,code:String):String=withContext(Dispatchers.IO) {
        val root=validate(baseUrl)
        val connection=URL("$root/pair").openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects=false
            connection.requestMethod="POST"
            connection.connectTimeout=12000
            connection.readTimeout=15000
            connection.doOutput=true
            connection.setRequestProperty("Content-Type","application/json")
            val payload=JSONObject().put("code",code.trim()).put("deviceName","GPT Gateway Android")
                .toString().toByteArray(Charsets.UTF_8)
            connection.setFixedLengthStreamingMode(payload.size)
            connection.outputStream.use { it.write(payload) }
            val status=connection.responseCode
            val body=(if(status in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            if(status !in 200..299) throw IllegalStateException("设备配对失败（HTTP $status）：${safeMessage(body)}")
            JSONObject(body).optString("accessToken").takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("Bridge 没有返回设备访问令牌。")
        } finally { connection.disconnect() }
    }

    suspend fun status(context:Context,baseUrl:String):PcBridgeStatus=withContext(Dispatchers.IO) {
        val root=validate(baseUrl)
        val bearer=token(context).takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("尚未配对 PC Bridge。")
        val connection=URL("$root/v1/status").openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects=false
            connection.requestMethod="GET"
            connection.connectTimeout=10000
            connection.readTimeout=12000
            connection.setRequestProperty("Authorization","Bearer $bearer")
            val status=connection.responseCode
            val body=(if(status in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            if(status !in 200..299) throw IllegalStateException("PC Bridge 连接失败（HTTP $status）：${safeMessage(body)}")
            val json=JSONObject(body)
            PcBridgeStatus(json.optString("status","unknown"),json.optInt("pairedDevices"),json.optInt("pendingApprovals"))
        } finally { connection.disconnect() }
    }

    private fun validate(value:String):String {
        val normalized=value.trim().trimEnd('/')
        val uri=try { java.net.URI(normalized) } catch (_:Exception) { throw IllegalArgumentException("PC Bridge 地址格式不正确。") }
        val host=uri.host?.lowercase().orEmpty()
        val secure=uri.scheme.equals("https",true)
        val local=uri.scheme.equals("http",true) && host in setOf("localhost","127.0.0.1","::1")
        require(host.isNotBlank() && (secure || local)) { "远程 PC Bridge 必须使用 HTTPS；仅允许本机回环地址使用 HTTP。" }
        require(uri.userInfo==null && uri.query==null && uri.fragment==null) { "PC Bridge 地址不能包含用户名、密码、查询参数或片段。" }
        return normalized
    }

    private fun safeMessage(body:String):String=try {
        JSONObject(body).optString("error").takeIf { it.isNotBlank() }
            ?: JSONObject(body).optJSONObject("error")?.optString("message")?.take(240)
            ?: body.take(240)
    } catch (_:Exception) { body.take(240) }
}

@Composable
fun PcBridgeConnectionCard() {
    val context= androidx.compose.ui.platform.LocalContext.current
    val scope= androidx.compose.runtime.rememberCoroutineScope()
    var baseUrl by remember { mutableStateOf(PcBridgeStore.baseUrl(context)) }
    var pairingCode by remember { mutableStateOf("") }
    var paired by remember { mutableStateOf(PcBridgeStore.token(context).isNotBlank()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf<PcBridgeStatus?>(null) }

    Card(Modifier.fillMaxWidth().padding(bottom=10.dp),shape=RoundedCornerShape(16.dp)) {
        Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(9.dp)) {
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween,verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                Text("电脑执行节点（PC Bridge）",style=MaterialTheme.typography.titleMedium)
                AssistChip(onClick={},label={Text(if(paired)"已配对" else "未配对")})
            }
            Text("手机通过私有 Tailnet HTTPS 连接电脑；电脑上的 Codex App Server 负责执行。不会把 ChatGPT Plan 凭证转交给电脑。",
                style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedTextField(value=baseUrl,onValueChange={baseUrl=it},modifier=Modifier.fillMaxWidth(),
                label={Text("电脑的 Tailnet HTTPS 地址")},placeholder={Text("https://your-pc.tailnet.ts.net")},singleLine=true)
            if(!paired) {
                OutlinedTextField(value=pairingCode,onValueChange={pairingCode=it},modifier=Modifier.fillMaxWidth(),
                    label={Text("电脑终端显示的一次性配对码")},singleLine=true,visualTransformation=PasswordVisualTransformation())
                Button(onClick={
                    scope.launch {
                        busy=true; error=null
                        try {
                            val token=PcBridgeStore.pair(context,baseUrl,pairingCode)
                            PcBridgeStore.save(context,baseUrl,token)
                            paired=true; pairingCode=""
                            status=PcBridgeStore.status(context,baseUrl)
                        } catch(e:Exception) { error=e.message ?: "配对失败。" }
                        finally { busy=false }
                    }
                },enabled=!busy && baseUrl.isNotBlank() && pairingCode.length>=6,modifier=Modifier.fillMaxWidth()) {
                    if(busy) CircularProgressIndicator(Modifier.size(16.dp),strokeWidth=2.dp)
                    else Icon(Icons.Default.Link,contentDescription=null)
                    Spacer(Modifier.width(6.dp)); Text(if(busy)"正在配对…" else "安全配对电脑")
                }
            } else {
                Button(onClick={
                    scope.launch {
                        busy=true; error=null
                        try { status=PcBridgeStore.status(context,baseUrl); PcBridgeStore.save(context,baseUrl,PcBridgeStore.token(context)) }
                        catch(e:Exception) { error=e.message ?: "连接检测失败。" }
                        finally { busy=false }
                    }
                },enabled=!busy && baseUrl.isNotBlank(),modifier=Modifier.fillMaxWidth()) {
                    if(busy) CircularProgressIndicator(Modifier.size(16.dp),strokeWidth=2.dp)
                    else Icon(Icons.Default.Refresh,contentDescription=null)
                    Spacer(Modifier.width(6.dp)); Text(if(busy)"正在检测…" else "检测电脑连接")
                }
                OutlinedButton(onClick={PcBridgeStore.disconnect(context);paired=false;status=null;error=null},modifier=Modifier.fillMaxWidth()) {
                    Text("解除本机配对")
                }
            }
            status?.let {
                Text("电脑状态：${if(it.status=="connected")"Codex 已连接" else "Bridge 在线，Codex 未启动"}")
                Text("已配对设备：${it.pairedDevices} · 待审批：${it.pendingApprovals}",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if(error!=null) Text(error!!,color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)
        }
    }
}
