package dev.jarvis.ime

import android.Manifest
import android.app.Activity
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
            text = "JARVIS フェーズ1\nUSB中継版です。録音の後に送信ボタンを押した場合だけMacへ送ります。"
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
        setContentView(ScrollView(this).apply { addView(panel) })
        panel.requestFocus()
    }
    override fun onResume() {
        super.onResume()
        updateMicStatus()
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

