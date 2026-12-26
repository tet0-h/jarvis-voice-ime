package dev.jarvis.ime

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class SetupActivity : Activity() {
    private lateinit var micStatus: TextView
    private lateinit var hostStatus: TextView
    private val hostSettings by lazy { HostSettings(this) }
    private lateinit var voiceStatus: TextView
    private val voiceSettings by lazy { HostSettings(this, GatewayRoute.CLOUD_VOICE) }
    private val personalSettings by lazy { HostSettings(this, GatewayRoute.PERSONAL) }
    private val uiPreferences by lazy { UiPreferences(this) }
    private val userDictionary by lazy { UserDictionaryStore(this) }
    private var pending: PersonalEnrollment? = null
    private var refreshPersonalUi: (() -> Unit)? = null
    private var refreshSoundCueUi: (() -> Unit)? = null
    private var refreshMicSourceUi: (() -> Unit)? = null
    private var refreshDictionaryUi: (() -> Unit)? = null
    private val importRequest = 41
    private val voiceRequest = 42
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(32), dp(16), dp(16))
            isFocusableInTouchMode = true
        }
        fun addButton(label: String, onPress: () -> Unit) {
            panel.addView(Button(this).apply {
                text = label
                minHeight = dp(72)
                setOnClickListener { onPress() }
            })
        }
        panel.addView(TextView(this).apply {
            text = "JARVIS 音声入力\n手動録音は送信ボタンでUSB中継へ。音声セッションは同意後、発話ごとに選択した中継（USB経由のGoogle、Wi-Fiモック、ホスト試験、クラウド Gemini 有料試験、$PERSONAL_LABEL［グローバル・Google Cloud 有料］）へ自動送信します。"
            textSize = 21f
        })
        addButton("1. キーボード設定を開く") {
            startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
        }
        addButton("2. 入力方法を選択・元に戻す") {
            getSystemService(InputMethodManager::class.java)?.showInputMethodPicker()
        }
        addButton("3. マイク権限をリクエスト") {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 10)
            else updateMicStatus()
        }
        micStatus = TextView(this)
        panel.addView(micStatus)
        addSoundCueSettings(panel)
        addMicSourceSettings(panel)
        addDictionarySettings(panel)
        fun addField(label: String, type: Int) {
            panel.addView(EditText(this).apply {
                hint = label
                inputType = type
                minHeight = dp(52)
                importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO
                isSaveEnabled = false
            })
        }
        addField("通常欄 A（ダミー文字のみ）", InputType.TYPE_CLASS_TEXT)
        addField("通常欄 B（フォーカス切替確認用）", InputType.TYPE_CLASS_TEXT)
        addField("パスワード欄（入力しない）",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        fun addSettings(label: String, request: Int, settings: HostSettings): TextView {
            val status = TextView(this)
            panel.addView(status)
            addButton("${label}の設定ファイルを選ぶ") {
                val picker = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                }
                try {
                    startActivityForResult(picker, request)
                } catch (_: ActivityNotFoundException) {
                    status.text = "この端末ではファイル選択を利用できません"
                }
            }
            addButton("端末の${label}設定を削除") {
                status.text = if (settings.clear()) "端末の設定を削除しました。失効は中継側で行ってください"
                    else "設定を削除できませんでした"
            }
            return status
        }
        addPersonalSettings(panel)
        hostStatus = addSettings("ホスト試験", importRequest, hostSettings)
        voiceStatus = addSettings("クラウド Gemini（有料試験）", voiceRequest, voiceSettings)
        setContentView(ScrollView(this).apply { addView(panel) })
        panel.requestFocus()
    }
    private fun addSoundCueSettings(panel: LinearLayout) {
        val status = TextView(this).apply { isSaveEnabled = false }
        val toggle = Button(this).apply { minHeight = dp(72); isAllCaps = false }
        fun refresh() {
            val enabled = uiPreferences.soundCueEnabled
            status.text = if (enabled) {
                "効果音：ON（話せる・確定・エラーを短い音で通知。録音開始前に鳴らして回り込みを防ぎます）"
            } else {
                "効果音：OFF（標準。必要な場合だけ ON にしてください）"
            }
            toggle.text = if (enabled) "効果音を OFF にする" else "効果音を ON にする（話せる・確定・エラー）"
        }
        toggle.setOnClickListener {
            uiPreferences.soundCueEnabled = !uiPreferences.soundCueEnabled
            refresh()
        }
        refreshSoundCueUi = ::refresh
        refresh()
        panel.addView(status)
        panel.addView(toggle)
    }
    private fun addMicSourceSettings(panel: LinearLayout) {
        val status = TextView(this).apply { isSaveEnabled = false }
        val toggle = Button(this).apply { minHeight = dp(72); isAllCaps = false }
        fun refresh() {
            val current = uiPreferences.micSource
            status.text = "マイク入力：${current.label}（水音や換気扇が多い場合は録音診断で比較できます）"
            toggle.text = "マイク入力を ${current.next().label} に切替"
        }
        toggle.setOnClickListener {
            uiPreferences.micSource = uiPreferences.micSource.next()
            refresh()
        }
        refreshMicSourceUi = ::refresh
        refresh()
        panel.addView(status)
        panel.addView(toggle)
    }
    private fun addDictionarySettings(panel: LinearLayout) {
        val status = TextView(this).apply { isSaveEnabled = false }
        val readingInput = EditText(this).apply {
            hint = "読み／誤変換（例: バイト）"
            inputType = InputType.TYPE_CLASS_TEXT
            minHeight = dp(52)
            importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO
            isSaveEnabled = false
        }
        val replacementInput = EditText(this).apply {
            hint = "候補表記（例: Vite）"
            inputType = InputType.TYPE_CLASS_TEXT
            minHeight = dp(52)
            importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO
            isSaveEnabled = false
        }
        val addButton = Button(this).apply {
            text = "ユーザー辞書に追加"
            minHeight = dp(72)
            isAllCaps = false
        }
        val listPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun refresh(feedback: String? = null) {
            val entries = userDictionary.entries()
            status.text = buildString {
                append("ユーザー辞書（${entries.size}/${DictionaryEntry.MAX_ENTRIES}件）：登録した語が下書きに出ると候補ボタンや「ジャービス、候補1」で置換できます（自動置換しません）。個人用音声送信時は変換後の表記のみを認識ヒントとして送信します（中継には保存しません）")
                if (!feedback.isNullOrEmpty()) append("\n").append(feedback)
            }
            listPanel.removeAllViews()
            for (entry in entries) {
                listPanel.addView(Button(this).apply {
                    text = "${entry.reading} → ${entry.replacement}（押して削除）"
                    minHeight = dp(72)
                    isAllCaps = false
                    setOnClickListener {
                        AlertDialog.Builder(this@SetupActivity)
                            .setMessage("「${entry.reading} → ${entry.replacement}」を辞書から削除しますか？")
                            .setNegativeButton("キャンセル", null)
                            .setPositiveButton("削除") { _, _ ->
                                userDictionary.remove(entry)
                                refresh("削除しました")
                            }.show()
                    }
                })
            }
        }
        addButton.setOnClickListener {
            val result = userDictionary.add(
                readingInput.text.toString(),
                replacementInput.text.toString(),
            )
            when (result) {
                UserDictionaryStore.AddResult.ADDED -> {
                    readingInput.setText("")
                    replacementInput.setText("")
                    refresh("辞書に追加しました")
                }
                UserDictionaryStore.AddResult.DUPLICATE -> refresh("同じ候補はすでに登録済みです")
                UserDictionaryStore.AddResult.FULL -> refresh("上限（${DictionaryEntry.MAX_ENTRIES}件）に達しています")
                UserDictionaryStore.AddResult.INVALID -> refresh("読みと別の候補表記を入力してください")
            }
        }
        refreshDictionaryUi = { refresh() }
        refresh()
        panel.addView(status)
        panel.addView(readingInput)
        panel.addView(replacementInput)
        panel.addView(addButton)
        panel.addView(listPanel)
    }
    private fun addPersonalSettings(panel: LinearLayout) {
        val status = TextView(this).apply {
            text = personalSettings.read()?.let { "$PERSONAL_LABEL 登録済み" }
                ?: "$PERSONAL_LABEL は未登録です。初回だけ専用の HTTPS 中継 URL を入力してください。"
            isSaveEnabled = false
        }
        val quickStartStatus = TextView(this).apply { isSaveEnabled = false }
        val quickStartToggle = Button(this).apply { minHeight = dp(72); isAllCaps = false }
        val origin = EditText(this).apply {
            hint = "https://…run.app"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO
            isSaveEnabled = false
        }
        val code = TextView(this).apply {
            setTextIsSelectable(true)
            isSaveEnabled = false
        }
        val prepare = Button(this).apply { text = "登録用の照合コードを作成"; minHeight = dp(72) }
        val finish = Button(this).apply { text = "管理者の承認後に登録"; minHeight = dp(72); isEnabled = false }
        val remove = Button(this).apply { text = "個人用の登録をこの端末から削除"; minHeight = dp(72) }
        fun refresh() {
            val config = personalSettings.read()
            val registered = config != null
            val quickApproved = uiPreferences.isPersonalQuickStartApproved(config)
            origin.isEnabled = !registered && pending == null
            prepare.isEnabled = !registered
            finish.isEnabled = pending != null
            remove.isEnabled = true
            code.text = pending?.publicCode.orEmpty()
            quickStartToggle.isEnabled = registered
            quickStartStatus.text = when {
                !registered -> "1タップ開始：端末登録後に設定できます（標準は毎回同意）"
                quickApproved -> "1タップ開始：ON（登録済みの個人用のみ1回押しで開始。登録や接続先が変わると自動解除）"
                else -> "1タップ開始：OFF（毎回「同意して開始」の2回押し）"
            }
            quickStartToggle.text = when {
                !registered -> "1タップ開始（端末登録後に設定可能）"
                quickApproved -> "1タップ開始を OFF に戻す"
                else -> "1タップ開始を ON にする（個人用のみ）"
            }
        }
        quickStartToggle.setOnClickListener {
            val config = personalSettings.read()
            if (config == null) {
                refresh()
                return@setOnClickListener
            }
            if (uiPreferences.isPersonalQuickStartApproved(config)) {
                uiPreferences.clearPersonalQuickStart()
                refresh()
                return@setOnClickListener
            }
            AlertDialog.Builder(this)
                .setTitle("1タップ開始を有効にしますか？")
                .setMessage("${config.personalConsent()}\n\n有効にすると、次回から「音声入力を開始」の1回押しで録音と自動送信が始まります。登録削除や送信先・方式の変更で自動的に解除されます。")
                .setNegativeButton("キャンセル", null)
                .setPositiveButton("同意して有効にする") { _, _ ->
                    val latest = personalSettings.read()
                    if (latest != null && latest.matches(config)) {
                        uiPreferences.approvePersonalQuickStart(latest)
                    }
                    refresh()
                }.show()
        }
        prepare.setOnClickListener {
            val url = origin.text.toString().trim()
            if (!GatewayConfig.personalOrigin(url)) {
                status.text = "専用 URL を確認してください。末尾の / は不要です。"
                return@setOnClickListener
            }
            pending = PersonalEnrollment(url)
            status.text = "$url\n照合コードを選択・コピーし、5分以内に管理者が承認してください。再作成すると前のコードは使えません。"
            refresh()
        }
        finish.setOnClickListener {
            val request = pending ?: return@setOnClickListener
            if (!request.valid()) {
                pending = null
                status.text = "照合コードが期限切れです。作成し直してください。"
                refresh()
                return@setOnClickListener
            }
            AlertDialog.Builder(this)
                .setTitle("$PERSONAL_LABEL の端末登録")
                .setMessage("${request.origin}\n承認した中継と一致しますか？ 登録時は録音しません。音声送信には毎回セッション開始の同意が必要です。")
                .setNegativeButton("キャンセル", null)
                .setPositiveButton("登録する") { _, _ ->
                    pending = null
                    code.text = ""
                    prepare.isEnabled = false
                    finish.isEnabled = false
                    remove.isEnabled = false
                    status.text = "登録中…"
                    Thread({
                        val record = try { request.exchange() } catch (_: Exception) { null }
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            if (record != null && personalSettings.save(record)) {
                                uiPreferences.clearPersonalQuickStart()
                                status.text = "$PERSONAL_LABEL 登録済み"
                            } else {
                                status.text = "登録を確認できません。自動再送はしません。中継側で端末を失効させてから再登録してください。"
                            }
                            refresh()
                        }
                    }, "jarvis-personal-register").start()
                }.show()
        }
        remove.setOnClickListener {
            AlertDialog.Builder(this)
                .setMessage("端末の個人用設定を削除しますか？ 中継側の失効は管理者が別途行ってください。")
                .setNegativeButton("キャンセル", null)
                .setPositiveButton("削除") { _, _ ->
                    pending = null
                    uiPreferences.clearPersonalQuickStart()
                    status.text = if (personalSettings.clear()) "端末設定を削除しました。中継側でも失効してください。"
                        else "削除に失敗しました。中継側で失効してください。"
                    refresh()
                }.show()
        }
        refreshPersonalUi = ::refresh
        refresh()
        panel.addView(status)
        panel.addView(quickStartStatus)
        panel.addView(quickStartToggle)
        panel.addView(origin)
        panel.addView(prepare)
        panel.addView(code)
        panel.addView(finish)
        panel.addView(remove)
    }

    override fun onResume() {
        super.onResume()
        updateMicStatus()
        refreshSoundCueUi?.invoke()
        refreshMicSourceUi?.invoke()
        refreshDictionaryUi?.invoke()
        refreshPersonalUi?.invoke()
        hostStatus.text = hostSettings.read()?.let { "ホスト試験：設定済み" }
            ?: "ホスト試験：未設定、期限切れ、または無効"
        voiceStatus.text = voiceSettings.read()?.let { "クラウド Gemini（有料試験）：設定済み" }
            ?: "クラウド Gemini：未設定、期限切れ、または無効"
    }
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val voice = when (requestCode) {
            importRequest -> false
            voiceRequest -> true
            else -> return
        }
        val settings = if (voice) voiceSettings else hostSettings
        val status = if (voice) voiceStatus else hostStatus
        val uri = data?.data ?: return
        if (uri.scheme != "content") return
        Thread({
            val bundle = try {
                contentResolver.openInputStream(uri)?.use { input ->
                    val bytes = ByteArray(1025)
                    var size = 0
                    while (size < bytes.size) {
                        val count = input.read(bytes, size, bytes.size - size)
                        if (count <= 0) break
                        size += count
                    }
                    require(size <= 1024)
                    String(bytes, 0, size, Charsets.UTF_8)
                }
            } catch (_: Exception) { null }
            val config = bundle?.let { settings.parse(it) }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (config == null || bundle == null) {
                    status.text = "無効または期限切れの設定です。変更しませんでした"
                    return@runOnUiThread
                }
                AlertDialog.Builder(this)
                    .setTitle(if (voice) "有料の実文字起こし・Google Gemini への送信先" else "試験用の音声送信先を確認")
                    .setMessage("${config.endpoint}\n信頼する中継と一致する場合だけ保存してください。元のファイルは保存後に削除してください。")
                    .setNegativeButton("キャンセル", null)
                    .setPositiveButton("保存") { _, _ ->
                        status.text = if (settings.save(bundle)) "${config.destination}：設定済み"
                            else "設定を保存できませんでした。期限と端末の鍵を確認してください"
                    }.show()
            }
        }, "jarvis-host-import").start()
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code == 10) updateMicStatus()
    }
    private fun updateMicStatus() {
        micStatus.text = if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
            "マイク権限：許可済み" else "マイク権限：未許可（テスト入力は利用可能）"
    }
}
