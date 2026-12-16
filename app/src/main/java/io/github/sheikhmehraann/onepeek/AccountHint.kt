package io.github.sheikhmehraann.onepeek

import android.accounts.AccountManager
import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import java.io.File
import java.util.ArrayDeque

internal object AccountHint {
    private const val TAG = "OnePeek"
    private const val PREFS_NAME = "onepeek_account"
    private const val PREF_SELECTED = "selected_account"
    private const val GOOGLE_ACCOUNT_TYPE = "com.google"

    const val KEY_LIBRARY_VERSION = "playBillingLibraryVersion"
    const val KEY_ACCOUNT_NAME = "accountName"
    const val KEY_EXTRA_ACCOUNT_NAME = "extra.accountName"
    const val MODULE_BILLING_LIBRARY_VERSION = "9.1.0"
    const val MODE_PLAY_DEFAULT = "__play_default__"
    private const val MAX_VIEW_SCAN_NODES = 2500
    private const val MAX_PREFS_BYTES = 131_072L
    private val emailTokenRegex = Regex("[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}")
    private val intentAccountKeys = listOf("EXTRA_ACCOUNT_NAME", "account_name", "accountName", "authAccount")
    private val ignoredPrefsNames = setOf("onepeek_account.xml", "onepeek_plan_a.xml")
    private val prefsAccountAttrRegex = Regex(
        """name="[^"]*(?:account|email|user|gaia)[^"]*"[^>]*>([^<]{3,160})<""",
        RegexOption.IGNORE_CASE,
    )

    @Volatile
    private var observed: String? = null

    @Volatile
    private var selected: String? = null

    @Volatile
    private var playDefaultMode: Boolean = false

    @Volatile
    private var autoInjectionSuppressed: Boolean = false

    @Volatile
    private var lastInjected: String? = null

    @Volatile
    private var missingAccountLogged = false

    private val injecting = ThreadLocal<Boolean>()

    val selectedAccount: String?
        get() = selected

    val observedAccount: String?
        get() = observed

    val isPlayDefaultMode: Boolean
        get() = playDefaultMode

    val isAutoInjectionSuppressed: Boolean
        get() = autoInjectionSuppressed

    val lastInjectedAccount: String?
        get() = lastInjected

    val effectiveAccount: String?
        get() = if (playDefaultMode) null else (selected ?: observed)

    fun setAutoInjectionSuppressed(suppressed: Boolean) {
        autoInjectionSuppressed = suppressed
    }

    internal fun resolveInjectionAccount(): String? = when {
        playDefaultMode -> null
        selected != null -> selected
        autoInjectionSuppressed -> null
        else -> observed
    }

    fun load(context: Context) {
        val raw = preferences(context).getString(PREF_SELECTED, null)
        if (raw == MODE_PLAY_DEFAULT) {
            playDefaultMode = true
            selected = null
        } else {
            playDefaultMode = false
            selected = sanitizeAccount(raw)
        }
    }

    fun select(context: Context, account: String?) {
        val editor = preferences(context).edit()
        if (account == MODE_PLAY_DEFAULT) {
            playDefaultMode = true
            selected = null
            lastInjected = null
            editor.putString(PREF_SELECTED, MODE_PLAY_DEFAULT)
            editor.apply()
            Log.i(TAG, "Account selection changed: Play Store default (no override)")
            return
        }
        val cleaned = sanitizeAccount(account)
        playDefaultMode = false
        selected = cleaned
        if (cleaned == null) {
            editor.remove(PREF_SELECTED)
        } else {
            editor.putString(PREF_SELECTED, cleaned)
        }
        editor.apply()
        Log.i(TAG, "Account selection changed: ${cleaned?.let(::mask) ?: "auto"}")
    }

    fun googleAccounts(context: Context): List<String> = try {
        AccountManager.get(context)
            .getAccountsByType(GOOGLE_ACCOUNT_TYPE)
            .mapNotNull { sanitizeAccount(it.name) }
            .distinct()
            .sorted()
    } catch (t: Throwable) {
        Log.w(TAG, "Unable to list Google accounts", t)
        emptyList()
    }

    fun onBundlePutString(bundle: Bundle?, key: String?, value: String?) {
        if (key == null) return
        if (key == KEY_ACCOUNT_NAME || key == KEY_EXTRA_ACCOUNT_NAME) {
            if (recordObserved(value)) {
                observed?.let { Log.i(TAG, "Observed Google One billing account: ${mask(it)}") }
            }
        } else if (isModuleBillingVersionWrite(key, value) && bundle != null) {
            inject(bundle)
        }
    }

    fun detectFromActivity(activity: Activity): Boolean {
        val known = googleAccounts(activity)
        val fromIntent = extractFromIntent(activity, known)
        val fromDisc = if (fromIntent == null) {
            findAccountDiscView(activity)?.let { view ->
                extractFromDiscHierarchy(view, known)
            }
        } else {
            null
        }
        val fromTree = if (fromIntent == null && fromDisc == null && known.isNotEmpty()) {
            scanViewTreeForKnownAccount(activity, known)
        } else {
            null
        }
        val fromPrefs = if (fromIntent == null && fromDisc == null && fromTree == null && known.isNotEmpty()) {
            scanHostSharedPrefsForKnownAccount(activity, known)
        } else {
            null
        }
        val matched = fromIntent ?: fromDisc ?: fromTree ?: fromPrefs ?: singleAccountFallback(known) ?: return false
        if (recordObserved(matched)) {
            Log.i(TAG, "Detected Google One UI account: ${mask(matched)}")
            return true
        }
        return false
    }

    private fun extractFromIntent(activity: Activity, knownAccounts: Collection<String>): String? {
        val extras = runCatching { activity.intent?.extras }.getOrNull() ?: return null
        for (key in intentAccountKeys) {
            val raw = runCatching { extras.getString(key) }.getOrNull() ?: continue
            extractKnownAccount(raw, knownAccounts)?.let { return it }
        }
        return null
    }

    private fun scanViewTreeForKnownAccount(activity: Activity, knownAccounts: Collection<String>): String? {
        val root = runCatching { activity.window?.decorView }.getOrNull() ?: return null
        val queue = ArrayDeque<View>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < MAX_VIEW_SCAN_NODES) {
            val view = queue.removeFirst()
            visited += 1
            extractKnownAccount(view.contentDescription, knownAccounts)?.let { return it }
            if (view is TextView) {
                extractKnownAccount(view.text, knownAccounts)?.let { return it }
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) {
                    val child = view.getChildAt(i)
                    if (child != null) queue.addLast(child)
                }
            }
        }
        return null
    }

    private fun scanHostSharedPrefsForKnownAccount(context: Context, knownAccounts: Collection<String>): String? {
        val dataDir = runCatching { context.applicationContext.applicationInfo.dataDir }.getOrNull() ?: return null
        val prefsDir = File(dataDir, "shared_prefs")
        if (!prefsDir.isDirectory) return null
        val files = runCatching {
            prefsDir.listFiles { file ->
                file.isFile &&
                    file.name.endsWith(".xml") &&
                    file.name !in ignoredPrefsNames &&
                    file.length() in 1L..MAX_PREFS_BYTES
            }?.sortedByDescending { it.lastModified() }
        }.getOrNull().orEmpty()
        for (file in files.take(20)) {
            val xml = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: continue
            extractAccountFromPrefsXml(xml, knownAccounts)?.let { return it }
        }
        return null
    }

    internal fun extractAccountFromPrefsXml(xml: String?, knownAccounts: Collection<String>): String? {
        if (xml.isNullOrBlank() || knownAccounts.isEmpty()) return null
        for (match in prefsAccountAttrRegex.findAll(xml)) {
            val value = match.groupValues.getOrNull(1) ?: continue
            extractKnownAccount(value, knownAccounts)?.let { return it }
        }
        return null
    }

    internal fun singleAccountFallback(knownAccounts: Collection<String>): String? {
        val uniqueByLower = LinkedHashMap<String, String>()
        for (account in knownAccounts) {
            val cleaned = sanitizeAccount(account) ?: continue
            uniqueByLower.putIfAbsent(cleaned.lowercase(), cleaned)
        }
        return if (uniqueByLower.size == 1) uniqueByLower.values.first() else null
    }

    internal fun extractKnownAccount(text: CharSequence?, knownAccounts: Collection<String>): String? {
        if (text.isNullOrBlank()) return null
        val knownByLower = LinkedHashMap<String, String>(knownAccounts.size)
        for (account in knownAccounts) {
            val cleaned = sanitizeAccount(account) ?: continue
            knownByLower.putIfAbsent(cleaned.lowercase(), cleaned)
        }
        var fallback: String? = null
        for (match in emailTokenRegex.findAll(text)) {
            val cleaned = sanitizeAccount(match.value) ?: continue
            if (knownByLower.isNotEmpty()) {
                val canonical = knownByLower[cleaned.lowercase()]
                if (canonical != null) return canonical
            } else if (fallback == null) {
                fallback = cleaned
            }
        }
        return if (knownByLower.isEmpty()) fallback else null
    }

    private fun extractFromDiscHierarchy(view: View, knownAccounts: Collection<String>): String? {
        extractKnownAccount(view.contentDescription, knownAccounts)?.let { return it }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                val child = view.getChildAt(i) ?: continue
                extractKnownAccount(child.contentDescription, knownAccounts)?.let { return it }
            }
        }
        if (knownAccounts.isEmpty()) return null
        // Fallback for locales/builds where SelectedAccountDisc omits the email from contentDescription:
        // inspect AccountParticleDisc's bound account model object (e.g. GoogleOwner{accountName=...}).
        inspectModelFields(view, knownAccounts, depth = 0)?.let { return it }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                val child = view.getChildAt(i) ?: continue
                inspectModelFields(child, knownAccounts, depth = 0)?.let { return it }
            }
        }
        return null
    }

    private fun inspectModelFields(target: Any, knownAccounts: Collection<String>, depth: Int): String? {
        if (depth > 1) return null
        return runCatching {
            for (field in target.javaClass.declaredFields) {
                if (field.type.isPrimitive) continue
                field.isAccessible = true
                val value = field.get(target) ?: continue
                if (value is Context) continue
                val simpleName = value.javaClass.simpleName
                if (simpleName == "AccountParticleDisc" || simpleName == "SelectedAccountDisc") {
                    inspectModelFields(value, knownAccounts, depth + 1)?.let { return@runCatching it }
                    continue
                }
                if (value is View) continue
                val raw = runCatching { value.toString() }.getOrNull() ?: continue
                if ('@' in raw) {
                    extractKnownAccount(raw, knownAccounts)?.let { return@runCatching it }
                }
            }
            null
        }.getOrNull()
    }

    private fun findAccountDiscView(activity: Activity): View? {
        runCatching {
            val discId = activity.resources.getIdentifier("selected_account_disc", "id", activity.packageName)
            if (discId != 0) {
                activity.findViewById<View>(discId)?.let { return it }
            }
        }
        val root = runCatching { activity.window?.decorView }.getOrNull() ?: return null
        val queue = ArrayDeque<View>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < MAX_VIEW_SCAN_NODES) {
            val view = queue.removeFirst()
            visited += 1
            val simpleName = view.javaClass.simpleName
            if (simpleName == "SelectedAccountDisc" || simpleName == "AccountParticleDisc") {
                return view
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) {
                    val child = view.getChildAt(i)
                    if (child != null) queue.addLast(child)
                }
            }
        }
        return null
    }

    internal fun isModuleBillingVersionWrite(key: String?, value: String?): Boolean = key == KEY_LIBRARY_VERSION && value == MODULE_BILLING_LIBRARY_VERSION

    internal fun recordObserved(value: String?): Boolean {
        if (injecting.get() == true) return false
        val cleaned = sanitizeAccount(value) ?: return false
        if (cleaned == observed) return false
        observed = cleaned
        missingAccountLogged = false
        return true
    }

    internal fun sanitizeAccount(raw: String?): String? {
        val trimmed = raw?.trim() ?: return null
        val at = trimmed.indexOf('@')
        if (at <= 0 || at == trimmed.lastIndex || trimmed.any(Char::isWhitespace)) return null
        return trimmed
    }

    internal fun mask(account: String): String {
        val at = account.indexOf('@')
        if (at <= 0) return "***"
        return account.first() + "***" + account.substring(at)
    }

    private fun inject(bundle: Bundle) {
        if (bundle.containsKey(KEY_ACCOUNT_NAME)) return
        if (playDefaultMode) {
            lastInjected = null
            return
        }
        val account = resolveInjectionAccount()
        if (account == null) {
            lastInjected = null
            if (!missingAccountLogged && !autoInjectionSuppressed) {
                missingAccountLogged = true
                Log.w(TAG, "No Google One account observed yet; Play Store will choose default account")
            }
            return
        }
        injecting.set(true)
        try {
            bundle.putString(KEY_ACCOUNT_NAME, account)
            lastInjected = account
        } finally {
            injecting.remove()
        }
        Log.d(TAG, "Attached account to Play Billing request: ${mask(account)}")
    }

    private fun preferences(context: Context) = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    internal fun resetForTest() {
        observed = null
        selected = null
        playDefaultMode = false
        autoInjectionSuppressed = false
        lastInjected = null
        missingAccountLogged = false
        injecting.remove()
    }

    internal fun setSelectedForTest(account: String?) {
        if (account == MODE_PLAY_DEFAULT) {
            playDefaultMode = true
            selected = null
        } else {
            playDefaultMode = false
            selected = sanitizeAccount(account)
        }
    }
}
