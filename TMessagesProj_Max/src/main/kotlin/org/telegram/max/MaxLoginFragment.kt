package org.telegram.max

import android.content.Context
import android.graphics.Typeface
import android.text.InputType
import android.widget.Toast
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.MaxSection
import org.telegram.ui.ActionBar.ActionBar
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Components.LayoutHelper

/**
 * Вход в MAX: номер телефона, затем код из сообщения. Если аккаунта на номере ещё нет,
 * сервер вместо входа отдаёт токен регистрации, и экран просит имя — это третий шаг.
 */
class MaxLoginFragment(private val fromTab: Boolean = false, pendingChatId: Long? = null) : BaseFragment() {

    private var pendingChatId: Long? = pendingChatId
    private var pendingAccount: Long? = null
    private var pendingNamespace: String? = null
    private var initialAuthSeen = false

    private lateinit var input: EditText
    private lateinit var lastNameInput: EditText
    private lateinit var hint: TextView
    private lateinit var button: TextView
    private lateinit var status: TextView
    private lateinit var diag: TextView
    private lateinit var connection: TextView
    private lateinit var retirementNotice: TextView
    private lateinit var retirementButton: TextView
    private lateinit var restartCode: TextView
    private var destroyed = false
    private var authBlocked = true
    private var authCheck = 0
    private var retirementBusy = false
    private var retirementOperation = 0
    private var reconnectable = false
    private var connectOperation = 0
    private var connecting = false
    private var authFormOperation = 0

    /** Результат внешней проверки; null — ещё не пришёл или не удался. */
    private var ipLine: String? = null
    private var ipChecking = false

    private var tempToken: String? = null
    private var busy = false

    /** Шаг: номер -> код -> пароль (если стоит) или имя (если номер новый). */
    private var step = STEP_PHONE

    /** Из вкладки главного экрана — просто возвращаемся: вкладка сама покажет чаты. */
    private fun onLoggedIn() {
        MaxSection.notifyUnreadChanged()
        val target = pendingChatId
        pendingChatId = null
        if (target != null) presentFragment(MaxChatFragment(target), true)
        else if (fromTab) finishFragment() else presentFragment(MaxDialogsFragment(), true)
    }

    override fun createView(context: Context): View {
        actionBar.setBackButtonImage(org.telegram.messenger.R.drawable.ic_ab_back)
        actionBar.setAllowOverlayTitle(true)
        actionBar.setTitle("MAX")
        actionBar.setActionBarMenuOnItemClick(object : ActionBar.ActionBarMenuOnItemClick() {
            override fun onItemClick(id: Int) {
                if (id == -1) finishFragment()
            }
        })

        val root = FrameLayout(context)
        root.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite))

        val column = LinearLayout(context)
        column.orientation = LinearLayout.VERTICAL
        column.setPadding(AndroidUtilities.dp(24f), AndroidUtilities.dp(24f), AndroidUtilities.dp(24f), AndroidUtilities.dp(24f))

        // Подключение: внешний IP со страной и то, кем нас видит сам MAX. Нажатие — проверить заново.
        connection = TextView(context)
        connection.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 14f)
        connection.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText))
        connection.text = "Проверяем подключение…"
        connection.setOnClickListener { checkIp() }
        column.addView(connection, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0f, 0f, 0f, 20f))

        retirementNotice = TextView(context).apply {
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 15f)
            setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText))
            visibility = View.GONE
        }
        column.addView(retirementNotice, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT))
        retirementButton = TextView(context).apply {
            text = "Завершить выход"
            contentDescription = text
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 15f)
            setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText2))
            setPadding(0, AndroidUtilities.dp(12f), 0, AndroidUtilities.dp(12f))
            visibility = View.GONE
            setOnClickListener { confirmRetirement() }
        }
        column.addView(retirementButton, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT))

        hint = TextView(context)
        hint.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 15f)
        hint.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText))
        hint.text = PHONE_HINT
        column.addView(hint, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT))

        input = EditText(context)
        input.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 18f)
        input.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText))
        input.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText))
        input.hint = "+7 999 000 00 00"
        input.inputType = InputType.TYPE_CLASS_PHONE
        input.setBackgroundColor(0)
        column.addView(input, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0f, 16f, 0f, 0f))

        lastNameInput = EditText(context)
        lastNameInput.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 18f)
        lastNameInput.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText))
        lastNameInput.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText))
        lastNameInput.hint = "Фамилия (необязательно)"
        lastNameInput.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
        lastNameInput.setBackgroundColor(0)
        lastNameInput.visibility = View.GONE
        column.addView(lastNameInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0f, 12f, 0f, 0f))

        button = TextView(context)
        button.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 15f)
        button.typeface = AndroidUtilities.bold()
        button.setTextColor(Theme.getColor(Theme.key_featuredStickers_buttonText))
        button.gravity = Gravity.CENTER
        button.text = "Получить код"
        button.setPadding(0, AndroidUtilities.dp(14f), 0, AndroidUtilities.dp(14f))
        button.background = Theme.createSimpleSelectorRoundRectDrawable(
            AndroidUtilities.dp(8f),
            Theme.getColor(Theme.key_featuredStickers_addButton),
            Theme.getColor(Theme.key_featuredStickers_addButtonPressed)
        )
        button.setOnClickListener { onButtonClick() }
        column.addView(button, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0f, 24f, 0f, 0f))

        restartCode = TextView(context).apply {
            text = "Запросить новый код"
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 15f)
            setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText2))
            setPadding(0, AndroidUtilities.dp(12f), 0, AndroidUtilities.dp(12f))
            visibility = View.GONE
            setOnClickListener { resetPhoneStep() }
        }
        column.addView(restartCode, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT))

        status = TextView(context)
        status.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 14f)
        status.setTextColor(Theme.getColor(Theme.key_text_RedRegular))
        column.addView(status, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0f, 16f, 0f, 0f))

        // Ответ сервера как есть. Пока раздел обкатывается, это единственный способ
        // понять, почему код не дошёл: лог приложения с телефона не достать.
        diag = TextView(context)
        diag.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 11f)
        diag.setTextIsSelectable(true)
        diag.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText))
        diag.setOnLongClickListener {
            AndroidUtilities.addToClipboard(diag.text.toString())
            Toast.makeText(context, "Скопировано", Toast.LENGTH_SHORT).show()
            true
        }
        column.addView(diag, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0f, 20f, 0f, 0f))

        root.addView(column, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP))
        fragmentView = root
        checkIp()
        checkAuthState { if (!authBlocked) connect() }
        return root
    }

    override fun onFragmentDestroy() {
        destroyed = true
        authCheck++
        retirementOperation++
        connectOperation++
        authFormOperation++
        super.onFragmentDestroy()
    }

    private fun checkAuthState(done: () -> Unit = {}) {
        if (destroyed) return
        val operation = ++authCheck
        button.isEnabled = false
        MaxClient.readAuthState { state -> AndroidUtilities.runOnUIThread {
            if (destroyed || operation != authCheck) return@runOnUIThread
            if (!initialAuthSeen) {
                initialAuthSeen = true
                if (state.canReconnect && state.accountId != null && !state.namespace.isNullOrBlank()) {
                    pendingAccount = state.accountId
                    pendingNamespace = state.namespace
                } else pendingChatId = null
            } else if (pendingChatId != null && (!state.canReconnect || state.accountId != pendingAccount || state.namespace != pendingNamespace)) {
                pendingChatId = null
            }
            authBlocked = state.phase == MaxAuthOwnershipPhase.BLOCKED || state.phase == MaxAuthOwnershipPhase.RETIREMENT_REQUIRED || state.phase == MaxAuthOwnershipPhase.UNINITIALIZED
            reconnectable = !authBlocked && state.canReconnect
            retirementNotice.visibility = if (authBlocked || reconnectable) View.VISIBLE else View.GONE
            retirementButton.visibility = if (authBlocked || reconnectable) View.VISIBLE else View.GONE
            retirementButton.isEnabled = !retirementBusy
            retirementNotice.text = if (reconnectable) "На этом устройстве сохранён аккаунт MAX."
            else if (state.phase == MaxAuthOwnershipPhase.RETIREMENT_REQUIRED)
                "Предыдущий выход не завершён. Завершите выход, чтобы продолжить вход."
            else "Не удалось прочитать данные входа. Для продолжения завершите локальный выход."
            done()
        } }
    }

    private fun confirmRetirement() {
        if (destroyed || retirementBusy || (!authBlocked && !reconnectable)) return
        val context = parentActivity ?: return
        showDialog(AlertDialog.Builder(context).setTitle("Завершить выход?")
            .setMessage("Аккаунт MAX будет отключён на этом устройстве. Telegram это не затронет.")
            .setPositiveButton("Завершить выход") { _, _ -> finishRetirement() }
            .setNegativeButton("Отмена", null).create())
    }

    private fun finishRetirement() {
        if (destroyed || retirementBusy || (!authBlocked && !reconnectable)) return
        pendingChatId = null
        connectOperation++
        authFormOperation++
        busy = false
        connecting = false
        retirementBusy = true
        retirementButton.isEnabled = false
        val operation = ++retirementOperation
        MaxClient.finishAuthRetirement { error -> AndroidUtilities.runOnUIThread {
            if (destroyed || operation != retirementOperation) return@runOnUIThread
            retirementBusy = false
            retirementButton.isEnabled = true
            if (error != null) status.text = "Не удалось завершить выход. Попробуйте ещё раз."
            else {
                status.text = ""
                checkAuthState { if (!authBlocked) connect() }
            }
        } }
    }

    /**
     * Поднимаем соединение сразу при открытии экрана: до рукопожатия сервер не примет ни
     * запрос кода, ни вход, а пользователь должен видеть, что идёт подключение.
     */
    private fun connect() {
        if (destroyed || authBlocked || retirementBusy || connecting) return
        val operation = ++connectOperation
        val resuming = reconnectable
        val originEpoch = MaxClient.accountEpoch
        val origin = MaxAuthRuntime.cachedView()
        connecting = true
        hint.text = "Подключаемся к MAX…"
        button.isEnabled = false
        MaxClient.start { error ->
            AndroidUtilities.runOnUIThread {
                if (destroyed || operation != connectOperation || MaxClient.accountEpoch != originEpoch) return@runOnUIThread
                checkAuthState {
                    if (destroyed || operation != connectOperation || MaxClient.accountEpoch != originEpoch) return@checkAuthState
                    connecting = false
                    if (!authBlocked) {
                        button.isEnabled = true
                        showDiagnostics()
                        showConnection()
                        if (resuming || reconnectable) {
                            val current = MaxAuthRuntime.cachedView()
                            val matches = current?.canReconnect == true && current.accountId != null && !current.namespace.isNullOrBlank() &&
                                (origin?.namespace == null || origin.namespace == current.namespace && origin.accountId == current.accountId)
                            if (error == null && matches) onLoggedIn()
                            else {
                                hint.text = "Не удалось подключить сохранённый аккаунт."
                                status.text = "Проверьте подключение и попробуйте ещё раз."
                                button.text = "Повторить подключение"
                            }
                        } else {
                            if (step == STEP_PHONE) hint.text = PHONE_HINT
                            if (error != null) status.text = "Не удалось подключиться: " + MaxLog.describe(error)
                        }
                    }
                }
            }
        }
    }

    private fun onButtonClick() {
        if (destroyed || busy || authBlocked || retirementBusy) return
        if (reconnectable) { connect(); return }
        // Пароль берём как есть: пробелы по краям могут быть его частью.
        val value = if (step == STEP_PASSWORD) input.text.toString() else input.text.toString().trim()
        if (value.isEmpty()) return
        busy = true
        val operation = ++authFormOperation
        val originEpoch = MaxClient.accountEpoch
        status.text = ""
        button.text = "Подождите…"

        when (step) {
            STEP_PHONE -> MaxClient.requestCode(value) { token, error ->
                AndroidUtilities.runOnUIThread {
                    if (destroyed || operation != authFormOperation || MaxClient.accountEpoch != originEpoch) return@runOnUIThread
                    busy = false
                    if (token == null) {
                        fail(error)
                        return@runOnUIThread
                    }
                    showDiagnostics()
                    tempToken = token
                    step = STEP_CODE
                    restartCode.visibility = View.VISIBLE
                    hint.text = "Код отправлен. Он приходит сообщением, а если MAX уже\n" +
                        "стоит на этом номере — внутрь него"
                    input.setText("")
                    input.inputType = InputType.TYPE_CLASS_NUMBER
                    input.hint = "Код из сообщения"
                    button.text = "Войти"
                }
            }

            STEP_CODE -> {
                val pending = tempToken
                if (pending == null) {
                    busy = false
                    fail(IllegalStateException("потерян токен, запросите код заново"))
                    return
                }
                MaxClient.verifyCode(value, pending) { error ->
                AndroidUtilities.runOnUIThread {
                    if (destroyed || operation != authFormOperation || MaxClient.accountEpoch != originEpoch) return@runOnUIThread
                    busy = false
                    if (error is PasswordRequired) {
                        // На аккаунте облачный пароль: код верный, остаётся ввести пароль.
                        showPasswordStep(error.hint)
                        return@runOnUIThread
                    }
                    if (error is RegistrationRequired) {
                        // Номера ещё нет в MAX: остаётся представиться и завершить регистрацию.
                        step = STEP_NAME
                        hint.text = "Этого номера ещё нет в MAX. Как вас зовут?"
                        input.setText("")
                        input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
                        input.hint = "Имя"
                        lastNameInput.visibility = View.VISIBLE
                        button.text = "Зарегистрироваться"
                        return@runOnUIThread
                    }
                    if (error != null) {
                        fail(error)
                        return@runOnUIThread
                    }
                    if (confirmedAccount()) onLoggedIn() else fail(IllegalStateException("Вход не завершён"))
                    }
                }
            }

            STEP_PASSWORD -> MaxClient.checkPassword(value) { error ->
                AndroidUtilities.runOnUIThread {
                    if (destroyed || operation != authFormOperation || MaxClient.accountEpoch != originEpoch) return@runOnUIThread
                    busy = false
                    if (error is WrongPassword) {
                        input.setText("")
                        fail(IllegalStateException("Неверный пароль, попробуйте ещё раз"))
                        return@runOnUIThread
                    }
                    if (error != null) {
                        fail(error)
                        return@runOnUIThread
                    }
                    if (confirmedAccount()) onLoggedIn() else fail(IllegalStateException("Вход не завершён"))
                }
            }

            else -> MaxClient.completeRegistration(value, lastNameInput.text.toString().trim()) { error ->
                AndroidUtilities.runOnUIThread {
                    if (destroyed || operation != authFormOperation || MaxClient.accountEpoch != originEpoch) return@runOnUIThread
                    busy = false
                    if (error != null) {
                        fail(error)
                        return@runOnUIThread
                    }
                    if (confirmedAccount()) onLoggedIn() else fail(IllegalStateException("Вход не завершён"))
                }
            }
        }
    }

    private fun confirmedAccount(): Boolean {
        val state = MaxAuthRuntime.cachedView() ?: return false
        return state.canReconnect && state.accountId != null && !state.namespace.isNullOrBlank()
    }

    private fun resetPhoneStep() {
        if (destroyed || authBlocked || reconnectable || retirementBusy) return
        authFormOperation++
        busy = false
        tempToken = null
        step = STEP_PHONE
        input.setText("")
        input.inputType = InputType.TYPE_CLASS_PHONE
        input.hint = "+7 999 000 00 00"
        lastNameInput.setText("")
        lastNameInput.visibility = View.GONE
        hint.text = PHONE_HINT
        status.text = ""
        button.text = "Получить код"
        restartCode.visibility = View.GONE
    }

    private fun checkIp() {
        if (ipChecking) return
        ipChecking = true
        ipLine = null
        showConnection()
        Thread {
            val result = MaxIpCheck.lookup()
            AndroidUtilities.runOnUIThread {
                ipChecking = false
                ipLine = if (result == null) "IP: не удалось определить"
                else MaxIpCheck.describe(result.countryCode) + " · " + result.ip
                showConnection()
            }
        }.start()
    }

    private fun showConnection() {
        if (!::connection.isInitialized) return
        val lines = ArrayList<String>()
        lines.add(ipLine ?: "Проверяем подключение…")
        val location = MaxClient.serverLocation
        val vpn = MaxClient.serverSeesVpn
        if (location != null || vpn != null) {
            val where = if (location != null) MaxIpCheck.describe(location.uppercase()) else "страна неизвестна"
            val vpnText = when (vpn) {
                true -> ", видит VPN"
                false -> ", VPN не видит"
                null -> ""
            }
            lines.add("MAX видит: $where$vpnText")
        }
        connection.text = lines.joinToString("\n")
    }

    private fun showPasswordStep(passwordHint: String?) {
        step = STEP_PASSWORD
        hint.text = if (passwordHint.isNullOrEmpty()) "На аккаунте стоит облачный пароль. Введите его"
        else "На аккаунте стоит облачный пароль. Введите его\nПодсказка: $passwordHint"
        input.setText("")
        input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        input.transformationMethod = android.text.method.PasswordTransformationMethod.getInstance()
        input.hint = "Пароль"
        status.text = ""
        button.text = "Продолжить"
        showDiagnostics()
    }

    /** Подтягивает ответы сервера на экран после каждого шага. */
    private fun showDiagnostics() {
        if (!::diag.isInitialized) return
        diag.text = MaxClient.diagnostics
    }

    private fun fail(error: Throwable?) {
        showDiagnostics()
        status.text = if (error == null) "Не получилось, попробуйте ещё раз" else MaxLog.describe(error)
        button.text = when (step) {
            STEP_PHONE -> "Получить код"
            STEP_CODE -> "Войти"
            STEP_PASSWORD -> "Продолжить"
            else -> "Зарегистрироваться"
        }
    }

    companion object {
        private const val PHONE_HINT =
            "Введите номер телефона. Если аккаунта MAX на нём нет, после кода " +
                "предложим зарегистрироваться"

        private const val STEP_PHONE = 0
        private const val STEP_CODE = 1
        private const val STEP_NAME = 2
        private const val STEP_PASSWORD = 3
    }
}
