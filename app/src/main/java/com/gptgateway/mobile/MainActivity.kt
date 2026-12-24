package com.gptgateway.mobile

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay

class MainActivity:ComponentActivity() {
    private val permission=registerForActivityResult(ActivityResultContracts.RequestPermission()){}
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        if(Build.VERSION.SDK_INT>=33 && ContextCompat.checkSelfPermission(this,Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED)
            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        setContent { GatewayApp({ ContextCompat.startForegroundService(this,Intent(this,GatewayService::class.java)) },{ stopService(Intent(this,GatewayService::class.java)) }) }
    }
}

@Composable
private fun GatewayApp(onStart:()->Unit,onStop:()->Unit) {
    var tab by remember { mutableIntStateOf(0) }
    var dark by remember { mutableStateOf(true) }
    var running by remember { mutableStateOf(GatewayState.running) }
    var apiKey by remember { mutableStateOf(GatewayState.apiKey) }
    LaunchedEffect(Unit) { while(true) { running=GatewayState.running; apiKey=GatewayState.apiKey; delay(500) } }
    val scheme=if(dark) darkColorScheme(primary=androidx.compose.ui.graphics.Color(0xFF36B98A),background=androidx.compose.ui.graphics.Color(0xFF101319),surface=androidx.compose.ui.graphics.Color(0xFF1B222B))
        else lightColorScheme(primary=androidx.compose.ui.graphics.Color(0xFF168B68))
    MaterialTheme(colorScheme=scheme) {
        Scaffold(containerColor=MaterialTheme.colorScheme.background,bottomBar={
            NavigationBar {
                listOf("首页","模型","连接","设置").forEachIndexed { i,label ->
                    NavigationBarItem(selected=tab==i,onClick={tab=i},icon={
                        Icon(when(i){0->Icons.Default.Home;1->Icons.Default.Memory;2->Icons.Default.Hub;else->Icons.Default.Settings},contentDescription=label)
                    },label={Text(label)})
                }
            }
        }) { padding ->
            Column(Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp)) {
                when(tab) {
                    0->HomeScreen(running,onStart,onStop)
                    1->ModelsScreen()
                    2->ConnectionsScreen(apiKey)
                    else->SettingsScreen(dark){dark=it}
                }
            }
        }
    }
}

@Composable private fun HomeScreen(running:Boolean,onStart:()->Unit,onStop:()->Unit) {
    Text("GPT Gateway",style=MaterialTheme.typography.headlineMedium,fontWeight=FontWeight.Bold)
    Text("MOBILE AI GATEWAY",color=MaterialTheme.colorScheme.onSurfaceVariant)
    Spacer(Modifier.height(20.dp))
    Card(shape=RoundedCornerShape(22.dp)) {
        Column(Modifier.fillMaxWidth().padding(20.dp)) {
            Row(verticalAlignment=Alignment.CenterVertically) {
                Text("Gateway Service",Modifier.weight(1f),fontWeight=FontWeight.SemiBold)
                AssistChip(onClick={},label={Text(if(running)"运行中" else "已停止")})
            }
            Text(if(running)"ONLINE" else "OFFLINE",style=MaterialTheme.typography.headlineLarge,color=if(running) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,fontWeight=FontWeight.Bold)
            Text("127.0.0.1 · Port 8020",color=MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                Button(onClick=onStart,Modifier.weight(1f),enabled=!running){Text("启动服务")}
                OutlinedButton(onClick=onStop,Modifier.weight(1f),enabled=running){Text("停止服务")}
            }
        }
    }
    Spacer(Modifier.height(18.dp))
    InfoCard("当前模型",GatewayState.MODEL,"本地 Demo 模型，不是真实 GPT")
    InfoCard("API 地址","http://127.0.0.1:${GatewayState.PORT}/v1","供 OpenAI Compatible 客户端使用")
    InfoCard("请求次数",GatewayState.requests.toString(),"当前进程统计")
}

@Composable private fun ModelsScreen() {
    Text("模型中心",style=MaterialTheme.typography.headlineMedium,fontWeight=FontWeight.Bold)
    Spacer(Modifier.height(14.dp))
    InfoCard("Gateway Demo",GatewayState.MODEL,"本地测试，无上游费用")
    InfoCard("GPT-6.2 / GPT-6.3","尚未连接","接入后按账号实际权限显示")
    InfoCard("限时 / 优惠模型","动态发现","仅展示上游可验证的模型与权限")
}

@Composable private fun ConnectionsScreen(apiKey:String) {
    var reveal by remember { mutableStateOf(false) }
    val clipboard=LocalClipboardManager.current
    Text("连接管理",style=MaterialTheme.typography.headlineMedium,fontWeight=FontWeight.Bold)
    Spacer(Modifier.height(14.dp))
    InfoCard("Operit 地址","http://127.0.0.1:${GatewayState.PORT}/v1","OpenAI Compatible")
    Card(Modifier.fillMaxWidth().padding(bottom=10.dp),shape=RoundedCornerShape(16.dp)) {
        Column(Modifier.padding(16.dp)) {
            Text("本机 API Key",color=MaterialTheme.colorScheme.onSurfaceVariant)
            Text(if(apiKey.isBlank())"启动网关后生成" else if(reveal)apiKey else apiKey.take(6)+"••••••••",style=MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick={reveal=!reveal},enabled=apiKey.isNotBlank()){Text(if(reveal)"隐藏" else "显示")}
                Button(onClick={if(apiKey.isNotBlank())clipboard.setText(AnnotatedString(apiKey))},enabled=apiKey.isNotBlank()){Text("复制 Key")}
            }
            Text("密钥使用 Android Keystore 加密保存。",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    InfoCard("ChatGPT 账号连接","研究中","不读取或复制浏览器 Cookie")
    InfoCard("OpenAI API","未配置","API 计费与 ChatGPT Plus 订阅分开")
}

@Composable private fun SettingsScreen(dark:Boolean,onDark:(Boolean)->Unit) {
    Text("设置",style=MaterialTheme.typography.headlineMedium,fontWeight=FontWeight.Bold)
    Card(Modifier.fillMaxWidth().padding(top=14.dp)) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment=Alignment.CenterVertically) {
                Text("深色主题",Modifier.weight(1f))
                Switch(checked=dark,onCheckedChange=onDark)
            }
            HorizontalDivider()
            Text("服务端口：8020",Modifier.padding(top=12.dp))
            Text("默认仅监听 127.0.0.1",color=MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    Spacer(Modifier.height(12.dp))
    InfoCard("安全","本机访问 + Bearer Key","公网和局域网访问默认关闭")
    InfoCard("日志","基础诊断","首版不记录聊天正文和凭证")
}

@Composable private fun InfoCard(title:String,value:String,subtitle:String) {
    Card(Modifier.fillMaxWidth().padding(bottom=10.dp),shape=RoundedCornerShape(16.dp)) {
        Column(Modifier.padding(16.dp)) {
            Text(title,style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(4.dp))
            Text(value,style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.SemiBold)
            Text(subtitle,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
