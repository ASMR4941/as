package com.gptgateway.mobile

import android.app.Notification
import android.app.NotificationChannel
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import fi.iki.elonen.NanoHTTPD

class GatewayService:Service() {
    private var server:GatewayHttpServer?=null
    override fun onCreate() {
        super.onCreate()
        GatewayState.apiKey=SecretStore.getOrCreateApiKey(this)
        GatewayState.requireApiKey=getSharedPreferences("gateway_settings",MODE_PRIVATE).getBoolean("require_api_key",true)
        if (Build.VERSION.SDK_INT>=26) getSystemService(android.app.NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("gateway","Gateway service",android.app.NotificationManager.IMPORTANCE_LOW))
        startForeground(1001,notification("Starting local gateway"))
        try {
            server=GatewayHttpServer(this).also { it.start(NanoHTTPD.SOCKET_READ_TIMEOUT,false) }
            GatewayState.running=true
        } catch (_:Exception) { GatewayState.running=false; stopSelf() }
    }
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int)=START_STICKY
    override fun onDestroy() { server?.stop(); server=null; GatewayState.running=false; super.onDestroy() }
    override fun onBind(intent:Intent?):IBinder?=null
    private fun notification(text:String):Notification=NotificationCompat.Builder(this,"gateway")
        .setContentTitle("GPT Gateway").setContentText(text).setSmallIcon(android.R.drawable.stat_sys_upload_done).setOngoing(true).build()
}
