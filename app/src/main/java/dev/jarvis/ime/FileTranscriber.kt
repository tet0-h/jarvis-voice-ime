package dev.jarvis.ime

internal fun interface FileTranscriber {
    fun transcribe(wav: ByteArray): String
}

internal object FakeTranscriber : FileTranscriber {
    override fun transcribe(wav: ByteArray): String {
        require(wav.size > 44)
        return "これは録音テスト用のサンプル文です。"
    }
}
