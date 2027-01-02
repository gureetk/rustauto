//! JNI surface for the Kotlin shell (`ca.gureet.rustauto.RustAuto`). Builds
//! `librustauto.so`.
//!
//! All real session and protocol logic lives in [`host`] so it can be unit- and
//! integration-tested on the host without a JVM. This crate root contains only
//! thin JNI entry points: argument conversion, JVM thread attachment, panic
//! containment, and error reporting.
//!
//! # Handle lifecycle and threading rules
//!
//! - `nativeInit()` may be called from any thread and is idempotent.
//! - `nativeImportIdentity(cert, key, label)` may be called from any thread
//!   before starting a session. Re-importing with the same `label` replaces the
//!   existing identity in place; distinct labels append additional identities.
//! - `nativeCertificateNotAfter(label)` may be called from any thread.
//! - `nativeOpenUsb(fd)` **always** takes ownership of `fd` (when `fd >= 0`)
//!   and keeps it as the process's one USB accessory connection, so that Rust
//!   closes `fd` once and the USB accessory driver is never left in `EBUSY`.
//!   The connection outlives the sessions on it; `nativeIsUsbOpen()` says
//!   whether it still works. Both may be called from any thread.
//! - `nativeStartDesk(callback)` and `nativeStartUsb(callback)` return an
//!   opaque non-zero `jlong` handle (`Box<SessionHost>`) on success or `0` on
//!   failure.
//! - `nativeSubmitVideo(handle, driverDisplay, buffer, offset, size, ptsUs, codecConfig)` and
//!   `nativeStop(handle)` are thread-safe with respect to each other and may be
//!   called concurrently from any thread (for example, the MediaCodec drain
//!   thread and the Android main thread) while `handle` is live.
//! - `nativeRelease(handle)` frees the boxed [`host::SessionHost`] **exactly
//!   once**. The caller must ensure no concurrent `nativeSubmitVideo` or
//!   `nativeStop` call is in progress for `handle` when `nativeRelease` runs,
//!   and must never pass `handle` again afterwards. `nativeRelease` is
//!   non-blocking (it signals graceful shutdown and drops the handle without
//!   joining blocking transport threads).
//! - All `RustAutoCallback` methods are invoked sequentially on one dedicated
//!   Rust event thread (`"rustauto-events"`), attached to the JVM once via
//!   `JavaVM::attach_current_thread`. Any pending Java exception thrown by a
//!   callback is logged and cleared immediately so it never corrupts subsequent
//!   JNI calls.

pub mod android_log;
#[cfg(any(target_os = "linux", target_os = "android"))]
pub mod desk;
pub mod host;

#[cfg(unix)]
use std::os::fd::FromRawFd;
#[cfg(unix)]
use std::os::fd::OwnedFd;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::sync::{LazyLock, Mutex, MutexGuard, PoisonError};

use aap_core::navigation::{Arrival, Distance, NavigationClaim, Turn, TurnDistance};
use aap_core::session::CarOptions;
use aap_core::session::{CoveredEdges, SessionConfig, SessionEnd};
use aap_core::video::VideoRejectReason;
use bytes::Bytes;
use jni::errors::Error as JniError;
use jni::objects::{JByteArray, JByteBuffer, JObject, JString};
use jni::refs::Global;
use jni::strings::JNIStr;
use jni::sys::{jboolean, jint, jlong};
use jni::vm::JavaVM;
use jni::{Env, EnvUnowned, JValue, jni_sig, jni_str};

#[cfg(unix)]
use crate::host::UsbLink;
use crate::host::{
    HostEvents, IdentityStore, KeyPress, SessionHost, TouchInput, TouchPointer, VideoStart,
    host_config,
};

/// Return codes for `nativeSubmitVideo`.
const SUBMIT_OK: jint = 0;
const SUBMIT_ERR_CLOSED: jint = 1;
const SUBMIT_ERR_INVALID_ARG: jint = 2;

static IDENTITIES: LazyLock<Mutex<IdentityStore>> =
    LazyLock::new(|| Mutex::new(IdentityStore::new()));

fn lock_identities() -> MutexGuard<'static, IdentityStore> {
    IDENTITIES.lock().unwrap_or_else(PoisonError::into_inner)
}

/// The USB accessory connection, kept from one session to the next. A phone
/// has at most one.
#[cfg(unix)]
static USB: Mutex<Option<UsbLink>> = Mutex::new(None);

#[cfg(unix)]
fn lock_usb() -> MutexGuard<'static, Option<UsbLink>> {
    USB.lock().unwrap_or_else(PoisonError::into_inner)
}

fn host_to_handle(host: SessionHost) -> jlong {
    let raw = Box::into_raw(Box::new(host));
    let addr = raw.expose_provenance();
    let Ok(addr_u64) = u64::try_from(addr) else {
        // Reclaim so we never leak on an unsupported >64-bit pointer platform.
        // SAFETY: `raw` came directly from `Box::into_raw` above.
        drop(unsafe { Box::from_raw(raw) });
        return 0;
    };
    i64::from_ne_bytes(addr_u64.to_ne_bytes())
}

fn handle_to_ptr(handle: jlong) -> Option<*mut SessionHost> {
    if handle == 0 {
        return None;
    }
    let addr_u64 = u64::from_ne_bytes(handle.to_ne_bytes());
    let addr = usize::try_from(addr_u64).ok()?;
    Some(std::ptr::with_exposed_provenance_mut(addr))
}

fn clamp_u32_to_jint(value: u32) -> jint {
    jint::try_from(value).unwrap_or(jint::MAX)
}

/// Flattens touch pointers into `[id, x, y, id, x, y, ...]` for one `int[]`.
fn pack_pointers(pointers: &[TouchPointer]) -> Vec<jint> {
    pointers
        .iter()
        .flat_map(|p| {
            [
                clamp_u32_to_jint(p.id),
                clamp_u32_to_jint(p.x),
                clamp_u32_to_jint(p.y),
            ]
        })
        .collect()
}

/// Bridges [`HostEvents`] to a Kotlin `ca.gureet.rustauto.RustAutoCallback`
/// global reference on the single dedicated `"rustauto-events"` thread.
struct JniEvents {
    jvm: JavaVM,
    callback: Global<JObject<'static>>,
}

impl JniEvents {
    fn new(jvm: JavaVM, callback: Global<JObject<'static>>) -> Self {
        Self { jvm, callback }
    }

    fn invoke<F>(&self, method_name: &'static str, f: F)
    where
        F: FnOnce(&mut Env<'_>, &JObject<'_>) -> Result<(), JniError>,
    {
        // `attach_current_thread` attaches the `"rustauto-events"` thread
        // permanently on the first callback, reuses the TLS attachment cheaply
        // on all subsequent callbacks, pushes/pops a fresh JNI local frame per
        // call, and detaches automatically when the thread exits.
        let res = self
            .jvm
            .attach_current_thread(|env| -> Result<(), JniError> {
                let call_res = f(env, self.callback.as_obj());
                if env.exception_check() {
                    tracing::error!(
                        method = method_name,
                        "Kotlin callback threw a Java exception; clearing"
                    );
                    env.exception_describe();
                    env.exception_clear();
                } else if let Err(err) = call_res {
                    tracing::error!(
                        method = method_name,
                        error = %err,
                        "JNI callback invocation failed"
                    );
                }
                Ok(())
            });

        if let Err(err) = res {
            tracing::error!(
                method = method_name,
                error = %err,
                "failed to attach event thread for JNI callback"
            );
        }
    }
}

/// Calls that both screens' callbacks share. `name` is the Kotlin method, and
/// `log_name` the same for logs.
impl JniEvents {
    fn signal(&self, log_name: &'static str, name: &JNIStr) {
        self.invoke(log_name, |env, cb| {
            env.call_method(cb, name, jni_sig!(() -> void), &[])?;
            Ok(())
        });
    }

    fn video_started(&self, log_name: &'static str, name: &JNIStr, video: &VideoStart) {
        self.invoke(log_name, |env, cb| {
            env.call_method(
                cb,
                name,
                jni_sig!(
                    (
                        width: jint,
                        height: jint,
                        fps: jint,
                        max_unacked: jint,
                        margin_width: jint,
                        margin_height: jint,
                        margin_left: jint,
                        margin_top: jint,
                        dpi: jint,
                        h265: jboolean
                    ) -> void
                ),
                &[
                    JValue::Int(clamp_u32_to_jint(video.width)),
                    JValue::Int(clamp_u32_to_jint(video.height)),
                    JValue::Int(clamp_u32_to_jint(video.fps)),
                    JValue::Int(clamp_u32_to_jint(video.max_unacked)),
                    JValue::Int(clamp_u32_to_jint(video.margin_width)),
                    JValue::Int(clamp_u32_to_jint(video.margin_height)),
                    JValue::Int(clamp_u32_to_jint(video.margin_left)),
                    JValue::Int(clamp_u32_to_jint(video.margin_top)),
                    JValue::Int(clamp_u32_to_jint(video.dpi)),
                    JValue::Bool(video.h265),
                ],
            )?;
            Ok(())
        });
    }

    fn video_window(&self, log_name: &'static str, name: &JNIStr, available: u32) {
        self.invoke(log_name, |env, cb| {
            env.call_method(
                cb,
                name,
                jni_sig!((available: jint) -> void),
                &[JValue::Int(clamp_u32_to_jint(available))],
            )?;
            Ok(())
        });
    }

    fn frame_rejected(&self, log_name: &'static str, name: &JNIStr, reason: &VideoRejectReason) {
        self.invoke(log_name, |env, cb| {
            let is_error = matches!(reason, VideoRejectReason::WindowFull { .. });
            let jreason = JString::from_str(env, reason.to_string())?;
            env.call_method(
                cb,
                name,
                jni_sig!((is_error: jboolean, reason: JString) -> void),
                &[JValue::Bool(is_error), JValue::Object(&jreason)],
            )?;
            Ok(())
        });
    }
}

impl HostEvents for JniEvents {
    fn on_state_changed(&mut self, state: &str) {
        self.invoke("onStateChanged", |env, cb| {
            let jstate = JString::from_str(env, state)?;
            env.call_method(
                cb,
                jni_str!("onStateChanged"),
                jni_sig!((state: JString) -> void),
                &[JValue::Object(&jstate)],
            )?;
            Ok(())
        });
    }

    fn on_head_unit_info(
        &mut self,
        name: &str,
        model: &str,
        identity: &str,
        touch_width: u32,
        touch_height: u32,
    ) {
        self.invoke("onHeadUnitInfo", |env, cb| {
            let jname = JString::from_str(env, name)?;
            let jmodel = JString::from_str(env, model)?;
            let jidentity = JString::from_str(env, identity)?;
            env.call_method(
                cb,
                jni_str!("onHeadUnitInfo"),
                jni_sig!((name: JString, model: JString, identity: JString, touch_width: jint, touch_height: jint) -> void),
                &[
                    JValue::Object(&jname),
                    JValue::Object(&jmodel),
                    JValue::Object(&jidentity),
                    JValue::Int(clamp_u32_to_jint(touch_width)),
                    JValue::Int(clamp_u32_to_jint(touch_height)),
                ],
            )?;
            Ok(())
        });
    }

    fn on_touch(&mut self, touch: &TouchInput) {
        self.invoke("onTouch", |env, cb| {
            let packed = pack_pointers(&touch.pointers);
            let array = env.new_int_array(packed.len())?;
            array.set_region(env, 0, &packed)?;
            env.call_method(
                cb,
                jni_str!("onTouch"),
                jni_sig!((action: jint, action_index: jint, pointers: jint[]) -> void),
                &[
                    JValue::Int(touch.action.to_wire()),
                    JValue::Int(clamp_u32_to_jint(touch.action_index)),
                    JValue::Object(&array),
                ],
            )?;
            Ok(())
        });
    }

    fn on_key(&mut self, key: &KeyPress) {
        self.invoke("onKey", |env, cb| {
            env.call_method(
                cb,
                jni_str!("onKey"),
                jni_sig!((code: jint, down: jboolean, long_press: jboolean) -> void),
                &[
                    JValue::Int(clamp_u32_to_jint(key.code)),
                    JValue::Bool(key.down),
                    JValue::Bool(key.long_press),
                ],
            )?;
            Ok(())
        });
    }

    fn on_night_mode(&mut self, night: bool) {
        self.invoke("onNightMode", |env, cb| {
            env.call_method(
                cb,
                jni_str!("onNightMode"),
                jni_sig!((night: jboolean) -> void),
                &[JValue::Bool(night)],
            )?;
            Ok(())
        });
    }

    fn on_video_started(&mut self, video: &VideoStart) {
        self.video_started("onVideoStarted", jni_str!("onVideoStarted"), video);
    }

    fn on_keyframe_needed(&mut self) {
        self.signal("onKeyframeNeeded", jni_str!("onKeyframeNeeded"));
    }

    fn on_video_paused(&mut self) {
        self.signal("onVideoPaused", jni_str!("onVideoPaused"));
    }

    fn on_native_screen(&mut self, transient: bool) {
        self.invoke("onCarScreen", |env, cb| {
            env.call_method(
                cb,
                jni_str!("onCarScreen"),
                jni_sig!((transient: jboolean) -> void),
                &[JValue::Bool(transient)],
            )?;
            Ok(())
        });
    }

    fn on_video_window(&mut self, available: u32) {
        self.video_window("onVideoWindow", jni_str!("onVideoWindow"), available);
    }

    fn on_frame_rejected(&mut self, reason: &VideoRejectReason) {
        self.frame_rejected("onFrameRejected", jni_str!("onFrameRejected"), reason);
    }

    fn on_driver_display_started(&mut self, video: &VideoStart, covered: CoveredEdges) {
        self.invoke("onDriverDisplayCovered", |env, cb| {
            env.call_method(
                cb,
                jni_str!("onDriverDisplayCovered"),
                jni_sig!((left: jint, top: jint, right: jint, bottom: jint) -> void),
                &[
                    JValue::Int(clamp_u32_to_jint(covered.left)),
                    JValue::Int(clamp_u32_to_jint(covered.top)),
                    JValue::Int(clamp_u32_to_jint(covered.right)),
                    JValue::Int(clamp_u32_to_jint(covered.bottom)),
                ],
            )?;
            Ok(())
        });
        self.video_started(
            "onDriverDisplayStarted",
            jni_str!("onDriverDisplayStarted"),
            video,
        );
    }

    fn on_driver_display_keyframe_needed(&mut self) {
        self.signal(
            "onDriverDisplayKeyframeNeeded",
            jni_str!("onDriverDisplayKeyframeNeeded"),
        );
    }

    fn on_driver_display_paused(&mut self) {
        self.signal("onDriverDisplayPaused", jni_str!("onDriverDisplayPaused"));
    }

    fn on_driver_display_window(&mut self, available: u32) {
        self.video_window(
            "onDriverDisplayWindow",
            jni_str!("onDriverDisplayWindow"),
            available,
        );
    }

    fn on_driver_display_frame_rejected(&mut self, reason: &VideoRejectReason) {
        self.frame_rejected(
            "onDriverDisplayFrameRejected",
            jni_str!("onDriverDisplayFrameRejected"),
            reason,
        );
    }

    fn on_driver_display_unavailable(&mut self) {
        self.signal(
            "onDriverDisplayUnavailable",
            jni_str!("onDriverDisplayUnavailable"),
        );
    }

    fn on_closed(&mut self, end: SessionEnd, cause: &str) {
        self.invoke("onClosed", |env, cb| {
            let jcause = JString::from_str(env, cause)?;
            env.call_method(
                cb,
                jni_str!("onClosed"),
                jni_sig!((end: jint, cause: JString) -> void),
                &[JValue::Int(end.code()), JValue::Object(&jcause)],
            )?;
            Ok(())
        });
    }
}

fn prepare_jni_events<'caller>(
    env: &mut Env<'caller>,
    callback: &JObject<'caller>,
) -> Result<JniEvents, String> {
    if callback.is_null() {
        return Err("callback must not be null".to_owned());
    }
    let jvm = env
        .get_java_vm()
        .map_err(|err| format!("failed to obtain JavaVM: {err}"))?;
    let global_cb = env
        .new_global_ref(callback)
        .map_err(|err| format!("failed to create GlobalRef for callback: {err}"))?;
    Ok(JniEvents::new(jvm, global_cb))
}

/// The steering wheel keys to bind when Kotlin asks for them.
fn wheel_keycodes(wheel_keys: jboolean) -> Vec<u32> {
    if wheel_keys {
        aap_core::input::WHEEL_KEYCODES.to_vec()
    } else {
        Vec::new()
    }
}

/// The cars with settings of their own, from Kotlin: records separated by
/// U+001E, each a `0` or `1` for the steering wheel keys, another for the
/// driver display, and the car's identity. A record that isn't that is left
/// out.
fn car_options(records: &str) -> Vec<CarOptions> {
    let flag = |c: Option<char>| match c {
        Some('0') => Some(false),
        Some('1') => Some(true),
        _ => None,
    };
    records
        .split('\u{1e}')
        .filter_map(|record| {
            let mut chars = record.chars();
            let wheel_keys = flag(chars.next())?;
            let driver_display = flag(chars.next())?;
            Some(CarOptions {
                identity: chars.as_str().to_owned(),
                keycodes: wheel_keycodes(wheel_keys),
                driver_display,
            })
        })
        .collect()
}

fn rotation_hook() -> host::AuthRejectionHook {
    Box::new(|failed_index| {
        lock_identities().rotate_after_auth_rejection(failed_index);
    })
}

/// Initializes Rust logging to Android logcat (tag `"rustauto"`). Idempotent.
#[unsafe(no_mangle)]
pub extern "C" fn Java_ca_gureet_rustauto_RustAuto_nativeInit<'caller>(
    _unowned_env: EnvUnowned<'caller>,
    _this: JObject<'caller>,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        android_log::init_logging();
    }));
}

/// When the certificate imported as `label` expires, in seconds since the Unix
/// epoch, or `Long.MIN_VALUE` if nothing was imported under that name.
#[unsafe(no_mangle)]
pub extern "C" fn Java_ca_gureet_rustauto_RustAuto_nativeCertificateNotAfter<'caller>(
    mut unowned_env: EnvUnowned<'caller>,
    _this: JObject<'caller>,
    label: JString<'caller>,
) -> jlong {
    catch_unwind(AssertUnwindSafe(|| {
        let outcome = unowned_env.with_env(|env| -> Result<jlong, JniError> {
            let label = label.try_to_string(env)?;
            Ok(lock_identities().not_after(&label).unwrap_or(jlong::MIN))
        });
        match outcome.into_outcome() {
            jni::Outcome::Ok(seconds) => seconds,
            jni::Outcome::Err(err) => {
                tracing::error!(error = %err, "JNI error in nativeCertificateNotAfter");
                jlong::MIN
            }
            jni::Outcome::Panic(_) => {
                tracing::error!("panic caught in nativeCertificateNotAfter");
                jlong::MIN
            }
        }
    }))
    .unwrap_or(jlong::MIN)
}

/// Imports and validates a PEM certificate chain and private key.
///
/// Returns `null` on success or a human-readable error message on failure.
#[unsafe(no_mangle)]
pub extern "C" fn Java_ca_gureet_rustauto_RustAuto_nativeImportIdentity<'caller>(
    mut unowned_env: EnvUnowned<'caller>,
    _this: JObject<'caller>,
    cert: JByteArray<'caller>,
    key: JByteArray<'caller>,
    label: JString<'caller>,
) -> JString<'caller> {
    catch_unwind(AssertUnwindSafe(|| {
        let outcome = unowned_env.with_env(|env| -> Result<JString<'caller>, JniError> {
            let cert_bytes = match env.convert_byte_array(&cert) {
                Ok(bytes) => bytes,
                Err(err) => {
                    return JString::from_str(
                        env,
                        format!("failed to read certificate bytes: {err}"),
                    );
                }
            };
            let key_bytes = match env.convert_byte_array(&key) {
                Ok(bytes) => bytes,
                Err(err) => {
                    return JString::from_str(
                        env,
                        format!("failed to read private key bytes: {err}"),
                    );
                }
            };
            let label_str = if label.is_null() {
                "phone".to_owned()
            } else {
                match label.try_to_string(env) {
                    Ok(s) if !s.is_empty() => s,
                    Ok(_) => "phone".to_owned(),
                    Err(err) => {
                        return JString::from_str(env, format!("invalid label string: {err}"));
                    }
                }
            };

            // Catch a panic here, while `env` is still usable, so it is reported
            // as an error. Letting it reach the outer handler would return null,
            // which Kotlin reads as a successful import.
            let import_res = catch_unwind(AssertUnwindSafe(|| {
                lock_identities().import_pem(&cert_bytes, &key_bytes, label_str)
            }));
            match import_res {
                Ok(Ok(_)) => Ok(JString::null()),
                Ok(Err(err)) => JString::from_str(env, err.to_string()),
                Err(_) => {
                    tracing::error!("panic caught while importing identity");
                    JString::from_str(env, "internal error while importing certificate")
                }
            }
        });

        outcome.resolve::<jni::errors::LogErrorAndDefault>()
    }))
    .unwrap_or_else(|_| {
        tracing::error!("panic caught in nativeImportIdentity");
        JString::null()
    })
}

/// Waits for Google's Desktop Head Unit on the abstract socket
/// [`desk::DESK_SOCKET_NAME`], which only `adb` can connect to, and runs an AAP
/// session with it.
///
/// Returns a non-zero session handle on success or `0` on failure.
#[unsafe(no_mangle)]
pub extern "C" fn Java_ca_gureet_rustauto_RustAuto_nativeStartDesk<'caller>(
    mut unowned_env: EnvUnowned<'caller>,
    _this: JObject<'caller>,
    wheel_keys: jboolean,
    driver_display: jboolean,
    cars: JString<'caller>,
    callback: JObject<'caller>,
) -> jlong {
    catch_unwind(AssertUnwindSafe(|| {
        #[cfg(not(any(target_os = "linux", target_os = "android")))]
        {
            let _ = (&mut unowned_env, &callback, wheel_keys, driver_display, &cars);
            tracing::error!("nativeStartDesk is only supported on Linux and Android");
            return 0;
        }

        #[cfg(any(target_os = "linux", target_os = "android"))]
        {
            let outcome = unowned_env.with_env(|env| -> Result<jlong, JniError> {
                let events = match prepare_jni_events(env, &callback) {
                    Ok(events) => events,
                    Err(err) => {
                        tracing::error!(error = %err, "nativeStartDesk invalid callback");
                        return Ok(0);
                    }
                };

                let (identities, identity_index) = match lock_identities().snapshot_for_session() {
                    Ok(snap) => snap,
                    Err(err) => {
                        tracing::error!(error = %err, "nativeStartDesk failed");
                        return Ok(0);
                    }
                };

                let cars = match cars.try_to_string(env) {
                    Ok(records) => car_options(&records),
                    Err(err) => {
                        tracing::error!(error = %err, "nativeStartDesk: can't read the cars' settings");
                        Vec::new()
                    }
                };

                let config = SessionConfig {
                    identity_index,
                    keycodes: wheel_keycodes(wheel_keys),
                    driver_display,
                    car_options: cars,
                    ..host_config()
                };

                let listener =
                    match desk::DeskListener::bind(desk::DESK_SOCKET_NAME, &desk::ADB_UIDS) {
                        Ok(listener) => listener,
                        Err(err) => {
                            tracing::error!(error = %err, "desk mode: can't listen for adb");
                            return Ok(0);
                        }
                    };
                match SessionHost::start_desk(
                    listener,
                    identities,
                    config,
                    events,
                    Some(rotation_hook()),
                ) {
                    Ok(host) => Ok(host_to_handle(host)),
                    Err(err) => {
                        tracing::error!(error = %err, "nativeStartDesk failed");
                        Ok(0)
                    }
                }
            });

            outcome.resolve::<jni::errors::LogErrorAndDefault>()
        }
    }))
    .unwrap_or_else(|_| {
        tracing::error!("panic caught in nativeStartDesk");
        0
    })
}

/// Takes ownership of a detached USB accessory `fd` (from
/// `ParcelFileDescriptor.detachFd()`) and keeps the connection for
/// `nativeStartUsb`, in place of the one before.
///
/// Always closes `fd` exactly once, when the accessory is unplugged.
#[unsafe(no_mangle)]
pub extern "C" fn Java_ca_gureet_rustauto_RustAuto_nativeOpenUsb<'caller>(
    _unowned_env: EnvUnowned<'caller>,
    _this: JObject<'caller>,
    fd: jint,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if fd < 0 {
            tracing::error!(fd, "nativeOpenUsb called with negative fd");
            return;
        }

        #[cfg(not(unix))]
        tracing::error!("nativeOpenUsb is only supported on Unix/Android targets");

        #[cfg(unix)]
        {
            // SAFETY: Kotlin obtained `fd` from `ParcelFileDescriptor.detachFd()`
            // on the original descriptor, transferring sole ownership to Rust.
            let owned_fd = unsafe { OwnedFd::from_raw_fd(fd) };
            match UsbLink::new(owned_fd) {
                Ok(link) => *lock_usb() = Some(link),
                Err(err) => tracing::error!(%err, "failed to open the USB connection: {err}"),
            }
        }
    }));
}

/// Whether the accessory of the last `nativeOpenUsb` is still plugged in, as
/// far as reading it has shown.
#[unsafe(no_mangle)]
pub extern "C" fn Java_ca_gureet_rustauto_RustAuto_nativeIsUsbOpen<'caller>(
    _unowned_env: EnvUnowned<'caller>,
    _this: JObject<'caller>,
) -> jboolean {
    catch_unwind(AssertUnwindSafe(|| {
        #[cfg(not(unix))]
        return false;

        #[cfg(unix)]
        lock_usb().as_ref().is_some_and(UsbLink::is_alive)
    }))
    .unwrap_or(false)
}

/// Runs an AAP session on the connection of `nativeOpenUsb`. If one ran on it
/// before, this one waits for the head unit to start over.
///
/// Returns a non-zero handle on success or `0` on failure. Either way the
/// connection stays open.
#[unsafe(no_mangle)]
pub extern "C" fn Java_ca_gureet_rustauto_RustAuto_nativeStartUsb<'caller>(
    mut unowned_env: EnvUnowned<'caller>,
    _this: JObject<'caller>,
    wheel_keys: jboolean,
    driver_display: jboolean,
    cars: JString<'caller>,
    callback: JObject<'caller>,
) -> jlong {
    catch_unwind(AssertUnwindSafe(|| {
        #[cfg(not(unix))]
        {
            let _ = (&mut unowned_env, &callback, wheel_keys, driver_display, &cars);
            tracing::error!("nativeStartUsb is only supported on Unix/Android targets");
            return 0;
        }

        #[cfg(unix)]
        {
            let outcome = unowned_env.with_env(|env| -> Result<jlong, JniError> {
                let events = match prepare_jni_events(env, &callback) {
                    Ok(events) => events,
                    Err(err) => {
                        tracing::error!(error = %err, "nativeStartUsb invalid callback");
                        return Ok(0);
                    }
                };

                let (identities, identity_index) = match lock_identities().snapshot_for_session() {
                    Ok(snap) => snap,
                    Err(err) => {
                        tracing::error!(error = %err, "nativeStartUsb failed");
                        return Ok(0);
                    }
                };

                let cars = match cars.try_to_string(env) {
                    Ok(records) => car_options(&records),
                    Err(err) => {
                        tracing::error!(error = %err, "nativeStartUsb: can't read the cars' settings");
                        Vec::new()
                    }
                };

                let config = SessionConfig {
                    identity_index,
                    keycodes: wheel_keycodes(wheel_keys),
                    driver_display,
                    car_options: cars,
                    ..host_config()
                };

                let usb = lock_usb();
                let Some(link) = usb.as_ref() else {
                    tracing::error!("nativeStartUsb called before nativeOpenUsb");
                    return Ok(0);
                };
                match SessionHost::start_usb(
                    link,
                    identities,
                    config,
                    events,
                    Some(rotation_hook()),
                ) {
                    Ok(host) => Ok(host_to_handle(host)),
                    Err(err) => {
                        tracing::error!(error = %err, "nativeStartUsb failed");
                        Ok(0)
                    }
                }
            });

            outcome.resolve::<jni::errors::LogErrorAndDefault>()
        }
    }))
    .unwrap_or_else(|_| {
        tracing::error!("panic caught in nativeStartUsb");
        0
    })
}

/// Copies one encoded H.264 access unit (or codec config) once out of a direct
/// `ByteBuffer` and queues it onto the running session, for the main screen or
/// the driver display.
///
/// Returns `0` on success, `1` if the session is closed (or handle is `0`), or
/// `2` if the buffer or `(offset, size)` bounds are invalid.
#[unsafe(no_mangle)]
pub extern "C" fn Java_ca_gureet_rustauto_RustAuto_nativeSubmitVideo<'caller>(
    mut unowned_env: EnvUnowned<'caller>,
    _this: JObject<'caller>,
    handle: jlong,
    driver_display: jboolean,
    buffer: JByteBuffer<'caller>,
    offset: jint,
    size: jint,
    pts_us: jlong,
    codec_config: jboolean,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(ptr) = handle_to_ptr(handle) else {
            return SUBMIT_ERR_CLOSED;
        };

        let outcome = unowned_env.with_env(|env| -> Result<jint, JniError> {
            let Ok(offset_usize) = usize::try_from(offset) else {
                tracing::warn!(offset, "nativeSubmitVideo rejected negative offset");
                return Ok(SUBMIT_ERR_INVALID_ARG);
            };
            let Ok(size_usize) = usize::try_from(size) else {
                tracing::warn!(size, "nativeSubmitVideo rejected negative size");
                return Ok(SUBMIT_ERR_INVALID_ARG);
            };

            let Ok(buf_ptr) = env.get_direct_buffer_address(&buffer) else {
                tracing::warn!("nativeSubmitVideo requires a non-null direct ByteBuffer");
                return Ok(SUBMIT_ERR_INVALID_ARG);
            };
            let Ok(capacity) = env.get_direct_buffer_capacity(&buffer) else {
                tracing::warn!("nativeSubmitVideo failed to query direct ByteBuffer capacity");
                return Ok(SUBMIT_ERR_INVALID_ARG);
            };
            let Some(end) = offset_usize.checked_add(size_usize) else {
                tracing::warn!(
                    offset = offset_usize,
                    size = size_usize,
                    "nativeSubmitVideo offset + size overflowed"
                );
                return Ok(SUBMIT_ERR_INVALID_ARG);
            };
            if end > capacity {
                tracing::warn!(
                    offset = offset_usize,
                    size = size_usize,
                    capacity,
                    "nativeSubmitVideo slice out of direct ByteBuffer bounds"
                );
                return Ok(SUBMIT_ERR_INVALID_ARG);
            }

            // Copy the encoded access unit once inside the JNI call (AGENTS.md rule 9).
            let data = if size_usize == 0 {
                Bytes::new()
            } else {
                // SAFETY: `buf_ptr` is non-null and valid for `capacity` bytes
                // while `buffer` is live in this JNI frame, and we verified
                // `offset_usize + size_usize <= capacity`.
                let slice =
                    unsafe { std::slice::from_raw_parts(buf_ptr.add(offset_usize), size_usize) };
                Bytes::copy_from_slice(slice)
            };

            let timestamp_us = u64::try_from(pts_us).unwrap_or(0);
            let is_codec_config: bool = codec_config;

            // SAFETY: Caller guarantees `handle` is live and not concurrently
            // freed by `nativeRelease`. `SessionHost::submit_video` takes
            // `&self` and is thread-safe.
            let host = unsafe { &*ptr };
            let result = if driver_display {
                host.submit_driver_display(data, timestamp_us, is_codec_config)
            } else {
                host.submit_video(data, timestamp_us, is_codec_config)
            };
            match result {
                Ok(()) => Ok(SUBMIT_OK),
                Err(_) => Ok(SUBMIT_ERR_CLOSED),
            }
        });

        match outcome.into_outcome() {
            jni::Outcome::Ok(code) => code,
            jni::Outcome::Err(err) => {
                tracing::error!(error = %err, "JNI error in nativeSubmitVideo");
                SUBMIT_ERR_INVALID_ARG
            }
            jni::Outcome::Panic(_) => {
                tracing::error!("panic caught in nativeSubmitVideo");
                SUBMIT_ERR_CLOSED
            }
        }
    }))
    .unwrap_or_else(|_| {
        tracing::error!("outer panic caught in nativeSubmitVideo");
        SUBMIT_ERR_CLOSED
    })
}

/// Triggers graceful local shutdown on a live session handle. Non-blocking.
#[unsafe(no_mangle)]
pub extern "C" fn Java_ca_gureet_rustauto_RustAuto_nativeStop<'caller>(
    _unowned_env: EnvUnowned<'caller>,
    _this: JObject<'caller>,
    handle: jlong,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if let Some(ptr) = handle_to_ptr(handle) {
            // SAFETY: Caller guarantees `handle` is live and not concurrently
            // freed by `nativeRelease`. `SessionHost::stop` takes `&self`.
            let host = unsafe { &*ptr };
            host.stop();
        }
    }));
}

/// Tells the head unit whether the phone navigates (`claimed`), and whether a
/// route is running. Non-blocking; before the session is ready it's kept until
/// then.
#[unsafe(no_mangle)]
pub extern "C" fn Java_ca_gureet_rustauto_RustAuto_nativeSetNavigation<'caller>(
    _unowned_env: EnvUnowned<'caller>,
    _this: JObject<'caller>,
    handle: jlong,
    claimed: jboolean,
    route: jboolean,
) {
    let claim = match (claimed, route) {
        (false, _) => NavigationClaim::None,
        (true, false) => NavigationClaim::Focus,
        (true, true) => NavigationClaim::Route,
    };
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if let Some(ptr) = handle_to_ptr(handle) {
            // SAFETY: Caller guarantees `handle` is live and not concurrently
            // freed by `nativeRelease`. `SessionHost::set_navigation` takes `&self`.
            let host = unsafe { &*ptr };
            if host.set_navigation(claim).is_err() {
                tracing::debug!("navigation change ignored: session closed");
            }
        }
    }));
}

/// Tells the head unit the next turn and how far it is; a negative number or
/// an empty road is a value that isn't known. Non-blocking; it's sent while a route is claimed.
#[unsafe(no_mangle)]
pub extern "C" fn Java_ca_gureet_rustauto_RustAuto_nativeSetTurn<'caller>(
    mut unowned_env: EnvUnowned<'caller>,
    _this: JObject<'caller>,
    handle: jlong,
    maneuver: jint,
    exit_number: jint,
    exit_angle: jint,
    road: JString<'caller>,
    cue: JString<'caller>,
    current_road: JString<'caller>,
    meters: jint,
    display_value: JString<'caller>,
    display_unit: jint,
    seconds: jlong,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        let outcome = unowned_env.with_env(|env| -> Result<(), JniError> {
            let turn = Turn {
                maneuver: u32::try_from(maneuver).unwrap_or_default(),
                exit_number: u32::try_from(exit_number).ok(),
                exit_angle: u32::try_from(exit_angle).ok(),
                road: road.try_to_string(env)?,
                cue: cue.try_to_string(env)?,
                current_road: Some(current_road.try_to_string(env)?).filter(|r| !r.is_empty()),
            };
            let distance = TurnDistance {
                distance: Distance {
                    meters: u32::try_from(meters).unwrap_or_default(),
                    display_value: display_value.try_to_string(env)?,
                    display_unit: u32::try_from(display_unit).unwrap_or_default(),
                },
                seconds: u64::try_from(seconds).ok(),
            };
            set_turn(handle, Some((turn, distance)));
            Ok(())
        });
        outcome.resolve::<jni::errors::LogErrorAndDefault>();
    }));
}

/// Sets the end of the route, which goes to the head unit with the next turn.
/// A negative number or an empty text is a value that isn't known.
/// Non-blocking.
#[unsafe(no_mangle)]
pub extern "C" fn Java_ca_gureet_rustauto_RustAuto_nativeSetArrival<'caller>(
    mut unowned_env: EnvUnowned<'caller>,
    _this: JObject<'caller>,
    handle: jlong,
    place: JString<'caller>,
    meters: jint,
    display_value: JString<'caller>,
    display_unit: jint,
    seconds: jlong,
    clock: JString<'caller>,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        let outcome = unowned_env.with_env(|env| -> Result<(), JniError> {
            let display_value = display_value.try_to_string(env)?;
            let arrival = Arrival {
                place: place.try_to_string(env)?,
                distance: u32::try_from(meters).ok().map(|meters| Distance {
                    meters,
                    display_value,
                    display_unit: u32::try_from(display_unit).unwrap_or_default(),
                }),
                seconds: u64::try_from(seconds).ok(),
                clock: Some(clock.try_to_string(env)?).filter(|c| !c.is_empty()),
            };
            set_arrival(handle, Some(arrival));
            Ok(())
        });
        outcome.resolve::<jni::errors::LogErrorAndDefault>();
    }));
}

/// The end of the route isn't known. Non-blocking.
#[unsafe(no_mangle)]
pub extern "C" fn Java_ca_gureet_rustauto_RustAuto_nativeClearArrival<'caller>(
    _unowned_env: EnvUnowned<'caller>,
    _this: JObject<'caller>,
    handle: jlong,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| set_arrival(handle, None)));
}

fn set_arrival(handle: jlong, arrival: Option<Arrival>) {
    if let Some(ptr) = handle_to_ptr(handle) {
        // SAFETY: Caller guarantees `handle` is live and not concurrently
        // freed by `nativeRelease`. `SessionHost::set_arrival` takes `&self`.
        let host = unsafe { &*ptr };
        if host.set_arrival(arrival).is_err() {
            tracing::debug!("arrival ignored: session closed");
        }
    }
}

/// Tells the head unit that there's no turn to show. Non-blocking.
#[unsafe(no_mangle)]
pub extern "C" fn Java_ca_gureet_rustauto_RustAuto_nativeClearTurn<'caller>(
    _unowned_env: EnvUnowned<'caller>,
    _this: JObject<'caller>,
    handle: jlong,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| set_turn(handle, None)));
}

fn set_turn(handle: jlong, turn: Option<(Turn, TurnDistance)>) {
    if let Some(ptr) = handle_to_ptr(handle) {
        // SAFETY: Caller guarantees `handle` is live and not concurrently
        // freed by `nativeRelease`. `SessionHost::set_turn` takes `&self`.
        let host = unsafe { &*ptr };
        if host.set_turn(turn).is_err() {
            tracing::debug!("turn ignored: session closed");
        }
    }
}

/// Asks the head unit to show its own screen instead of rustauto's.
/// Non-blocking; ignored unless video is streaming.
#[unsafe(no_mangle)]
pub extern "C" fn Java_ca_gureet_rustauto_RustAuto_nativeExitToCar<'caller>(
    _unowned_env: EnvUnowned<'caller>,
    _this: JObject<'caller>,
    handle: jlong,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if let Some(ptr) = handle_to_ptr(handle) {
            // SAFETY: Caller guarantees `handle` is live and not concurrently
            // freed by `nativeRelease`. `SessionHost::exit_to_native` takes `&self`.
            let host = unsafe { &*ptr };
            if host.exit_to_native().is_err() {
                tracing::debug!("exit to the car's screen ignored: session closed");
            }
        }
    }));
}

/// Asks the head unit to show rustauto again instead of its own screen.
/// Non-blocking; ignored unless video is waiting for the screen.
#[unsafe(no_mangle)]
pub extern "C" fn Java_ca_gureet_rustauto_RustAuto_nativeReturnFromCar<'caller>(
    _unowned_env: EnvUnowned<'caller>,
    _this: JObject<'caller>,
    handle: jlong,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if let Some(ptr) = handle_to_ptr(handle) {
            // SAFETY: Caller guarantees `handle` is live and not concurrently
            // freed by `nativeRelease`. `SessionHost::return_from_native`
            // takes `&self`.
            let host = unsafe { &*ptr };
            if host.return_from_native().is_err() {
                tracing::debug!("asking for the car's screen ignored: session closed");
            }
        }
    }));
}

/// Gets the picture back on a car screen that's stuck: restarts the video
/// stream, or asks for the screen while the head unit is showing its own. The
/// session stays connected. Non-blocking.
#[unsafe(no_mangle)]
pub extern "C" fn Java_ca_gureet_rustauto_RustAuto_nativeRestartVideo<'caller>(
    _unowned_env: EnvUnowned<'caller>,
    _this: JObject<'caller>,
    handle: jlong,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if let Some(ptr) = handle_to_ptr(handle) {
            // SAFETY: Caller guarantees `handle` is live and not concurrently
            // freed by `nativeRelease`. `SessionHost::restart_video` takes `&self`.
            let host = unsafe { &*ptr };
            if host.restart_video().is_err() {
                tracing::debug!("picture restart ignored: session closed");
            }
        }
    }));
}

/// Restarts one video stream because the phone's encoder for it failed.
/// Ignored while the head unit shows its own screen. Non-blocking.
#[unsafe(no_mangle)]
pub extern "C" fn Java_ca_gureet_rustauto_RustAuto_nativeRecoverVideo<'caller>(
    _unowned_env: EnvUnowned<'caller>,
    _this: JObject<'caller>,
    handle: jlong,
    driver_display: jboolean,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if let Some(ptr) = handle_to_ptr(handle) {
            // SAFETY: Caller guarantees `handle` is live and not concurrently
            // freed by `nativeRelease`. Both methods take `&self`.
            let host = unsafe { &*ptr };
            let result = if driver_display {
                host.recover_driver_display()
            } else {
                host.recover_video()
            };
            if result.is_err() {
                tracing::debug!("picture recovery ignored: session closed");
            }
        }
    }));
}

/// Frees a [`SessionHost`] handle allocated by `nativeStartDesk` or
/// `nativeStartUsb` exactly once.
///
/// Caller must ensure no concurrent `nativeSubmitVideo` or `nativeStop` calls
/// are in flight for `handle`, and must never use `handle` again afterwards.
#[unsafe(no_mangle)]
pub extern "C" fn Java_ca_gureet_rustauto_RustAuto_nativeRelease<'caller>(
    _unowned_env: EnvUnowned<'caller>,
    _this: JObject<'caller>,
    handle: jlong,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if let Some(ptr) = handle_to_ptr(handle) {
            // SAFETY: `ptr` was returned by `host_to_handle` (`Box::into_raw`),
            // and the caller guarantees exclusive ownership for this single
            // release call.
            let host = unsafe { Box::from_raw(ptr) };
            drop(host);
        }
    }));
}

#[cfg(test)]
mod car_options_tests {
    use super::car_options;

    #[test]
    fn reads_each_car_and_leaves_out_what_it_cant() {
        let cars = car_options("10a|b|2\u{1e}01c\u{1e}x1d\u{1e}");
        assert_eq!(cars.len(), 2);
        assert_eq!(cars[0].identity, "a|b|2");
        assert!(!cars[0].keycodes.is_empty());
        assert!(!cars[0].driver_display);
        assert_eq!(cars[1].identity, "c");
        assert!(cars[1].keycodes.is_empty());
        assert!(cars[1].driver_display);
        assert!(car_options("").is_empty());
    }
}
