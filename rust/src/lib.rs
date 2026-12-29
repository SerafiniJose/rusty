use std::collections::HashMap;
use std::{env, thread};
use std::sync::{Arc, Mutex, Once, OnceLock};
use std::sync::atomic::{AtomicU16, AtomicU32, Ordering};
use std::time::Duration;
use std::backtrace::Backtrace;
use std::future::{self, Future};
use std::pin::Pin;

use jni::{JNIEnv, JavaVM};
use jni::objects::{GlobalRef, JClass, JObject, JString, JValue};
use jni::sys::{jfloat, jint};

//librespot imports (0.8 umbrella crate)
use librespot::core::{Session, SessionConfig, SpotifyUri, FileId};
use librespot::core::config::DeviceType;
use librespot::core::authentication::Credentials;
use librespot::connect::{ConnectConfig, Spirc};
use librespot::playback::config::{PlayerConfig, Bitrate};
use librespot::playback::player::{Player, PlayerEvent, PlayerEventChannel};
use librespot::playback::mixer::{Mixer, MixerConfig};
use librespot::metadata::{Episode, Metadata, Track};
use librespot::metadata::image::{Image, ImageSize};

//helpers
use sha1::{Sha1, Digest};
use futures::stream::StreamExt; //required for discovery.next()
use tokio::runtime::Runtime;
use tokio::sync::watch;
use tokio::time::{sleep_until, Instant};
use log::{info, error, LevelFilter};
use android_logger::Config;

/// Audio output: librespot `Sink` over android.media.AudioTrack via JNI — see the module docs.
mod audio_sink;

/// Duck-aware wrapper around librespot's soft mixer, used to lower the Spotify volume
/// while a DLNA/TTS announcement plays through the app's own player — see the module docs.
mod duck;
use duck::DuckingMixer;

/// Thread-safe state for the single active native Spotify Connect receiver.
///
/// Holds the Tokio runtime that drives the discovery/session/player tasks plus a
/// `watch` channel used to broadcast a cooperative shutdown signal into the
/// discovery loop and any active Spirc session. Replaces the previous
/// `static mut RUNTIME_HANDLE`, which could never actually stop the receiver.
///
/// `rename_tx` carries a new receiver name into the running discovery loop so it
/// can re-advertise in place (drop + recreate the mDNS service under the same
/// device id) without tearing the runtime — and therefore the foreground service
/// and UI — down.
struct ReceiverState {
    runtime: Runtime,
    shutdown_tx: watch::Sender<bool>,
    rename_tx: watch::Sender<String>,
    /// Handle to the spawned discovery loop, awaited on shutdown so its libmdns
    /// `Discovery` is dropped cleanly (responder still alive) before the runtime is
    /// torn down — otherwise libmdns panics in `Service::drop`.
    discovery_handle: tokio::task::JoinHandle<()>,
    device_name: String,
    bitrate: Bitrate,
}

/// Everything the discovery loop must own while a controller is connected.
///
/// Held in an `Option<ActiveSession>` inside `start_discovery_loop`: `Some` while a
/// session is live, `None` when the receiver is idle and discoverable. This lets the
/// loop poll `discovery.next()` (to accept a *new* controller — possibly a different
/// account) and the running `spirc_task` *concurrently in the same select!*, instead
/// of blocking on one session at a time. A new connection therefore preempts the
/// current session rather than being stuck behind it (which previously required a
/// force-stop to recover). Mirrors librespot's own reference client loop.
///
/// `Spirc` is intentionally NOT held here — it is not `Clone`, and the handle already
/// lives in `spirc_slot()` (used by JNI for transport commands); teardown takes it
/// from that slot, exactly as the previous explicit-shutdown path did.
struct ActiveSession {
    /// The receiver's own Spotify session. Kept so teardown can `shutdown()` it
    /// (which is what actually invalidates it and ends `spirc_task`).
    session: Session,
    /// The Spirc run-loop future, boxed+pinned so it lives across loop iterations and
    /// can be polled by `&mut` in a select arm. Completes only when the session goes
    /// invalid or Spirc is shut down — NOT merely because the controller's phone app
    /// was closed (the receiver stays the active device until something ends it).
    spirc_task: Pin<Box<dyn Future<Output = ()> + Send>>,
    /// The spawned `consume_player_events` task; aborted on teardown so the player/
    /// mixer (moved into `Spirc::new`) drop and the event channel closes.
    player_events_handle: tokio::task::JoinHandle<()>,
}

/// Grace period granted to async tasks (mDNS de-registration, Spirc goodbye,
/// session shutdown) before the runtime is forcibly torn down.
const SHUTDOWN_GRACE: Duration = Duration::from_millis(1500);

/// How long a session may stay paused/idle (no active playback) before the receiver
/// releases it on its own, returning to the discoverable idle state. A session that
/// is actively *playing* is never released by this timeout — only paused/stopped
/// ones — so closing the controller mid-playback keeps the music going. Tunable.
const IDLE_SESSION_TIMEOUT: Duration = Duration::from_secs(10 * 60);

/// Spotify Web Player client id, used for keymaster access-token requests. Public/well-known.
const TOKEN_CLIENT_ID: &str = "65b708073fc0480ea92a077233ca87bd";
/// The client id this receiver presents for everything: the zeroconf advertisement,
/// the client token, login5, and spclient.
///
/// librespot defaults this per platform, so on Android it picks the Android client
/// id — but a Connect receiver never mints its own credential. It replays whatever
/// the controller handed over in the zeroconf blob, and Spotify only honours that
/// credential under the client id that issued it. Presenting the Android id
/// therefore works for a phone controller and is refused for a desktop one, which
/// is left hanging on "Connecting..." forever (issue #9). go-librespot, which
/// desktop controllers do work against, presents this single id throughout — and
/// consistency matters as much as the value, because the client token is minted
/// per client id and login5 rejects a request whose token was issued to another.
const RECEIVER_CLIENT_ID: &str = TOKEN_CLIENT_ID;
/// Scopes requested for the access token (lyrics + profile + playback read).
const TOKEN_SCOPES: &str =
    "streaming,user-read-playback-state,user-read-currently-playing,user-read-private,user-read-email";

static RECEIVER: OnceLock<Mutex<Option<ReceiverState>>> = OnceLock::new();
static INIT_ANDROID_CONTEXT: Once = Once::new();
static INIT_PANIC_HOOK: Once = Once::new();
static JAVA_VM: OnceLock<JavaVM> = OnceLock::new();
static SPOTIFY_SERVICE_CLASS: OnceLock<GlobalRef> = OnceLock::new();

/// Process-wide handle to the active session's `Spirc`, used to dispatch transport
/// commands (play/pause/next/prev) from JNI. `Spirc` is just a clonable command
/// sender (`tokio::sync::mpsc::UnboundedSender`), so it is `Send` and its methods
/// are non-blocking — safe to call from the Android UI thread. Set when a session
/// connects, cleared when it ends, so commands outside a session are safe no-ops.
static SPIRC_CONTROL: OnceLock<Mutex<Option<Spirc>>> = OnceLock::new();

/// Process-wide handle to the active `Session`, used by JNI to mint access tokens over the
/// existing Mercury connection. Set when a session connects, cleared when it ends, so a token
/// request outside a session is a safe no-op. `Session` is an `Arc` handle, so cloning is cheap.
static SESSION_HANDLE: OnceLock<Mutex<Option<Session>>> = OnceLock::new();

/// Process-wide handle to the active session's ducking mixer, used by JNI
/// (`setSpotifyAttenuation`) to lower/restore the Spotify volume while a DLNA stream plays.
/// Set when a session connects, cleared on every teardown path, so duck calls outside
/// a session are safe no-ops.
static DUCK_MIXER: OnceLock<Mutex<Option<Arc<DuckingMixer>>>> = OnceLock::new();

/// Process-wide handle to the active session's `Player`, used by JNI (`setCrossfadeSeconds`) to
/// change the crossfade on a session that is already playing. `Player::set_crossfade` is a
/// non-blocking mpsc send, so it is safe from the Android UI thread. Set when a session connects
/// (a clone of the `Arc` taken before the player moves into `Spirc::new`) and cleared on every
/// teardown path: `Player::drop` joins the player thread, so an `Arc` that outlived its session
/// would keep that thread alive past it.
static PLAYER_HANDLE: OnceLock<Mutex<Option<Arc<Player>>>> = OnceLock::new();

/// Process-wide Tokio runtime handle, set on each `startDevice`. Lets a JNI call made from
/// outside the runtime (e.g. requestAccessToken) spawn an async task onto it.
static RUNTIME_HANDLE: OnceLock<Mutex<Option<tokio::runtime::Handle>>> = OnceLock::new();

/// The detached shutdown thread of a receiver `stopDevice` just signalled, kept until the
/// next `startDevice` can join it. `stopDevice` empties the receiver slot immediately but its
/// shutdown thread still owns the old runtime/libmdns responder for up to the grace period, so
/// a start that raced it must join here before creating a replacement (two live responders
/// abort the process).
static PENDING_SHUTDOWN: OnceLock<Mutex<Option<thread::JoinHandle<()>>>> = OnceLock::new();

/// Serializes `startDevice` calls. Without it, two starts that race the pending-shutdown join
/// could both see an empty receiver slot and create two libmdns responders. Stops never take
/// this lock, so the Android main thread is not blocked by a start.
static START_LOCK: OnceLock<Mutex<()>> = OnceLock::new();

/// Volume a NEW Connect session starts at, as librespot's raw `initial_volume` position
/// (0..=u16::MAX). Read by the discovery loop just before each `build_active_session`, so a
/// change made from settings applies to the next controller that connects — no receiver
/// restart, and a session already playing is never interrupted. Seeded by `startDevice` and
/// updated by `setStartupVolume`.
static STARTUP_VOLUME: AtomicU16 = AtomicU16::new(u16::MAX);

/// Maps a 0..=100 percentage onto librespot's raw volume position. Out-of-range input is
/// clamped rather than rejected: this crosses a JNI boundary and a silent receiver would be
/// a far worse failure than a clamped one.
fn startup_volume_from_percent(percent: i32) -> u16 {
    let percent = percent.clamp(0, 100) as u32;
    ((percent * u16::MAX as u32) / 100) as u16
}

/// A UI/API seek target as `Spirc::set_position_ms` wants it: never negative. Spirc itself drops
/// a target past the track's end (`handle_seek` warns and returns), so only the lower bound is
/// enforced here; Kotlin callers clamp to the duration they know before calling.
fn seek_position_from_jint(position_ms: jint) -> u32 {
    position_ms.max(0) as u32
}

/// Crossfade length in milliseconds (0 = gapless, librespot's default), capped at 12 s like the
/// official client. Read when each session's `PlayerConfig` is built, and pushed onto the live
/// player by `setCrossfadeSeconds` as well, so a change applies at the track boundary currently
/// being approached — no receiver restart, no session cycle. Seeded by `SpotifyService` before
/// `startDevice` and by `HomeActivity` on every start.
static CROSSFADE_MS: AtomicU32 = AtomicU32::new(0);

/// Longest crossfade the player honours; the same value as librespot-playback's `CROSSFADE_MAX`
/// (upstream PR #1756), which clamps anything larger anyway.
const CROSSFADE_MAX_SECONDS: i32 = 12;

/// Maps the settings slider's whole seconds onto the player's `Duration`. Out-of-range input is
/// clamped rather than rejected: this crosses a JNI boundary, and a wrong fade is a far smaller
/// failure than a panic in the audio core.
fn crossfade_from_seconds(seconds: i32) -> Duration {
    Duration::from_secs(seconds.clamp(0, CROSSFADE_MAX_SECONDS) as u64)
}

/// Returns the process-wide receiver slot, initialising it on first use.
fn receiver_slot() -> &'static Mutex<Option<ReceiverState>> {
    RECEIVER.get_or_init(|| Mutex::new(None))
}

/// Returns the process-wide Spirc control slot, initialising it on first use.
fn spirc_slot() -> &'static Mutex<Option<Spirc>> {
    SPIRC_CONTROL.get_or_init(|| Mutex::new(None))
}

/// Returns the process-wide session slot, initialising it on first use.
fn session_slot() -> &'static Mutex<Option<Session>> {
    SESSION_HANDLE.get_or_init(|| Mutex::new(None))
}

/// Returns the process-wide ducking-mixer slot, initialising it on first use.
fn duck_slot() -> &'static Mutex<Option<Arc<DuckingMixer>>> {
    DUCK_MIXER.get_or_init(|| Mutex::new(None))
}

/// Returns the process-wide player-handle slot, initialising it on first use.
fn player_slot() -> &'static Mutex<Option<Arc<Player>>> {
    PLAYER_HANDLE.get_or_init(|| Mutex::new(None))
}

/// Returns the process-wide runtime-handle slot, initialising it on first use.
fn runtime_handle_slot() -> &'static Mutex<Option<tokio::runtime::Handle>> {
    RUNTIME_HANDLE.get_or_init(|| Mutex::new(None))
}

/// Returns the process-wide pending-shutdown slot, initialising it on first use.
fn pending_shutdown_slot() -> &'static Mutex<Option<thread::JoinHandle<()>>> {
    PENDING_SHUTDOWN.get_or_init(|| Mutex::new(None))
}

/// Returns the process-wide start lock, initialising it on first use.
fn start_lock() -> &'static Mutex<()> {
    START_LOCK.get_or_init(|| Mutex::new(()))
}

/// Synchronously shuts an existing receiver down and waits for its runtime — and
/// therefore its mDNS responder — to fully stop before returning.
///
/// Used when we are about to start a *replacement* receiver in the same process
/// (e.g. a bitrate change). Starting a second `libmdns` responder while the old one
/// is still alive makes the old one's `Service::drop` panic ("responder died:
/// SendError") and abort the process. Blocking here guarantees the old responder is
/// gone before the new one is created. Called from the service's background start
/// thread, so the block is harmless.
fn shutdown_blocking(state: ReceiverState) {
    let ReceiverState { runtime, shutdown_tx, discovery_handle, device_name, .. } = state;
    // Drop the runtime handle so token requests between stop and the next start are inert.
    *runtime_handle_slot().lock().unwrap_or_else(|poison| poison.into_inner()) = None;
    let _ = shutdown_tx.send(true);
    // Drive the discovery loop to a clean stop FIRST: it drops its libmdns Discovery
    // while the responder task is still alive (a clean mDNS de-register). Forcing the
    // runtime down without this drops the Service after its responder is gone, which
    // makes libmdns panic ("responder died").
    let _ = runtime.block_on(async {
        tokio::time::timeout(SHUTDOWN_GRACE, discovery_handle).await
    });
    runtime.shutdown_timeout(Duration::from_millis(200));
    info!("Native receiver '{}' fully stopped before restart", device_name);
}

/// Signals an existing receiver to shut down and tears its runtime down on a
/// detached thread, so callers (the Android service/main thread that invokes
/// stopDevice()/onDestroy()) never block on the grace period. The handle is returned so the
/// next start can wait for that teardown to finish first.
fn spawn_shutdown(state: ReceiverState) -> thread::JoinHandle<()> {
    let ReceiverState { runtime, shutdown_tx, discovery_handle, device_name, .. } = state;
    // Drop the runtime handle so token requests between stop and the next start are inert.
    *runtime_handle_slot().lock().unwrap_or_else(|poison| poison.into_inner()) = None;
    // Ask the discovery loop + active session to stop cooperatively. This makes
    // the discovery loop drop its Discovery handle (removing the mDNS
    // advertisement and HTTP server) and triggers spirc.shutdown()/
    // session.shutdown() for any connected session.
    let _ = shutdown_tx.send(true);
    thread::spawn(move || {
        // Let the discovery loop drop its libmdns Discovery cleanly (responder still
        // alive) before tearing the runtime down, otherwise libmdns panics on drop.
        // Then allow a short grace period for any remaining tasks, then force-abort.
        let _ = runtime.block_on(async {
            tokio::time::timeout(SHUTDOWN_GRACE, discovery_handle).await
        });
        runtime.shutdown_timeout(Duration::from_millis(200));
        info!("Native receiver '{}' fully stopped", device_name);
    })
}

/// Derives a stable 40-char SHA-1 hex Spotify Connect device id from a persisted
/// per-install seed (passed from Android SharedPreferences). Falls back to the
/// historical constant if the seed is empty so behaviour never regresses.
fn derive_device_id(seed: &str) -> String {
    let seed = seed.trim();
    let seed = if seed.is_empty() { "android_device_id" } else { seed };
    let mut hasher = Sha1::new();
    hasher.update(seed.as_bytes());
    hex::encode(hasher.finalize())
}

fn bitrate_from_kbps(bitrate_kbps: i32) -> Bitrate {
    match bitrate_kbps {
        96 => Bitrate::Bitrate96,
        320 => Bitrate::Bitrate320,
        _ => Bitrate::Bitrate160,
    }
}

fn bitrate_label(bitrate: Bitrate) -> &'static str {
    match bitrate {
        Bitrate::Bitrate96 => "96",
        Bitrate::Bitrate160 => "160",
        Bitrate::Bitrate320 => "320",
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_rusty_app_NativeBridge_initAndroidContext(
    mut env: JNIEnv,
    _class: JClass,
    _context: JObject,
    cache_dir_java: JString,
) {
    let cache_dir: String = env
        .get_string(&cache_dir_java)
        .expect("Couldn't get cache dir java string!")
        .into();
    env::set_var("TMPDIR", &cache_dir);
    env::set_var("TEMP", &cache_dir);
    env::set_var("TMP", &cache_dir);

    INIT_ANDROID_CONTEXT.call_once(|| {
        let java_vm = env.get_java_vm().expect("Failed to get JavaVM");
        let _ = JAVA_VM.set(java_vm);

        // Cache the SpotifyService class used by the JNI callbacks (playback/status/
        // token). This path MUST match the app package. It was previously the stale
        // pre-rename name ("com/example/spotifyreceiver/SpotifyService"), which made
        // find_class fail; the `.expect()` that followed then panicked, and unwinding
        // that panic burned ~8s on the main thread (initAndroidContext runs inside
        // SpotifyService.onCreate), which tripped the foreground-service "did not call
        // startForeground in time" ANR and killed the service on launch. Handle a miss
        // gracefully now: clear the pending JNI exception and carry on with callbacks
        // disabled, rather than taking down the service.
        match env
            .find_class("dev/rusty/app/SpotifyService")
            .and_then(|class| env.new_global_ref(class))
        {
            Ok(service_class) => {
                let _ = SPOTIFY_SERVICE_CLASS.set(service_class);
            }
            Err(e) => {
                if env.exception_check().unwrap_or(false) {
                    let _ = env.exception_clear();
                }
                error!("Failed to cache SpotifyService class; JNI callbacks disabled: {:?}", e);
            }
        }

        // Cache the PcmOutput class and method IDs for the audio sink. The sink lives on
        // librespot's player thread — a bare Rust thread whose FindClass would go through
        // the system class loader and miss app classes — so the lookup happens here, on a
        // Java-attached thread. Same graceful-miss policy as above: Spotify audio stays
        // silent (start() fails, the player pauses) but the service keeps running.
        if let Err(e) = audio_sink::init(&mut env) {
            if env.exception_check().unwrap_or(false) {
                let _ = env.exception_clear();
            }
            error!("Failed to cache PcmOutput class; Spotify audio output disabled: {e}");
        }

        info!("Android context initialized (AudioTrack sink); TMPDIR={}", cache_dir);
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_rusty_app_NativeBridge_initLogger(
    _env: JNIEnv,
    _class: JClass,
) {
    android_logger::init_once(
        Config::default().with_max_level(LevelFilter::Info).with_tag("RustSpotify"),
    );
    INIT_PANIC_HOOK.call_once(|| {
        std::panic::set_hook(Box::new(|panic_info| {
            error!("Rust panic: {}\nBacktrace:\n{:?}", panic_info, Backtrace::force_capture());
        }));
    });
    info!("Rust Logger Initialized");
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_rusty_app_NativeBridge_startDevice(
    mut env: JNIEnv,
    _class: JClass,
    device_name_java: JString,
    device_id_java: JString,
    bitrate_kbps: i32,
    startup_volume_percent: i32,
) {
    let device_name: String = env
        .get_string(&device_name_java)
        .expect("Couldn't get java string!")
        .into();
    // Persisted per-install id from Android SharedPreferences. Defaults to empty
    // (handled by derive_device_id) if the bridge ever passes a null string.
    let device_id_seed: String = env
        .get_string(&device_id_java)
        .map(Into::into)
        .unwrap_or_default();

    // Serialize starts: two concurrent JNI starts must not both join the old shutdown and then
    // create a responder. The guard is held for the whole start, which runs on a background
    // thread; stopDevice does not take this lock and stays non-blocking.
    let _start_guard = start_lock().lock().unwrap_or_else(|poison| poison.into_inner());

    let slot = receiver_slot();
    let mut guard = slot.lock().unwrap_or_else(|poison| poison.into_inner());

    // A `stopDevice` that just returned has only *signalled* the old receiver: its shutdown
    // thread (and libmdns responder) can outlive it for the whole grace period. Wait for it
    // before creating any runtime, otherwise two live responders make the old `Service::drop`
    // panic and abort. The handle is published under the receiver lock, so checking it under
    // that lock cannot miss one; the join must run with the lock released.
    loop {
        let pending = pending_shutdown_slot()
            .lock()
            .unwrap_or_else(|poison| poison.into_inner())
            .take();
        match pending {
            Some(handle) => {
                drop(guard);
                let _ = handle.join();
                guard = slot.lock().unwrap_or_else(|poison| poison.into_inner());
            }
            None => break,
        }
    }

    let bitrate = bitrate_from_kbps(bitrate_kbps);
    // Seeded before the idempotent-start check below: a duplicate start with a different
    // startup volume must still update the volume the NEXT session gets, and it needs no
    // receiver restart to do so.
    STARTUP_VOLUME.store(startup_volume_from_percent(startup_volume_percent), Ordering::Relaxed);

    // Idempotent start: if a receiver with the same name/bitrate is already
    // running, do nothing. This absorbs repeated onStartCommand()/START_STICKY
    // deliveries.
    if let Some(existing) = guard.as_ref() {
        if existing.device_name == device_name && existing.bitrate == bitrate {
            info!(
                "Native receiver already running as '{}' at {}kbps; ignoring duplicate start",
                device_name,
                bitrate_label(bitrate)
            );
            return;
        }
        // A different name or playback quality was requested: stop the old
        // receiver first so we never leak native discovery/session/player tasks.
        info!(
            "Native receiver running as '{}' at {}kbps; stopping it before starting '{}' at {}kbps",
            existing.device_name,
            bitrate_label(existing.bitrate),
            device_name,
            bitrate_label(bitrate)
        );
        if let Some(previous) = guard.take() {
            // Block until the old receiver (and its mDNS responder) is fully gone
            // before creating the replacement — two live libmdns responders make the
            // old one panic on drop. This thread is the service's background start
            // thread, so blocking briefly here is fine.
            shutdown_blocking(previous);
        }
    }

    let device_id = derive_device_id(&device_id_seed);
    info!(
        "Starting Spotify Receiver: name='{}' device_id={} bitrate={}kbps",
        device_name,
        device_id,
        bitrate_label(bitrate)
    );

    let runtime = match Runtime::new() {
        Ok(runtime) => runtime,
        Err(e) => {
            error!("Failed to create Tokio runtime: {:?}", e);
            return;
        }
    };

    // Record the runtime handle so JNI calls (e.g. requestAccessToken) can spawn onto it.
    *runtime_handle_slot().lock().unwrap_or_else(|poison| poison.into_inner()) =
        Some(runtime.handle().clone());

    let (shutdown_tx, shutdown_rx) = watch::channel(false);
    // Seeded with the current name; `changed()` only fires on a later send(), so
    // the initial value never triggers a spurious re-advertise.
    let (rename_tx, rename_rx) = watch::channel(device_name.clone());
    let loop_name = device_name.clone();
    let loop_device_id = device_id.clone();
    let discovery_handle = runtime.spawn(async move {
        start_discovery_loop(loop_name, loop_device_id, bitrate, shutdown_rx, rename_rx).await;
    });

    *guard = Some(ReceiverState {
        runtime,
        shutdown_tx,
        rename_tx,
        discovery_handle,
        device_name,
        bitrate,
    });
}

async fn start_discovery_loop(
    device_name: String,
    device_id: String,
    bitrate: Bitrate,
    mut shutdown_rx: watch::Receiver<bool>,
    mut rename_rx: watch::Receiver<String>,
) {
    // 0.8: ConnectConfig moved to librespot::connect and changed shape.
    // autoplay moved to SessionConfig; has_volume_ctrl -> disable_volume (inverted);
    // initial_volume Option<u16> -> plain u16 (0..=u16::MAX); Rusty drives it from the
    // "Startup volume" setting (u16::MAX = 100%) instead of librespot's old 50% default.
    let mut connect_config = ConnectConfig {
        name: device_name,
        device_type: DeviceType::Speaker,
        is_group: false,
        // Overwritten from STARTUP_VOLUME on every connection (see the discovery loop);
        // this seed only covers the window before the first controller connects.
        initial_volume: STARTUP_VOLUME.load(Ordering::Relaxed),
        disable_volume: false,
        volume_steps: 64,
    };

    // 0.8: discovery requires a client_id. Advertise the same one the session
    // presents, so a controller sees in getInfo what it will be authenticated under.
    let client_id = RECEIVER_CLIENT_ID.to_string();

    // 0.8: librespot::discovery::Discovery::builder(device_id, client_id) -> Builder -> launch()
    let mut discovery = match librespot::discovery::Discovery::builder(
        device_id.clone(),
        client_id.clone(),
    )
    .name(connect_config.name.clone())
    .device_type(DeviceType::Speaker)
    .is_group(false)
    .port(0)
    .launch()
    {
        Ok(discovery) => discovery,
        Err(e) => {
            error!("Failed to start Zeroconf discovery: {:?}", e);
            return;
        }
    };

    info!("Discovery started. Waiting for connection...");

    // `Some` while a controller is connected; `None` when idle and discoverable.
    // Polled concurrently with `discovery.next()` below so a NEW connection (even a
    // different account) preempts the current session instead of being stuck behind
    // it — the bug this whole restructure fixes.
    let mut active: Option<ActiveSession> = None;

    loop {
        tokio::select! {
            biased;
            _ = shutdown_rx.changed() => {
                info!("Shutdown requested; leaving discovery loop");
                if let Some(mut current) = active.take() {
                    teardown_active_session(&mut current);
                    // Best-effort drain of the Spirc goodbye; bounded by the caller's
                    // SHUTDOWN_GRACE timeout around the whole discovery handle.
                    let _ = current.spirc_task.await;
                }
                break;
            }
            _ = rename_rx.changed() => {
                let new_name = rename_rx.borrow().clone();
                info!("Rename requested; re-advertising in place as '{}'", new_name);
                connect_config.name = new_name.clone();
                drop(discovery);
                discovery = match librespot::discovery::Discovery::builder(
                    device_id.clone(),
                    client_id.clone(),
                )
                .name(new_name.clone())
                .device_type(DeviceType::Speaker)
                .is_group(false)
                .port(0)
                .launch()
                {
                    Ok(discovery) => discovery,
                    Err(e) => {
                        error!("Failed to re-advertise discovery after rename: {:?}", e);
                        // Leaving the loop for good: drop the session first so the
                        // process-wide slots (PLAYER_HANDLE included) don't outlive it.
                        if let Some(mut current) = active.take() {
                            teardown_active_session(&mut current);
                        }
                        return;
                    }
                };
            }
            maybe_credentials = discovery.next() => {
                match maybe_credentials {
                    Some(credentials) => {
                        info!("Connection request received!");
                        // Preempt any active session (e.g. a different account taking
                        // over). Tear it down, then drain its goodbye off to the side
                        // so it doesn't block the new connection. No disconnect callback
                        // here — the connected callback inside build_active_session
                        // overwrites the UI directly, avoiding an idle flicker.
                        if let Some(mut old) = active.take() {
                            info!("Preempting active session for the new controller");
                            teardown_active_session(&mut old);
                            tokio::spawn(old.spirc_task);
                        }
                        // Re-read per connection so a startup-volume change from settings
                        // lands on the next controller without cycling the receiver.
                        connect_config.initial_volume = STARTUP_VOLUME.load(Ordering::Relaxed);
                        match build_active_session(
                            connect_config.clone(),
                            device_id.clone(),
                            bitrate,
                            credentials,
                        ).await {
                            Ok(session) => {
                                info!("Session established");
                                active = Some(session);
                            }
                            Err(e) => {
                                error!("Session error: {:?}", e);
                                // Make sure we land in a clean idle state if setup
                                // failed partway (slots may have been set).
                                *spirc_slot().lock().unwrap_or_else(|poison| poison.into_inner()) = None;
                                *session_slot().lock().unwrap_or_else(|poison| poison.into_inner()) = None;
                                *duck_slot().lock().unwrap_or_else(|poison| poison.into_inner()) = None;
                                *player_slot().lock().unwrap_or_else(|poison| poison.into_inner()) = None;
                                active = None;
                            }
                        }
                    }
                    None => {
                        error!("Discovery stream ended unexpectedly");
                        // Same as the shutdown arm: clear the slots before leaving the
                        // loop, so PLAYER_HANDLE never keeps an Arc<Player> past its session.
                        if let Some(mut current) = active.take() {
                            teardown_active_session(&mut current);
                        }
                        break;
                    }
                }
            }
            // The active session ended on its own: the receiver's session went invalid
            // (network loss / remote logout) or the idle timeout shut it down. Return to
            // idle and notify Android. Only polled while a session is live; when idle the
            // arm parks on `future::pending()` so it never fires. The `&mut active` borrow
            // lives only inside this future, which select! drops before running any arm
            // body — so the other arms remain free to reassign `active`.
            _ = async {
                match active.as_mut() {
                    Some(current) => (&mut current.spirc_task).await,
                    None => future::pending::<()>().await,
                }
            }, if active.is_some() => {
                info!("Spirc control loop ended on its own; returning receiver to idle");
                if let Some(mut current) = active.take() {
                    teardown_active_session(&mut current);
                }
                send_native_receiver_disconnected();
            }
        }
    }

    drop(discovery);
    info!("Discovery loop exited; mDNS advertisement stopped for this receiver");
}

/// Sets up one controller connection: builds the session/player/mixer, spawns the
/// player-event forwarder, connects via `Spirc::new`, wires the JNI/session/spirc
/// slots, and fires the connected callback. Returns the live handles for the
/// discovery loop to own. Unlike the old `connect_and_play`, it does NOT block on
/// the spirc task — the loop polls that itself so it can simultaneously watch
/// `discovery.next()` for a preempting (possibly different-account) connection.
async fn build_active_session(
    connect_config: ConnectConfig,
    device_id: String,
    bitrate: Bitrate,
    credentials: Credentials,
) -> Result<ActiveSession, Box<dyn std::error::Error>> {
    let session_config = SessionConfig {
        device_id,
        client_id: RECEIVER_CLIENT_ID.to_string(),
        // 0.8: autoplay moved here from ConnectConfig. Preserve prior autoplay: true.
        autoplay: Some(true),
        ..SessionConfig::default()
    };
    // 0.8: build the Session but DO NOT connect here. Spirc::new connects internally
    // (it calls session.connect(credentials, true)); connecting twice errors.
    let session = Session::new(session_config, None);

    let crossfade = Duration::from_millis(u64::from(CROSSFADE_MS.load(Ordering::Relaxed)));
    let player_config = PlayerConfig {
        bitrate,
        crossfade,
        ..PlayerConfig::default()
    };
    info!(
        "Player configured for bitrate {}kbps, crossfade {}s",
        bitrate_label(bitrate),
        crossfade.as_secs()
    );

    // Duck-aware wrapper around the soft mixer: Spirc volume changes and DLNA ducking
    // serialize behind one lock, and the Connect slider only ever sees the logical volume.
    let mixer: Arc<DuckingMixer> =
        Arc::new(<DuckingMixer as Mixer>::open(MixerConfig::default()).expect("Failed to open mixer"));

    // 0.8: Player::new returns Arc<Player>; the sink closure now takes NO args and runs on
    // the player thread. Our AudioTrack sink replaces librespot's stock rodio backend: deep
    // buffer, power-saving mode, underrun accounting, and Android does the route following.
    let player = Player::new(
        player_config,
        session.clone(),
        mixer.get_soft_volume(),
        move || -> Box<dyn librespot::playback::audio_backend::Sink> {
            Box::new(audio_sink::AudioTrackSink::new())
        },
    );

    // Keep a handle so `setCrossfadeSeconds` can reach the live player; the Arc itself moves
    // into Spirc::new below. Cleared in teardown_active_session and the discovery loop's
    // error path — see PLAYER_HANDLE.
    *player_slot().lock().unwrap_or_else(|poison| poison.into_inner()) = Some(Arc::clone(&player));

    // 0.8: the event channel is pulled from the player (no longer returned by Player::new).
    let event_channel = player.get_player_event_channel();
    let player_events_handle = tokio::spawn(consume_player_events(session.clone(), event_channel));

    info!("Player initialized. Starting Spotify Connect control loop.");

    // 0.8: Spirc::new is async, takes credentials, connects internally, returns Result.
    // player (Arc<Player>) is moved in; the mixer is handed over as an Arc<dyn Mixer> so
    // every Connect volume change goes through the ducking wrapper's lock. We keep our own
    // Arc so JNI can duck/restore it (see duck_slot()).
    let (spirc, spirc_task) = Spirc::new(
        connect_config,
        session.clone(),
        credentials,
        player,
        Arc::clone(&mixer) as Arc<dyn Mixer>,
    )
    .await?;

    // The session is connected now (Spirc::new did it) — publish the connected event.
    let username = session.username();
    info!("Connected to Spotify! User: {}", username);

    // Expose the session so JNI can mint access tokens over its connection. MUST be set before
    // send_native_receiver_connected: that callback is a synchronous JNI call into Android, whose
    // onNativeReceiverConnected synchronously calls requestAccessToken(), which reads this slot.
    // Set here — after Spirc::new connected the session — so the connect-time mint sees a live
    // session rather than an empty slot.
    *session_slot().lock().unwrap_or_else(|poison| poison.into_inner()) = Some(session.clone());
    send_native_receiver_connected(&username);

    *spirc_slot().lock().unwrap_or_else(|poison| poison.into_inner()) = Some(spirc);

    *duck_slot().lock().unwrap_or_else(|poison| poison.into_inner()) = Some(mixer);

    Ok(ActiveSession {
        session,
        spirc_task: Box::pin(spirc_task),
        player_events_handle,
    })
}

/// Tears down a live session: shuts down Spirc (taken from `spirc_slot()`), invalidates
/// the Session (so any still-running `spirc_task` completes), aborts the player-event
/// task, and clears the global slots so JNI transport/token calls become safe no-ops.
/// Used both on takeover (before building the replacement) and on shutdown. Does NOT
/// await the spirc_task — the caller decides whether to drain (spawn) or drop it.
fn teardown_active_session(active: &mut ActiveSession) {
    if let Some(spirc) = spirc_slot().lock().unwrap_or_else(|poison| poison.into_inner()).take() {
        let _ = spirc.shutdown(); // 0.8: returns Result<(), Error>
    }
    if !active.session.is_invalid() {
        active.session.shutdown();
    }
    // Stop the player-event forwarding task; the player/mixer are dropped with it.
    active.player_events_handle.abort();
    // Token requests after the session ends become safe no-ops.
    *session_slot().lock().unwrap_or_else(|poison| poison.into_inner()) = None;
    // Duck calls after the session ends become safe no-ops (the next session starts unducked).
    *duck_slot().lock().unwrap_or_else(|poison| poison.into_inner()) = None;
    // Drop our clone so the player thread can end with the session (Player::drop joins it).
    *player_slot().lock().unwrap_or_else(|poison| poison.into_inner()) = None;
}

/// Cached track metadata `(title, artist, duration_ms, cover_url)`.
type TrackMetadata = (String, String, u32, Option<String>);
/// Fingerprint of the last published playback event, used to drop exact dupes.
type EventFingerprint = (String, SpotifyUri, i64, i64);

async fn consume_player_events(session: Session, mut event_channel: PlayerEventChannel) {
    let mut metadata_cache: HashMap<SpotifyUri, TrackMetadata> = HashMap::new();
    let mut last_published: Option<EventFingerprint> = None;
    // When set, playback is paused/stopped and the session is released if it stays idle
    // past this instant (IDLE_SESSION_TIMEOUT). Cleared on (re)start so an actively
    // playing session is never auto-released. `Instant` is absolute, so recreating the
    // timer each loop iteration does not drift. Copied into a fresh local per iteration
    // (and moved into the timer future) so the timer never borrows `idle_deadline`,
    // leaving the event arm free to mutate it.
    let mut idle_deadline: Option<Instant> = None;
    let mut arrival = TrackArrival::default();

    loop {
        let deadline = idle_deadline;
        tokio::select! {
            biased;
            maybe_event = event_channel.recv() => {
                let Some(event) = maybe_event else { break; };
                match event {
                    // 0.8: `Started` removed; `Loading` carries play_request_id+track_id+position_ms.
                    PlayerEvent::Loading { track_id, position_ms, .. } => {
                        idle_deadline = None;
                        publish_track_event(&session, "LOADING", track_id, position_ms, 0, &mut metadata_cache, &mut last_published, &mut arrival).await;
                    }
                    // 0.8: Playing/Paused no longer carry duration_ms; pass 0 and let metadata fill it.
                    PlayerEvent::Playing { track_id, position_ms, .. } => {
                        idle_deadline = None;
                        publish_track_event(&session, "PLAYING", track_id, position_ms, 0, &mut metadata_cache, &mut last_published, &mut arrival).await;
                    }
                    // A seek republishes the transport state we are already in, at the new
                    // position. Guarding on last_published is belt-and-braces — librespot 0.8 only
                    // emits Seeked from its own Playing or Paused states, and a seek during Loading
                    // restarts the load and emits Loading instead — but it states the intent, and
                    // it keeps the idle-timeout bookkeeping identical to the Playing/Paused arms
                    // below, which is the easy thing to get wrong here.
                    PlayerEvent::Seeked { track_id, position_ms, .. } => {
                        match last_published.as_ref().map(|fp| fp.0.as_str()) {
                            Some("PLAYING") => {
                                idle_deadline = None;
                                publish_track_event(&session, "PLAYING", track_id, position_ms, 0, &mut metadata_cache, &mut last_published, &mut arrival).await;
                            }
                            Some("PAUSED") => {
                                idle_deadline = Some(Instant::now() + IDLE_SESSION_TIMEOUT);
                                publish_track_event(&session, "PAUSED", track_id, position_ms, 0, &mut metadata_cache, &mut last_published, &mut arrival).await;
                            }
                            _ => {}
                        }
                    }
                    // Drift correction: librespot emits this when the decoder's position has
                    // fallen a second or more behind the nominal clock, and only from its own
                    // Playing state (upstream's spirc.rs groups it with Playing for that reason).
                    // Same treatment as a seek — republish at the corrected position — with no
                    // PAUSED arm to mirror, because a paused player has no clock to drift.
                    PlayerEvent::PositionCorrection { track_id, position_ms, .. } => {
                        if last_published.as_ref().map(|fp| fp.0.as_str()) == Some("PLAYING") {
                            idle_deadline = None;
                            publish_track_event(&session, "PLAYING", track_id, position_ms, 0, &mut metadata_cache, &mut last_published, &mut arrival).await;
                        }
                    }
                    PlayerEvent::Paused { track_id, position_ms, .. } => {
                        idle_deadline = Some(Instant::now() + IDLE_SESSION_TIMEOUT);
                        publish_track_event(&session, "PAUSED", track_id, position_ms, 0, &mut metadata_cache, &mut last_published, &mut arrival).await;
                    }
                    PlayerEvent::Stopped { track_id, .. } => {
                        idle_deadline = Some(Instant::now() + IDLE_SESSION_TIMEOUT);
                        publish_track_event(&session, "STOPPED", track_id, 0, 0, &mut metadata_cache, &mut last_published, &mut arrival).await;
                    }
                    PlayerEvent::Unavailable { track_id, .. } => {
                        idle_deadline = Some(Instant::now() + IDLE_SESSION_TIMEOUT);
                        publish_track_event(&session, "UNAVAILABLE", track_id, 0, 0, &mut metadata_cache, &mut last_published, &mut arrival).await;
                    }
                    // Published by nothing on its own: it marks the next track as one that
                    // followed this one, as opposed to one the listener picked.
                    PlayerEvent::EndOfTrack { .. } => arrival.ended(),
                    PlayerEvent::Preloading { track_id } => {
                        if let Some((title, artist, _duration, _cover)) = resolve_cached_metadata(&session, track_id, &mut metadata_cache).await {
                            info!("Preloading possible next track: {} — {}", title, artist);
                        }
                    }
                    _ => {}
                }
            }
            _ = async move {
                match deadline {
                    Some(d) => sleep_until(d).await,
                    None => future::pending::<()>().await,
                }
            }, if deadline.is_some() => {
                info!(
                    "Session idle for {}s; releasing it and returning the receiver to idle",
                    IDLE_SESSION_TIMEOUT.as_secs()
                );
                // Invalidate the session so spirc_task ends; the discovery loop's
                // session-ended arm then tears down and notifies Android (-> idle).
                session.shutdown();
                break;
            }
        }
    }
}

async fn publish_track_event(
    session: &Session,
    playback_state: &str,
    track_id: SpotifyUri,
    position_ms: u32,
    duration_ms: u32,
    metadata_cache: &mut HashMap<SpotifyUri, TrackMetadata>,
    last_published: &mut Option<EventFingerprint>,
    arrival: &mut TrackArrival,
) {
    let auto_advanced = arrival.observe(&track_id);
    let metadata = if matches!(playback_state, "STOPPED") {
        None
    } else {
        resolve_cached_metadata(session, track_id.clone(), metadata_cache).await
    };

    let (title, artist, metadata_duration_ms, cover_url) = metadata.unwrap_or_else(|| {
        if matches!(playback_state, "UNAVAILABLE") {
            ("Track unavailable".to_string(), "Unknown artist".to_string(), 0, None)
        } else {
            ("Unknown track".to_string(), "Unknown artist".to_string(), 0, None)
        }
    });
    let final_duration_ms = if duration_ms > 0 { duration_ms } else { metadata_duration_ms };

    // base62 (22-char) track id for the Android UI. Compute from a borrow BEFORE track_id is
    // moved into the fingerprint below — 0.8's SpotifyUri is not Copy (Local/Unknown hold Strings).
    // 0.8 deprecated to_base62() in favour of SpotifyUri::to_id() (same value; to_base62 just
    // forwards to it). Returns Err for local/unknown URIs, which .ok() maps to None.
    let track_id_base62 = track_id.to_id().ok();

    // Coalesce exact-duplicate consecutive events.
    let fingerprint: EventFingerprint = (
        playback_state.to_string(),
        track_id,
        position_ms as i64,
        final_duration_ms as i64,
    );
    if last_published.as_ref() == Some(&fingerprint) {
        return;
    }
    *last_published = Some(fingerprint);

    send_native_playback_event(
        playback_state,
        Some(&title),
        Some(&artist),
        position_ms as i64,
        final_duration_ms as i64,
        None,
        None,
        true,
        cover_url.as_deref(),
        track_id_base62.as_deref(),
        auto_advanced,
    );
}

/// Tells the UI how the current track came to be playing: by following the previous one on its
/// own (the player reached the end, or began a crossfade into it — both announce `EndOfTrack`
/// first), or because the listener picked it (skip, previous, a tap in a list, a new context),
/// which librespot loads without ending the old track. The screen dissolves between covers for
/// the crossfade only in the first case, matching what the audio does.
#[derive(Default)]
struct TrackArrival {
    track: Option<SpotifyUri>,
    ended: bool,
    auto_advanced: bool,
}

impl TrackArrival {
    /// The playing track ran out (or is crossfading out); whatever plays next followed it.
    fn ended(&mut self) {
        self.ended = true;
    }

    /// Records an event about `track` and answers whether that track followed its predecessor
    /// on its own. Settled on the first event of a new track and kept for the rest of its events.
    fn observe(&mut self, track: &SpotifyUri) -> bool {
        if self.track.as_ref() != Some(track) {
            self.auto_advanced = self.ended;
            self.track = Some(track.clone());
        }
        self.ended = false;
        self.auto_advanced
    }
}

/// Resolves track metadata, consulting (and populating) the per-session cache so
/// the same track id is only fetched from Spotify once per session.
async fn resolve_cached_metadata(
    session: &Session,
    track_id: SpotifyUri,
    metadata_cache: &mut HashMap<SpotifyUri, TrackMetadata>,
) -> Option<TrackMetadata> {
    if let Some(cached) = metadata_cache.get(&track_id) {
        return Some(cached.clone());
    }
    let resolved = resolve_spotify_metadata(session, &track_id).await;
    if let Some(metadata) = &resolved {
        metadata_cache.insert(track_id, metadata.clone());
    }
    resolved
}

async fn resolve_spotify_metadata(session: &Session, track_id: &SpotifyUri) -> Option<TrackMetadata> {
    // 0.8: Metadata::get takes &SpotifyUri; Track::get validates the URI is a Track variant
    // (an Episode URI falls through to Episode::get below).
    if let Ok(track) = Track::get(session, track_id).await {
        // 0.8: track.artists is Vec<Artist> with names inline — no per-artist fetch.
        let mut artist_names = Vec::new();
        for artist in track.artists.iter().take(4) {
            if !artist.name.trim().is_empty() {
                artist_names.push(artist.name.clone());
            }
        }
        let artists = if artist_names.is_empty() {
            "Unknown artist".to_string()
        } else {
            artist_names.join(", ")
        };
        // 0.8: track.album is the embedded Album; covers is Vec<Image>, each Image has id: FileId.
        // The renditions aren't size-ordered, so pick the largest instead of the first.
        let cover_url = best_cover_url(&track.album.covers);
        return Some((track.name, artists, track.duration.max(0) as u32, cover_url));
    }

    if let Ok(episode) = Episode::get(session, track_id).await {
        // 0.8: episode.show (id) is gone; show_name is inline. No Show::get needed.
        let show_name = if episode.show_name.trim().is_empty() {
            "Podcast".to_string()
        } else {
            episode.show_name.clone()
        };
        let cover_url = best_cover_url(&episode.covers);
        return Some((episode.name, show_name, episode.duration.max(0) as u32, cover_url));
    }

    // SpotifyUri may not impl Debug; log the URI string form.
    error!("Failed to resolve metadata for player event track id: {:?}", track_id.to_uri());
    None
}

/// Builds the public CDN URL for a Spotify image `FileId` (40-char base16 hex).
fn cover_url_from_file(file: &FileId) -> Option<String> {
    file.to_base16().ok().map(|hex| format!("https://i.scdn.co/image/{}", hex))
}

/// Ranks a cover rendition's size enum. Spotify serves DEFAULT < SMALL < LARGE < XLARGE.
fn size_rank(size: ImageSize) -> i32 {
    match size {
        ImageSize::DEFAULT => 0,
        ImageSize::SMALL => 1,
        ImageSize::LARGE => 2,
        ImageSize::XLARGE => 3,
    }
}

/// Picks the highest-resolution rendition from a set of Spotify cover images.
///
/// Spotify attaches several renditions of each cover (typically 64, 300 and 640 px) as
/// separate `Image`s, and the list is *not* ordered by size — so `.first()` can hand back
/// the 64 px thumbnail, which the now-playing screen then upscales into a blurry mess.
/// We rank by pixel area (width * height), falling back to the `Size` enum when width and
/// height are absent (they come back as 0 from Spotify's protobuf). This reliably yields
/// the 640 px art, which is the largest rendition i.scdn.co serves.
fn best_cover_url(covers: &[Image]) -> Option<String> {
    covers
        .iter()
        .max_by_key(|img| (img.width as i64 * img.height as i64, size_rank(img.size)))
        .and_then(|img| cover_url_from_file(&img.id))
}

fn send_native_receiver_connected(username: &str) {
    let Some(java_vm) = JAVA_VM.get() else {
        error!("Cannot publish connected event before JavaVM is initialized");
        return;
    };
    let Some(service_class) = SPOTIFY_SERVICE_CLASS.get() else {
        error!("Cannot publish connected event before SpotifyService class is initialized");
        return;
    };
    let Ok(mut env) = java_vm.attach_current_thread() else {
        error!("Failed to attach Rust connect thread to JVM");
        return;
    };

    let username_obj = match env.new_string(username) {
        Ok(value) => JObject::from(value),
        Err(e) => {
            error!("Failed to create session username Java string: {:?}", e);
            return;
        }
    };

    if let Err(e) = env.call_static_method(
        service_class,
        "onNativeReceiverConnected",
        "(Ljava/lang/String;)V",
        &[JValue::Object(&username_obj)],
    ) {
        error!("Failed to publish native connected event to Android: {:?}", e);
    }

    if let Ok(true) = env.exception_check() {
        let _ = env.exception_describe();
        let _ = env.exception_clear();
        error!("Android threw while handling native connected event");
    }
}

/// Notifies Android that the active session ended on its own (network loss, remote
/// logout, or the idle timeout) and the receiver has returned to idle/discoverable.
/// Mirrors `send_native_receiver_connected` but carries no payload. NOT fired on a
/// takeover — there the following connected callback updates the UI directly.
fn send_native_receiver_disconnected() {
    let Some(java_vm) = JAVA_VM.get() else {
        error!("Cannot publish disconnected event before JavaVM is initialized");
        return;
    };
    let Some(service_class) = SPOTIFY_SERVICE_CLASS.get() else {
        error!("Cannot publish disconnected event before SpotifyService class is initialized");
        return;
    };
    let Ok(mut env) = java_vm.attach_current_thread() else {
        error!("Failed to attach Rust disconnect thread to JVM");
        return;
    };

    if let Err(e) = env.call_static_method(
        service_class,
        "onNativeReceiverDisconnected",
        "()V",
        &[],
    ) {
        error!("Failed to publish native disconnected event to Android: {:?}", e);
    }

    if let Ok(true) = env.exception_check() {
        let _ = env.exception_describe();
        let _ = env.exception_clear();
        error!("Android threw while handling native disconnected event");
    }
}

fn send_native_access_token(token: Option<&str>, expires_in: i32) {
    let Some(java_vm) = JAVA_VM.get() else {
        error!("Cannot publish access token before JavaVM is initialized");
        return;
    };
    let Some(service_class) = SPOTIFY_SERVICE_CLASS.get() else {
        error!("Cannot publish access token before SpotifyService class is initialized");
        return;
    };
    let Ok(mut env) = java_vm.attach_current_thread() else {
        error!("Failed to attach Rust token thread to JVM");
        return;
    };

    let token_obj = match token {
        Some(value) => match env.new_string(value) {
            Ok(jstr) => JObject::from(jstr),
            Err(e) => {
                error!("Failed to create access token Java string: {:?}", e);
                return;
            }
        },
        None => JObject::null(),
    };

    if let Err(e) = env.call_static_method(
        service_class,
        "onNativeAccessToken",
        "(Ljava/lang/String;I)V",
        &[JValue::Object(&token_obj), JValue::Int(expires_in)],
    ) {
        error!("Failed to publish access token to Android: {:?}", e);
    }

    if let Ok(true) = env.exception_check() {
        let _ = env.exception_describe();
        let _ = env.exception_clear();
        error!("Android threw while handling native access token");
    }
}

fn send_native_playback_event(
    playback_state: &str,
    title: Option<&str>,
    artist: Option<&str>,
    elapsed_ms: i64,
    duration_ms: i64,
    queue_title: Option<&str>,
    queue_artist: Option<&str>,
    queue_unavailable: bool,
    cover_url: Option<&str>,
    track_id: Option<&str>,
    auto_advanced: bool,
) {
    let Some(java_vm) = JAVA_VM.get() else {
        error!("Cannot publish playback event before JavaVM is initialized");
        return;
    };
    let Some(service_class) = SPOTIFY_SERVICE_CLASS.get() else {
        error!("Cannot publish playback event before SpotifyService class is initialized");
        return;
    };
    let Ok(mut env) = java_vm.attach_current_thread() else {
        error!("Failed to attach Rust player event thread to JVM");
        return;
    };

    let state_string = match env.new_string(playback_state) {
        Ok(value) => value,
        Err(e) => {
            error!("Failed to create playback state Java string: {:?}", e);
            return;
        }
    };
    let title_string = title.and_then(|value| env.new_string(value).ok());
    let artist_string = artist.and_then(|value| env.new_string(value).ok());
    let queue_title_string = queue_title.and_then(|value| env.new_string(value).ok());
    let queue_artist_string = queue_artist.and_then(|value| env.new_string(value).ok());
    let cover_string = cover_url.and_then(|value| env.new_string(value).ok());
    let track_id_string = track_id.and_then(|value| env.new_string(value).ok());

    let state_obj = JObject::from(state_string);
    let title_obj = title_string.map(JObject::from).unwrap_or_else(JObject::null);
    let artist_obj = artist_string.map(JObject::from).unwrap_or_else(JObject::null);
    let queue_title_obj = queue_title_string.map(JObject::from).unwrap_or_else(JObject::null);
    let queue_artist_obj = queue_artist_string.map(JObject::from).unwrap_or_else(JObject::null);
    let cover_obj = cover_string.map(JObject::from).unwrap_or_else(JObject::null);
    let track_id_obj = track_id_string.map(JObject::from).unwrap_or_else(JObject::null);
    let queue_flag: u8 = if queue_unavailable { 1 } else { 0 };

    if let Err(e) = env.call_static_method(
        service_class,
        "onNativePlaybackEvent",
        "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;JJLjava/lang/String;Ljava/lang/String;ZLjava/lang/String;Ljava/lang/String;Z)V",
        &[
            JValue::Object(&state_obj),
            JValue::Object(&title_obj),
            JValue::Object(&artist_obj),
            JValue::Long(elapsed_ms),
            JValue::Long(duration_ms),
            JValue::Object(&queue_title_obj),
            JValue::Object(&queue_artist_obj),
            JValue::Bool(queue_flag),
            JValue::Object(&cover_obj),
            JValue::Object(&track_id_obj),
            JValue::Bool(u8::from(auto_advanced)),
        ],
    ) {
        error!("Failed to publish native playback event to Android: {:?}", e);
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_rusty_app_NativeBridge_stopDevice(
    _env: JNIEnv,
    _class: JClass,
) {
    info!("stopDevice called");
    let mut guard = receiver_slot().lock().unwrap_or_else(|poison| poison.into_inner());
    match guard.take() {
        Some(state) => {
            // Record the shutdown thread in the pending slot while still holding the receiver
            // lock: a `startDevice` checks that slot under this same lock, so it can never see
            // an empty receiver slot before the handle is visible, and must join it before
            // creating a second libmdns responder (which aborts the process). Storing a handle
            // does not block, so this stays non-blocking for the caller.
            let handle = spawn_shutdown(state);
            *pending_shutdown_slot().lock().unwrap_or_else(|poison| poison.into_inner()) =
                Some(handle);
        }
        None => info!("stopDevice: no active native receiver to stop"),
    }
}

/// Dispatches a transport command to the active session's `Spirc`, if any.
///
/// `Spirc` methods are non-blocking sends over an mpsc channel, so this is safe to
/// call directly from the Android UI thread. When no session is connected the slot
/// is empty and the command is a logged no-op, so UI taps before/after a session
/// are harmless.
fn dispatch_spirc(name: &str, action: impl FnOnce(&Spirc) -> Result<(), librespot::core::Error>) {
    let guard = spirc_slot().lock().unwrap_or_else(|poison| poison.into_inner());
    match guard.as_ref() {
        Some(spirc) => match action(spirc) {
            Ok(_) => info!("Spirc transport command '{}' dispatched", name),
            Err(e) => error!("Spirc transport command '{}' failed: {:?}", name, e),
        },
        None => info!("Spirc transport command '{}' ignored: no active session", name),
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_rusty_app_NativeBridge_play(
    _env: JNIEnv,
    _class: JClass,
) {
    dispatch_spirc("play", |spirc| spirc.play());
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_rusty_app_NativeBridge_pause(
    _env: JNIEnv,
    _class: JClass,
) {
    dispatch_spirc("pause", |spirc| spirc.pause());
}

/// Fades the audible Spotify volume to `factor` (1.0 = full, 0.0 = silence) over `fade_ms`.
/// Goes through the session's `DuckingMixer`, so the Connect volume slider never sees the
/// attenuation and a user volume change mid-fade is not clobbered. Sanitises its inputs
/// (NaN → 1.0, clamped to [0,1], negative durations → instant). A no-op when no session is
/// active (the next session's mixer starts unattenuated).
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_rusty_app_NativeBridge_setSpotifyAttenuation(
    _env: JNIEnv,
    _class: JClass,
    factor: jfloat,
    fade_ms: jint,
) {
    if let Some(mixer) = duck_slot()
        .lock()
        .unwrap_or_else(|poison| poison.into_inner())
        .as_ref()
    {
        mixer.set_attenuation(f64::from(factor), fade_ms.max(0) as u32);
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_rusty_app_NativeBridge_nextTrack(
    _env: JNIEnv,
    _class: JClass,
) {
    dispatch_spirc("next", |spirc| spirc.next());
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_rusty_app_NativeBridge_previousTrack(
    _env: JNIEnv,
    _class: JClass,
) {
    dispatch_spirc("previous", |spirc| spirc.prev());
}

/// Seeks the current track. Goes through `Spirc` rather than the `Player` directly so the connect
/// state is updated too (the controlling Spotify app follows) and librespot emits `Seeked`, which
/// `consume_player_events` republishes as PLAYING/PAUSED at the new position — the confirmation
/// the now-playing bar waits for. A logged no-op when no session is active.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_rusty_app_NativeBridge_seek(
    _env: JNIEnv,
    _class: JClass,
    position_ms: jint,
) {
    let target = seek_position_from_jint(position_ms);
    dispatch_spirc("seek", |spirc| spirc.set_position_ms(target));
}

/// Renames the running receiver in place: signals the discovery loop to re-advertise
/// the mDNS service under `device_name_java` (keeping the same device id) without
/// restarting the runtime, foreground service, or UI. If a session is actively
/// playing the new name is applied when that session next goes idle; renames while
/// idle take effect immediately.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_rusty_app_NativeBridge_renameDevice(
    mut env: JNIEnv,
    _class: JClass,
    device_name_java: JString,
) {
    let new_name: String = match env.get_string(&device_name_java) {
        Ok(value) => Into::<String>::into(value).trim().to_string(),
        Err(e) => {
            error!("renameDevice: failed to read new device name: {:?}", e);
            return;
        }
    };
    if new_name.is_empty() {
        info!("renameDevice: ignoring empty name");
        return;
    }

    let mut guard = receiver_slot()
        .lock()
        .unwrap_or_else(|poison| poison.into_inner());
    match guard.as_mut() {
        Some(state) => {
            // Keep device_name in sync so a later startDevice() with this name is
            // treated as already-running (idempotent) instead of a full restart.
            state.device_name = new_name.clone();
            if state.rename_tx.send(new_name.clone()).is_err() {
                error!("renameDevice: discovery loop has ended; rename not applied");
            } else {
                info!("renameDevice: signalled in-place re-advertise as '{}'", new_name);
            }
        }
        None => info!("renameDevice: no active native receiver to rename"),
    }
}

/// Asynchronously mints a Spotify access token over the active session's Mercury connection and
/// delivers it to Android via `SpotifyService.onNativeAccessToken`. Non-blocking: returns
/// immediately and spawns the request on the runtime. A no-op (logged) when no session is active.
/// Updates the volume a NEW Connect session will start at (0..=100). Takes effect on the
/// next controller that connects: an already-playing session keeps whatever volume it has,
/// so changing the setting mid-playback never jolts the room.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_rusty_app_NativeBridge_setStartupVolume(
    _env: JNIEnv,
    _class: JClass,
    percent: jint,
) {
    let raw = startup_volume_from_percent(percent);
    STARTUP_VOLUME.store(raw, Ordering::Relaxed);
    info!("Startup volume set to {}% (raw {})", percent.clamp(0, 100), raw);
}

/// Sets the crossfade between tracks (0..=12 whole seconds, 0 = gapless). Applied at once to a
/// session that is playing — the player honours it at the next track boundary or manual skip —
/// and remembered for every session after it. Before a session exists only the remembered part
/// happens, so the call is always safe.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_rusty_app_NativeBridge_setCrossfadeSeconds(
    _env: JNIEnv,
    _class: JClass,
    seconds: jint,
) {
    let crossfade = crossfade_from_seconds(seconds);
    CROSSFADE_MS.store(crossfade.as_millis() as u32, Ordering::Relaxed);
    // Clone the Arc out and release the slot lock before talking to the player.
    let live = player_slot()
        .lock()
        .unwrap_or_else(|poison| poison.into_inner())
        .as_ref()
        .cloned();
    match live {
        Some(player) => {
            player.set_crossfade(crossfade);
            info!("Crossfade set to {}s (applied to the live session)", crossfade.as_secs());
            // Hand the clone to a detached thread to drop. If teardown raced us and this
            // is the last Arc, `Player::drop` joins the player thread — which must never
            // happen on the Android main thread that makes this JNI call (ANR).
            thread::spawn(move || drop(player));
        }
        None => info!(
            "Crossfade set to {}s (no active session; applies to the next one)",
            crossfade.as_secs()
        ),
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_rusty_app_NativeBridge_requestAccessToken(
    _env: JNIEnv,
    _class: JClass,
) {
    let session = match session_slot().lock().unwrap_or_else(|p| p.into_inner()).as_ref().cloned() {
        Some(session) => session,
        None => {
            info!("requestAccessToken: no active session; ignoring");
            return;
        }
    };
    let handle = match runtime_handle_slot().lock().unwrap_or_else(|p| p.into_inner()).as_ref().cloned() {
        Some(handle) => handle,
        None => {
            error!("requestAccessToken: no runtime handle available");
            return;
        }
    };

    handle.spawn(async move {
        // Prefer login5, which is where Spotify now mints access tokens: the session
        // already holds one from connecting, so this is a cached read rather than a
        // round trip. The old hm://keymaster/token/authenticated endpoint that
        // `TokenProvider` talks to over Mercury answers 403 for this account —
        // "Invalid client" while the receiver presented a mismatched client id, and
        // "Invalid request" once it presented a coherent one — which is what left
        // lyrics and Canvas blank even on sessions that connected fine.
        //
        // Mercury stays as a fallback rather than being deleted: it is the only path
        // that can request a narrower scope set, and if Spotify's posture shifts
        // again a working receiver should not depend on exactly one token source.
        let token = match session.login5().auth_token().await {
            Ok(token) => Ok(token),
            Err(login5_error) => {
                info!("login5 token unavailable ({login5_error}); falling back to Mercury");
                session
                    .token_provider()
                    .get_token_with_client_id(TOKEN_SCOPES, TOKEN_CLIENT_ID)
                    .await
                    .map_err(|mercury_error| (login5_error, mercury_error))
            }
        };

        match token {
            Ok(token) => {
                let expires_in = token.expires_in.as_secs() as i32;
                info!("Access token acquired (expires in {}s)", expires_in);
                send_native_access_token(Some(&token.access_token), expires_in);
            }
            Err((login5_error, mercury_error)) => {
                error!(
                    "Failed to acquire access token: login5: {:?}; Mercury: {:?}",
                    login5_error, mercury_error
                );
                send_native_access_token(None, 0);
            }
        }
    });
}

#[cfg(test)]
mod startup_volume_tests {
    use super::startup_volume_from_percent;

    #[test]
    fn maps_the_endpoints_and_the_middle() {
        assert_eq!(startup_volume_from_percent(0), 0);
        assert_eq!(startup_volume_from_percent(100), u16::MAX);
        // 50% lands on librespot's old hard-coded default, +/- integer rounding.
        assert!((startup_volume_from_percent(50) as i32 - 32768).abs() <= 1);
    }

    #[test]
    fn clamps_out_of_range_input() {
        assert_eq!(startup_volume_from_percent(-40), 0);
        assert_eq!(startup_volume_from_percent(1000), u16::MAX);
    }
}

#[cfg(test)]
mod seek_tests {
    use super::seek_position_from_jint;

    #[test]
    fn negative_targets_become_zero() {
        // A UI cannot produce one, but a control-API caller can; Spirc wants a u32.
        assert_eq!(seek_position_from_jint(-1), 0);
        assert_eq!(seek_position_from_jint(i32::MIN), 0);
    }

    #[test]
    fn non_negative_targets_pass_through() {
        assert_eq!(seek_position_from_jint(0), 0);
        assert_eq!(seek_position_from_jint(12_345), 12_345);
        assert_eq!(seek_position_from_jint(i32::MAX), i32::MAX as u32);
    }
}

#[cfg(test)]
mod crossfade_tests {
    use super::crossfade_from_seconds;
    use std::time::Duration;

    #[test]
    fn maps_whole_seconds() {
        assert_eq!(crossfade_from_seconds(0), Duration::ZERO);
        assert_eq!(crossfade_from_seconds(6), Duration::from_secs(6));
        assert_eq!(crossfade_from_seconds(12), Duration::from_secs(12));
    }

    #[test]
    fn clamps_out_of_range_input() {
        // Crosses a JNI boundary: a bad value must never panic or exceed the player's 12 s cap.
        assert_eq!(crossfade_from_seconds(-3), Duration::ZERO);
        assert_eq!(crossfade_from_seconds(60), Duration::from_secs(12));
    }
}

#[cfg(test)]
mod track_arrival_tests {
    use super::TrackArrival;
    use librespot::core::SpotifyUri;

    fn track(id: &str) -> SpotifyUri {
        SpotifyUri::from_uri(&format!("spotify:track:{id}")).unwrap()
    }

    #[test]
    fn a_track_that_follows_the_end_of_the_last_one_auto_advanced() {
        let mut arrival = TrackArrival::default();
        assert!(!arrival.observe(&track("4uLU6hMCjMI75M1A2tKUQC")));
        arrival.ended();
        assert!(arrival.observe(&track("7GhIk7Il098yCjg4BQjzvb")));
    }

    #[test]
    fn a_track_loaded_mid_song_was_picked() {
        let mut arrival = TrackArrival::default();
        arrival.observe(&track("4uLU6hMCjMI75M1A2tKUQC"));
        assert!(!arrival.observe(&track("7GhIk7Il098yCjg4BQjzvb")));
    }

    #[test]
    fn the_answer_holds_for_every_event_of_the_same_track() {
        let mut arrival = TrackArrival::default();
        arrival.observe(&track("4uLU6hMCjMI75M1A2tKUQC"));
        arrival.ended();
        let next = track("7GhIk7Il098yCjg4BQjzvb");
        assert!(arrival.observe(&next)); // LOADING
        assert!(arrival.observe(&next)); // PLAYING
        assert!(arrival.observe(&next)); // PAUSED
    }

    #[test]
    fn a_pick_after_the_last_track_stopped_is_still_a_pick() {
        let mut arrival = TrackArrival::default();
        let last = track("4uLU6hMCjMI75M1A2tKUQC");
        arrival.observe(&last);
        arrival.ended();
        arrival.observe(&last); // STOPPED at the end of the context
        assert!(!arrival.observe(&track("7GhIk7Il098yCjg4BQjzvb")));
    }
}
