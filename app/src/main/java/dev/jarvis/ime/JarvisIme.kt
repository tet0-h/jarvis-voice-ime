package dev.jarvis.ime

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioRecord
import android.media.AudioAttributes
import android.media.AudioTrack
import android.media.AudioFormat
import android.media.MediaRecorder
import android.os.SystemClock
import java.util.concurrent.Executors
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

internal fun android.content.Context.dp(value: Int) =
    (value * resources.displayMetrics.density + .5f).toInt()

class JarvisIme : InputMethodService() {
    private val handler = Handler(Looper.getMainLooper())
    private val draft = DraftSession()
    private val consent = SessionConsent()
    private var sessionConfig: GatewayConfig? = null
    private var pendingConfig: GatewayConfig? = null
    private val destination get() = sessionConfig?.destination.orEmpty()
    private val personalSettings by lazy { HostSettings(this, GatewayRoute.PERSONAL) }
    private val voiceSettings by lazy { HostSettings(this, GatewayRoute.CLOUD_VOICE) }
    private val hostSettings by lazy { HostSettings(this) }
    private val uiPreferences by lazy { UiPreferences(this) }
    private val userDictionary by lazy { UserDictionaryStore(this) }
    private var cachedDictionary: List<DictionaryEntry> = emptyList()
    private val dismissedCandidates = mutableMapOf<String, Int>()
    private var activeCandidates: CandidateGroup? = null
    private val cuePlayer = SoundCuePlayer()
    private var pendingMicStart: Runnable? = null
    private fun playCue(cue: SoundCue): Long {
        if (!uiPreferences.soundCueEnabled) return 0L
        return if (cuePlayer.play(cue)) cue.micDelayMs else 0L
    }
    private fun readConfig(route: GatewayRoute) = when (route) {
        GatewayRoute.PERSONAL -> personalSettings.read()
        GatewayRoute.CLOUD_VOICE -> voiceSettings.read()
        GatewayRoute.HOST_TEST -> hostSettings.read()
        GatewayRoute.USB -> GatewayConfig.read(filesDir, wifi = false)
        GatewayRoute.WIFI_MOCK -> GatewayConfig.read(filesDir, wifi = true)
    }
    private fun current(config: GatewayConfig) = config.matches(readConfig(config.route))
    private var pendingWav: ByteArray? = null
    private var preparedAt = 0L
    private var guidedFeedback = ""
    private val consentTimeout = Runnable {
        if (consent.expired(now())) {
            clearConsent()
            render("マイク OFF")
        }
    }
    private var guided: GuidedSession? = null
    private var gate: UtteranceGate? = null
    private var segmentAt = 0L
    private var upload: GatewayUpload? = null
    private val sessionTimeout = Runnable {
        stopCapture()
        render("音声セッション終了：時間上限。下書きは保持しました")
    }
    private fun now() = SystemClock.elapsedRealtime()
    private fun microphoneAllowed() =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    private val worker = Executors.newSingleThreadExecutor()
    private enum class DiagnosticMode(val label: String) { AUTO("自動"), MANUAL("手動") }
    private data class LocalClip(
        val rate: Int,
        val samples: ShortArray,
        val reason: String,
        val sourceLabel: String,
        val noiseFloorRms: Int?,
    ) {
        val durationMs get() = samples.size * 1000L / rate
    }
    private var diagnosticMode: DiagnosticMode? = null
    private var diagnosticSource: MicSource = MicSource.MIC
    private val diagnosticClips = mutableMapOf<DiagnosticMode, LocalClip>()
    private var diagnosticPanel: LinearLayout? = null
    private var diagnosticButtons: DiagnosticButtons? = null
    private data class DiagnosticButtons(
        val open: Button, val source: Button, val auto: Button, val manual: Button, val stop: Button,
        val playAuto: Button, val playManual: Button, val close: Button
    )
    private var diagnosticOpen = false
    private var player: AudioTrack? = null
    private val finishPlayback = Runnable { releasePlayback(); render() }
    private val expireDiagnostic = Runnable {
        if (diagnosticOpen) {
            stopCapture()
            render("録音診断を終了しました：時間切れ。音声は消去済み")
        }
    }
    private var recorder: AudioRecord? = null
    private var pcm: PcmCapture? = null
    private val samples = ShortArray(4096)
    private var started = 0L
    private var captureToken = 0L
    private val collect = object : Runnable {
        override fun run() {
            val source = recorder ?: return
            val buffer = pcm ?: return
            if (!canUse || captureToken != draft.activeToken || !microphoneAllowed()) {
                stopCapture()
                render("録音を停止しました")
                return
            }
            val n = try { source.read(samples, 0, samples.size, AudioRecord.READ_NON_BLOCKING) }
                catch (_: RuntimeException) { -1 }
            if (n < 0) { stopCapture(); playCue(SoundCue.ERROR); render("録音エラー：下書きは保持しました"); return }
            val detector = gate
            if (detector == null) {
                buffer.add(samples, n)
                samples.fill(0)
                if (now() - started >= 8000) {
                    if (diagnosticMode != null) finishDiagnostic("8秒の上限")
                    else finishCapture()
                } else {
                    render(if (diagnosticMode != null) "手動：録音中。話し終えたら「録音停止」（最大8秒）"
                        else "録音中（最大8秒）・ピーク ${buffer.peak * 100 / 32768}%")
                    handler.postDelayed(this, 40)
                }
                return
            }
            val tick = now()
            val testing = diagnosticMode == DiagnosticMode.AUTO
            val session = guided
            if (if (testing) tick - started >= 30_000
                else session == null || !session.canSend(tick) || session.idle(tick) || sessionConfig?.valid() != true) {
                samples.fill(0)
                stopCapture()
                render(if (testing) "録音診断を終了しました：発話待ち30秒の上限。音声は消去済み"
                    else "音声セッション終了：時間上限。下書きは保持しました")
                return
            }
            val wasStarted = detector.started
            val result = detector.record(samples, n, buffer)
            if (detector.started && !wasStarted) segmentAt = tick
            samples.fill(0)
            if (result == GateResult.END ||
                (detector.hasSpeech && (buffer.isFull || tick - segmentAt >= 7750))) {
                if (testing) finishDiagnostic(if (result == GateResult.END) "無音判定" else "録音時間の上限")
                else finishCapture()
                return
            }
            if (result == GateResult.DROP) {
                buffer.clear()
                gate = UtteranceGate(source.sampleRate, UtteranceGate.DEFAULT_CALIBRATION_MS)
            }
            val speechDetected = gate?.started == true
            val prefix = if (speechDetected) "発話を録音中" else "次の発話を待っています"
            if (testing) render("自動［${diagnosticSource.shortLabel}］：$prefix（環境音基準 ${gate?.noiseFloorRms ?: 0}・端末内のみ）")
            else if (personalSession) {
                // Keep the last result separate from the live microphone state.
                if (speechDetected != wasStarted) render()
            } else render(listOf(guidedFeedback, "$prefix（無音で区切り、${destination}へ自動送信）").filter { it.isNotEmpty() }.joinToString("\n"))
            handler.postDelayed(this, 40)
        }
    }
    private var editorTarget: EditorTarget? = null
    private var safe = false
    private var visible = false
    private var selStart = -1
    private var selEnd = -1
    private var cursorRevision = 0L
    private var cursorAtRecording: VoiceCursor? = null
    private fun cursor() = VoiceCursor(selStart, selEnd, cursorRevision)
    private val commandWaitTimeout = Runnable {
        if (draft.expireCommandWait(SystemClock.elapsedRealtime()) && draft.activeToken == null && canUse) {
            render("コマンドの待ち時間が切れました。通常入力に戻ります")
        }
    }
    private var fakeIndex = 0
    private var message = ""
    private val personalSession get() = sessionConfig?.route == GatewayRoute.PERSONAL
    private var statusBanner: LinearLayout? = null
    private var stateText: TextView? = null
    private var microphoneText: TextView? = null
    private var feedbackText: TextView? = null
    private var previewLabel: TextView? = null
    private var preview: DraftPreviewView? = null
    private var present: Widgets? = null
    private var testToolsExpanded = false
    private var endpointDetails = ""
    private var finishingVoice = false
    private var editingAi = false
    private var pendingEdit: PendingEdit? = null
    private val busyNetwork get() = finishingVoice || editingAi
    private var confirmDrop = false
    private data class SelectionApproval(val start: Int, val end: Int, val revision: Long)
    private var replaceApproval: SelectionApproval? = null
    private val captureTimeout = Runnable {
        stopCapture()
        playCue(SoundCue.ERROR)
        render("文字起こし処理が時間切れ：下書きは保持しました")
    }
    private data class Widgets(
        val voice: Button, val demo: Button, val pause: Button,
        val undo: Button, val discard: Button, val commit: Button, val send: Button, val guided: Button, val wifi: Button, val host: Button, val cloudVoice: Button, val personal: Button,
        val finishSegment: Button,
        val editPanel: LinearLayout, val editHeader: TextView, val editPreview: TextView,
        val editApply: Button, val editDismiss: Button,
        val candidatePanel: LinearLayout, val candidateHeader: TextView,
        val candidateOptions: List<Button>, val candidateDismiss: Button,
        val testToggle: Button, val testPanel: LinearLayout,
        val connectionToggle: Button, val connectionDetails: TextView
    )
    private val canUse get() = visible && safe && currentInputConnection != null

    override fun onCreateInputView(): View {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setBackgroundColor(Color.rgb(14, 24, 32))
        }
        stateText = TextView(this).apply {
            textSize = 22f
            setTextColor(VoiceUiStatus.OFF.accentColor)
        }
        microphoneText = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.WHITE)
        }
        statusBanner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setBackgroundColor(VoiceUiStatus.OFF.bannerBgColor)
            addView(stateText)
            addView(microphoneText)
        }
        panel.addView(statusBanner, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })

        feedbackText = TextView(this).apply {
            textSize = 16f
            setTextColor(Color.WHITE)
            isSaveEnabled = false
        }
        previewLabel = TextView(this).apply {
            text = "下書き（未確定）"
            textSize = 14f
            setTextColor(Color.rgb(180, 211, 217))
        }
        preview = DraftPreviewView(this)
        fun btn(label: String, action: () -> Unit) = Button(this).apply {
            text = label
            isAllCaps = false
            minHeight = dp(72)
            setOnClickListener { action() }
        }
        fun rowIn(parent: LinearLayout, vararg buttons: Button) {
            parent.addView(LinearLayout(this).apply {
                buttons.forEachIndexed { i, b ->
                    addView(b, LinearLayout.LayoutParams(0, -2, 1f).apply {
                        if (i < buttons.lastIndex) marginEnd = dp(8)
                    })
                }
            })
        }
        val voice = btn("録音する") { startVoice() }
        val demo = btn("デモ入力") { addDemo() }
        val pause = btn("録音を終了") { pauseVoice() }
        val send = btn("USB中継へ送信") { sendWav() }
        val undo = btn("ひとつ戻す") { undoDraft() }
        val discard = btn("下書きを破棄") { discardDraft() }
        val commit = btn("入力欄に確定") { commitDraft() }
        val guidedButton = btn("USB 音声セッション") { startGuided(GatewayRoute.USB) }
        val wifiButton = btn("Wi-Fi モック") { startGuided(GatewayRoute.WIFI_MOCK) }
        val hostButton = btn("ホスト試験") { startGuided(GatewayRoute.HOST_TEST) }
        val personalButton = btn("音声入力を開始") { startGuided(GatewayRoute.PERSONAL) }
        val finishSegment = btn("今すぐ区切る") { finishSegmentNow() }
        val cloudButton = btn("クラウド Gemini（有料試験）") { startGuided(GatewayRoute.CLOUD_VOICE) }
        val editHeader = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.rgb(142, 240, 246))
            isSaveEnabled = false
        }
        val editPreview = TextView(this).apply {
            textSize = 16f
            setTextColor(Color.WHITE)
            isSaveEnabled = false
            setPadding(0, dp(4), 0, dp(6))
        }
        val editApply = btn("適用して") { applyPendingEditAction() }
        val editDismiss = btn("取り消し") { dismissPendingEditAction() }
        val editPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setBackgroundColor(Color.rgb(18, 44, 56))
            addView(editHeader)
            addView(editPreview)
            rowIn(this, editApply, editDismiss)
        }
        val candidateHeader = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.rgb(142, 240, 246))
            isSaveEnabled = false
        }
        val candidateOptions = List(UserDictionaryMatcher.MAX_OPTIONS) { index ->
            btn("") { applyCandidateButton(index + 1) }
        }
        val candidateDismiss = btn("そのまま") { dismissCandidatesButton() }
        val candidatePanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setBackgroundColor(Color.rgb(20, 38, 48))
            addView(candidateHeader)
            rowIn(this, *(candidateOptions + candidateDismiss).toTypedArray())
        }
        val testPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val testToggle = btn("試験ツールを開く") {
            if (canUse && draft.activeToken == null && !diagnosticOpen && !editingAi) {
                testToolsExpanded = !testToolsExpanded
                endpointDetails = ""
                val awaiting = consent.pending(now())
                if (!testToolsExpanded && awaiting != null && awaiting.route != GatewayRoute.PERSONAL) {
                    clearConsent()
                    render("マイク OFF")
                } else render()
            }
        }
        // Start/stop stays above the result and draft, whose contents may change size.
        rowIn(panel, personalButton, finishSegment)
        panel.addView(feedbackText)
        panel.addView(previewLabel)
        preview?.let { panel.addView(it, LinearLayout.LayoutParams(-1, it.previewHeight)) }
        panel.addView(editPanel, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(4)
            bottomMargin = dp(4)
        })
        panel.addView(candidatePanel, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(4)
            bottomMargin = dp(4)
        })
        rowIn(panel, undo, discard, commit)
        rowIn(panel, btn("IME切替") {
            stopCapture()
            render("マイク OFF")
            getSystemService(InputMethodManager::class.java)?.showInputMethodPicker()
        }, testToggle)
        panel.addView(testPanel)
        rowIn(testPanel, voice, demo, pause)
        rowIn(testPanel, guidedButton, wifiButton, hostButton)
        rowIn(testPanel, cloudButton, send)
        val diagnosticToggle = btn("録音診断（送信なし）") {
            if (!canUse || draft.activeToken != null) return@btn
            stopCapture()
            diagnosticSource = uiPreferences.micSource
            diagnosticOpen = true
            renewDiagnosticExpiry()
            render("録音診断：端末内だけで比較。音声はファイルに保存しません")
        }
        rowIn(testPanel, diagnosticToggle)
        val connectionDetails = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 16f
            isSaveEnabled = false
        }
        val connectionToggle = btn("接続先URLを表示") {
            if (canUse && testToolsExpanded && draft.activeToken == null && !diagnosticOpen) {
                endpointDetails = if (endpointDetails.isNotEmpty()) "" else listOf(
                    GatewayRoute.PERSONAL to "日常用",
                    GatewayRoute.HOST_TEST to "ホスト試験",
                    GatewayRoute.CLOUD_VOICE to "クラウド Gemini（有料試験）"
                ).joinToString("\n") { (route, label) ->
                    "$label：${readConfig(route)?.endpoint ?: "有効な設定なし"}"
                }
                render()
            }
        }
        rowIn(testPanel, connectionToggle)
        testPanel.addView(connectionDetails)
        val modePanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        diagnosticPanel = modePanel
        testPanel.addView(modePanel)
        val sourceToggle = btn("マイク入力：MIC") {
            if (canUse && diagnosticOpen && draft.activeToken == null) {
                diagnosticSource = diagnosticSource.next()
                renewDiagnosticExpiry()
                render("録音診断：${diagnosticSource.label} に切り替えました")
            }
        }
        val auto = btn("自動で録る") { startVoice(diagnostics = DiagnosticMode.AUTO) }
        val manual = btn("手動で録る") { startVoice(diagnostics = DiagnosticMode.MANUAL) }
        val stop = btn("録音停止") {
            if (diagnosticMode == DiagnosticMode.MANUAL) finishDiagnostic("手動停止")
        }
        val playAuto = btn("自動を再生") { playDiagnostic(DiagnosticMode.AUTO) }
        val playManual = btn("手動を再生") { playDiagnostic(DiagnosticMode.MANUAL) }
        val close = btn("消去して閉じる") { stopCapture(); render("診断音声を消去しました") }
        rowIn(modePanel, sourceToggle)
        rowIn(modePanel, auto, manual, stop)
        rowIn(modePanel, playAuto, playManual, close)
        diagnosticButtons = DiagnosticButtons(
            diagnosticToggle, sourceToggle, auto, manual, stop, playAuto, playManual, close
        )
        present = Widgets(
            voice, demo, pause, undo, discard, commit, send, guidedButton, wifiButton, hostButton,
            cloudButton, personalButton, finishSegment,
            editPanel, editHeader, editPreview, editApply, editDismiss,
            candidatePanel, candidateHeader, candidateOptions, candidateDismiss,
            testToggle, testPanel, connectionToggle, connectionDetails
        )
        render()
        return ScrollView(this).apply { addView(panel) }
    }

    override fun onEvaluateFullscreenMode() = false
    override fun onStartInput(info: EditorInfo?, restarting: Boolean) {
        cachedDictionary = userDictionary.entries()
        val next = EditorTarget.from(info)
        if (editorTarget?.sameRestartTarget(next, restarting) == true) {
            stopCapture()
            confirmDrop = false
            replaceApproval = null
            updateEditor(info, next)
            render(if (draft.text.isNotEmpty()) "下書きを保持しました" else "マイク OFF")
        } else {
            clearSession()
            updateEditor(info, next)
        }
        super.onStartInput(info, restarting)
    }
    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        cachedDictionary = userDictionary.entries()
        val next = EditorTarget.from(info)
        val sameRestart = editorTarget?.sameRestartTarget(next, restarting) == true
        if (sameRestart) {
            stopCapture()
            confirmDrop = false
            replaceApproval = null
        } else if (editorTarget != next || next?.allowed != true) {
            clearSession()
        }
        updateEditor(info, next)
        visible = true
        render(if (sameRestart && draft.text.isNotEmpty()) "下書きを保持しました" else "マイク OFF")
    }
    override fun onFinishInputView(finishingInput: Boolean) {
        clearSession()
        super.onFinishInputView(finishingInput)
    }
    override fun onFinishInput() { clearSession(); super.onFinishInput() }
    override fun onWindowHidden() { clearSession(); super.onWindowHidden() }
    override fun onDestroy() { clearSession(); cuePlayer.release(); worker.shutdown(); super.onDestroy() }
    override fun onUpdateSelection(
        oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int,
        candidatesStart: Int, candidatesEnd: Int
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        if (selStart != newSelStart || selEnd != newSelEnd) {
            replaceApproval = null
            cursorRevision++
        }
        selStart = newSelStart
        selEnd = newSelEnd
        if ((guided != null || diagnosticOpen) && (oldSelStart != newSelStart || oldSelEnd != newSelEnd)) {
            stopCapture()
            render("カーソルが移動したため録音・再生を停止しました")
        } else render()
    }
    private fun updateEditor(info: EditorInfo?, target: EditorTarget? = EditorTarget.from(info)) {
        editorTarget = target
        safe = target?.allowed == true
        val nextStart = info?.initialSelStart ?: -1
        val nextEnd = info?.initialSelEnd ?: -1
        if (selStart != nextStart || selEnd != nextEnd) {
            replaceApproval = null
            cursorRevision++
        }
        selStart = nextStart
        selEnd = nextEnd
    }
    private fun clearSession() {
        testToolsExpanded = false
        endpointDetails = ""
        editorTarget = null
        visible = false
        safe = false
        confirmDrop = false
        replaceApproval = null
        pendingEdit = null
        dismissedCandidates.clear()
        activeCandidates = null
        stopCapture()
        draft.reset()
        fakeIndex = 0
        render("マイク OFF")
    }

    private fun pruneDismissedCandidates() {
        dismissedCandidates.entries.removeAll { it.value > draft.text.length }
    }

    private fun addDemo() {
        if (!canUse || busyNetwork) return
        clearConsent()
        clearCommandWait()
        confirmDrop = false
        pendingEdit = null
        val token = draft.start() ?: return
        val phrases = listOf("こんにちは。", "JARVISの音声入力テストです。", "VueとTypeScriptを使っています。")
        draft.finish(token, phrases[fakeIndex++ % phrases.size])
        render("デモ文を追加（マイクは使いません）")
    }
    private fun applyPendingEditAction(fromVoice: Boolean = false): Boolean {
        if (!canUse || diagnosticOpen || (!fromVoice && busyNetwork)) return false
        val pending = pendingEdit?.takeIf { it.revision == draft.revision }
        if (pending == null) {
            pendingEdit = null
            render("適用できるAI編集案がありません")
            return false
        }
        if (!fromVoice && draft.activeToken != null) stopCapture()
        clearCommandWait()
        confirmDrop = false
        replaceApproval = null
        pendingEdit = null
        return when (draft.applyPendingEdit(pending)) {
            VoiceResult.EDIT_APPLIED -> {
                pruneDismissedCandidates()
                render("AI編集案を下書きに適用しました（未確定）")
                true
            }
            VoiceResult.TOO_LONG -> {
                playCue(SoundCue.ERROR)
                render("文字数の上限を超えるため変更していません。下書きは保持しました")
                false
            }
            else -> {
                render("下書きが変わったためAI編集案を破棄しました")
                false
            }
        }
    }
    private fun dismissPendingEditAction(fromVoice: Boolean = false): Boolean {
        if (!canUse || diagnosticOpen || (!fromVoice && busyNetwork)) return false
        if (pendingEdit == null) return false
        if (!fromVoice && draft.activeToken != null) stopCapture()
        clearCommandWait()
        confirmDrop = false
        replaceApproval = null
        pendingEdit = null
        render("AI編集案を取り消しました（下書きは変更していません）")
        return true
    }
    private fun applyCandidateButton(number: Int) {
        if (!canUse || diagnosticOpen || busyNetwork) return
        val group = activeCandidates ?: return
        if (draft.activeToken != null) stopCapture()
        clearCommandWait()
        confirmDrop = false
        replaceApproval = null
        pendingEdit = null
        when (draft.applyCandidate(group, number)) {
            VoiceResult.CANDIDATE_APPLIED -> render("候補を適用しました")
            VoiceResult.TOO_LONG -> {
                playCue(SoundCue.ERROR)
                render("文字数の上限を超えるため変更していません。下書きは保持しました")
            }
            else -> render("該当する候補がありません")
        }
    }
    private fun dismissCandidatesButton() {
        if (!canUse || diagnosticOpen || busyNetwork) return
        val group = activeCandidates ?: return
        if (draft.activeToken != null) stopCapture()
        clearCommandWait()
        confirmDrop = false
        replaceApproval = null
        dismissedCandidates[group.reading] = group.end
        render("候補を閉じました")
    }
    private fun undoDraft() {
        if (!canUse || diagnosticOpen || busyNetwork || !draft.canUndo) return
        if (draft.activeToken != null) stopCapture()
        clearCommandWait()
        confirmDrop = false
        replaceApproval = null
        pendingEdit = null
        if (draft.undoLast()) {
            pruneDismissedCandidates()
            render("直前の変更を取り消しました")
        }
    }
    private fun discardDraft() {
        if (!canUse || diagnosticOpen || busyNetwork || draft.text.isEmpty()) return
        val stopped = draft.activeToken != null
        if (stopped) stopCapture()
        clearCommandWait()
        replaceApproval = null
        pendingEdit = null
        if (confirmDrop) {
            confirmDrop = false
            dismissedCandidates.clear()
            draft.reset()
            render("下書きを破棄しました")
        } else {
            confirmDrop = true
            render(if (stopped) "音声入力を停止しました。もう一度押すと破棄します" else "もう一度押すと破棄します")
        }
    }
    private fun commitDraft(fromVoice: Boolean = false) {
        if (!canUse || diagnosticOpen || (!fromVoice && busyNetwork)) return
        if (!fromVoice && draft.activeToken != null) stopCapture()
        if (draft.activeToken != null) return
        clearCommandWait()
        confirmDrop = false
        pendingEdit = null
        if (draft.text.isEmpty()) {
            replaceApproval = null
            render("確定する下書きがありません")
            return
        }
        if (fromVoice && !cursor().canConfirm(cursorAtRecording)) {
            replaceApproval = null
            if (guided == null) playCue(SoundCue.ERROR)
            render("音声では確定できません。カーソルと選択範囲を確認してください")
            return
        }
        if (selStart < 0 || selEnd < 0) {
            if (!fromVoice || guided == null) playCue(SoundCue.ERROR)
            render("入力欄にカーソルを置いてください")
            return
        }
        if (selStart != selEnd) {
            val current = SelectionApproval(selStart, selEnd, draft.revision)
            if (replaceApproval != current) {
                replaceApproval = current
                render("選択中の文字を置き換えるには、もう一度押してください")
                return
            }
        }
        replaceApproval = null
        val connection = currentInputConnection ?: return
        if (guided != null) stopCapture()
        val ok = draft.confirm { text ->
            try { connection.commitText(text, 1) } catch (_: RuntimeException) { false }
        }
        if (ok) dismissedCandidates.clear()
        playCue(if (ok) SoundCue.COMMITTED else SoundCue.ERROR)
        render(if (ok) "入力欄に反映しました（未送信）" else "入力に失敗：下書きは保持しました")
    }

    private fun clearConsent() {
        consent.clear()
        handler.removeCallbacks(consentTimeout)
    }

    private fun startGuided(route: GatewayRoute) {
        if (diagnosticOpen) return
        endpointDetails = ""
        if (route == GatewayRoute.PERSONAL) testToolsExpanded = false
        if (guided != null) {
            stopCapture()
            render("音声セッションを停止しました（下書きは保持）")
            return
        }
        if (!canUse || draft.activeToken != null || editingAi) return
        if (!microphoneAllowed()) {
            clearConsent()
            playCue(SoundCue.ERROR)
            render("JARVISアプリでマイクを許可してください")
            return
        }
        val config = readConfig(route)
        if (config == null || (route == GatewayRoute.USB && !config.live)) {
            clearConsent()
            playCue(SoundCue.ERROR)
            render(when (route) {
                GatewayRoute.WIFI_MOCK -> "Wi-Fi モックが未設定・無効・期限切れです。中継設定を確認してください"
                GatewayRoute.PERSONAL -> "$PERSONAL_LABEL が未登録または無効です。JARVISアプリで登録してください"
                GatewayRoute.CLOUD_VOICE -> "クラウド Gemini が未設定・無効・期限切れです。JARVISアプリで専用設定を取り込んでください"
                GatewayRoute.HOST_TEST -> "ホスト試験が未設定・無効・期限切れです。JARVISアプリで設定を取り込んでください"
                GatewayRoute.USB -> "MacでGemini中継を --session 付きで起動してください"
            })
            return
        }
        val quickStart = route == GatewayRoute.PERSONAL && uiPreferences.isPersonalQuickStartApproved(config)
        if (!quickStart && !consent.confirm(config, now())) {
            handler.removeCallbacks(consentTimeout)
            handler.postDelayed(consentTimeout, SessionConsent.WINDOW_MS)
            render(when (route) {
                GatewayRoute.PERSONAL -> config.personalConsent()
                GatewayRoute.CLOUD_VOICE -> "有料の実文字起こし。発話を設定済みの中継経由で Google Gemini へ自動送信します。最大2分、全端末合計4回、各8秒。送信先と料金に同意する場合だけもう一度押してください"
                GatewayRoute.HOST_TEST -> "発話を設定済みの試験用中継へ自動送信します。固定応答のみ、最大2分・8回。同意する場合だけもう一度押してください"
                GatewayRoute.WIFI_MOCK -> "発話を設定済みのWi-Fiモックへ自動送信します。最大2分・8回、固定文のみ、API利用なし。もう一度押して開始"
                GatewayRoute.USB -> "発話をGemini（Google）へ自動送信します。最大2分・8回のAPI利用料。開始するにはもう一度押してください"
            })
            return
        }
        clearConsent()
        confirmDrop = false
        sessionConfig = config
        if (personalSession) message = ""
        guidedFeedback = ""
        guided = GuidedSession(now(), if (route == GatewayRoute.CLOUD_VOICE) 4 else 8)
        handler.postDelayed(sessionTimeout, 120_000)
        startVoice(inSession = true)
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun startVoice(
        inSession: Boolean = false,
        diagnostics: DiagnosticMode? = null,
        leadCue: SoundCue = SoundCue.READY,
    ) {
        if (!canUse || draft.activeToken != null || editingAi || diagnosticOpen != (diagnostics != null)) return
        if (diagnostics != null) {
            releasePlayback()
            diagnosticClips.remove(diagnostics)?.samples?.fill(0)
            renewDiagnosticExpiry()
        }
        clearConsent()
        if (!inSession) confirmDrop = false
        if (!microphoneAllowed()) {
            stopCapture()
            playCue(SoundCue.ERROR)
            render("JARVISアプリでマイクを許可してください")
            return
        }
        if (inSession && (guided?.canSend(now()) != true || sessionConfig?.let { current(it) } != true)) {
            stopCapture()
            render("音声セッションを終了しました（下書きは保持）")
            return
        }
        val token = draft.start(forVoice = true) ?: return
        cursorAtRecording = cursor()
        if (inSession && diagnostics == null) {
            if (personalSession) render() // Preparing; recorder is published only after startRecording succeeds.
            val delayMs = playCue(leadCue)
            if (delayMs > 0L) {
                val launch = Runnable {
                    pendingMicStart = null
                    cuePlayer.release()
                    if (!canUse || !microphoneAllowed() || draft.activeToken != token ||
                        guided?.canSend(now()) != true || sessionConfig?.let { current(it) } != true) {
                        stopCapture()
                        render("音声セッションを停止しました（下書きは保持）")
                        return@Runnable
                    }
                    openRecorder(token, inSession = true, diagnostics = null)
                }
                pendingMicStart = launch
                handler.postDelayed(launch, delayMs)
                return
            }
        }
        openRecorder(token, inSession, diagnostics)
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun openRecorder(token: Long, inSession: Boolean, diagnostics: DiagnosticMode?) {
        if (personalSession) render()
        val micSource = if (diagnostics != null) diagnosticSource else uiPreferences.micSource
        for (rate in intArrayOf(16000, 48000, 44100)) {
            val channel = AudioFormat.CHANNEL_IN_MONO
            val format = AudioFormat.ENCODING_PCM_16BIT
            val min = AudioRecord.getMinBufferSize(rate, channel, format)
            if (min <= 0) continue
            val source = try { AudioRecord(micSource.androidSource, rate, channel, format, maxOf(min * 2, rate / 2)) }
                catch (_: RuntimeException) { continue }
            val ready = try {
                if (source.state == AudioRecord.STATE_INITIALIZED) source.startRecording()
                source.recordingState == AudioRecord.RECORDSTATE_RECORDING
            } catch (_: RuntimeException) { false }
            if (!ready) {
                try { source.release() } catch (_: RuntimeException) { }
                continue
            }
            recorder = source
            captureToken = token
            pcm = PcmCapture(rate, 8)
            started = now()
            diagnosticMode = diagnostics
            gate = if (inSession || diagnostics == DiagnosticMode.AUTO) {
                UtteranceGate(rate, UtteranceGate.DEFAULT_CALIBRATION_MS)
            } else null
            guided?.beginListening(started)
            render(when (diagnostics) {
                DiagnosticMode.AUTO -> "自動［${micSource.shortLabel}］：発話を待っています（端末内のみ）"
                DiagnosticMode.MANUAL -> "手動［${micSource.shortLabel}］：録音中（端末内のみ・最大8秒）"
                null -> when {
                    personalSession -> message
                    inSession -> "次の発話を待っています（${destination}へ自動送信）"
                    else -> "録音中（最大8秒・まだ送信しません）"
                }
            })
            handler.post(collect)
            return
        }
        stopCapture()
        playCue(SoundCue.ERROR)
        render(if (micSource == MicSource.VOICE_RECOGNITION) {
            "録音を開始できませんでした（VOICE_RECOGNITION 非対応の可能性があります）"
        } else "録音を開始できませんでした")
    }

    private fun finishSegmentNow() {
        if (!canFinishSegmentNow(
                active = canUse,
                diagnosticOpen = diagnosticOpen,
                guidedActive = guided != null,
                recorderOpen = recorder != null,
                transcribing = finishingVoice,
                speechDetected = gate?.started == true,
                hasSignal = pcm?.hasSignal == true,
            )) return
        finishCapture()
    }

    private fun pauseVoice() {
        if (!canUse) return
        if (guided != null) {
            stopCapture()
            render("音声セッションを停止しました（下書きは保持）")
        } else if (recorder != null) finishCapture()
        else if (pendingWav != null) {
            stopCapture()
            render("録音を破棄しました")
        }
    }

    private fun renewDiagnosticExpiry() {
        handler.removeCallbacks(expireDiagnostic)
        handler.postDelayed(expireDiagnostic, 120_000)
    }

    private fun finishDiagnostic(reason: String) {
        val mode = diagnosticMode ?: return
        val buffer = pcm ?: return
        val rate = recorder?.sampleRate ?: return
        val noiseFloor = gate?.noiseFloorRms
        val sourceLabel = diagnosticSource.shortLabel
        val keep = canUse && microphoneAllowed() && draft.activeToken == captureToken && buffer.hasSignal
        releaseRecorder()
        diagnosticMode = null
        pcm = null
        draft.cancelCapture()
        cursorAtRecording = null
        if (keep) {
            diagnosticClips.put(
                mode,
                LocalClip(rate, buffer.playbackSamples(), reason, sourceLabel, noiseFloor),
            )?.samples?.fill(0)
        }
        buffer.clear()
        if (!canUse || !microphoneAllowed()) {
            stopCapture()
            render("録音を停止し、音声を消去しました")
            return
        }
        renewDiagnosticExpiry()
        render(if (keep) "${mode.label}［$sourceLabel］：録音終了（$reason）。再生で確認できます"
            else "${mode.label}［$sourceLabel］：音声が取れませんでした。もう一度録ってください")
    }

    private fun playDiagnostic(mode: DiagnosticMode) {
        if (!canUse || !diagnosticOpen || draft.activeToken != null) return
        if (!microphoneAllowed()) {
            stopCapture()
            render("マイク権限がないため診断音声を消去しました")
            return
        }
        val clip = diagnosticClips[mode] ?: return
        releasePlayback()
        try {
            val output = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(clip.rate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(clip.samples.size * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            player = output
            if (output.write(clip.samples, 0, clip.samples.size, AudioTrack.WRITE_BLOCKING) != clip.samples.size) {
                releasePlayback()
                render("再生できませんでした")
                return
            }
            output.play()
            handler.postDelayed(finishPlayback, clip.durationMs + 500)
            val duration = String.format(java.util.Locale.JAPAN, "%.2f", clip.durationMs / 1000.0)
            renewDiagnosticExpiry()
            val floorNote = clip.noiseFloorRms?.let { "・環境音基準 $it" }.orEmpty()
            render("${mode.label}の録音［${clip.sourceLabel}］：${duration}秒（${clip.reason}$floorNote）")
        } catch (_: RuntimeException) {
            releasePlayback()
            render("再生できませんでした")
        }
    }

    private fun releasePlayback() {
        handler.removeCallbacks(finishPlayback)
        val output = player
        player = null
        if (output != null) {
            try { output.stop() } catch (_: RuntimeException) { }
            try { output.release() } catch (_: RuntimeException) { }
        }
    }

    private fun finishCapture() {
        if (diagnosticOpen) return
        val buffer = pcm ?: return
        val token = captureToken
        releaseRecorder()
        pcm = null
        if (!canUse || draft.activeToken != token || !buffer.hasSignal) {
            buffer.clear()
            stopCapture()
            render("信号を取得できませんでした")
            return
        }
        val config = if (guided != null) sessionConfig else GatewayConfig.read(filesDir, wifi = false)
        if (config == null || !current(config) || !microphoneAllowed()) {
            buffer.clear()
            stopCapture()
            render("中継の設定・期限とマイク権限を確認してください")
            return
        }
        pendingWav = buffer.wav()
        buffer.clear()
        pendingConfig = config
        preparedAt = now()
        if (guided != null) {
            sendWav()
            return
        }
        handler.postDelayed(captureTimeout, 30000)
        render(if (config.live) "録音終了：Gemini（Google）へ送信できます。API利用料がかかります"
            else "録音終了：次のボタンでMacへ送信（模擬応答・APIなし）")
    }

    private fun sendWav() {
        val wav = pendingWav ?: return
        val token = captureToken
        val config = pendingConfig
        if (!canUse || draft.activeToken != token || config == null || !current(config) ||
            !microphoneAllowed() || now() - preparedAt >= 30000) {
            stopCapture()
            render("中継設定が変わったか、録音が時間切れです。録音し直してください")
            return
        }
        val session = guided
        if (session != null && (!config.matches(sessionConfig) || !session.reserve(now()))) {
            stopCapture()
            render("音声セッションを終了しました（下書きは保持）")
            return
        }
        pendingConfig = null
        val uploadDeadline = now() + 22_000
        val sending = GatewayUpload {
            val tick = now()
            tick < uploadDeadline && session?.expired(tick) != true
        }
        upload = sending
        pendingWav = null
        handler.removeCallbacks(captureTimeout)
        finishingVoice = true
        render(when {
            config.route == GatewayRoute.PERSONAL -> message
            config.live -> "Geminiで文字起こし中"
            else -> "${config.destination}から模擬応答を待っています"
        })
        val vocabularyHeader = if (config.route == GatewayRoute.PERSONAL) {
            UserDictionaryCodec.encodeVocabularyHeader(cachedDictionary)
        } else null
        handler.postDelayed(captureTimeout, 22_000)
        worker.execute {
            val response = try {
                sending.check()
                check(current(config) && microphoneAllowed())
                Result.success(HttpsTranscriber(config).transcribe(wav, sending, vocabularyHeader))
            } catch (error: Exception) {
                Result.failure(error)
            } finally {
                wav.fill(0)
            }
            handler.post {
                if (draft.activeToken != token || upload !== sending) return@post
                upload = null
                if (!canUse || !microphoneAllowed() || now() >= uploadDeadline || !current(config) ||
                    (session != null && (guided !== session || session.expired(now())))) {
                    stopCapture()
                    render("音声入力を停止しました（下書きは保持）")
                    return@post
                }
                handler.removeCallbacks(captureTimeout)
                finishingVoice = false
                val text = response.getOrNull()
                if (text.isNullOrBlank()) {
                    stopCapture()
                    playCue(SoundCue.ERROR)
                    val errorCode = response.exceptionOrNull()?.message
                        ?.takeIf { it.matches(Regex("Gateway HTTP [0-9]{3}")) }
                    if (config.route == GatewayRoute.PERSONAL) {
                        val reason = when (errorCode) {
                            "Gateway HTTP 401" -> "端末登録が無効です"
                            "Gateway HTTP 410" -> "中継停止中または利用期限切れです"
                            "Gateway HTTP 429" -> "日次上限または処理中です"
                            else -> "文字起こしに失敗しました"
                        }
                        render("$reason。下書きを保持し、セッションを停止しました")
                    } else render(if (errorCode != null) "中継エラー：$errorCode" else "結果なし、または中継に接続できません")
                } else {
                    val speechResult = if (config.live) handleSpeechFinal(token, text) else {
                        clearCommandWait()
                        val added = draft.finish(token, text)
                        render(if (added) "${config.destination}から模擬応答が届きました（実文字起こしなし）"
                            else "下書きの上限に達しました")
                        if (added) VoiceResult.APPENDED else VoiceResult.NO_TEXT
                    }
                    cursorAtRecording = null
                    if (speechResult == VoiceResult.AI_EDIT_REQUEST) {
                        val instruction = draft.pendingAiInstruction
                        if (config.route == GatewayRoute.PERSONAL && !instruction.isNullOrBlank()) {
                            requestAiEdit(config, instruction, resumeSession = session)
                            return@post
                        }
                        render("AI編集は個人用中継（Cloud Run）でのみ利用できます。下書きは保持しました")
                    }
                    val speechError = (speechResult == VoiceResult.CONFIRM && guided === session) ||
                        speechResult in setOf(
                            VoiceResult.NO_TEXT, VoiceResult.UNKNOWN, VoiceResult.NO_UNDO,
                            VoiceResult.NOT_FOUND, VoiceResult.AMBIGUOUS, VoiceResult.TOO_LONG,
                            VoiceResult.INVALID_CANDIDATE, VoiceResult.AI_EDIT_REQUEST,
                        )
                    if (session != null && guided === session) {
                        val outcome = message
                        if (session.canSend(now())) {
                            guidedFeedback = outcome
                            startVoice(
                                inSession = true,
                                leadCue = if (speechError) SoundCue.ERROR else SoundCue.READY,
                            )
                            if (guided === session && !personalSession) {
                                render("$outcome\n次の発話を待っています（${destination}へ自動送信）")
                            }
                        } else {
                            stopCapture()
                            if (speechError) playCue(SoundCue.ERROR)
                            render("$outcome。音声セッション終了：上限に達しました")
                        }
                    } else if (speechError) {
                        playCue(SoundCue.ERROR)
                    }
                }
            }
        }
    }

    private fun requestAiEdit(config: GatewayConfig, instruction: String, resumeSession: GuidedSession?) {
        if (!canUse || !current(config) || draft.text.isBlank() || draft.activeToken != null || editingAi) {
            render("AI編集を開始できませんでした（下書きは保持）")
            return
        }
        val targetDraft = draft.text
        val targetRevision = draft.revision
        val vocabulary = UserDictionaryCodec.vocabularyTerms(cachedDictionary)
        val deadline = now() + 22_000
        val sending = GatewayUpload {
            val tick = now()
            tick < deadline && resumeSession?.expired(tick) != true
        }
        upload = sending
        editingAi = true
        pendingEdit = null
        handler.removeCallbacks(captureTimeout)
        handler.postDelayed(captureTimeout, 22_000)
        render("AI編集案を作成中...")
        worker.execute {
            val response = try {
                sending.check()
                check(current(config))
                Result.success(HttpsEditor(config).propose(targetDraft, instruction, vocabulary, sending))
            } catch (error: Exception) {
                Result.failure(error)
            }
            handler.post {
                if (upload !== sending) return@post
                upload = null
                editingAi = false
                handler.removeCallbacks(captureTimeout)
                if (!canUse || !current(config) || now() >= deadline || draft.revision != targetRevision ||
                    (resumeSession != null && (guided !== resumeSession || resumeSession.expired(now())))) {
                    if (guided != null) stopCapture()
                    render("AI編集を中止しました（下書きは保持）")
                    return@post
                }
                val proposal = response.getOrNull()
                var editError = false
                if (proposal == null) {
                    editError = true
                    val errorCode = response.exceptionOrNull()?.message
                        ?.takeIf { it.matches(Regex("Gateway HTTP [0-9]{3}")) }
                    if (errorCode in setOf("Gateway HTTP 401", "Gateway HTTP 410", "Gateway HTTP 429")) {
                        stopCapture()
                        playCue(SoundCue.ERROR)
                        val reason = when (errorCode) {
                            "Gateway HTTP 401" -> "端末登録が無効です"
                            "Gateway HTTP 410" -> "中継停止中または利用期限切れです"
                            else -> "日次上限または処理中です"
                        }
                        render("$reason。下書きを保持し、セッションを停止しました")
                        return@post
                    }
                    render(if (errorCode == "Gateway HTTP 404") {
                        "AI編集は中継側で未有効です。下書きは保持しました"
                    } else "AI編集案の作成に失敗しました。下書きは保持しました")
                } else {
                    when (proposal.status) {
                        EditStatus.PROPOSAL -> {
                            val built = EditProposalCodec.buildPending(draft.text, draft.revision, proposal)
                            if (built != null) {
                                pendingEdit = built
                                render("AI編集案を作成しました。「ジャービス、適用して」またはボタンで反映できます")
                            } else {
                                editError = true
                                render("AI編集案を検証できませんでした。下書きは保持しました")
                            }
                        }
                        EditStatus.CLARIFY -> render("確認：${proposal.message}（下書きは変更していません）")
                        EditStatus.NO_CHANGE -> render("変更不要：${proposal.message}")
                    }
                }
                if (resumeSession != null && guided === resumeSession) {
                    val outcome = message
                    if (resumeSession.canSend(now())) {
                        guidedFeedback = outcome
                        startVoice(
                            inSession = true,
                            leadCue = if (editError) SoundCue.ERROR else SoundCue.READY,
                        )
                    } else {
                        stopCapture()
                        if (editError) playCue(SoundCue.ERROR)
                        render("$outcome。音声セッション終了：上限に達しました")
                    }
                } else if (editError) {
                    playCue(SoundCue.ERROR)
                }
            }
        }
    }

    private fun handleSpeechFinal(token: Long, text: String): VoiceResult {
        val candidates = activeCandidates
        val result = draft.finishSpeech(token, text, SystemClock.elapsedRealtime(), candidates)
        if (result == VoiceResult.STALE) return result
        handler.removeCallbacks(commandWaitTimeout)
        replaceApproval = null
        if (result !in setOf(
                VoiceResult.WAITING, VoiceResult.DISCARD_REQUEST,
                VoiceResult.DISCARD_CONFIRM, VoiceResult.DISCARD_CANCEL,
            )) {
            confirmDrop = false
        }
        if (result !in setOf(
                VoiceResult.WAITING, VoiceResult.APPLY_PENDING_EDIT,
                VoiceResult.DISCARD_CANCEL, VoiceResult.PAUSED,
            )) {
            pendingEdit = null
        }
        when (result) {
            VoiceResult.CONFIRM -> commitDraft(fromVoice = true)
            VoiceResult.PAUSED -> {
                stopCapture()
                render("一時停止しました（下書きは保持）")
            }
            VoiceResult.NEWLINE -> render("改行しました")
            VoiceResult.DELETED -> render("語句を削除しました")
            VoiceResult.DELETED_SENTENCE -> render("最後の一文を削除しました")
            VoiceResult.CANDIDATE_APPLIED -> render("候補を適用しました")
            VoiceResult.CANDIDATES_DISMISSED -> {
                candidates?.let { dismissedCandidates[it.reading] = it.end }
                render("候補を閉じました")
            }
            VoiceResult.INVALID_CANDIDATE -> render("該当する候補がありません")
            VoiceResult.AI_EDIT_REQUEST -> Unit
            VoiceResult.APPLY_PENDING_EDIT -> {
                if (!applyPendingEditAction(fromVoice = true)) return VoiceResult.NOT_FOUND
            }
            VoiceResult.EDIT_APPLIED -> render("AI編集案を下書きに適用しました（未確定）")
            VoiceResult.DISCARD_REQUEST -> {
                if (draft.text.isEmpty()) {
                    confirmDrop = false
                    render("破棄する下書きがありません")
                } else {
                    confirmDrop = true
                    render("下書きを破棄しますか？「ジャービス、破棄して」またはボタンで確定、「ジャービス、取り消し」で中止")
                }
            }
            VoiceResult.DISCARD_CONFIRM -> {
                if (confirmDrop && draft.text.isNotEmpty()) {
                    confirmDrop = false
                    dismissedCandidates.clear()
                    draft.reset()
                    render("下書きを破棄しました")
                } else if (draft.text.isEmpty()) {
                    confirmDrop = false
                    render("破棄する下書きがありません")
                } else {
                    confirmDrop = true
                    render("下書きを破棄しますか？「ジャービス、破棄して」またはボタンで確定、「ジャービス、取り消し」で中止")
                }
            }
            VoiceResult.DISCARD_CANCEL -> {
                if (dismissPendingEditAction(fromVoice = true)) {
                    // Pending AI edit dismissed without altering draft.
                } else if (confirmDrop) {
                    confirmDrop = false
                    render("破棄を取り消しました")
                } else {
                    render("取り消す操作がありません")
                }
            }
            VoiceResult.WAITING -> {
                handler.postDelayed(commandWaitTimeout, DraftSession.COMMAND_WAIT_MILLIS)
                render("コマンド待ち（10秒）。普段は「ジャービス、確定」のように続けて話せます")
            }
            VoiceResult.APPENDED -> render("下書きに追加しました")
            VoiceResult.NO_TEXT -> render("文字を追加できませんでした。下書きは保持しました")
            VoiceResult.UNKNOWN -> render("対応していないコマンドです。下書きは変更していません")
            VoiceResult.UNDONE -> {
                pruneDismissedCandidates()
                render("直前の変更を取り消しました")
            }
            VoiceResult.NO_UNDO -> render("取り消す変更がありません")
            VoiceResult.REPLACED -> render("語句を置き換えました")
            VoiceResult.NOT_FOUND -> render("下書きに対象が見つかりません")
            VoiceResult.AMBIGUOUS -> render("対象が複数あります。前後の語を含めて指定してください")
            VoiceResult.UNCHANGED -> render("同じ語句のため、置き換えていません")
            VoiceResult.TOO_LONG -> render("文字数の上限を超えるため変更していません。下書きは保持しました")
            VoiceResult.STALE -> Unit
        }
        return result
    }

    private fun clearCommandWait() {
        draft.clearCommandWait()
        handler.removeCallbacks(commandWaitTimeout)
    }

    private fun releaseRecorder() {
        pendingMicStart?.let { handler.removeCallbacks(it) }
        pendingMicStart = null
        handler.removeCallbacks(collect)
        gate?.clearPreRoll()
        gate = null
        val source = recorder
        recorder = null
        if (source != null) {
            try { source.stop() } catch (_: RuntimeException) { }
            try { source.release() } catch (_: RuntimeException) { }
        }
        samples.fill(0)
    }

    private fun stopCapture() {
        diagnosticMode = null
        diagnosticOpen = false
        handler.removeCallbacks(expireDiagnostic)
        releasePlayback()
        cuePlayer.release()
        diagnosticClips.values.forEach { it.samples.fill(0) }
        diagnosticClips.clear()
        clearConsent()
        sessionConfig = null
        pendingConfig = null
        guided = null
        guidedFeedback = ""
        handler.removeCallbacks(sessionTimeout)
        upload?.cancel()
        upload = null
        clearCommandWait()
        cursorAtRecording = null
        draft.cancelCapture()
        handler.removeCallbacks(captureTimeout)
        releaseRecorder()
        pendingWav?.fill(0)
        pendingWav = null
        pcm?.clear()
        pcm = null
        finishingVoice = false
        editingAi = false
    }

    private fun TextView.showText(value: String) {
        if (!text.contentEquals(value)) text = value
    }

    private fun render(status: String = message) {
        message = status
        val active = canUse
        val idle = draft.activeToken == null && !editingAi
        if (!active || !idle || diagnosticOpen) endpointDetails = ""
        if (pendingEdit != null && pendingEdit?.revision != draft.revision) pendingEdit = null
        val currentEdit = if (active && !diagnosticOpen) pendingEdit else null
        activeCandidates = if (active && !diagnosticOpen && currentEdit == null) {
            UserDictionaryMatcher.findLatest(
                draft = draft.text,
                revision = draft.revision,
                entries = cachedDictionary,
                dismissedEndByReading = dismissedCandidates,
            )
        } else null
        val voiceState = VoiceUiStatus.from(
            active = active,
            recorderOpen = recorder != null,
            waitingForSpeech = gate?.started == false,
            startingSession = guided != null,
            transcribing = busyNetwork,
        )
        statusBanner?.setBackgroundColor(voiceState.bannerBgColor)
        stateText?.apply {
            setTextColor(voiceState.accentColor)
            showText(voiceState.label)
        }
        val progress = guided?.let { sessionProgressLabel(it.clips, it.maxClips) }
        val micLabel = listOfNotNull(
            voiceState.microphone,
            progress,
            if (active && !diagnosticOpen && uiPreferences.micSource == MicSource.VOICE_RECOGNITION) "VOICE" else null,
        ).joinToString(" ・ ")
        microphoneText?.showText(micLabel)
        feedbackText?.apply {
            // No duplicate idle label; keep consent, errors and test guidance complete.
            val feedback = status.takeIf { active && it != "マイク OFF" }.orEmpty()
            showText(feedback)
            visibility = if (feedback.isEmpty()) View.GONE else View.VISIBLE
        }
        previewLabel?.visibility = if (active) View.VISIBLE else View.GONE
        preview?.apply {
            visibility = if (active) View.VISIBLE else View.GONE
            if (active) show(draft.text, draft.partial) else clear()
        }
        diagnosticPanel?.visibility = if (active && diagnosticOpen) View.VISIBLE else View.GONE
        diagnosticButtons?.apply {
            open.visibility = if (diagnosticOpen) View.GONE else View.VISIBLE
            open.isEnabled = active && idle
            source.text = "マイク入力：${diagnosticSource.label}（押して切替）"
            source.isEnabled = active && idle
            auto.text = if (diagnosticMode == DiagnosticMode.AUTO) {
                if (gate?.started == true) "自動：録音中" else "自動：発話待ち"
            } else "自動で録る"
            manual.text = if (diagnosticMode == DiagnosticMode.MANUAL) "手動：録音中" else "手動で録る"
            auto.isEnabled = active && idle
            manual.isEnabled = active && idle
            stop.isEnabled = active && diagnosticMode == DiagnosticMode.MANUAL
            playAuto.isEnabled = active && idle && DiagnosticMode.AUTO in diagnosticClips
            playManual.isEnabled = active && idle && DiagnosticMode.MANUAL in diagnosticClips
        }
        present?.apply {
            testPanel.visibility = if (active && testToolsExpanded) View.VISIBLE else View.GONE
            testToggle.visibility = if (active) View.VISIBLE else View.GONE
            testToggle.isEnabled = idle && !busyNetwork && !diagnosticOpen
            testToggle.text = if (testToolsExpanded) "試験ツールを閉じる" else "試験ツールを開く"
            connectionToggle.isEnabled = active && idle && !diagnosticOpen
            connectionToggle.text = if (endpointDetails.isEmpty()) "接続先URLを表示" else "接続先URLを隠す"
            connectionDetails.text = endpointDetails
            connectionDetails.visibility =
                if (active && testToolsExpanded && endpointDetails.isNotEmpty()) View.VISIBLE else View.GONE
            voice.isEnabled = active && idle && !diagnosticOpen
            demo.isEnabled = voice.isEnabled && draft.text.length < 4000
            pause.text = if (this@JarvisIme.guided != null) "セッション停止"
                else if (pendingWav == null) "録音を終了" else "録音を破棄"
            pause.isEnabled = active && !idle && !diagnosticOpen && (!busyNetwork || this@JarvisIme.guided != null)
            fun sessionButton(button: Button, route: GatewayRoute, label: String, stopLabel: String = "$label を停止") {
                val running = sessionConfig?.route == route
                val awaiting = consent.pending(now())
                button.isEnabled = active && !diagnosticOpen && (idle || running)
                button.text = when {
                    running -> stopLabel
                    awaiting?.route == route ->
                        "同意して開始（${awaiting?.destination}へ送信）"
                    else -> label
                }
            }
            sessionButton(guided, GatewayRoute.USB, "USB 音声セッション")
            sessionButton(wifi, GatewayRoute.WIFI_MOCK, "Wi-Fi モック")
            sessionButton(host, GatewayRoute.HOST_TEST, "ホスト試験")
            sessionButton(personal, GatewayRoute.PERSONAL, "音声入力を開始", "音声入力を停止")
            sessionButton(cloudVoice, GatewayRoute.CLOUD_VOICE, "クラウド Gemini（有料試験）")
            finishSegment.visibility = if (active && this@JarvisIme.guided != null && !diagnosticOpen) {
                View.VISIBLE
            } else View.GONE
            finishSegment.isEnabled = canFinishSegmentNow(
                active = active,
                diagnosticOpen = diagnosticOpen,
                guidedActive = this@JarvisIme.guided != null,
                recorderOpen = recorder != null,
                transcribing = busyNetwork,
                speechDetected = gate?.started == true,
                hasSignal = pcm?.hasSignal == true,
            )
            val editOperable = active && !diagnosticOpen && !busyNetwork && currentEdit != null
            editPanel.visibility = if (currentEdit != null) View.VISIBLE else View.GONE
            if (currentEdit != null) {
                editHeader.showText(
                    "AI編集案（未適用・${currentEdit.proposal.patches.size}箇所）：${currentEdit.proposal.message}"
                )
                editPreview.showText(currentEdit.previewText)
                editApply.isEnabled = editOperable
                editDismiss.isEnabled = editOperable
            }
            val candidates = activeCandidates
            val candidatesOperable = active && !diagnosticOpen && !busyNetwork && candidates != null
            candidatePanel.visibility = if (candidates != null) View.VISIBLE else View.GONE
            if (candidates != null) {
                candidateHeader.showText("候補「${candidates.reading}」：「ジャービス、候補1」またはボタン")
                candidateOptions.forEachIndexed { idx, button ->
                    val option = candidates.options.getOrNull(idx)
                    button.visibility = if (option != null) View.VISIBLE else View.GONE
                    button.isEnabled = candidatesOperable && option != null
                    if (option != null) button.text = "${idx + 1} $option"
                }
                candidateDismiss.isEnabled = candidatesOperable
            }
            send.isEnabled = active && pendingWav != null && !busyNetwork
            send.text = if (pendingWav != null && pendingConfig?.live == true) "Geminiへ送信" else "Macへ送信"
            val draftButtons = DraftButtonState.from(
                active = active,
                diagnosticOpen = diagnosticOpen,
                transcribing = busyNetwork,
                hasDraft = draft.text.isNotEmpty(),
                hasUndo = draft.canUndo,
            )
            undo.isEnabled = draftButtons.canUndo
            discard.isEnabled = draftButtons.canDiscard
            discard.text = if (confirmDrop) "破棄する" else "下書きを破棄"
            commit.isEnabled = draftButtons.canCommit
            commit.text = if (replaceApproval == SelectionApproval(selStart, selEnd, draft.revision))
                "選択範囲を置換" else "入力欄に確定"
        }
    }
}
