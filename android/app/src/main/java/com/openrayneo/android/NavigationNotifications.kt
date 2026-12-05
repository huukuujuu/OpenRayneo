// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import kotlin.math.roundToInt
import org.json.JSONObject

internal object NavigationFeed {
    const val PACKAGE = "com.autonavi.minimap"

    data class Entry(
        val key: String,
        val title: String,
        val texts: List<String>,
        val updatedAt: Long,
        val channel: String,
    ) {
        val instruction
            get() = GaodeNotificationParser.parse(texts)
    }

    val entries = linkedMapOf<String, Entry>()
    val observers = mutableSetOf<() -> Unit>()
    private var preferences: android.content.SharedPreferences? = null
    var listenerState = NotificationReadState()
        private set

    var lastSnapshotAt = 0L
        private set

    val connected
        get() = listenerState.phase == NotificationReadPhase.CONNECTED

    var selectedKey: String? = null
        private set

    var enabled = false
        private set

    val selected
        get() = if (enabled) entries[selectedKey] else null

    val status: String
        get() =
            when {
                !connected -> listenerState.detail
                !enabled -> "Amap에서 내비게이션을 시작한 뒤 따라갈 알림을 선택하세요"
                selected == null -> "선택한 Amap 알림 대기 중. 알림이 바뀌었다면 다시 선택하세요"
                selected?.instruction == null -> "Amap 알림을 받았지만 인식 가능한 회전 방향과 거리가 없습니다. Amap을 확인하세요"
                else -> selected!!.instruction!!.let { "Amap 안내: ${it.direction} · ${it.meters}m" }
            }

    val frame: String?
        get() {
            if (!enabled) return null
            if (!connected) return NavigationFrame.status("알림 읽기 끊김", "휴대폰 확인")
            val entry = selected ?: return NavigationFrame.status("Amap 알림 대기", "휴대폰 안내 기준")
            return entry.instruction?.let {
                NavigationFrame.render(it.direction, it.meters, entry.title)
            } ?: NavigationFrame.status("안내 미인식", "Amap 확인")
        }

    fun initialize(context: Context) {
        if (preferences != null) return
        preferences = context.getSharedPreferences("navigation_notification", Context.MODE_PRIVATE)
        selectedKey = preferences!!.getString("key", null)
        enabled = false
        preferences!!.edit().putBoolean("enabled", false).remove("automaticSelection").apply()
    }

    fun connection(value: NotificationReadState) {
        listenerState = value
        if (!connected) entries.clear()
        changed()
    }

    fun replace(snapshot: List<Entry>, state: NotificationReadState) {
        listenerState = state
        lastSnapshotAt = System.currentTimeMillis()
        entries.clear()
        snapshot.forEach { entries[it.key] = it }
        changed()
    }

    fun update(entry: Entry) {
        entries[entry.key] = entry
        changed()
    }

    fun remove(key: String) {
        if (entries.remove(key) != null) changed()
    }

    fun follow(key: String) {
        check(entries.containsKey(key)) { "해당 알림이 사라졌습니다. Amap에서 내비게이션을 시작한 뒤 새로 고치세요" }
        selectedKey = key
        enabled = true
        preferences
            ?.edit()
            ?.putString("key", key)
            ?.putBoolean("enabled", true)
            ?.apply()
        changed()
    }

    fun stop() {
        enabled = false
        preferences
            ?.edit()
            ?.putBoolean("enabled", false)
            ?.apply()
        changed()
    }

    private fun changed() = observers.toList().forEach { it() }
}

internal class NavigationNotifications : NotificationListenerService() {
    private val reader =
        object : NavigationNotificationReader {
            override fun snapshot(): List<NavigationFeed.Entry> =
                checkNotNull(activeNotifications) { "알림 스냅샷을 사용할 수 없음" }
                    .filter { it.packageName == NavigationFeed.PACKAGE }
                    .mapNotNull(::parseSafely)

            override fun unbind() = requestUnbind()
        }

    override fun onCreate() {
        super.onCreate()
        NavigationFeed.initialize(this)
        initialize(this)
        PhoneAlerts.load(this)
    }

    override fun onListenerConnected() {
        // Gmail for the mail widget: start from what is showing now.
        runCatching { activeNotifications?.filter { it.packageName == MailFeed.PACKAGE }?.let(MailFeed::reset) }
        recovery!!.connected(reader)
    }

    override fun onListenerDisconnected() {
        recovery!!.disconnected(reader)
    }

    override fun onNotificationPosted(notification: StatusBarNotification) {
        // Another app's malformed extras must not take down the listener (and navigation with it).
        try {
            if (notification.packageName == MailFeed.PACKAGE) MailFeed.posted(notification)
            PhoneAlerts.posted(this, notification)
        } catch (failure: Exception) { Log.w("OpenRayneo", "알림 읽기 실패: ${failure.javaClass.simpleName}") }
        if (notification.packageName != NavigationFeed.PACKAGE || recovery?.owns(reader) != true)
            return
        val entry = parseSafely(notification)
        if (entry != null) NavigationFeed.update(entry) else NavigationFeed.remove(notification.key)
    }

    override fun onNotificationRemoved(notification: StatusBarNotification) {
        if (notification.packageName == MailFeed.PACKAGE) MailFeed.removed(notification.key)
        PhoneAlerts.removed(notification.key)
        if (notification.packageName == NavigationFeed.PACKAGE && recovery?.owns(reader) == true)
            NavigationFeed.remove(notification.key)
    }

    private fun parseSafely(item: StatusBarNotification): NavigationFeed.Entry? =
        try {
            parse(item)
        } catch (failure: Exception) {
            Log.w("OpenRayneo", "Amap 알림 파싱 실패: ${failure.javaClass.simpleName}")
            null
        }

    private fun parse(item: StatusBarNotification): NavigationFeed.Entry? {
        val notification = item.notification
        if (notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return null
        if (notification.channelId != "ROUTE_CHANNEL_ID" && notification.category != "navigation")
            return null
        val extras = notification.extras ?: Bundle.EMPTY
        val texts =
            buildList {
                    for (key in
                        listOf(
                            Notification.EXTRA_TITLE,
                            Notification.EXTRA_TEXT,
                            Notification.EXTRA_BIG_TEXT,
                            Notification.EXTRA_SUB_TEXT,
                            Notification.EXTRA_SUMMARY_TEXT,
                        )) {
                        extras
                            .getCharSequence(key)
                            ?.toString()
                            ?.trim()
                            ?.takeIf { it.isNotBlank() }
                            ?.let(::add)
                    }
                    extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.forEach { value ->
                        value?.toString()?.trim()?.takeIf { it.isNotBlank() }?.let(::add)
                    }
                    runCatching { extras.getString("miui.focus.param")?.let(::JSONObject) }
                        .getOrNull()
                        ?.let { focus ->
                            for (key in listOf("title", "content")) focus
                                .optString(key)
                                .takeIf { it.isNotBlank() }
                                ?.let(::add)
                        }
                }
                .distinct()
        return NavigationFeed.Entry(
            item.key,
            extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty(),
            texts,
            item.postTime,
            notification.channelId.orEmpty(),
        )
    }

    override fun onDestroy() {
        recovery?.disconnected(reader)
        super.onDestroy()
    }

    companion object {
        private var recovery: NotificationRecovery? = null
        private val main = Handler(Looper.getMainLooper())

        private fun initialize(context: Context) {
            if (recovery != null) return
            val application = context.applicationContext
            val component = ComponentName(application, NavigationNotifications::class.java)
            recovery =
                NotificationRecovery(
                    authorized = {
                        application
                            .getSystemService(NotificationManager::class.java)
                            .isNotificationListenerAccessGranted(component)
                    },
                    bind = { requestRebind(component) },
                    resetBinding = { if (Build.VERSION.SDK_INT >= 34) requestUnbind(component) },
                    schedule = { task, delay -> main.postDelayed(task, delay) },
                    cancel = { main.removeCallbacks(it) },
                    changed = NavigationFeed::connection,
                    replace = NavigationFeed::replace,
                    log = { Log.i("OpenRayneo", it) },
                )
        }

        /**
         * App foreground entry and background health checks resnapshot even if already connected.
         */
        fun refresh(context: Context, foreground: Boolean = false) {
            initialize(context)
            recovery!!.refresh(manual = foreground)
        }

        /** User-requested recovery keeps authorization and the selected notification unchanged. */
        fun requestConnection(context: Context) {
            initialize(context)
            recovery!!.refresh(manual = true, restart = true)
        }
    }
}

internal object GaodeNotificationParser {
    data class Instruction(val direction: String, val meters: Int)

    private val actions =
        linkedMapOf(
            "向左前方行驶" to "좌전방",
            "向右前方行驶" to "우전방",
            "向左后方行驶" to "좌후방",
            "向右后方行驶" to "우후방",
            "进入左转专用道" to "좌측 유지",
            "进入左侧辅路" to "좌측 유지",
            "进入右侧辅路" to "우측 유지",
            "走左侧辅路" to "좌측 유지",
            "走右侧辅路" to "우측 유지",
            "左侧上匝道" to "좌측 유지",
            "右侧上匝道" to "우측 유지",
            "左前方转弯" to "좌전방",
            "右前方转弯" to "우전방",
            "向左转弯" to "좌회전",
            "向右转弯" to "우회전",
            "沿主路行驶" to "직진",
            "向左前方" to "좌전방",
            "向右前方" to "우전방",
            "向左后方" to "좌후방",
            "向右后方" to "우후방",
            "前方掉头" to "유턴",
            "左转掉头" to "유턴",
            "右转掉头" to "유턴",
            "继续直行" to "직진",
            "保持直行" to "직진",
            "靠左行驶" to "좌측 유지",
            "靠右行驶" to "우측 유지",
            "驶入匝道" to "우측 유지",
            "进入辅路" to "우측 유지",
            "到达目的地" to "도착",
            "到达终点" to "도착",
            "向左转" to "좌회전",
            "向右转" to "우회전",
            "上匝道" to "우측 유지",
            "走辅路" to "우측 유지",
            "直行" to "직진",
            "左转" to "좌회전",
            "右转" to "우회전",
            "掉头" to "유턴",
            "靠左" to "좌측 유지",
            "靠右" to "우측 유지",
        )
    private val action =
        actions.keys.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }
    private const val number = "([0-9]+(?:\\.[0-9]+)?)\\s*(公里|千米|米|km|m)"
    private const val roundabout =
        "(?:(?:进入|驶入)?环岛(?:[，,\\s]*(?:从)?第\\s*[0-9一二三四五六七八九十]+\\s*个?出口(?:驶出)?)?|从?第\\s*[0-9一二三四五六七八九十]+\\s*个?出口驶出环岛)"

    // Observed real notification: android.text = "直行314米｜高德导航中".
    private val roundaboutActionFirst =
        Regex("^$roundabout\\s*$number(?:[，,。｜|\\s]|$)", RegexOption.IGNORE_CASE)
    private val roundaboutDistanceFirst =
        Regex(
            "^(?:前方\\s*)?$number\\s*(?:后|处)?[，,\\s]*$roundabout(?:[，,。｜|\\s]|进入|驶入|$)",
            RegexOption.IGNORE_CASE,
        )
    private val roundaboutImmediate =
        Regex(
            "^(?:请\\s*)?(?:(?:进入|驶入)?环岛[，,\\s]*(?:从)?第\\s*[0-9一二三四五六七八九十]+\\s*个?出口(?:驶出)?|从?第\\s*[0-9一二三四五六七八九十]+\\s*个?出口驶出环岛)(?:[，,。｜|\\s]|$)",
        )
    private val actionFirst =
        Regex("^($action)\\s*$number(?:[，,。｜|\\s]|$)", RegexOption.IGNORE_CASE)
    private val distanceFirst =
        Regex(
            "^(?:前方\\s*)?$number\\s*(?:后|处)?[，,\\s]*($action)(?:[，,。｜|\\s]|进入|驶入|沿|$)",
            RegexOption.IGNORE_CASE,
        )
    private val arrivalImmediate =
        Regex("^(?:已|即将)?到达(?:目的地|终点)(?:附近)?(?:[，,。！!｜|\\s]|$)")

    fun parse(texts: List<String>): Instruction? {
        for (text in texts) {
            val normalized = text.trim()
            val rbFirst = roundaboutActionFirst.find(normalized)
            if (rbFirst != null)
                return distanceInstruction("회전교차로", rbFirst.groupValues[1], rbFirst.groupValues[2])
            val rbSecond = roundaboutDistanceFirst.find(normalized)
            if (rbSecond != null)
                return distanceInstruction("회전교차로", rbSecond.groupValues[1], rbSecond.groupValues[2])
            if (roundaboutImmediate.containsMatchIn(normalized))
                return Instruction("회전교차로", 0)
            val first = actionFirst.find(normalized)
            if (first != null)
                return instruction(first.groupValues[1], first.groupValues[2], first.groupValues[3])
            val second = distanceFirst.find(normalized)
            if (second != null)
                return instruction(
                    second.groupValues[3],
                    second.groupValues[1],
                    second.groupValues[2],
                )
            if (arrivalImmediate.containsMatchIn(normalized))
                return Instruction("도착", 0)
        }
        return null
    }

    private fun instruction(action: String, value: String, unit: String): Instruction? {
        val direction = actions[action] ?: return null
        return distanceInstruction(direction, value, unit)
    }

    private fun distanceInstruction(direction: String, value: String, unit: String): Instruction? {
        val distance = value.toDoubleOrNull() ?: return null
        val meters = distance * if (unit.lowercase() in setOf("公里", "千米", "km")) 1000 else 1
        if (!meters.isFinite() || meters !in 0.0..9999.0) return null
        return Instruction(direction, meters.roundToInt())
    }
}
