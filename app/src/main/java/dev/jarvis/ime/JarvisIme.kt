package dev.jarvis.ime

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioRecord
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
    private val transcriber by lazy { UsbTranscriber(this) }
    private var pendingWav: ByteArray? = null
    private var pendingLive = false
    private var preparedAt = 0L
    private val worker = Executors.newSingleThreadExecutor()
    private var recorder: AudioRecord? = null
    private var pcm: PcmCapture? = null
    private val samples = ShortArray(4096)
    private var started = 0L
    private var captureToken = 0L
    private val collect = object : Runnable {
        override fun run() {
            val source = recorder ?: return
            val buffer = pcm ?: return
            if (!canUse || captureToken != draft.activeToken) { stopCapture(); return }
            val n = try { source.read(samples, 0, samples.size, AudioRecord.READ_NON_BLOCKING) }
                catch (_: RuntimeException) { -1 }
            if (n < 0) { stopCapture(); render("録音エラー：下書きは保持しました"); return }
            buffer.add(samples, n)
            samples.fill(0)
            if (SystemClock.elapsedRealtime() - started >= 8000) finishCapture()
            else {
                render("録音中（最大8秒）・ピーク ${buffer.peak * 100 / 32768}%")
                handler.postDelayed(this, 40)
            }
        }
    }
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
    private var message = "マイク OFF"
    private var stateText: TextView? = null
    private var previewText: TextView? = null
    private var present: Widgets? = null
    private var finishingVoice = false
    private var confirmDrop = false
    private data class SelectionApproval(val start: Int, val end: Int, val revision: Long)
    private var replaceApproval: SelectionApproval? = null
    private val captureTimeout = Runnable {
        stopCapture()
        render("文字起こし処理が時間切れ：下書きは保持しました")
    }
    private data class Widgets(
        val voice: Button, val demo: Button, val pause: Button,
        val undo: Button, val discard: Button, val commit: Button, val send: Button
    )
    private val canUse get() = visible && safe && currentInputConnection != null

    override fun onCreateInputView(): View {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setBackgroundColor(Color.rgb(14, 24, 32))
        }
        stateText = TextView(this).apply { setTextColor(Color.rgb(142, 240, 246)); textSize = 16f }
        previewText = TextView(this).apply {
            textSize = 21f
            setTextColor(Color.WHITE)
            maxLines = 4
            isSaveEnabled = false
        }
        panel.addView(stateText)
        panel.addView(previewText)
        fun btn(label: String, action: () -> Unit) = Button(this).apply {
            text = label
            isAllCaps = false
            minHeight = dp(72)
            setOnClickListener { action() }
        }
        fun row(vararg buttons: Button) {
            panel.addView(LinearLayout(this).apply {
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
        val undo = btn("ひとつ戻す") { clearCommandWait(); confirmDrop = false; if (canUse && draft.undoLast()) render("直前の変更を取り消しました") }
        val discard = btn("下書きを破棄") { discardDraft() }
        val commit = btn("入力欄に確定") { commitDraft() }
        row(voice, demo, pause)
        row(undo, discard, commit)
        row(send, btn("IME切替") {
            stopCapture()
            render("マイク OFF")
            getSystemService(InputMethodManager::class.java)?.showInputMethodPicker()
        })
        present = Widgets(voice, demo, pause, undo, discard, commit, send)
        render()
        return ScrollView(this).apply { addView(panel) }
    }

    override fun onEvaluateFullscreenMode() = false
    override fun onStartInput(info: EditorInfo?, restarting: Boolean) {
        clearSession()
        updateEditor(info)
        super.onStartInput(info, restarting)
    }
    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        updateEditor(info)
        visible = true
        render("マイク OFF")
    }
    override fun onFinishInputView(finishingInput: Boolean) {
        clearSession()
        super.onFinishInputView(finishingInput)
    }
    override fun onFinishInput() { clearSession(); super.onFinishInput() }
    override fun onWindowHidden() { clearSession(); super.onWindowHidden() }
    override fun onDestroy() { clearSession(); worker.shutdown(); super.onDestroy() }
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
        render()
    }
    private fun updateEditor(info: EditorInfo?) {
        safe = info?.let { InputPolicy.allows(it.inputType, it.imeOptions) } ?: false
        selStart = info?.initialSelStart ?: -1
        selEnd = info?.initialSelEnd ?: -1
    }
    private fun clearSession() {
        visible = false
        safe = false
        confirmDrop = false
        replaceApproval = null
        stopCapture()
        draft.reset()
        fakeIndex = 0
        render("マイク OFF")
    }

    private fun addDemo() {
        if (!canUse) return
        clearCommandWait()
        confirmDrop = false
        val token = draft.start() ?: return
        val phrases = listOf("こんにちは。", "JARVISの音声入力テストです。", "VueとTypeScriptを使っています。")
        draft.finish(token, phrases[fakeIndex++ % phrases.size])
        render("デモ文を追加（マイクは使いません）")
    }
    private fun discardDraft() {
        clearCommandWait()
        replaceApproval = null
        if (!canUse || draft.activeToken != null || draft.text.isEmpty()) return
        if (confirmDrop) {
            confirmDrop = false
            draft.reset()
            render("下書きを破棄しました")
        } else {
            confirmDrop = true
            render("もう一度押すと破棄します")
        }
    }
    private fun commitDraft(fromVoice: Boolean = false) {
        if (!canUse || draft.activeToken != null) return
        clearCommandWait()
        confirmDrop = false
        if (draft.text.isEmpty()) {
            replaceApproval = null
            render("確定する下書きがありません")
            return
        }
        if (fromVoice && !cursor().canConfirm(cursorAtRecording)) {
            replaceApproval = null
            render("音声では確定できません。カーソルと選択範囲を確認してください")
            return
        }
        if (selStart < 0 || selEnd < 0) {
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
        val ok = draft.confirm { text ->
            try { connection.commitText(text, 1) } catch (_: RuntimeException) { false }
        }
        render(if (ok) "入力欄に反映しました（未送信）" else "入力に失敗：下書きは保持しました")
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun startVoice() {
        if (!canUse || draft.activeToken != null) return
        confirmDrop = false
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            render("JARVISアプリでマイクを許可してください")
            return
        }
        val token = draft.start(forVoice = true) ?: return
        cursorAtRecording = cursor()
        for (rate in intArrayOf(16000, 48000, 44100)) {
            val channel = AudioFormat.CHANNEL_IN_MONO
            val format = AudioFormat.ENCODING_PCM_16BIT
            val min = AudioRecord.getMinBufferSize(rate, channel, format)
            if (min <= 0) continue
            val source = try { AudioRecord(MediaRecorder.AudioSource.MIC, rate, channel, format, maxOf(min * 2, rate / 2)) }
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
            started = SystemClock.elapsedRealtime()
            render("録音中（最大8秒・まだ送信しません）")
            handler.post(collect)
            return
        }
        stopCapture()
        render("録音を開始できませんでした")
    }

    private fun pauseVoice() {
        if (!canUse) return
        if (recorder != null) finishCapture()
        else if (pendingWav != null) {
            stopCapture()
            render("録音を破棄しました")
        }
    }

    private fun finishCapture() {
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
        val config = transcriber.config()
        if (config !is UsbConfig.Ready) {
            buffer.clear()
            stopCapture()
            render("Macの中継を起動してから録音してください")
            return
        }
        pendingWav = buffer.wav()
        buffer.clear()
        pendingLive = config.live
        preparedAt = SystemClock.elapsedRealtime()
        handler.postDelayed(captureTimeout, 30000)
        render(if (config.live) "録音終了：Gemini（Google）へ送信できます。API利用料がかかります"
            else "録音終了：次のボタンでMacへ送信（模擬応答・APIなし）")
    }

    private fun sendWav() {
        val wav = pendingWav ?: return
        val token = captureToken
        val config = transcriber.config()
        if (!canUse || draft.activeToken != token || config !is UsbConfig.Ready ||
            config.live != pendingLive || SystemClock.elapsedRealtime() - preparedAt >= 30000) {
            stopCapture()
            render("中継設定が変わったか、録音が時間切れです。録音し直してください")
            return
        }
        val live = pendingLive
        pendingWav = null
        handler.removeCallbacks(captureTimeout)
        finishingVoice = true
        render(if (live) "Geminiで文字起こし中" else "Macの中継から模擬応答を待っています")
        handler.postDelayed(captureTimeout, 22000)
        worker.execute {
            val response = try { Result.success(transcriber.transcribe(wav, live)) }
                catch (error: Exception) { Result.failure(error) }
                finally { wav.fill(0) }
            handler.post {
                if (draft.activeToken != token || !canUse) return@post
                handler.removeCallbacks(captureTimeout)
                finishingVoice = false
                val text = response.getOrNull()
                if (text.isNullOrBlank()) {
                    draft.cancelCapture()
                    clearCommandWait()
                    cursorAtRecording = null
                    val errorCode = response.exceptionOrNull()?.message
                        ?.takeIf { it.matches(Regex("Gateway HTTP [0-9]{3}")) }
                    render(if (errorCode != null) "中継エラー：$errorCode" else "結果なし、または中継に接続できません")
                } else {
                    if (live) handleSpeechFinal(token, text)
                    else {
                        clearCommandWait()
                        draft.finish(token, text)
                        render("Macから模擬応答が届きました（実文字起こしなし）")
                    }
                    cursorAtRecording = null
                }
            }
        }
    }

    private fun handleSpeechFinal(token: Long, text: String) {
        val result = draft.finishSpeech(token, text, SystemClock.elapsedRealtime())
        if (result == VoiceResult.STALE) return
        handler.removeCallbacks(commandWaitTimeout)
        replaceApproval = null
        when (result) {
            VoiceResult.CONFIRM -> commitDraft(fromVoice = true)
            VoiceResult.WAITING -> {
                handler.postDelayed(commandWaitTimeout, DraftSession.COMMAND_WAIT_MILLIS)
                render("コマンド待ち（10秒）。普段は「ジャービス、確定」のように続けて話せます")
            }
            VoiceResult.APPENDED -> render("文字起こしを下書きに追加（入力欄には未反映）")
            VoiceResult.NO_TEXT -> render("文字を追加できませんでした。下書きは保持しました")
            VoiceResult.UNKNOWN -> render("対応していないコマンドです。下書きは変更していません")
            VoiceResult.UNDONE -> render("直前の変更を取り消しました")
            VoiceResult.NO_UNDO -> render("取り消す変更がありません")
            VoiceResult.REPLACED -> render("下書きの語句を置き換えました")
            VoiceResult.NOT_FOUND -> render("下書きに置き換え対象が見つかりません")
            VoiceResult.AMBIGUOUS -> render("対象が複数あります。前後の語を含めて指定してください")
            VoiceResult.UNCHANGED -> render("同じ語句のため、置き換えていません")
            VoiceResult.TOO_LONG -> render("置き換えると文字数の上限を超えます。下書きは保持しました")
            VoiceResult.STALE -> Unit
        }
    }

    private fun clearCommandWait() {
        draft.clearCommandWait()
        handler.removeCallbacks(commandWaitTimeout)
    }

    private fun releaseRecorder() {
        handler.removeCallbacks(collect)
        val source = recorder
        recorder = null
        if (source != null) {
            try { source.stop() } catch (_: RuntimeException) { }
            try { source.release() } catch (_: RuntimeException) { }
        }
        samples.fill(0)
    }

    private fun stopCapture() {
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
    }

    private fun render(status: String = message) {
        message = status
        val active = canUse
        val idle = draft.activeToken == null
        stateText?.text = if (active) status else "この欄ではテストできません"
        previewText?.text = if (!active) "" else buildString {
            append(if (draft.text.isEmpty()) "下書き：なし" else "下書き：${draft.text}")
            if (draft.partial.isNotEmpty()) append("\n認識途中：${draft.partial}")
        }
        present?.apply {
            voice.isEnabled = active && idle
            demo.isEnabled = voice.isEnabled && draft.text.length < 4000
            pause.text = if (pendingWav == null) "録音を終了" else "録音を破棄"
            pause.isEnabled = active && !idle && !finishingVoice
            send.isEnabled = active && pendingWav != null && !finishingVoice
            send.text = if (pendingWav != null && pendingLive) "Geminiへ送信" else "Macへ送信"
            undo.isEnabled = active && idle && draft.text.isNotEmpty()
            discard.isEnabled = undo.isEnabled
            discard.text = if (confirmDrop) "破棄する" else "下書きを破棄"
            commit.isEnabled = active && idle && draft.text.isNotEmpty()
            commit.text = if (replaceApproval == SelectionApproval(selStart, selEnd, draft.revision))
                "選択範囲を置換" else "入力欄に確定"
        }
    }
}

