package com.bobobei.capture

import android.content.Context
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** Keep just connection transitions, without peer identifiers, invitations or payloads. */
internal object LinkEvents {
    private val format=DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")
    private fun prefs(context:Context)=context.getSharedPreferences("link_events",Context.MODE_PRIVATE)
    @Synchronized fun add(context:Context,event:String) {
        val p=prefs(context)
        val line=LocalDateTime.now().format(format)+"  "+event
        val previous=p.getString("recent","").orEmpty().lineSequence().take(59).joinToString("\n")
        p.edit().putString("recent","$line\n$previous").apply()
    }
    fun recent(context:Context)=prefs(context).getString("recent","暂无记录")
}
