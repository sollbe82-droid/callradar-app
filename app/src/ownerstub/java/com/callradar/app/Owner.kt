package com.callradar.app

import android.content.Context
import android.content.Intent

data class OwnerMenu(val icon: String, val title: String, val sub: String, val action: (Context) -> Unit)

object Owner {
    const val ON = false
    fun noteFg(pkg: String) {}
    fun onUberNotif(ctx: Context, title: String, text: String, pi: android.app.PendingIntent?): Boolean = false
    fun onUberScreen(svc: NaviIntentReceiver, allText: String) {}
    fun onUberClick(svc: NaviIntentReceiver, clickedText: String) {}
    fun testAction(ctx: Context, intent: Intent?): Boolean = false
    fun menuItems(ctx: Context): List<OwnerMenu> = emptyList()
}
