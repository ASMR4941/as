package com.gptgateway.mobile

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.isSystemInDarkTheme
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity:ComponentActivity() {
    private val permission=registerForActivityResult(ActivityResultContracts.RequestPermission()){}
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        if(Build.VERSION.SDK_INT>=33 && ContextCompat.checkSelfPermission(this,Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED)
            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        setContent {
            GatewayApp(
                onStart={ ContextCompat.startForegroundService(this,Intent(this,GatewayService::class.java)) },
                onStop={ stopService(Intent(this,GatewayService::class.java)) },
                onSignIn={ ChatGptSessionProvider.beginSignIn(this) },
                onDisconnect={ ChatGptSessionProvider.disconnect(this) }
            )
        }
    }
}

@Composable
private fun GatewayApp(onStart:()->Unit,onStop:()->Unit,onSignIn:()->Unit,onDisconnect:()->Unit) {
    val context=LocalContext.current
    val settings=context.getSharedPreferences("gateway_settings",0)
    var tab by remember { mutableIntStateOf(0) }
    var themeMode by remember { mutableStateOf(settings.getString("theme_mode","dark") ?: "dark") }
    val dark=themeMode=="dark" || (themeMode=="system" && isSystemInDarkTheme())
    var running by remember { mutableStateOf(GatewayState.running) }
    var apiKey by remember { mutableStateOf(GatewayState.apiKey) }
    var account by remember { mutableStateOf<ChatGptAccount?>(null) }
    var models by remember { mutableStateOf<List<ChatGptModel>>(emptyList()) }
    var modelError by remember { mutableStateOf<String?>(null) }
    var refreshing by remember { mutableStateOf(false) }
    var selectedChatGptModel by remember { mutableStateOf<String?>(GatewayBackend.selectedChatGptModel(context).ifBlank { null }) }
    var signInError by remember { mutableStateOf<String?>(null) }
    var testPrompt by remember { mutableStateOf("请只回复：GPT Gateway 真实模型连接成功。") }
    var testResponse by remember { mutableStateOf<String?>(null) }
    var testError by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    var providerConfig by remember { mutableStateOf(ProviderStore.load(context)) }
    var providerModels by remember { mutableStateOf(ProviderStore.cachedModels(context).map(::ProviderModel)) }
    var providerError by remember { mutableStateOf<String?>(null) }
    var providerBusy by remember { mutableStateOf(false) }
    var providerTestBusy by remember { mutableStateOf(false) }
    var providerTestResult by remember { mutableStateOf<String?>(null) }
    var requireApiKey by remember { mutableStateOf(context.getSharedPreferences("gateway_settings",0).getBoolean("require_api_key",true)) }
    val scope= rememberCoroutineScope()
    LaunchedEffect(Unit) {
        while(true) {
            running=GatewayState.running
            apiKey=GatewayState.apiKey
            account=ChatGptSessionProvider.status(context)
            signInError=ChatGptSessionProvider.error()
            delay(700)
        }
    }
    val scheme=if(dark) darkColorScheme(
        primary=androidx.compose.ui.graphics.Color(0xFF55C9A0),
        onPrimary=androidx.compose.ui.graphics.Color(0xFF06251B),
        primaryContainer=androidx.compose.ui.graphics.Color(0xFF174C3C),
        onPrimaryContainer=androidx.compose.ui.graphics.Color(0xFFD2F7E8),
        background=androidx.compose.ui.graphics.Color(0xFF101419),
        surface=androidx.compose.ui.graphics.Color(0xFF191F26),
        surfaceVariant=androidx.compose.ui.graphics.Color(0xFF252D36),
        outline=androidx.compose.ui.graphics.Color(0xFF46515C)
    ) else lightColorScheme(
        primary=androidx.compose.ui.graphics.Color(0xFF167B5D),
        onPrimary=androidx.compose.ui.graphics.Color.White,
        primaryContainer=androidx.compose.ui.graphics.Color(0xFFD0F1E3),
        onPrimaryContainer=androidx.compose.ui.graphics.Color(0xFF073B2A),
        background=androidx.compose.ui.graphics.Color(0xFFF6F8F7),
        surface=androidx.compose.ui.graphics.Color(0xFFFFFFFF),
        surfaceVariant=androidx.compose.ui.graphics.Color(0xFFE9EFEC)
    )
    MaterialTheme(colorScheme=scheme) {
        Scaffold(containerColor=MaterialTheme.colorScheme.background,bottomBar={
            NavigationBar {
                listOf("聊天","首页","模型","连接","设置").forEachIndexed { i,label ->
                    NavigationBarItem(selected=tab==i,onClick={tab=i},icon={
                        Icon(when(i){0->Icons.Default.Chat;1->Icons.Default.Home;2->Icons.Default.Memory;3->Icons.Default.Hub;else->Icons.Default.Settings},contentDescription=label)
                    },label={Text(label)})
                }
            }
        }) { padding ->
            if(tab==0) {
                Box(Modifier.padding(padding).fillMaxSize()) {
                    ChatWorkspaceScreen(account,models,selectedChatGptModel){ selectedChatGptModel=it }
                }
            } else {
              Column(Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal=18.dp, vertical=16.dp)) {
                when(tab) {
                    1->HomeScreen(running,onStart,onStop,providerConfig,apiKey,requireApiKey,account,models,selectedChatGptModel)
                    2->ModelsScreen(
                        providerConfig,providerModels,providerError,providerBusy,providerTestBusy,providerTestResult,
                        account,models,selectedChatGptModel,refreshing,modelError,
                        onRefreshAccountModels={
                            scope.launch {
                                refreshing=true; modelError=null
                                try {
                                    models=ChatGptSessionProvider.refreshModels(context)
                                    if(selectedChatGptModel==null || models.none { it.slug==selectedChatGptModel }) {
                                        selectedChatGptModel=models.firstOrNull()?.slug
                                        selectedChatGptModel?.let { GatewayBackend.selectChatGptModel(context,it) }
                                    }
                                } catch(e:Exception) { modelError=e.message ?: "账号模型目录刷新失败" }
                                finally { refreshing=false }
                            }
                        },
                        onSelectAccountModel={ selectedChatGptModel=it; GatewayBackend.selectChatGptModel(context,it) },
                        onConfigChange={ providerConfig=it },
                        onSave={
                            try {
                                ProviderStore.save(context,providerConfig)
                                providerConfig=ProviderStore.load(context)
                                providerModels=ProviderStore.cachedModels(context).map(::ProviderModel)
                                providerError="Provider 配置已安全保存。"
                            } catch(e:Exception) { providerError=e.message ?: "保存失败" }
                        },
                        onRefresh={
                            scope.launch {
                                providerBusy=true; providerError=null
                                try {
                                    ProviderStore.save(context,providerConfig)
                                    providerConfig=ProviderStore.load(context)
                                    providerModels=ProviderStore.refreshModels(context)
                                }
                                catch(e:Exception) { providerError=e.message ?: "模型目录刷新失败" }
                                finally { providerBusy=false }
                            }
                        },
                        onSelectModel={ id ->
                            providerConfig=providerConfig.copy(modelId=id)
                            try { ProviderStore.save(context,providerConfig); providerError="已切换活动模型。"; providerTestResult=null }
                            catch(e:Exception) { providerError=e.message ?: "模型切换失败" }
                        },
                        onTestProvider={
                            scope.launch {
                                providerTestBusy=true; providerError=null; providerTestResult=null
                                try {
                                    ProviderStore.save(context,providerConfig)
                                    providerConfig=ProviderStore.load(context)
                                    providerModels=ProviderStore.cachedModels(context).map(::ProviderModel)
                                    providerTestResult=ProviderStore.testChat(context)
                                } catch(e:Exception) { providerError=e.message ?: "聊天接口测试失败" }
                                finally { providerTestBusy=false }
                            }
                        }
                    )
                    3->ConnectionsScreen(
                        apiKey,providerConfig,account,signInError,onSignIn,onDisconnect,
                        testPrompt,testResponse,testError,testing,
                        onPromptChange={ testPrompt=it },
                        onTest={
                            scope.launch {
                                testing=true; testError=null; testResponse=null
                                try {
                                    val catalog=if(models.isEmpty()) ChatGptSessionProvider.refreshModels(context) else models
                                    models=catalog
                                    val selected=selectedChatGptModel?.takeIf { id -> catalog.any { it.slug==id } }
                                        ?: catalog.firstOrNull()?.slug
                                        ?: throw IllegalStateException("账号模型目录为空，暂时没有可测试的模型。")
                                    selectedChatGptModel=selected
                                    testResponse=ChatGptSessionProvider.testInference(context,selected,testPrompt)
                                } catch(e:Exception) {
                                    testError=e.message ?: "真实模型请求失败"
                                } finally { testing=false }
                            }
                        }
                    )
                    else->SettingsScreen(
                        themeMode, { mode->
                            themeMode=mode
                            settings.edit().putString("theme_mode",mode).apply()
                        },
                        requireApiKey,
                        { enabled ->
                            requireApiKey=enabled
                            GatewayState.requireApiKey=enabled
                            context.getSharedPreferences("gateway_settings",0).edit().putBoolean("require_api_key",enabled).apply()
                        }
                    )
                }
              }
            }
        }
    }
}

@Composable private fun HomeScreen(running:Boolean,onStart:()->Unit,onStop:()->Unit,provider:OpenAIProviderConfig,apiKey:String,requireApiKey:Boolean,account:ChatGptAccount?,accountModels:List<ChatGptModel>,selectedAccountModel:String?) {
    val clipboard=LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }
    val address="http://127.0.0.1:${GatewayState.PORT}/v1"
    val context=LocalContext.current
    var backend by remember { mutableStateOf(GatewayBackend.active(context)) }
    val chatGptReady = account?.canUsePlan == true && selectedAccountModel?.isNotBlank() == true
    val usingChatGpt = backend == GatewayBackend.CHATGPT
    val configured = if(usingChatGpt) chatGptReady else provider.apiKey.isNotBlank() && provider.modelId.isNotBlank()
    val modelLabel = if(usingChatGpt) selectedAccountModel.orEmpty() else provider.modelId
    Text("GPT Gateway",style=MaterialTheme.typography.headlineMedium,fontWeight=FontWeight.Bold)
    Text("MOBILE AI GATEWAY",color=MaterialTheme.colorScheme.onSurfaceVariant)
    Spacer(Modifier.height(20.dp))
    Card(shape=RoundedCornerShape(22.dp)) {
        Column(Modifier.fillMaxWidth().padding(20.dp)) {
            Row(verticalAlignment=Alignment.CenterVertically) {
                Text("Gateway 服务",Modifier.weight(1f),fontWeight=FontWeight.SemiBold)
                Text(if(running)"● 运行中" else "○ 已停止",color=if(running) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,style=MaterialTheme.typography.labelMedium)
            }
            Text(if(running)"本机网关正在监听" else "启动后即可供本机应用连接",
                style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
            Text("127.0.0.1 · Port 8020",style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.SemiBold)
            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp),verticalAlignment=Alignment.CenterVertically) {
                Button(onClick={if(running) onStop() else onStart()},Modifier.weight(1f),
                    colors=ButtonDefaults.buttonColors(containerColor=if(running) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)) {
                    Icon(if(running) Icons.Default.Stop else Icons.Default.PlayArrow,contentDescription=null)
                    Spacer(Modifier.width(6.dp)); Text(if(running)"停止服务" else "启动服务")
                }
                OutlinedButton(onClick={clipboard.setText(AnnotatedString(address));copied=true},Modifier.weight(1f)) {
                    Icon(Icons.Default.ContentCopy,contentDescription=null); Spacer(Modifier.width(6.dp)); Text(if(copied)"已复制" else "复制地址")
                }
            }
        }
    }
    Spacer(Modifier.height(18.dp))
    InfoCard("当前上游",if(configured) (if(usingChatGpt) "ChatGPT 账号 · " else provider.name + " · ") + modelLabel else if(usingChatGpt) "请连接 ChatGPT 并选择模型" else "尚未配置真实 API Provider","网关将按这里选择的上游处理其他 App 的请求。")
    Card(Modifier.fillMaxWidth(),shape=RoundedCornerShape(18.dp)) {
        Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text("网关上游模式",fontWeight=FontWeight.SemiBold)
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp),modifier=Modifier.fillMaxWidth()) {
                OutlinedButton(onClick={ backend=GatewayBackend.PROVIDER; GatewayBackend.select(context,backend) },modifier=Modifier.weight(1f)) {
                    Text(if(!usingChatGpt) "✓ API Provider" else "API Provider")
                }
                OutlinedButton(onClick={ backend=GatewayBackend.CHATGPT; GatewayBackend.select(context,backend) },modifier=Modifier.weight(1f)) {
                    Text(if(usingChatGpt) "✓ ChatGPT 账号" else "ChatGPT 账号")
                }
            }
            Text(if(usingChatGpt) {
                if(chatGptReady) "已选择 ChatGPT Plan 上游模型：$modelLabel" else "需要先在「连接」页面授权 ChatGPT，并在「模型」页面刷新、选择账号模型。"
            } else "使用「模型」页面配置的 OpenAI Compatible API Provider。",
                style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    Card(Modifier.fillMaxWidth(),shape=RoundedCornerShape(18.dp)) {
        Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text("供其他 App 使用",fontWeight=FontWeight.SemiBold)
            Text("Base URL  $address",style=MaterialTheme.typography.bodySmall)
            Text("模型  ${modelLabel.ifBlank { if(usingChatGpt) "请先选择 ChatGPT 模型" else "请先配置 Provider" }}",style=MaterialTheme.typography.bodySmall)
            Text("认证  ${if(requireApiKey) "Bearer API Key" else "无密钥（仅本机回环）"}",style=MaterialTheme.typography.bodySmall)
            OutlinedButton(
                onClick={
                    val keyLine=if(requireApiKey) "API Key: $apiKey\n" else "API Key: (留空)\n"
                    clipboard.setText(AnnotatedString("Base URL: $address\n${keyLine}Model: $modelLabel"))
                    copied=true
                },
                modifier=Modifier.fillMaxWidth(),
                enabled=running && configured && (!requireApiKey || apiKey.isNotBlank())
            ) {
                Icon(Icons.Default.ContentCopy,contentDescription=null)
                Spacer(Modifier.width(6.dp))
                Text("复制完整 API 参数")
            }
            if(!configured) Text(if(usingChatGpt) "先连接 ChatGPT 账号，并在「模型」页面选择账号模型。" else "先到「模型」页面添加并测试上游 Provider。",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.error)
            else if(!running) Text("启动 Gateway 后，其他 App 才能连接。",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.error)
        }
    }
}

@Composable private fun ModelsScreen(
    config:OpenAIProviderConfig,
    models:List<ProviderModel>,
    error:String?,
    busy:Boolean,
    testBusy:Boolean,
    testResult:String?,
    account:ChatGptAccount?,
    accountModels:List<ChatGptModel>,
    selectedAccountModel:String?,
    accountRefreshing:Boolean,
    accountError:String?,
    onRefreshAccountModels:()->Unit,
    onSelectAccountModel:(String)->Unit,
    onConfigChange:(OpenAIProviderConfig)->Unit,
    onSave:()->Unit,
    onRefresh:()->Unit,
    onSelectModel:(String)->Unit,
    onTestProvider:()->Unit
) {
    val context = LocalContext.current
    var profiles by remember { mutableStateOf(ProviderProfileRegistry.profiles(context)) }
    var selectedProfileId by remember { mutableStateOf(ProviderProfileRegistry.activeId(context)) }
    var profileMenuExpanded by remember { mutableStateOf(false) }
    var visibleModels by remember { mutableStateOf(models) }
    LaunchedEffect(models) { visibleModels = models }
    LaunchedEffect(selectedProfileId) {
        visibleModels = ProviderProfileRegistry.cachedModels(context).map(::ProviderModel)
    }
    Text("模型与 Provider",style=MaterialTheme.typography.headlineMedium,fontWeight=FontWeight.Bold)
    Text("管理多个独立的 API 服务商配置。切换活动 Provider 后，本机兼容接口会使用对应配置。",
        color=MaterialTheme.colorScheme.onSurfaceVariant)
    Spacer(Modifier.height(10.dp))
    Card(Modifier.fillMaxWidth(),shape=RoundedCornerShape(16.dp)) {
        Column(Modifier.padding(14.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment=Alignment.CenterVertically) {
                Text("ChatGPT 账号模型",Modifier.weight(1f),fontWeight=FontWeight.SemiBold)
                Text(if(account?.canUsePlan==true)"已授权" else "未连接",
                    style=MaterialTheme.typography.labelSmall,
                    color=if(account?.canUsePlan==true) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text("与 API Provider 分开管理；可用性以当前账号实时返回为准。",
                style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            if(account?.canUsePlan==true) {
                OutlinedButton(onClick=onRefreshAccountModels,enabled=!accountRefreshing,modifier=Modifier.fillMaxWidth()) {
                    if(accountRefreshing) CircularProgressIndicator(Modifier.size(16.dp),strokeWidth=2.dp)
                    else Icon(Icons.Default.Refresh,contentDescription=null)
                    Spacer(Modifier.width(6.dp));Text(if(accountRefreshing)"正在刷新…" else "刷新账号模型")
                }
                if(accountError!=null) Text(accountError,color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)
                if(accountModels.isEmpty()) {
                    Text("尚未读取模型目录。",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    accountModels.forEach { model ->
                        Row(Modifier.fillMaxWidth().padding(vertical=3.dp),verticalAlignment=Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(model.displayName,fontWeight=FontWeight.Medium)
                                Text(model.slug,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if(selectedAccountModel==model.slug) Icon(Icons.Default.CheckCircle,contentDescription="当前模型",tint=MaterialTheme.colorScheme.primary)
                            else TextButton(onClick={onSelectAccountModel(model.slug)}) { Text("使用") }
                        }
                    }
                }
            } else {
                Text("先在「连接」页面完成账号授权。这里不会要求应用提供手机号，也不会绕过上游安全验证。",
                    style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    Spacer(Modifier.height(12.dp))
    Card(Modifier.fillMaxWidth(), shape=RoundedCornerShape(16.dp)) {
        Column(Modifier.padding(14.dp), verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text("活动 Provider", fontWeight=FontWeight.SemiBold)
            Box {
                OutlinedButton(onClick={ profileMenuExpanded=true }, modifier=Modifier.fillMaxWidth()) {
                    Text(profiles.firstOrNull { it.id==selectedProfileId }?.config?.name
                        ?: "选择 Provider", modifier=Modifier.weight(1f))
                    Icon(Icons.Default.ExpandMore, contentDescription=null)
                }
                DropdownMenu(expanded=profileMenuExpanded,onDismissRequest={profileMenuExpanded=false}) {
                    profiles.forEach { profile ->
                        DropdownMenuItem(
                            text={ Text(profile.config.name.ifBlank { "未命名 Provider" }) },
                            leadingIcon={ if(profile.id==selectedProfileId) Icon(Icons.Default.Check,contentDescription=null) },
                            onClick={
                                ProviderProfileRegistry.select(context,profile.id)
                                selectedProfileId=profile.id
                                onConfigChange(profile.config)
                                profileMenuExpanded=false
                            }
                        )
                    }
                }
            }
            OutlinedButton(onClick={
                val profile=ProviderProfileRegistry.add(context)
                profiles=ProviderProfileRegistry.profiles(context)
                selectedProfileId=profile.id
                visibleModels=emptyList()
                onConfigChange(profile.config)
            },modifier=Modifier.fillMaxWidth()) {
                Icon(Icons.Default.Add,contentDescription=null)
                Spacer(Modifier.width(6.dp))
                Text("新增 Provider 配置")
            }
            Text("每个 Provider 独立保存 API Key 和模型目录；ChatGPT Plan 授权不属于此列表。",
                style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    Spacer(Modifier.height(14.dp))
    Card(Modifier.fillMaxWidth(),shape=RoundedCornerShape(18.dp)) {
        Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
            Text("上游 Provider",fontWeight=FontWeight.SemiBold)
            OutlinedTextField(value=config.name,onValueChange={onConfigChange(config.copy(name=it))},
                modifier=Modifier.fillMaxWidth(),label={Text("名称")},singleLine=true)
            OutlinedTextField(value=config.baseUrl,onValueChange={onConfigChange(config.copy(baseUrl=it))},
                modifier=Modifier.fillMaxWidth(),label={Text("Base URL")},placeholder={Text("https://api.openai.com/v1")},singleLine=true)
            OutlinedTextField(value=config.apiKey,onValueChange={onConfigChange(config.copy(apiKey=it))},
                modifier=Modifier.fillMaxWidth(),label={Text("上游 API Key")},singleLine=true,
                visualTransformation=PasswordVisualTransformation())
            OutlinedTextField(value=config.modelId,onValueChange={onConfigChange(config.copy(modelId=it))},
                modifier=Modifier.fillMaxWidth(),label={Text("模型 ID")},placeholder={Text("填写服务商实际提供的模型 ID")},singleLine=true)
            Text("密钥使用 Android Keystore 加密保存。ChatGPT 订阅授权不会被转发给第三方。",
                style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            Button(onClick={
                onSave()
                profiles=ProviderProfileRegistry.profiles(context)
                selectedProfileId=ProviderProfileRegistry.activeId(context)
            },modifier=Modifier.fillMaxWidth(),
                enabled=config.baseUrl.isNotBlank() && config.apiKey.isNotBlank() && config.modelId.isNotBlank()) {
                Icon(Icons.Default.Save,contentDescription=null); Spacer(Modifier.width(6.dp)); Text("保存 Provider")
            }
            OutlinedButton(onClick=onRefresh,modifier=Modifier.fillMaxWidth(),enabled=!busy && !testBusy && config.apiKey.isNotBlank() && config.baseUrl.isNotBlank()) {
                if(busy) CircularProgressIndicator(Modifier.size(16.dp),strokeWidth=2.dp)
                else Icon(Icons.Default.Refresh,contentDescription=null)
                Spacer(Modifier.width(6.dp)); Text(if(busy)"正在读取模型…" else "测试认证并刷新模型")
            }
            OutlinedButton(onClick=onTestProvider,modifier=Modifier.fillMaxWidth(),enabled=!busy && !testBusy && config.apiKey.isNotBlank() && config.modelId.isNotBlank()) {
                if(testBusy) CircularProgressIndicator(Modifier.size(16.dp),strokeWidth=2.dp)
                else Icon(Icons.Default.Send,contentDescription=null)
                Spacer(Modifier.width(6.dp)); Text(if(testBusy)"正在发送真实测试请求…" else "测试真实聊天请求")
            }
            if(testResult!=null) Text("聊天测试成功：$testResult",color=MaterialTheme.colorScheme.primary,style=MaterialTheme.typography.bodySmall)
            if(error!=null) Text(error,color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)
        }
    }
    Spacer(Modifier.height(14.dp))
    Text("上游返回的模型",fontWeight=FontWeight.SemiBold)
    if(visibleModels.isEmpty()) {
        InfoCard("尚未读取模型","保存配置后刷新","如果服务商不支持模型目录，也可以手动填写模型 ID。")
    } else {
        visibleModels.forEach { model ->
            Card(Modifier.fillMaxWidth().padding(bottom=8.dp),shape=RoundedCornerShape(14.dp)) {
                Row(Modifier.fillMaxWidth().padding(14.dp),verticalAlignment=Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(model.id,fontWeight=FontWeight.Medium)
                        Text(if(model.id==config.modelId)"当前使用" else "点击设为活动模型",
                            style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if(model.id==config.modelId) Icon(Icons.Default.CheckCircle,contentDescription="当前模型",tint=MaterialTheme.colorScheme.primary)
                    else TextButton(onClick={onSelectModel(model.id)}) { Text("使用") }
                }
            }
        }
    }
}

@Composable private fun ConnectionsScreen(
    apiKey:String,provider:OpenAIProviderConfig,account:ChatGptAccount?,error:String?,onSignIn:()->Unit,onDisconnect:()->Unit,
    testPrompt:String,testResponse:String?,testError:String?,testing:Boolean,
    onPromptChange:(String)->Unit,onTest:()->Unit
) {
    var reveal by remember { mutableStateOf(false) }
    var cookPassphrase by remember { mutableStateOf("") }
    var cookMessage by remember { mutableStateOf<String?>(null) }
    val context=LocalContext.current
    val exportCookLauncher=rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if(uri!=null) {
            try {
                val raw=ChatGptSessionProvider.exportSessionForBackup(context)
                val bytes=CookBackup.encrypt(raw,cookPassphrase.toCharArray())
                context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                    ?: throw IllegalStateException("无法写入备份文件。")
                cookMessage="COOK 加密备份已导出。请妥善保管备份密码。"
            } catch(e:Exception) { cookMessage=e.message ?: "COOK 导出失败。" }
        }
    }
    val importCookLauncher=rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if(uri!=null) {
            try {
                val bytes=context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw IllegalStateException("无法读取备份文件。")
                val raw=CookBackup.decrypt(bytes,cookPassphrase.toCharArray())
                ChatGptSessionProvider.importSessionFromBackup(context,raw)
                cookMessage="COOK 会话已导入。正在刷新账号状态。"
            } catch(e:Exception) { cookMessage=e.message ?: "COOK 导入失败，请检查备份密码。" }
        }
    }
    val clipboard=LocalClipboardManager.current
    Text("连接",style=MaterialTheme.typography.headlineMedium,fontWeight=FontWeight.Bold)
    Spacer(Modifier.height(14.dp))
    InfoCard("本机兼容接口","http://127.0.0.1:${GatewayState.PORT}/v1","使用已配置的 OpenAI Compatible Provider 转发；ChatGPT Plan 凭证不会转交给第三方")
    Card(Modifier.fillMaxWidth().padding(bottom=10.dp),shape=RoundedCornerShape(16.dp)) {
        Column(Modifier.padding(16.dp)) {
            Text("Operit 连接参数",fontWeight=FontWeight.SemiBold)
            Text("Base URL  http://127.0.0.1:${GatewayState.PORT}/v1",style=MaterialTheme.typography.bodySmall)
            Text("模型  ${provider.modelId.ifBlank { GatewayState.MODEL }}",style=MaterialTheme.typography.bodySmall)
            Text("认证  ${if(GatewayState.requireApiKey) "需要本机 API Key" else "无密钥模式"}",style=MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick={
                val localKey = if (GatewayState.requireApiKey) apiKey else ""
                val all = "Base URL: http://127.0.0.1:${GatewayState.PORT}/v1\nAPI Key: ${localKey}\nModel: ${provider.modelId.ifBlank { GatewayState.MODEL }}"
                clipboard.setText(AnnotatedString(all))
            },modifier=Modifier.fillMaxWidth(),enabled=apiKey.isNotBlank() || !GatewayState.requireApiKey) {
                Icon(Icons.Default.ContentCopy,contentDescription=null); Spacer(Modifier.width(6.dp)); Text("一键复制 Operit 参数")
            }
        }
    }
    Card(Modifier.fillMaxWidth().padding(bottom=10.dp),shape=RoundedCornerShape(16.dp)) {
        Column(Modifier.padding(16.dp)) {
            Text("本机 API Key",color=MaterialTheme.colorScheme.onSurfaceVariant)
            Text(if(apiKey.isBlank())"启动网关后生成" else if(reveal)apiKey else apiKey.take(6)+"••••••••",style=MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick={reveal=!reveal},enabled=apiKey.isNotBlank()){Text(if(reveal)"隐藏" else "显示")}
                Button(onClick={if(apiKey.isNotBlank())clipboard.setText(AnnotatedString(apiKey))},enabled=apiKey.isNotBlank()){Text("复制 Key")}
            }
            Text("本机密钥与 ChatGPT 账号授权相互独立。",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    Card(Modifier.fillMaxWidth().padding(bottom=10.dp),shape=RoundedCornerShape(16.dp)) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment=Alignment.CenterVertically) {
                Text("ChatGPT 账号",Modifier.weight(1f),fontWeight=FontWeight.SemiBold)
                AssistChip(onClick={},label={Text(if(account?.connected==true)"已连接" else "未连接")})
            }
            Text("重要：此账号授权仅用于 GPT Gateway 应用内的模型目录与请求测试，不会转交给 Operit。Operit 需要独立的 API Provider，或由 Operit 自身实现官方授权。",
                style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            if(account?.connected==true) {
                Text(account.email.ifBlank { "已验证账号" })
                Text(if(account.canUsePlan)"已获得 ChatGPT Plan 使用授权" else "仅完成身份登录，尚未获得 Plan 使用权限",
                    color=MaterialTheme.colorScheme.onSurfaceVariant,style=MaterialTheme.typography.bodySmall)
                if(!account.canUsePlan) {
                    Text("当前仅完成身份登录。重新授权并允许 Plan 使用权限后才能调用真实模型。",
                        style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.error)
                    Button(onClick=onSignIn,modifier=Modifier.fillMaxWidth()){Text("重新授权 Plan 使用权限")}
                }
                OutlinedButton(onClick=onDisconnect){Text("断开账号")}
            } else {
                Text("使用系统浏览器进行官方授权；GPT Gateway 不收集手机号。",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(8.dp))
                Button(onClick=onSignIn,modifier=Modifier.fillMaxWidth()){Text("Continue with ChatGPT")}
            }
            if(error!=null) Text(error,color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)
            HorizontalDivider(Modifier.padding(vertical=12.dp))
            Text("COOK · 会话备份与复用",fontWeight=FontWeight.SemiBold)
            Text("将应用已授权的 ChatGPT 会话制作成加密备份，可在另一台已安装 GPT Gateway 的设备上恢复。备份包含敏感授权凭据，必须设置独立密码；不导出浏览器 Cookie。",
                    style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(
                    value=cookPassphrase,onValueChange={cookPassphrase=it},
                    modifier=Modifier.fillMaxWidth(),label={Text("COOK 备份密码（至少 10 位）")},
                    visualTransformation=PasswordVisualTransformation(),singleLine=true
                )
                Row(horizontalArrangement=Arrangement.spacedBy(8.dp),modifier=Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        onClick={exportCookLauncher.launch("gpt-gateway-cook-backup.cook")},
                        modifier=Modifier.weight(1f),enabled=cookPassphrase.length>=10 && account?.connected==true
                    ) { Icon(Icons.Default.FileUpload,contentDescription=null); Spacer(Modifier.width(6.dp)); Text("导出 COOK") }
                    OutlinedButton(
                        onClick={importCookLauncher.launch(arrayOf("application/octet-stream","application/*","*/*"))},
                        modifier=Modifier.weight(1f),enabled=cookPassphrase.length>=10
                    ) { Icon(Icons.Default.FileDownload,contentDescription=null); Spacer(Modifier.width(6.dp)); Text("导入 COOK") }
                }
            if(account?.connected!=true) Text("当前没有已连接会话时，可以先导入 COOK 备份，或使用上方官方授权流程登录。",
                style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            if(cookMessage!=null) Text(cookMessage!!,style=MaterialTheme.typography.bodySmall,
                color=if(cookMessage!!.contains("失败")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
            if(account?.canUsePlan == true) {
                HorizontalDivider(Modifier.padding(vertical=12.dp))
                Text("真实模型连通性测试",fontWeight=FontWeight.SemiBold)
                Text("模型目录与选择已集中到「模型」页面，连接页只负责账号授权与连通性检查。",
                    style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                HorizontalDivider(Modifier.padding(vertical=12.dp))
                Text("请求直接从 GPT Gateway 发往官方 Responses API，不经过 Operit 兼容接口。",
                    style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(
                    value=testPrompt,onValueChange=onPromptChange,
                    modifier=Modifier.fillMaxWidth(),label={Text("测试消息")},
                    enabled=!testing,singleLine=false,minLines=2
                )
                Button(onClick=onTest,enabled=!testing && testPrompt.isNotBlank(),modifier=Modifier.fillMaxWidth()) {
                    if(testing) CircularProgressIndicator(Modifier.size(18.dp),strokeWidth=2.dp)
                    else Icon(Icons.Default.Send,contentDescription=null)
                    Spacer(Modifier.width(8.dp)); Text(if(testing)"正在请求真实模型…" else "发送真实测试请求")
                }
                if(testResponse!=null) InfoCard("真实模型回复",testResponse,"已收到 response.completed")
                if(testError!=null) Text(testError,color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)
            }
            Text("如果 OpenAI 对账号本身强制要求手机号验证，应用不会尝试绕过。",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    Spacer(Modifier.height(8.dp))
    PcBridgeConnectionCard()
}

@Composable private fun SettingsScreen(themeMode:String,onThemeMode:(String)->Unit,requireApiKey:Boolean,onRequireApiKey:(Boolean)->Unit) {
    Text("设置",style=MaterialTheme.typography.headlineMedium,fontWeight=FontWeight.Bold)
    Text("控制应用外观与本机网关安全。",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
    Spacer(Modifier.height(14.dp))
    Card(Modifier.fillMaxWidth(),shape=RoundedCornerShape(18.dp)) {
        Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            Text("外观",style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.SemiBold)
            Text("主题模式",style=MaterialTheme.typography.labelLarge,color=MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                listOf("system" to "跟随系统","light" to "浅色","dark" to "深色").forEach { (value,label) ->
                    FilterChip(selected=themeMode==value,onClick={onThemeMode(value)},label={Text(label)})
                }
            }
            HorizontalDivider()
            Text("本机网关安全",style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.SemiBold)
            Row(verticalAlignment=Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("API Key 验证",fontWeight=FontWeight.Medium)
                    Text(if(requireApiKey)"请求需要 Bearer Key" else "本机回环请求无需密钥",
                        color=MaterialTheme.colorScheme.onSurfaceVariant,style=MaterialTheme.typography.bodySmall)
                }
                Switch(checked=requireApiKey,onCheckedChange=onRequireApiKey)
            }
            HorizontalDivider()
            Text("本机服务",style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.SemiBold)
            Row(verticalAlignment=Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("监听地址")
                    Text("127.0.0.1",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text("仅本机",style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.primary)
            }
            Row(verticalAlignment=Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("服务端口")
                    Text("不影响 Operit 的 8017 端口",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text("8020",style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.SemiBold)
            }
        }
    }
    Spacer(Modifier.height(12.dp))
    InfoCard("安全边界","本机回环 + 可选 Bearer Key","默认不开放局域网或公网访问；关闭 Key 仅建议在可信的本机回环环境使用。")
    InfoCard("诊断","基础状态信息","不应记录聊天正文、API Key 或账号会话凭证。")
    Text("GPT Gateway · Android",Modifier.padding(top=8.dp),style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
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
