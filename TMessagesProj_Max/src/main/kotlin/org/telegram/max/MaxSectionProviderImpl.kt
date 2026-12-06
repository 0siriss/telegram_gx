package org.telegram.max

import android.content.Intent
import org.telegram.messenger.MaxSection
import org.telegram.ui.ActionBar.BaseFragment

/** Реализация точки входа: подставляется из модуля приложения при старте. */
class MaxSectionProviderImpl : MaxSection.Provider {

    override fun isAvailable(): Boolean = MaxNative.available

    override fun createFragment(): BaseFragment =
        if (MaxClient.isLoggedIn) MaxDialogsFragment() else MaxLoginFragment()

    override fun createTabFragment(): BaseFragment = MaxDialogsFragment(inTab = true)

    override fun createChatFragment(chatId: Long): BaseFragment? {
        val state = MaxAuthRuntime.cachedView()
        if (!MaxClient.isLoggedIn || state?.canReconnect != true || state.accountId == null || state.namespace.isNullOrBlank())
            return MaxLoginFragment(pendingChatId = chatId)
        // После перезапуска процесса уведомление ещё может висеть: поднимаем кеш и связь.
        MaxClient.restoreFromCache()
        MaxClient.start { }
        return MaxChatFragment(chatId)
    }

    override fun createShareFragment(intent: Intent): BaseFragment {
        val shareIntent = Intent(intent)
        if (!MaxClient.isLoggedIn) return MaxShareLoginFragment()
        val epoch = MaxClient.accountEpoch
        lateinit var picker: MaxDialogsFragment
        picker = MaxDialogsFragment(pick = { chat ->
            if (MaxClient.isLoggedIn && epoch == MaxClient.accountEpoch) {
                picker.presentFragment(MaxChatFragment(chat.id, incomingShare = Intent(shareIntent)))
            }
        })
        return picker
    }

    override fun getUnreadCount(): Int = if (MaxClient.isLoggedIn) MaxClient.chats.sumOf { it.unread } else 0
}
