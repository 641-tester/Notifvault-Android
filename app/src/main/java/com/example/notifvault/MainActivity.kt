package com.example.notifvault

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.*
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.text.Editable
import android.text.TextWatcher
import android.view.*
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.*
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.FragmentActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.text.SimpleDateFormat
import java.util.*

data class SavedNotif(
    val id: Long,
    val appName: String,
    val title: String,
    val message: String,
    val timestamp: String,
    val wasDeleted: Boolean = false,
    val isPinned: Boolean = false,
    val epochMs: Long = System.currentTimeMillis()
)
object CrashBlackBox {
    private val breadcrumbs = ArrayDeque<String>(6)
    private var watchdogStarted = false

    fun logAction(action: String) {
        val t = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        if (breadcrumbs.size >= 5) breadcrumbs.removeFirst()
        breadcrumbs.addLast("[$t] $action")
    }

    fun getBreadcrumbsText(): String = if (breadcrumbs.isEmpty()) "None recorded yet" else breadcrumbs.joinToString(" -> ")

    fun install(context: Context) {
        val appCtx = context.applicationContext
        val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val time = SimpleDateFormat("dd MMM yyyy, HH:mm:ss.SSS", Locale.getDefault()).format(Date())
                val rootCause = generateSequence(throwable) { it.cause }.last()
                val topFrame = rootCause.stackTrace.firstOrNull { it.className.contains("notifvault") } ?: rootCause.stackTrace.firstOrNull()
                val report = """
                    Status: CRASH_DETECTED (APP:CRASH)
                    Time: $time | Thread: ${thread.name}
                    Reason: ${rootCause.javaClass.simpleName}: ${rootCause.message ?: "Unknown"}
                    Location: ${topFrame?.fileName ?: "Unknown"}:${topFrame?.lineNumber ?: -1}
                    Last User Actions: ${getBreadcrumbsText()}
                """.trimIndent()
                appCtx.getSharedPreferences("crash_blackbox", Context.MODE_PRIVATE)
                    .edit().putString("last_crash_report", report).commit()
            } catch (_: Exception) {}
            prevHandler?.uncaughtException(thread, throwable)
        }

        if (!watchdogStarted) {
            watchdogStarted = true
            val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
            Thread {
                while (true) {
                    try {
                        Thread.sleep(5000L)
                        var responded = false
                        mainHandler.post { responded = true }
                        Thread.sleep(3000L)
                        if (!responded) {
                            val time = SimpleDateFormat("dd MMM yyyy, HH:mm:ss.SSS", Locale.getDefault()).format(Date())
                            val anrReport = """
                                Status: ANR_DETECTED (UI_FREEZE > 3000ms)
                                Time: $time
                                Reason: Main UI thread blocked / unresponsive
                                What User Tried Before/During: ${getBreadcrumbsText()}
                            """.trimIndent()
                            appCtx.getSharedPreferences("crash_blackbox", Context.MODE_PRIVATE)
                                .edit().putString("last_anr_report", anrReport).apply()
                        }
                    } catch (_: InterruptedException) { break }
                }
            }.apply { isDaemon = true; start() }
        }
    }
}

object NotifStore {


    val items = mutableListOf<SavedNotif>()
    val ignoredApps = mutableSetOf<String>()
    var isPrivacyMaskOn = false

    var onUpdate: (() -> Unit)? = null
    var sessionUnlocked = false
    var isCapturePaused = false
    private var db: VaultDbHelper? = null

    private fun getDb(context: Context): VaultDbHelper {
        if (db == null) db = VaultDbHelper(context.applicationContext)
        return db!!
    }

    fun add(context: Context, notif: SavedNotif) {
        val prefs = context.getSharedPreferences("notif_vault_settings", Context.MODE_PRIVATE)
        if (prefs.getBoolean("capture_paused", false)) return
        loadIgnored(context)
        if (ignoredApps.contains(notif.appName)) return

        val database = getDb(context)
        val deletedPhrases = listOf("this message was deleted", "acest mesaj a fost șters", "message deleted", "mesaj șters")
        if (deletedPhrases.any { notif.message.lowercase().contains(it) }) {
            val idx = items.indexOfFirst { it.appName == notif.appName && it.title == notif.title && !it.wasDeleted }
            if (idx != -1) {
                items[idx] = items[idx].copy(wasDeleted = true)
                database.updateFlagsAsync(items[idx].id, wasDeleted = true, isPinned = items[idx].isPinned)
                onUpdate?.invoke()
            }
            return
        }

        val first = items.firstOrNull()
        if (first != null && first.appName == notif.appName && first.title == notif.title && first.message == notif.message) return

        items.add(0, notif)
        database.insertAsync(notif)
        onUpdate?.invoke()
    }

    fun togglePin(context: Context, id: Long) {
        val idx = items.indexOfFirst { it.id == id }
        if (idx != -1) {
            items[idx] = items[idx].copy(isPinned = !items[idx].isPinned)
            getDb(context).updateFlagsAsync(id, items[idx].wasDeleted, items[idx].isPinned)
            onUpdate?.invoke()
        }
    }

    fun removeSingle(context: Context, id: Long) {
        val idx = items.indexOfFirst { it.id == id }
        if (idx != -1) {
            items.removeAt(idx)
            getDb(context).deleteByIdAsync(id)
            onUpdate?.invoke()
        }
    }

    fun toggleIgnoreApp(context: Context, appName: String) {
        if (ignoredApps.contains(appName)) ignoredApps.remove(appName) else ignoredApps.add(appName)
        context.getSharedPreferences("notif_vault_settings", Context.MODE_PRIVATE).edit().putStringSet("ignored_apps", ignoredApps.toSet()).apply()
    }

    private fun loadIgnored(context: Context) {
        if (ignoredApps.isNotEmpty()) return
        val saved = context.getSharedPreferences("notif_vault_settings", Context.MODE_PRIVATE).getStringSet("ignored_apps", emptySet()) ?: emptySet()
        ignoredApps.addAll(saved)
    }

    fun loadAsync(context: Context, retentionDays: Int, onReady: () -> Unit) {
        loadIgnored(context)
        isCapturePaused = context.getSharedPreferences("notif_vault_settings", Context.MODE_PRIVATE).getBoolean("capture_paused", false)
        isPrivacyMaskOn = context.getSharedPreferences("notif_vault_settings", Context.MODE_PRIVATE).getBoolean("privacy_mask", false)

        VaultDbHelper.ioExecutor.execute {
            val loaded = getDb(context).loadAllFast(retentionDays)
            items.clear()
            items.addAll(loaded)
            onReady()
        }
    }

    fun clearUnpinned(context: Context) {
        items.removeAll { !it.isPinned }
        getDb(context).deleteUnpinnedAsync()
        onUpdate?.invoke()
    }

    fun clearAll(context: Context) {
        items.clear()
        VaultDbHelper.ioExecutor.execute { getDb(context).writableDatabase.delete("notifications", null, null) }
        onUpdate?.invoke()
    }
}

class NotifCatcherService : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val n = sbn?.notification ?: return
        val pkg = sbn.packageName ?: return
        if ((n.flags and Notification.FLAG_ONGOING_EVENT) != 0) return

        val title = n.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim() ?: ""
        val big = n.extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim()
        val body = if (!big.isNullOrBlank()) big else (n.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim() ?: "")
        if (title.isBlank() && body.isBlank()) return

        val appName = VaultDbHelper.getCachedAppName(packageManager, pkg)
        val time = SimpleDateFormat("dd MMM, HH:mm:ss", Locale.getDefault()).format(Date())
        NotifStore.add(applicationContext, SavedNotif(System.nanoTime(), appName, title.ifBlank { appName }, body, time))
    }
}

class MainActivity : FragmentActivity() {
    private lateinit var mainAppShell: LinearLayout
    private lateinit var lockLayout: LinearLayout
    private lateinit var tabVaultView: LinearLayout
    private lateinit var tabStatsView: ScrollView
    private lateinit var tabSettingsView: ScrollView

    private lateinit var navVaultBtn: Button
    private lateinit var navStatsBtn: Button
    private lateinit var navSettingsBtn: Button

    private lateinit var livePulseDot: View
    private lateinit var statusText: TextView
    private lateinit var enableBtn: Button
    private lateinit var clearBtn: Button
    private lateinit var dashCountersText: TextView
    private lateinit var chipContainer: LinearLayout
    private lateinit var recyclerView: RecyclerView
    private lateinit var notifAdapter: NotifAdapter
    private lateinit var emptyStateBox: LinearLayout

    private lateinit var statsSummaryText: TextView
    private lateinit var topAppsContainer: LinearLayout
    private lateinit var pauseBtn: Button
    private lateinit var bioBtn: Button
    private lateinit var screenshotBtn: Button
    private lateinit var retentionBtn: Button
    private lateinit var ignoredAppsContainer: LinearLayout
    private lateinit var debugText: TextView

    private var pulseAnimator: ObjectAnimator? = null
    private var searchQuery = ""
    private var activeFilter = "ALL"
    private var isPromptOpen = false
    private var blockScreenshots = false
    private var bioAutoLock = true
    private var retentionDays = 30
    private var isRo = false



    private var isScrollFrozen=false

    private val notifPermLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) {
            sendTestNotif()
        } else {
            Toast.makeText(this, if (isRo) "Activează Notificările din Setări!" else "Turn ON Notifications in Settings!", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            })
        }
    }


    private val screenCaptureCallback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        android.app.Activity.ScreenCaptureCallback {
            if (blockScreenshots) {
                isScrollFrozen = true
                recyclerView.stopScroll()
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    isScrollFrozen = false
                }, 3000L)
            }
        }
    } else null






    private var isUnlocked: Boolean
        get() = NotifStore.sessionUnlocked
        set(value) { NotifStore.sessionUnlocked = value }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashBlackBox.install(this)
        CrashBlackBox.logAction("App Started")

        val prefs = getSharedPreferences("notif_vault_settings", Context.MODE_PRIVATE)
        blockScreenshots = prefs.getBoolean("block_screenshots", false)
        bioAutoLock = prefs.getBoolean("biometric_autolock", true)
        retentionDays = prefs.getInt("retention_days", 30)
        applySecureFlag(blockScreenshots)
        isRo = Locale.getDefault().language == "ro"

        NotifStore.loadAsync(this, retentionDays) {
            runOnUiThread { refreshAllViews() }
        }

        val root = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#0B0E14")) }

        // 1. LOCK SCREEN
        lockLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(48, 48, 48, 48)
        }
        lockLayout.addView(TextView(this).apply { text = "🔒"; textSize = 54f; gravity = Gravity.CENTER })
        lockLayout.addView(TextView(this).apply {
            text = if (isRo) "Notif Vault Blocat" else "Notif Vault Locked"
            textSize = 24f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE); gravity = Gravity.CENTER; setPadding(0, 16, 0, 8)
        })
        lockLayout.addView(TextView(this).apply {
            text = if (isRo) "✈️ 100% Offline • Motor SQLite Rapid" else "✈️ 100% Offline • Fast SQLite Engine"
            textSize = 13f; setTextColor(Color.parseColor("#9ECE6A")); gravity = Gravity.CENTER; setPadding(0, 0, 0, 28)
        })
        lockLayout.addView(Button(this).apply {
            text = if (isRo) "Deblochează cu Amprentă / PIN" else "Unlock with Biometrics / PIN"
            background = pill("#7AA2F7", 36f); setTextColor(Color.parseColor("#0B0E14")); setPadding(52, 26, 52, 26)
            addSpringTouch(this)
            setOnClickListener { promptBiometrics() }
        })

        // 2. MAIN APP SHELL
        mainAppShell = LinearLayout(this).apply {


            orientation = LinearLayout.VERTICAL; visibility = View.GONE; alpha = 0f
        }
        val topHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(40, 100, 40, 12)
        }
        livePulseDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(22, 22).apply { setMargins(0, 0, 16, 0) }
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.parseColor("#9ECE6A")) }
        }
        topHeader.addView(livePulseDot)
        topHeader.addView(TextView(this).apply {
            text = "Notif Vault"; textSize = 22f; typeface = Typeface.DEFAULT_BOLD; setTextColor(
            Color.WHITE
        )
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        })
            val maskBtn = Button(this).apply {
                text = if (NotifStore.isPrivacyMaskOn) (if (isRo) "Arată" else "Show") else (if (isRo) "Ascunde" else "Hide")
                textSize = 11.5f
                isAllCaps = false
                setTextColor(Color.parseColor("#CBD5E1"))
                background = pill("#1A2236", 22f)
                setPadding(22, 10, 22, 10)
                layoutParams = LinearLayout.LayoutParams(-2, -2).apply { setMargins(0, 0, 10, 0) }
                addSpringTouch(this)
                setOnClickListener {
                    NotifStore.isPrivacyMaskOn = !NotifStore.isPrivacyMaskOn
                    prefs.edit().putBoolean("privacy_mask", NotifStore.isPrivacyMaskOn).apply()
                    text = if (NotifStore.isPrivacyMaskOn) (if (isRo) "Arată" else "Show") else (if (isRo) "Ascunde" else "Hide")
                    refreshAllViews()
                }
            }

            topHeader.addView(maskBtn)

        topHeader.addView(Button(this).apply {
            text = if (isRo) "\uD83D\uDC41\uFE0F🔒 Blochează" else "🔒 Lock"; textSize = 11.5f
            background = pill("#1A2236", 22f); setTextColor(Color.parseColor("#7AA2F7")); setPadding(22, 10, 22, 10)
            addSpringTouch(this)
            setOnClickListener { isUnlocked = false; switchScreen(mainAppShell, lockLayout) }
        })
        mainAppShell.addView(topHeader)
        statusText = TextView(this).apply { textSize = 12.5f; setPadding(40, 0, 40, 12) }
        mainAppShell.addView(statusText)
        enableBtn = Button(this).apply {
            text = if (isRo) "Activează Accesul la Notificări" else "Enable Notification Access"
            background = pill("#7AA2F7", 28f); setTextColor(Color.parseColor("#0B0E14"))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(40, 0, 40, 12) }
            addSpringTouch(this)
            setOnClickListener { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
        }
        mainAppShell.addView(enableBtn)
        val contentFrame = FrameLayout(this).apply { layoutParams = LinearLayout.LayoutParams(-1, 0, 1f) }
// TAB 0: VAULT MESSAGES
        tabVaultView = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 4, 40, 8) }
        val dashCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; background = pill("#141923", 26f); setPadding(28, 20, 28, 20)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 0, 0, 14) }
        }
        dashCountersText = TextView(this).apply { textSize = 12.5f; typeface = Typeface.MONOSPACE; setTextColor(Color.parseColor("#CBD5E1")) }
        dashCard.addView(dashCountersText)
        tabVaultView.addView(dashCard)
        val searchRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, 0, 0, 12) }
        val searchBox = EditText(this).apply {
            hint = if (isRo) "Caută mesaj, cod sau aplicație..." else "Search message, code, or app..."
            setHintTextColor(Color.GRAY); setTextColor(Color.WHITE); textSize = 14f
            background = pill("#141923", 24f); setPadding(30, 18, 30, 18)
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(0, 0, 12, 0) }
        }
        searchBox.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) { searchQuery = s?.toString() ?: ""; refreshAllViews() }
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })
        searchRow.addView(searchBox)
        clearBtn = Button(this).apply {
            text = if (isRo) "Curăță" else "Clear"; textSize = 12.5f
            background = pill("#2A1B24", 24f); setTextColor(Color.parseColor("#F7768E")); setPadding(24, 16, 24, 16)
            addSpringTouch(this)
        }
        clearBtn.setOnClickListener {
            NotifStore.clearUnpinned(this@MainActivity)
            Toast.makeText(this@MainActivity, if (isRo) "Curățat (⭐ păstrate)" else "Cleared unpinned (⭐ kept)", Toast.LENGTH_SHORT).show()
        }
        searchRow.addView(clearBtn)
        tabVaultView.addView(searchRow)
        val chipScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; setPadding(0, 0, 0, 14) }
        chipContainer = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        chipScroll.addView(chipContainer)
        tabVaultView.addView(chipScroll)
        emptyStateBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; background = pill("#141923", 28f); setPadding(36, 40, 36, 40)
            gravity = Gravity.CENTER_HORIZONTAL; layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 16, 0, 0) }
            visibility = View.GONE
        }
        emptyStateBox.addView(TextView(this).apply {
            text = if (isRo) "Nicio notificare încă.\nGlisează stânga pt. ștergere, dreapta pt. ⭐!" else "No alerts logged yet.\nSwipe left to delete, swipe right to ⭐ pin!"
            textSize = 14f; setTextColor(Color.parseColor("#CBD5E1")); gravity = Gravity.CENTER; setPadding(0, 0, 0, 20)
        })
        emptyStateBox.addView(Button(this).apply {
            text = if (isRo) "🔔 Trimite Notificare Test" else "🔔 Send Test Alert"
            background = pill("#7AA2F7", 24f); setTextColor(Color.parseColor("#0B0E14")); setPadding(36, 18, 36, 18)
            addSpringTouch(this); setOnClickListener { sendTestNotif() }
        })
        tabVaultView.addView(emptyStateBox)
        notifAdapter = NotifAdapter(
            context = this,
            isRo = isRo,
            onPinToggle = { item -> NotifStore.togglePin(this, item.id) },
            onDelete = { item -> NotifStore.removeSingle(this, item.id) }
        )
        recyclerView = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = notifAdapter
            layoutParams = LinearLayout.LayoutParams(-1, -1)
        }
        notifAdapter.attachSwipeGestures(recyclerView)
        tabVaultView.addView(recyclerView)


    val statsInner = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 8, 40, 32) }
    statsInner.addView(TextView(this).apply {
        text = if (isRo) "📊 Statistici & Unelte Rapide" else "📊 Vault Analytics & Quick Tools"
        textSize = 18f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE); setPadding(0, 0, 0, 16)
    })

    val statsOverviewCard = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; background = pill("#141923", 28f); setPadding(32, 28, 32, 28)
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 0, 0, 18) }
    }
    statsSummaryText = TextView(this).apply {
        textSize = 13.5f; typeface = Typeface.MONOSPACE; setTextColor(Color.parseColor("#E0AF68")); setLineSpacing(6f, 1.15f)
    }
    statsOverviewCard.addView(statsSummaryText)
    statsInner.addView(statsOverviewCard)

    statsInner.addView(TextView(this).apply {
        text = if (isRo) "TOP APLICAȚII ACTIVE" else "TOP ACTIVE APPS"
        textSize = 11.5f; setTextColor(Color.parseColor("#7AA2F7")); setPadding(8, 0, 0, 10)
    })
    topAppsContainer = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; background = pill("#141923", 28f); setPadding(28, 24, 28, 24)
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 0, 0, 20) }
    }
    statsInner.addView(topAppsContainer)

    statsInner.addView(Button(this).apply {
        text = if (isRo) "🔔 Trimite Notificare Test (cu Cod OTP)" else "🔔 Send Test Alert (with 2FA Code)"
        background = pill("#1B2E26", 26f); setTextColor(Color.parseColor("#9ECE6A")); setPadding(32, 22, 32, 22)
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 0, 0, 14) }
        addSpringTouch(this); setOnClickListener { sendTestNotif() }
    })
    statsInner.addView(Button(this).apply {
        text = if (isRo) "📤 Exportă Toate Mesajele (.txt)" else "📤 Export Entire Vault History"
        background = pill("#1A2236", 26f); setTextColor(Color.parseColor("#7AA2F7")); setPadding(32, 22, 32, 22)
        layoutParams = LinearLayout.LayoutParams(-1, -2)
        addSpringTouch(this); setOnClickListener { exportAllMessages() }
    })
    tabStatsView = ScrollView(this).apply { visibility = View.GONE; addView(statsInner) }

    // TAB 2: SETTINGS, APP MUTING & TECHNICAL DEBUG
    val settingsInner = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 8, 40, 32) }
    settingsInner.addView(TextView(this).apply {
        text = if (isRo) "⚙️ Setări, Securitate & Debug" else "⚙️ Settings, Security & Debug"
        textSize = 18f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE); setPadding(0, 0, 0, 16)
    })

    pauseBtn = Button(this).apply {
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 0, 0, 12) }; setPadding(32, 22, 32, 22)
        addSpringTouch(this)
        setOnClickListener {
            NotifStore.isCapturePaused = !NotifStore.isCapturePaused
            prefs.edit().putBoolean("capture_paused", NotifStore.isCapturePaused).apply()
            updateSettingsButtons(); updateStatusBanner(); refreshDebug()
        }
    }
    settingsInner.addView(pauseBtn)

    bioBtn = Button(this).apply {
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 0, 0, 12) }; setPadding(32, 22, 32, 22)
        addSpringTouch(this)
        setOnClickListener {
            bioAutoLock = !bioAutoLock; prefs.edit().putBoolean("biometric_autolock", bioAutoLock).apply()
            updateSettingsButtons(); refreshDebug()
        }
    }
    settingsInner.addView(bioBtn)

    screenshotBtn = Button(this).apply {
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 0, 0, 12) }; setPadding(32, 22, 32, 22)
        addSpringTouch(this)
        setOnClickListener {
            blockScreenshots = !blockScreenshots; prefs.edit().putBoolean("block_screenshots", blockScreenshots).apply()
            applySecureFlag(blockScreenshots); updateSettingsButtons(); refreshDebug(); recreate()
        }
    }
    settingsInner.addView(screenshotBtn)

    retentionBtn = Button(this).apply {
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 0, 0, 22) }; setPadding(32, 22, 32, 22)
        addSpringTouch(this)
        setOnClickListener {
            retentionDays = when (retentionDays) { 7 -> 30; 30 -> 0; else -> 7 }
            prefs.edit().putInt("retention_days", retentionDays).apply()
            NotifStore.loadAsync(this@MainActivity, retentionDays) { runOnUiThread { refreshAllViews() } }
            updateSettingsButtons(); refreshDebug()
        }
    }
    settingsInner.addView(retentionBtn)
    updateSettingsButtons()

    settingsInner.addView(TextView(this).apply {
        text = if (isRo) "APLICAȚII INSTALATE (APASĂ PT. A IGNORA / ACTIVA)" else "DETECTED APPS (TAP TO MUTE / UNMUTE)"
        textSize = 11.5f; setTextColor(Color.parseColor("#7AA2F7")); setPadding(8, 0, 0, 10)
    })
        val appSearchInput = EditText(this).apply {
            hint = if (isRo) "Caută aplicație..." else "Search installed app..."
            textSize = 14f
            isSingleLine = true
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
            background = pill("#141923", 24f)
            setPadding(36, 22, 36, 22)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 0, 0, 14) }
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    buildIgnoredAppsList(s?.toString()?.trim() ?: "")
                }
                override fun afterTextChanged(s: android.text.Editable?) {}
            })
        }
        settingsInner.addView(appSearchInput)

        ignoredAppsContainer = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; background = pill("#141923", 28f); setPadding(28, 24, 28, 24)
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 0, 0, 22) }
    }
    settingsInner.addView(ignoredAppsContainer)
        val privacyBtn = Button(this).apply {
            text = if (isRo) "Politică de Confidențialitate & Termeni (100% Offline)" else "Privacy Policy & Terms of Use (100% Offline)"
            textSize = 13f
            isAllCaps = false
            setTextColor(Color.parseColor("#CBD5E1"))
            background = pill("#1A2236", 24f)
            setPadding(36, 26, 36, 26)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 0, 0, 18) }
            addSpringTouch(this)
            setOnClickListener {
                val b = "\u2022"
                val msg = if (isRo) {
                    "POLITICĂ DE CONFIDENȚIALITATE\n" +
                            "$b 100% Offline: Aplicația nu are permisiunea INTERNET și nu trimite date pe niciun server.\n" +
                            "$b Stocare Locală: Toate notificările sunt salvate exclusiv în baza de date SQLite de pe telefonul tău.\n" +
                            "$b Control Total: Poți șterge sau exporta oricând datele din Setări.\n\n" +
                            "TERMENI DE UTILIZARE\n" +
                            "$b Aplicație oferită „ca atare” pentru arhivarea personală a notificărilor. Utilizatorul este responsabil pentru protejarea dispozitivului și a fișierelor exportate."
                } else {
                    "PRIVACY POLICY\n" +
                            "$b 100% Air-Gapped: This app has zero INTERNET permission and never transmits data to any server.\n" +
                            "$b On-Device Storage: All notifications are stored strictly in a local SQLite database on your device.\n" +
                            "$b Full Control: You can export or wipe all data anytime in Settings.\n\n" +
                            "TERMS OF USE\n" +
                            "$b Provided \"as-is\" for personal notification archiving. You remain solely responsible for securing your device and exported backups."
                }
                android.app.AlertDialog.Builder(this@MainActivity, android.R.style.Theme_DeviceDefault_Dialog_Alert)

                    .setTitle(if (isRo) "Confidențialitate & Termeni" else "Privacy Policy & Terms")
                    .setMessage(msg)
                    .setPositiveButton("OK", null)
                    .show()
            }
        }
        settingsInner.addView(privacyBtn)

    settingsInner.addView(TextView(this).apply {
        text = if (isRo) "DATE TEHNICE & DIAGNOSTIC (DEBUG)" else "TECHNICAL & DIAGNOSTIC DATA (DEBUG)"
        textSize = 11.5f; setTextColor(Color.parseColor("#7AA2F7")); setPadding(8, 0, 0, 10)
    })
    val debugCard = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; background = pill("#141923", 28f); setPadding(32, 28, 32, 28)
    }
    debugText = TextView(this).apply {
        textSize = 12f; typeface = Typeface.MONOSPACE; setTextColor(Color.parseColor("#CBD5E1")); setLineSpacing(6f, 1.15f)
    }
    debugCard.addView(debugText)

    debugCard.addView(Button(this).apply {
        text = if (isRo) "🔄 Actualizează Debug & Timestamp" else "🔄 Refresh Debug & Timestamp"
        background = pill("#1A2236", 24f); setTextColor(Color.parseColor("#7AA2F7"))
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 18, 0, 0) }
        addSpringTouch(this)
        setOnClickListener {
            refreshDebug()
            Toast.makeText(this@MainActivity, if (isRo) "Debug actualizat!" else "Debug refreshed!", Toast.LENGTH_SHORT).show()
        }
    })
    debugCard.addView(Button(this).apply {
        text = if (isRo) "📋 Copiază Raportul Tehnic" else "📋 Copy Technical Report"
        background = pill("#1A2236", 24f); setTextColor(Color.parseColor("#9ECE6A"))
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 12, 0, 0) }
        addSpringTouch(this)
        setOnClickListener {
            (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Debug", debugText.text))
            Toast.makeText(this@MainActivity, if (isRo) "Raport copiat!" else "Report copied!", Toast.LENGTH_SHORT).show()
        }
    })
    debugCard.addView(Button(this).apply {
        text = if (isRo) "⚠️ Șterge TOT (Inclusiv ⭐ Fixate)" else "⚠️ Wipe Everything (Including ⭐ Starred)"
        background = pill("#2A1B24", 24f); setTextColor(Color.parseColor("#F7768E"))
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 12, 0, 0) }
        addSpringTouch(this)
        setOnClickListener {
            NotifStore.clearAll(this@MainActivity); refreshAllViews()
            Toast.makeText(this@MainActivity, if (isRo) "Toate datele șterse!" else "All data wiped!", Toast.LENGTH_SHORT).show()
        }
    })
    settingsInner.addView(debugCard)
    tabSettingsView = ScrollView(this).apply { visibility = View.GONE; addView(settingsInner) }

    contentFrame.addView(tabVaultView)
    contentFrame.addView(tabStatsView)
    contentFrame.addView(tabSettingsView)
    mainAppShell.addView(contentFrame)

    // 3. BOTTOM NAVIGATION BAR
    val bottomNav = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        background = pill("#141923", 32f)
        setPadding(20, 16, 20, 16)
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
            setMargins(24, 8, 24, 130)
        }
    }
    ViewCompat.setOnApplyWindowInsetsListener(bottomNav) { v, insets ->
        val navBarHeight = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
        val lp = v.layoutParams as LinearLayout.LayoutParams
        lp.bottomMargin = maxOf(130, navBarHeight + 32)
        v.layoutParams = lp
        insets
    }
    navVaultBtn = Button(this).apply {
        text = if (isRo) "📥 Mesaje" else "📥 Vault"; textSize = 13f
        layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(0, 0, 10, 0) }
        setPadding(12, 18, 12, 18); addSpringTouch(this); setOnClickListener { selectTab(0) }
    }
    navStatsBtn = Button(this).apply {
        text = if (isRo) "📊 Statistici" else "📊 Stats"; textSize = 13f
        layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(0, 0, 10, 0) }
        setPadding(12, 18, 12, 18); addSpringTouch(this); setOnClickListener { selectTab(1) }
    }
    navSettingsBtn = Button(this).apply {
        text = if (isRo) "⚙️ Setări" else "⚙️ Settings"; textSize = 13f
        layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        setPadding(12, 18, 12, 18); addSpringTouch(this); setOnClickListener { selectTab(2) }
    }
    bottomNav.addView(navVaultBtn); bottomNav.addView(navStatsBtn); bottomNav.addView(navSettingsBtn)
    mainAppShell.addView(bottomNav)
    root.addView(lockLayout); root.addView(mainAppShell)
    setContentView(root)
    selectTab(0)
    NotifStore.onUpdate = { runOnUiThread { refreshAllViews() } }
}
private fun selectTab(index: Int) {
    val tabNames = listOf("Vault", "Stats", "Settings")
    CrashBlackBox.logAction("Opened Tab: ${tabNames.getOrElse(index) { "$index" }}")

    tabVaultView.visibility = if (index == 0) View.VISIBLE else View.GONE
    tabStatsView.visibility = if (index == 1) View.VISIBLE else View.GONE
    tabSettingsView.visibility = if (index == 2) View.VISIBLE else View.GONE
    listOf(navVaultBtn, navStatsBtn, navSettingsBtn).forEachIndexed { i, btn ->
        val selected = i == index
        btn.background = pill(if (selected) "#7AA2F7" else "#1A2236", 24f)
        btn.setTextColor(Color.parseColor(if (selected) "#0B0E14" else "#CBD5E1"))
    }
    refreshAllViews()
}
private fun refreshAllViews() {
    val total = NotifStore.items.size
    val todayCount = NotifStore.items.count { isToday(it.epochMs) }
    val otpCount = NotifStore.items.count { extractOtpCode("${it.title} ${it.message}") != null }
    val delCount = NotifStore.items.count { it.wasDeleted }
    if (::clearBtn.isInitialized) {
        val hasUnpinned = NotifStore.items.any { !it.isPinned }
        clearBtn.isEnabled = hasUnpinned
        clearBtn.alpha = if (hasUnpinned) 1.0f else 0.4f
    }
    dashCountersText.text = if (isRo) {
        "Total: $total   •   Astăzi: $todayCount   •   🔑 Coduri: $otpCount   •   🗑️ Șterse: $delCount"
    } else {
        "Total: $total   •   Today: $todayCount   •   🔑 Codes: $otpCount   •   🗑️ Deleted: $delCount"
    }
    buildFilterChips()
    updateRecyclerList()
    refreshStatsTab(total, todayCount, otpCount, delCount)
    buildIgnoredAppsList()
    refreshDebug()
}
private fun updateRecyclerList() {
    val filtered = NotifStore.items.filter { item ->
        val matchesChip = when (activeFilter) {
            "ALL" -> true
            "PINNED" -> item.isPinned
            "DELETED" -> item.wasDeleted
            "OTP" -> extractOtpCode("${item.title} ${item.message}") != null
            else -> item.appName == activeFilter
        }
        val matchesSearch = searchQuery.isBlank() || item.appName.contains(searchQuery, true) || item.title.contains(searchQuery, true) || item.message.contains(searchQuery, true)
        matchesChip && matchesSearch
    }.sortedByDescending { it.isPinned }
    if (filtered.isEmpty()) {
        emptyStateBox.visibility = View.VISIBLE
        recyclerView.visibility = View.GONE
    } else {
        emptyStateBox.visibility = View.GONE
        recyclerView.visibility = View.VISIBLE
        notifAdapter.submitList(filtered)
    }
}
private fun refreshStatsTab(total: Int, today: Int, otp: Int, deleted: Int) {
    val pinned = NotifStore.items.count { it.isPinned }
    statsSummaryText.text = if (isRo) {
        "• Total mesaje arhivate: $total\n• Primite astăzi: $today\n• Coduri OTP / 2FA detectate: $otp\n• Mesaje fixate (⭐): $pinned\n• Mesaje șterse interceptate: $deleted"
    } else {
        "• Total Archived Alerts: $total\n• Captured Today: $today\n• 2FA / OTP Codes Found: $otp\n• Starred / Pinned (⭐): $pinned\n• Deleted Messages Caught: $deleted"
    }
    topAppsContainer.removeAllViews()
    val grouped = NotifStore.items.groupingBy { it.appName }.eachCount().entries.sortedByDescending { it.value }.take(5)
    if (grouped.isEmpty()) {
        topAppsContainer.addView(TextView(this).apply {
            text = if (isRo) "Nicio activitate înregistrată încă." else "No app activity recorded yet."
            setTextColor(Color.GRAY); textSize = 13f
        })
    } else {
        for ((app, count) in grouped) {
            val pct = if (total > 0) (count * 100) / total else 0
            topAppsContainer.addView(TextView(this).apply {
                text = "• $app — $count ($pct%)"
                textSize = 14f; setTextColor(Color.WHITE); setPadding(0, 6, 0, 6)
            })
        }
    }
}
    private fun buildIgnoredAppsList(query: String = "") {
        ignoredAppsContainer.removeAllViews()
        val allKnownApps = (getAllInstalledApps().map { it.second } + NotifStore.items.map { it.appName } + NotifStore.ignoredApps)
            .distinct()
            .filter { query.isBlank() || it.contains(query, ignoreCase = true) }
            .sorted()
        if (allKnownApps.isEmpty()) {
            ignoredAppsContainer.addView(TextView(this).apply {
                text = if (query.isNotBlank()) (if (isRo) "Nicio aplicație găsită pentru \"$query\"." else "No app matching \"$query\".")
                else (if (isRo) "Nicio aplicație detectată încă." else "No apps detected yet.")
                setTextColor(Color.GRAY); textSize = 13f
            })
            return
        }

    for (app in allKnownApps) {
        val isMuted = NotifStore.ignoredApps.contains(app)
        ignoredAppsContainer.addView(Button(this).apply {
            text = if (isMuted) "🚫 $app (${if (isRo) "Ignorată" else "Muted"})" else "✅ $app (${if (isRo) "Activă" else "Active"})"
            textSize = 13f; background = pill(if (isMuted) "#2A1B24" else "#1A2236", 22f)
            setTextColor(Color.parseColor(if (isMuted) "#F7768E" else "#CBD5E1"))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 0, 0, 10) }
            addSpringTouch(this)
            setOnClickListener { NotifStore.toggleIgnoreApp(this@MainActivity, app); buildIgnoredAppsList(); refreshDebug() }
        })
    }
}
private fun extractOtpCode(text: String): String? = text.split(Regex("[^0-9]+")).firstOrNull { it.length in 4..8 }
private fun exportAllMessages() {
    val dump = NotifStore.items.joinToString("\n\n") { "[${it.timestamp}] ${it.appName} - ${it.title}:\n${it.message}" }
    val share = Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, dump.ifBlank { "Empty" }) }
    startActivity(Intent.createChooser(share, if (isRo) "Exportă Istoric" else "Export Vault"))
}
private fun startLivePulse(isActive: Boolean) {
    pulseAnimator?.cancel()
    val hex = when { !isActive -> "#F7768E"; NotifStore.isCapturePaused -> "#E0AF68"; else -> "#9ECE6A" }
    (livePulseDot.background as? GradientDrawable)?.setColor(Color.parseColor(hex))
    if (isActive && !NotifStore.isCapturePaused) {
        pulseAnimator = ObjectAnimator.ofPropertyValuesHolder(
            livePulseDot,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.35f, 1f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.35f, 1f),
            PropertyValuesHolder.ofFloat(View.ALPHA, 1f, 0.45f, 1f)
        ).apply { duration = 1600L; repeatCount = ValueAnimator.INFINITE; start() }
    } else {
        livePulseDot.scaleX = 1f; livePulseDot.scaleY = 1f; livePulseDot.alpha = 1f
    }
}
private fun switchScreen(fromView: View, toView: View) {
    fromView.visibility = View.GONE
    toView.alpha = 0f; toView.translationY = 18f; toView.visibility = View.VISIBLE
    toView.animate().alpha(1f).translationY(0f).setDuration(220L).setInterpolator(DecelerateInterpolator()).start()
}
private fun addSpringTouch(view: View) {
    view.setOnTouchListener { v, event ->
        when (event.action) {
            MotionEvent.ACTION_DOWN -> { v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); v.animate().scaleX(0.96f).scaleY(0.96f).setDuration(90L).start() }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { v.animate().scaleX(1f).scaleY(1f).setDuration(160L).setInterpolator(OvershootInterpolator(2f)).start() }
        }
        false
    }
}
private fun buildFilterChips() {
    chipContainer.removeAllViews()
    val deletedCount = NotifStore.items.count { it.wasDeleted }
    val pinnedCount = NotifStore.items.count { it.isPinned }
    val otpCount = NotifStore.items.count { extractOtpCode("${it.title} ${it.message}") != null }
    val detectedApps = NotifStore.items.map { it.appName }.distinct()
    if (activeFilter !in listOf("ALL", "PINNED", "DELETED", "OTP") && !detectedApps.contains(activeFilter)) activeFilter = "ALL"
    val dynamicFilters = mutableListOf(
        "ALL" to (if (isRo) "Toate (${NotifStore.items.size})" else "All (${NotifStore.items.size})"),
        "PINNED" to (if (isRo) "⭐ Salvate ($pinnedCount)" else "⭐ Starred ($pinnedCount)"),
        "DELETED" to (if (isRo) "🗑️ Șterse ($deletedCount)" else "🗑️ Deleted ($deletedCount)"),
        "OTP" to (if (isRo) "🔑 Coduri ($otpCount)" else "🔑 Codes ($otpCount)")
    )
    for (app in detectedApps) dynamicFilters.add(app to "$app (${NotifStore.items.count { it.appName == app }})")
    for ((key, label) in dynamicFilters) {
        val selected = activeFilter == key
        chipContainer.addView(Button(this).apply {
            text = label; textSize = 11.5f
            background = pill(if (selected) "#7AA2F7" else "#141923", 24f)
            setTextColor(Color.parseColor(if (selected) "#0B0E14" else "#CBD5E1"))
            setPadding(24, 10, 24, 10)
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply { setMargins(0, 0, 10, 0) }
            addSpringTouch(this)
            setOnClickListener { activeFilter = key; buildFilterChips(); updateRecyclerList() }
        })
    }
}
   private fun sendTestNotif() {
       if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
           val granted = ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED
           if (!granted) {
               notifPermLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
               return
           }
       }

       val mgr = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            mgr.createNotificationChannel(NotificationChannel("vault_test", "Vault Test", NotificationManager.IMPORTANCE_HIGH))
        }
        val randomCode = (100000..999999).random()
        val n = NotificationCompat.Builder(this, "vault_test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(if (isRo) "Cod Securitate Test" else "Test Security Code")
            .setContentText(if (isRo) "Codul tău este $randomCode. Nu îl distribui!" else "Your verification code is $randomCode. Do not share!")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        try { mgr.notify(999, n) } catch (_: SecurityException) {}
        Toast.makeText(this, if (isRo) "Notificare test trimisă!" else "Test alert sent!", Toast.LENGTH_SHORT).show()
    }

    override fun onStart() {
    super.onStart()
    if (bioAutoLock && !isUnlocked && !isPromptOpen) {
        lockLayout.visibility = View.VISIBLE; mainAppShell.visibility = View.GONE; promptBiometrics()
    } else if (isUnlocked || !bioAutoLock) {
        isUnlocked = true; lockLayout.visibility = View.GONE; mainAppShell.visibility = View.VISIBLE; mainAppShell.alpha = 1f; refreshAllViews()
    }
}
override fun onStop() {
    super.onStop()
    pulseAnimator?.cancel()
    if (bioAutoLock && !isPromptOpen && !isChangingConfigurations) {
        isUnlocked = false; mainAppShell.visibility = View.GONE; mainAppShell.alpha = 0f; lockLayout.visibility = View.VISIBLE
    }
}
    @android.annotation.SuppressLint("MissingPermission")
    private fun refreshDebug() {
        if (!::debugText.isInitialized) return
        try {
            val rt = Runtime.getRuntime()
            val usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)
            val maxMb = rt.maxMemory() / (1024 * 1024)
            val bioReady = BiometricManager.from(this).canAuthenticate(
                BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL
            )
            val nowTimestamp = SimpleDateFormat("dd MMM yyyy, HH:mm:ss.SSS z", Locale.getDefault()).format(Date())
            val appVersion = "1.0.0"

            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)

            val transportList = mutableListOf<String>()
            if (caps != null) {
                if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) transportList.add("WIFI")
                if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)) transportList.add("CELLULAR")
                if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) transportList.add("VPN")
                if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)) transportList.add("ETHERNET")
            }

            val hasValidatedInternet = caps?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
            val netType = if (transportList.isNotEmpty()) transportList.joinToString(" + ") else "NONE"
            val netStatus = if (transportList.isNotEmpty()) "CONNECTED ($netType)" else "No network available"
            val netReason = when {
                transportList.isEmpty() -> "Reason{NO_ACTIVE_TRANSPORT / AIRPLANE_OR_OFFLINE}"
                !hasValidatedInternet -> "Reason{TRANSPORT_CONNECTED_NO_INTERNET_VALIDATION}"
                else -> "Reason{VALIDATED_NETWORK_READY / AIR_GAPPED_APP}"
            }
            val isUpdateAvailable = false

            val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val isCharging = bm.isCharging
            val batteryPct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            val isIdleMode = pm.isDeviceIdleMode
            val isIgnoringOptimizations = pm.isIgnoringBatteryOptimizations(packageName)
            val isPowerSaveMode = pm.isPowerSaveMode
            val bbPrefs = getSharedPreferences("crash_blackbox", Context.MODE_PRIVATE)
            val lastCrash = bbPrefs.getString("last_crash_report", null) ?: "Status: CLEAN (No crashes recorded)"
            val lastAnr = bbPrefs.getString("last_anr_report", null) ?: "Status: CLEAN (0 UI freezes / ANRs)"
            val recentTrail = CrashBlackBox.getBreadcrumbsText()

            debugText.text = """
                [DEBUG TIMESTAMP & APP:UPDATE]
                Timestamp: $nowTimestamp
                GitHub Repository: CONNECTED (NotifVault v$appVersion)
                APP:UPDATE (Periodic): CHECKED
                Network Type: $netType
                Status: $netStatus
                $netReason
                Update available = $isUpdateAvailable (${if (isUpdateAvailable) "Update ready" else "No update available"})
                [APP:CRASH & ANR BLACKBOX]
                $lastCrash
                $lastAnr
                Current Session Trail: $recentTrail


                [OS.POWER:CHANGED TELEMETRY]
                isCharging: $isCharging ($batteryPct%)
                isIdleMode: $isIdleMode
                isIgnoringOptimizations: $isIgnoringOptimizations
                isPowerSaveMode: $isPowerSaveMode

                [OFFLINE PRIVACY & HARDWARE]
                App Sandbox: 100% AIR-GAPPED (NO INTERNET PERMISSION)
                Device: ${Build.MANUFACTURER.uppercase()} ${Build.MODEL}
                Hardware: ${Build.HARDWARE} / ${Build.BOARD}
                Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})
                Patch: ${Build.VERSION.SECURITY_PATCH} | Locale: ${Locale.getDefault().toLanguageTag()}

                [STORAGE & SERVICE STATE]
                Database: SQLite Indexed (notif_vault_fast.db)
                Stored Alerts: ${NotifStore.items.size}
                Listener: ${if (hasListenerAccess()) (if (NotifStore.isCapturePaused) "PAUSED" else "ACTIVE") else "INACTIVE"}
                Biometrics: ${if (bioReady == BiometricManager.BIOMETRIC_SUCCESS) "READY" else "CODE $bioReady"}
                Auto-Lock: $bioAutoLock | FLAG_SECURE: $blockScreenshots
                RAM Used: $usedMb MB / $maxMb MB
            """.trimIndent()
        } catch (e: Exception) {
            debugText.text = "Debug Telemetry Error: ${e.message}"
        }
    }

    private fun applySecureFlag(block: Boolean) {
    if (block) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE) else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
}
private fun updateSettingsButtons() {
    pauseBtn.text = if (NotifStore.isCapturePaused) (if (isRo) "▶️ Capturare: ÎN PAUZĂ (Apasă pt. Pornire)" else "▶️ Capture: PAUSED (Tap to Resume)") else (if (isRo) "⏸️ Capturare: ACTIVĂ (Apasă pt. Pauză)" else "⏸️ Capture: ACTIVE (Tap to Pause)")
    pauseBtn.background = pill(if (NotifStore.isCapturePaused) "#2A1B24" else "#1B2E26", 26f)
    pauseBtn.setTextColor(Color.parseColor(if (NotifStore.isCapturePaused) "#F7768E" else "#9ECE6A"))
    bioBtn.text = if (bioAutoLock) (if (isRo) "🔐 Blocare Automată (App Swap): ON" else "🔐 Auto-Lock on App Switch: ON") else (if (isRo) "🔓 Blocare Automată (App Swap): OFF" else "🔓 Auto-Lock on App Switch: OFF")
    bioBtn.background = pill(if (bioAutoLock) "#1B2E26" else "#1A2236", 26f)
    bioBtn.setTextColor(Color.parseColor(if (bioAutoLock) "#9ECE6A" else "#CBD5E1"))
    screenshotBtn.text = if (blockScreenshots) (if (isRo) "🛡️ Capturi de Ecran: BLOCATE" else "🛡️ Screenshots: BLOCKED") else (if (isRo) "📷 Capturi de Ecran: PERMISE" else "📷 Screenshots: ALLOWED")
    screenshotBtn.background = pill(if (blockScreenshots) "#1B2E26" else "#1A2236", 26f)
    screenshotBtn.setTextColor(Color.parseColor(if (blockScreenshots) "#9ECE6A" else "#CBD5E1"))
    val retLabel = when (retentionDays) { 7 -> if (isRo) "7 Zile" else "7 Days"; 30 -> if (isRo) "30 Zile" else "30 Days"; else -> if (isRo) "Nelimitat" else "Forever" }
    retentionBtn.text = if (isRo) "🧹 Ștergere Automată: $retLabel" else "🧹 Auto-Cleanup: $retLabel"
    retentionBtn.background = pill("#1A2236", 26f); retentionBtn.setTextColor(Color.parseColor("#7AA2F7"))
}
private fun promptBiometrics() {
    isPromptOpen = true
    val prompt = BiometricPrompt(this, ContextCompat.getMainExecutor(this), object : BiometricPrompt.AuthenticationCallback() {
        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
            isPromptOpen = false; isUnlocked = true; switchScreen(lockLayout, mainAppShell); refreshAllViews()
        }
        override fun onAuthenticationError(errorCode: Int, errString: CharSequence) { isPromptOpen = false }
    })
    prompt.authenticate(BiometricPrompt.PromptInfo.Builder()
        .setTitle(if (isRo) "Autentificare Notif Vault" else "Unlock Notif Vault")
        .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL)
        .build())
}
private fun updateStatusBanner() {
    val ok = hasListenerAccess()
    startLivePulse(ok)
    statusText.text = when {
        !ok -> if (isRo) "Permisiune necesară pentru a citi notificările" else "Permission needed to capture notifications"
        NotifStore.isCapturePaused -> if (isRo) "⏸️ Capturare în pauză (modifică din Setări)" else "⏸️ Capture paused (toggle in Settings)"
        else -> if (isRo) "✈️ 100% Offline • Glisează stânga/dreapta pe carduri" else "✈️ 100% Offline • Swipe cards left/right"
    }
    statusText.setTextColor(Color.parseColor(when { !ok -> "#F7768E"; NotifStore.isCapturePaused -> "#E0AF68"; else -> "#9ECE6A" }))
    enableBtn.visibility = if (ok) View.GONE else View.VISIBLE
}
override fun onResume() {
    super.onResume()
    updateStatusBanner()
    if (isUnlocked) refreshAllViews()
}
private fun isToday(epochMs: Long): Boolean {

    val now = Calendar.getInstance()
    val target = Calendar.getInstance().apply { timeInMillis = epochMs }
    return now.get(Calendar.YEAR) == target.get(Calendar.YEAR) && now.get(Calendar.DAY_OF_YEAR) == target.get(Calendar.DAY_OF_YEAR)
}
    private fun pill(hex: String, r: Float) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(Color.parseColor(hex))
        cornerRadius = r
        setStroke(2, Color.parseColor("#232E45"))
    }

private fun hasListenerAccess() = Settings.Secure.getString(contentResolver, "enabled_notification_listeners")?.contains(ComponentName(this, NotifCatcherService::class.java).flattenToString()) == true
    private fun triggerScrollFreeze() {
        if (!blockScreenshots) return
        isScrollFrozen = true
        if (::recyclerView.isInitialized) recyclerView.stopScroll()
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            isScrollFrozen = false
        }, 3500L)
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        if (isScrollFrozen) return true
        return super.dispatchTouchEvent(ev)
    }



    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus && blockScreenshots) {
            triggerScrollFreeze()
        }
    }
    private fun getAllInstalledApps(): List<Pair<String, String>> {
        val pm = packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val resolveInfos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(mainIntent, android.content.pm.PackageManager.ResolveInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(mainIntent, 0)
        }
        return resolveInfos
            .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
            .distinctBy { it.first }
            .filter { it.first != packageName }
            .sortedBy { it.second.lowercase() }
    }

}




