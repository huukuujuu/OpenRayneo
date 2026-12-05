// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.provider.ContactsContract
import android.speech.RecognizerIntent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

internal class MainActivity : ComponentActivity() {
    private val model: AppModel by viewModels()
    private var exportRecord: String? = null
    private val exportAudio = registerForActivityResult(ActivityResultContracts.CreateDocument("audio/wav")) { uri ->
        val id = exportRecord; exportRecord = null
        if (uri != null && id != null) model.exportRecording(id, uri)
    }
    // The pending request lives in the view model, so it survives the activity being recreated behind the file picker.
    private val exportText = registerForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) { uri ->
        val request = model.pendingTextExport; model.pendingTextExport = null
        if (uri != null && request != null) model.exportRecords(request.first, request.second, uri)
    }
    private var voiceSource = AnswerSource.MOBILE_AGENT
    private val contact = registerForActivityResult(ActivityResultContracts.PickContact()) { uri ->
        if (uri != null) model.attempt {
            contentResolver.query(uri, arrayOf(ContactsContract.Contacts.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) model.selectedContact = SelectedContact(cursor.getString(0), uri.toString())
            }
        }
    }
    private val permissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            model.refreshPermissions()
            if (model.wantsScan) {
                model.wantsScan = false
                if (model.bluetoothAllowed) model.scan()
                else model.error = "안경 연결에는 근처 기기 권한이 필요합니다. 나중에 설정에서 허용할 수 있으며 다른 설정은 계속 사용할 수 있습니다."
            }
        }
    private val locationPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (PhoneLocation.allowed(this)) model.attempt { model.service().enableLocationWhileVisible() }
    }
    private val importFile =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null)
                model.attempt {
                    val bytes = contentResolver.openInputStream(uri)!!.use { it.readNBytes(16385) }
                    require(bytes.size <= 16384) { "설정 파일이 너무 큼" }
                    model.importConfig(JSONObject(String(bytes, Charsets.UTF_8)))
                }
        }
    private val speech =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                val text =
                    result.data
                        ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                        ?.firstOrNull()
                        .orEmpty()
                if (voiceSource == AnswerSource.MOBILE_AGENT) model.phoneDraft = text
                else model.computerDraft = text
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        voiceSource =
            savedInstanceState?.getString("voiceSource")?.let(AnswerSource::valueOf)
                ?: AnswerSource.MOBILE_AGENT
        enableEdgeToEdge()
        setContent {
            CompanionTheme(model.appearance) {
                CompanionApp(
                    model,
                    UiActions(
                        bluetoothPermission = {
                            permissions.launch(arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT))
                        },
                        exportRecording = { id -> exportRecord = id; exportAudio.launch("OpenRayneo-meeting-$id.wav") },
                        exportRecords = { ids, title -> model.pendingTextExport = ids to title; exportText.launch("OpenRayneo-${RecordExport.fileName(title)}.md") },
                        contact = { contact.launch(null) },
                        calendarPermission = { permissions.launch(arrayOf(Manifest.permission.READ_CALENDAR)) },
                        ankiPermission = { permissions.launch(arrayOf(AnkiDroid.PERMISSION)) },
                        locationPermission = { locationPermission.launch(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)) },
                        scan = {
                            if (model.bluetoothAllowed) model.scan()
                            else {
                                model.wantsScan = true
                                permissions.launch(
                                    arrayOf(
                                        Manifest.permission.BLUETOOTH_SCAN,
                                        Manifest.permission.BLUETOOTH_CONNECT,
                                    )
                                )
                            }
                        },
                        notificationAccess = {
                            model.attempt {
                                startActivity(
                                    Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                                )
                            }
                        },
                        notificationPermission = {
                            permissions.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
                        },
                        appSettings = {
                            startActivity(
                                Intent(
                                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    Uri.parse("package:$packageName"),
                                )
                            )
                        },
                        openGaode = {
                            model.attempt {
                                startActivity(
                                    checkNotNull(
                                        packageManager.getLaunchIntentForPackage(
                                            NavigationFeed.PACKAGE
                                        )
                                    ) {
                                        "먼저 휴대폰에 Amap(가오더 지도)을 설치하세요"
                                    }
                                )
                            }
                        },
                        importConfig = {
                            importFile.launch(arrayOf("application/json", "text/plain"))
                        },
                        voice = { source ->
                            model.attempt {
                                voiceSource = source
                                speech.launch(
                                    Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                                        .putExtra(
                                            RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                                            RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
                                        )
                                        .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
                                )
                            }
                        },
                        switchOfficialApp = { official -> switchGlassesApp(official) },
                    ),
                )
            }
        }
    }

    /**
     * Hands the glasses to the official RayNeo app (or takes them back) without unpairing.
     * Only one app can hold the link, so the current one releases it first.
     */
    private fun switchGlassesApp(official: Boolean) {
        if (model.switchingApps) return
        if (!official && !model.bluetoothAllowed) {
            model.error = "안경에 연결하려면 근처 기기 권한이 필요합니다. 설정에서 먼저 허용해 주세요."
            return
        }
        val launch = if (official) AppSwitcher.findOfficialLaunchIntent(packageManager) else null
        if (official && launch == null) {
            model.error = "RayNeo 공식 앱이 설치되어 있지 않습니다."
            return
        }
        model.switchingApps = true
        lifecycleScope.launch {
            try {
                if (official) {
                    model.attempt { model.service().disconnect() }
                    val released = withTimeoutOrNull(8000) {
                        while (model.state.glasses.link.phase != LinkPhase.DISCONNECTED || model.state.glasses.disconnecting) delay(100)
                    } != null
                    if (!released) { model.error = "안경 연결을 놓지 못했습니다. '연결 해제'를 누른 뒤 다시 시도하세요."; return@launch }
                    model.attempt { startActivity(launch!!); model.notice = "안경 연결을 놓고 공식 앱으로 넘겼습니다. 페어링은 그대로입니다." }
                } else if (model.state.glasses.link.phase == LinkPhase.FULL) {
                    model.notice = "이미 안경에 연결되어 있습니다."
                } else {
                    val listed = runCatching { model.service().connection.showBonded() }
                    if (listed.isFailure) { model.error = listed.exceptionOrNull()?.message ?: "저장된 안경을 불러오지 못했습니다"; return@launch }
                    delay(600)
                    val saved = model.lastGlassesAddress
                    val choices = model.state.devices
                    val selected = if (saved.isNotBlank()) choices.firstOrNull { (it.classicAddress ?: it.bluetooth.address) == saved } else choices.singleOrNull()
                    if (selected != null) model.connect(selected, false)
                    else model.notice = "지난번 안경을 찾지 못했습니다. 공식 앱에서 연결을 끊었는지 확인한 뒤 '연결'에서 직접 골라 주세요."
                }
            } finally {
                model.switchingApps = false
            }
        }
    }

    override fun onResume() {
        super.onResume()
        model.refreshPermissions()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("voiceSource", voiceSource.name)
        super.onSaveInstanceState(outState)
    }
}

internal data class UiActions(
    val bluetoothPermission: () -> Unit,
    val exportRecording: (String) -> Unit,
    /** Records as one Markdown file; the title names the file and, for several records, heads it. */
    val exportRecords: (List<String>, String) -> Unit,
    val contact: () -> Unit,
    val calendarPermission: () -> Unit,
    val ankiPermission: () -> Unit,
    val locationPermission: () -> Unit,
    val scan: () -> Unit,
    val notificationAccess: () -> Unit,
    val notificationPermission: () -> Unit,
    val appSettings: () -> Unit,
    val openGaode: () -> Unit,
    val importConfig: () -> Unit,
    val voice: (AnswerSource) -> Unit,
    /** true: release the glasses and open the official RayNeo app; false: take the saved glasses back. */
    val switchOfficialApp: (Boolean) -> Unit,
)
