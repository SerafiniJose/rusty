package dev.rusty.app

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings

/**
 * Process-wide bootstrap for the receiver state store and HA dashboard repository.
 *
 * The store is stood up HERE, in the [Application], rather than in [HomeActivity], because
 * [BootReceiver] start-on-boot launches [SpotifyService] WITHOUT ever creating the activity.
 * A native status/playback callback can therefore fire before any activity exists, so the single
 * source of truth must already be live when the process starts.
 *
 * The Android adapters (main-thread [Handler] poster, [SystemClock] monotonic clock) are supplied
 * here — the pure [ReceiverStateStore] stays Android-free for JVM unit tests.
 */
class RustyApp : Application() {

    /** Process-wide single source of truth. Reach it via [from]. */
    lateinit var receiverStore: ReceiverStateStore
        private set

    /** Process-wide HA dashboard repository. Reach it via [haRepository]. */
    lateinit var haRepository: HomeAssistantDashboardRepository
        private set

    /** Process-wide playback-takeover driver. See [PlaybackTakeoverCoordinator]. */
    lateinit var takeoverCoordinator: PlaybackTakeoverCoordinator
        private set

    override fun onCreate() {
        super.onCreate()

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val deviceName = prefs.getString(KEY_DEVICE_NAME, DEFAULT_DEVICE_NAME) ?: DEFAULT_DEVICE_NAME

        // Sweep a plaintext API key into encrypted storage at startup. SecretStore migrates
        // lazily on first use, but "first use" only happens if the user opens the Slideshow
        // settings tab or the theme mounts — until then the plaintext value would sit on disk
        // indefinitely, which is the exact exposure this is meant to remove. Guarded on the key
        // actually being present so normal startups never pay for building the KeyStore-backed
        // store; the guard is a single prefs lookup and the whole path runs once, ever.
        if (!prefs.getString(SlideshowSettings.KEY_API_KEY, null).isNullOrBlank()) {
            SecretStore.of(this)
        }

        // Before anything can check for updates: the once-a-day answer is persisted through it.
        UpdateNotice.init(this)

        val mainHandler = Handler(mainLooper)
        receiverStore = ReceiverStateStore(
            initial = ReceiverDashboardState.waiting(deviceName),
            poster = MainPoster { mainHandler.post(it) },
            clock = MonotonicClock { SystemClock.elapsedRealtime() },
        )

        val haStore = object : HaStore {
            override fun load(origin: String): PersistedHa? {
                val cachedOrigin = prefs.getString(HomeAssistantFeature.KEY_DASHBOARDS_ORIGIN, null)
                if (!HomeAssistantDashboards.isCacheFresh(origin, cachedOrigin)) return null
                val cacheJson = prefs.getString(HomeAssistantFeature.KEY_DASHBOARDS_CACHE, null)
                val selectedJson = prefs.getString(HomeAssistantFeature.KEY_SELECTED_DASHBOARDS, null)
                val dashboards = HomeAssistantDashboards.parseCachedDashboards(cacheJson)
                val selectedPaths = HomeAssistantDashboards.parseSelectedPaths(selectedJson)
                return PersistedHa(dashboards, selectedPaths)
            }

            override fun save(origin: String, dashboards: List<HomeAssistantDashboards.HaDashboard>, selectedPaths: List<String>) {
                val cacheJson = HomeAssistantDashboards.serializeDashboards(dashboards)
                val selectedJson = HomeAssistantDashboards.serializeSelectedPaths(selectedPaths)
                prefs.edit()
                    .putString(HomeAssistantFeature.KEY_DASHBOARDS_CACHE, cacheJson)
                    .putString(HomeAssistantFeature.KEY_DASHBOARDS_ORIGIN, origin)
                    .putString(HomeAssistantFeature.KEY_SELECTED_DASHBOARDS, selectedJson)
                    .apply()
            }
        }

        val haScheduler = Scheduler { delayMs, action ->
            val cancellable = Cancellable { mainHandler.removeCallbacks(action) }
            mainHandler.postDelayed(action, delayMs)
            cancellable
        }

        haRepository = HomeAssistantDashboardRepository(
            store = haStore,
            poster = MainPoster { mainHandler.post(it) },
            scheduler = haScheduler,
        )

        // Heals a remote-control start the system refused at boot: every app launch re-syncs the
        // service to the toggle, which is the retry the bind-failure status model promises. Last,
        // because the service's runtime reads [receiverStore] and must not see it uninitialised.
        ControlService.syncFromPrefs(this)

        // Last: the takeover coordinator reads receiverStore and ScreenControlModel state.
        takeoverCoordinator = PlaybackTakeoverCoordinator(
            store = receiverStore,
            clock = MonotonicClock { SystemClock.elapsedRealtime() },
            toggles = { PlaybackTakeoverSettings.toggles(prefs) },
            canDrawOverlays = { AppForeground.canBringForward(this) },
            screenDesiredOn = { ScreenControlModel.desired().on },
            // Both effects moved into [AppForeground] so the remote-control route
            // (POST /api/foreground) performs the identical sequence rather than a second copy of
            // it. They stay SEPARATE lambdas here on purpose: the coordinator guards each with its
            // own runCatching, so a throwing wake must not swallow the launch.
            wakeScreen = { fakeOffActive -> AppForeground.wakeScreen(this, fakeOffActive) },
            launchHome = { AppForeground.launchHome(this) },
        )
        takeoverCoordinator.start()

        ChristmasIcon.sync(this)
        // Rusty runs for weeks without a restart, and some devices boot with a wrong clock.
        registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = ChristmasIcon.sync(context)
        }, IntentFilter(Intent.ACTION_DATE_CHANGED).apply {
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        })
    }

    companion object {
        private const val PREFS_NAME = "spotify_receiver_prefs"
        private const val KEY_DEVICE_NAME = "device_name"
        private const val DEFAULT_DEVICE_NAME = "Rusty Speaker"
        private const val PLAYBACK_WAKE_TIMEOUT_MS = 5_000L

        /** The process-wide store, reachable from any [Context]. */
        fun from(context: Context): ReceiverStateStore =
            (context.applicationContext as RustyApp).receiverStore

        /** The process-wide HA dashboard repository, reachable from any [Context]. */
        fun haRepository(context: Context): HomeAssistantDashboardRepository =
            (context.applicationContext as RustyApp).haRepository
    }
}
