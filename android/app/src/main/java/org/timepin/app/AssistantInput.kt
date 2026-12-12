package org.timepin.app

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.speech.RecognizerIntent
import android.view.View
import android.widget.HorizontalScrollView

internal const val CHAT_VOICE = 5850

internal fun chatSession(account: Account?): String =
    account?.let { hash(it.origin, it.user, it.cookie) } ?: "local"

internal fun MainActivity.resetConversation() {
    chatStream?.cancel()
    while (history.length() > 0) history.remove(0)
    conversation = ""
    chatPartial = ""
    retryChat = null
    chatRecovery = null
}

internal fun MainActivity.assistantActions(): View {
    val actions = row()
    fun item(label: String, action: () -> Unit) {
        actions.addView(button(label, action).apply { isEnabled = !modelBusy; textSize = 14f })
    }
    item("语音输入") {
        calendarDialog().setTitle("语音输入")
            .setMessage("系统语音服务可能联网识别声音。结果会放入输入框，修改后由你点发送。")
            .setNegativeButton("取消", null)
            .setPositiveButton("开始说话") { _, _ -> requestChatVoice() }.show()
    }
    if (chatMode == "calendar") item("偏好记忆") { editAssistantMemory() }
    item("清空对话") {
        resetConversation()
        draft = ""
        reload()
    }
    return HorizontalScrollView(this).apply { addView(actions) }
}

private fun MainActivity.requestChatVoice() {
    if (voiceRequest != null || modelBusy || chatOwner != chatSession(Account.read(this))) return
    val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        .putExtra(RecognizerIntent.EXTRA_PROMPT, "想查哪天的日程？")
    voiceRequest = Bundle().apply {
        putString("owner", chatOwner)
        putString("mode", chatMode)
        putString("key", historyKey)
        chatBookIds?.let { putStringArrayList("books", ArrayList(it)) }
    }
    try {
        startActivityForResult(intent, CHAT_VOICE)
    } catch (_: ActivityNotFoundException) {
        voiceRequest = null
        message("未找到系统语音识别服务，请使用键盘输入")
    } catch (_: SecurityException) {
        voiceRequest = null
        message("系统不允许语音识别，请使用键盘输入")
    }
}

internal fun MainActivity.receiveChatVoice(code: Int, data: Intent?) {
    val pending = voiceRequest ?: return
    voiceRequest = null
    if (code != Activity.RESULT_OK) return
    if (modelBusy || pending.getString("owner") != chatSession(Account.read(this)) ||
        pending.getString("mode") != chatMode || historyKey.isNotBlank() && pending.getString("key") != historyKey) {
        message("账号或对话范围已变化，请重新输入")
        return
    }
    val result = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.trim()
    if (result.isNullOrEmpty()) {
        message("未听清，请重试或使用键盘输入")
        return
    }
    draft = if (draft.isBlank()) result else draft.trimEnd() + " " + result
    reload()
}
