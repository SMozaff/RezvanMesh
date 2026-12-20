use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jboolean, jbyteArray, jint, jlong};
use jni::JNIEnv;
use parking_lot::{Mutex, RwLock};
use std::collections::HashMap;
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, LazyLock};

mod action;
mod contact_qr;
mod emergency;
mod engine;
mod managed_channel;
mod persistence;
mod power;
mod relay_queue;
mod room_journal;
mod routing;
mod session;
mod voice_broadcast;

use engine::MeshEngine;

/// Live engine instances, keyed by the opaque handle handed to Kotlin.
///
/// The JNI layer is called from several Kotlin coroutines (the service's
/// `serviceScope`, the periodic tick job, the Bluetooth callback threads) that
/// can all be inside a native call at the same time. Two problems follow from
/// that, and this registry fixes both:
///
/// 1. **Data race** — every JNI entry point needs `&mut MeshEngine`, which Rust
///    only hands out once. Each engine lives behind its own `Mutex`, and every
///    entry point locks it for the duration of the call.
/// 2. **Use-after-free on destroy** — `nativeDestroy` must be able to tear the
///    engine down while another thread is still inside a call. Holding the
///    engine in an `Arc` means a thread that already resolved the handle keeps
///    the engine alive; removal from the registry only drops *our* reference.
///    A resolved handle is always valid for the duration of the call, and once
///    the handle is removed, subsequent lookups return `None` instead of
///    dereferencing a freed pointer.
///
/// Holding a `jlong` and passing it back is therefore safe in both directions;
/// what must never happen is using a handle that was never issued, or one that
/// has already been destroyed. Both are handled here by `EngineRegistry::get`.
struct EngineRegistry {
    engines: RwLock<HashMap<jlong, Arc<Mutex<MeshEngine>>>>,
    next_handle: AtomicI64,
}

static REGISTRY: LazyLock<EngineRegistry> = LazyLock::new(|| EngineRegistry {
    engines: RwLock::new(HashMap::new()),
    next_handle: AtomicI64::new(1),
});

impl EngineRegistry {
    /// Resolve a Kotlin-held handle to a live engine, or `None` if the handle
    /// is zero, was never issued, or has already been destroyed.
    fn get(&self, handle: jlong) -> Option<Arc<Mutex<MeshEngine>>> {
        if handle == 0 {
            return None;
        }
        self.engines.read().get(&handle).cloned()
    }

    fn insert(&self, engine: MeshEngine) -> jlong {
        let mut next = self.next_handle.fetch_add(1, Ordering::Relaxed);
        // jlong is i64; the counter is monotonic so overflow is unreachable in
        // practice, but skip 0 (the sentinel Kotlin uses for "no engine") and
        // clamp back into range rather than wrapping onto a live handle.
        if next <= 0 {
            next = self.next_handle.fetch_add(1, Ordering::Relaxed).max(1);
        }
        let handle = next as jlong;
        self.engines
            .write()
            .insert(handle, Arc::new(Mutex::new(engine)));
        handle
    }

    /// Drop our reference to the engine. Any in-flight call that already
    /// resolved this handle keeps it alive until it finishes; new calls get
    /// `None`.
    fn remove(&self, handle: jlong) {
        if handle == 0 {
            return;
        }
        self.engines.write().remove(&handle);
    }
}

/// Resolve `handle` and run `f` against the locked engine.
///
/// Returns `None` (without calling `f`) when the handle is dead, so every
/// caller can distinguish "engine destroyed" from "engine returned nothing".
/// Native array marshalling happens *before* this call where relevant, so a
/// JNI exception is raised on a bad argument even if the engine is already
/// gone.
fn with_engine<F, R>(handle: jlong, f: F) -> Option<R>
where
    F: FnOnce(&mut MeshEngine) -> R,
{
    let engine = REGISTRY.get(handle)?;
    let mut guard = engine.lock();
    Some(f(&mut guard))
}

fn jbytearray_to_vec(env: &mut JNIEnv, array: &JByteArray) -> Result<Vec<u8>, String> {
    let size = env.get_array_length(array).map_err(|e| e.to_string())? as usize;
    let mut buf = vec![0u8; size];
    // JNI get_byte_array_region expects &mut [i8]; transmute the Vec<u8> buffer
    let buf_slice = unsafe { std::slice::from_raw_parts_mut(buf.as_mut_ptr() as *mut i8, size) };
    env.get_byte_array_region(array, 0, buf_slice)
        .map_err(|e| e.to_string())?;
    Ok(buf)
}

fn jbytearray_to_array<const N: usize>(
    env: &mut JNIEnv,
    array: &JByteArray,
) -> Result<[u8; N], String> {
    let bytes = jbytearray_to_vec(env, array)?;
    if bytes.len() != N {
        return Err(format!("expected {} bytes, got {}", N, bytes.len()));
    }
    let mut arr = [0u8; N];
    arr.copy_from_slice(&bytes);
    Ok(arr)
}

fn vec_to_jbytearray(env: &mut JNIEnv, data: &[u8]) -> Result<jbyteArray, String> {
    let arr = env.byte_array_from_slice(data).map_err(|e| e.to_string())?;
    Ok(arr.into_raw())
}

#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeInit(
    mut env: JNIEnv,
    _class: JClass,
    seed: JByteArray,
    storage_path: JString,
) -> jlong {
    let seed_array = match jbytearray_to_array::<32>(&mut env, &seed) {
        Ok(s) => s,
        Err(e) => {
            let _ = env.throw_new("java/lang/IllegalArgumentException", e);
            return 0;
        }
    };

    let storage_dir: Option<String> = if storage_path.is_null() {
        None
    } else {
        env.get_string(&storage_path).ok().map(|s| s.into())
    };

    // Real identity/signing provider (seed-derived Ed25519/X25519).
    // Message encryption is handled separately by vodozemac inside SessionManager.
    let crypto = Box::new(rezvan_crypto::SodiumCryptoProvider);
    let mut engine = MeshEngine::new(&seed_array, crypto);

    // Never overwrite an unreadable authenticated state with fresh keys.
    // Recovery requires an explicit local reset or restoration of a backup.
    if let Some(dir) = storage_dir.as_deref() {
        let path = persistence::state_path(dir);
        match persistence::load(&path, &seed_array) {
            Ok(Some(state)) => {
                if let Err(e) = engine.import_state(state) {
                    log::error!("mesh state restore failed: {e}");
                    return 0;
                }
            }
            Ok(None) => {}
            Err(e) => {
                log::error!("mesh state unavailable: {e}");
                return 0;
            }
        }
    }

    engine.invalidate_live_routes();
    REGISTRY.insert(engine)
}

/// Persist the engine's current state to the directory Android passed to
/// `nativeInit`.
///
/// Called periodically (not just on shutdown) because Android gives no
/// reliable "the process is about to die" signal -- a service killed under
/// memory pressure never runs `onDestroy`, so a save that only happens there
/// would lose everything exactly when it matters most.
#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeSaveState(
    mut env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
    storage_path: JString,
    seed: JByteArray,
) -> jboolean {
    let Ok(seed_array) = jbytearray_to_array::<32>(&mut env, &seed) else {
        return 0;
    };
    let Ok(dir) = env.get_string(&storage_path) else {
        return 0;
    };
    let dir: String = dir.into();

    // Hold the engine lock through the complete atomic write. Concurrent
    // periodic saves and send/ACK checkpoints must not publish older snapshots
    // after a newer ratchet or sequence has been committed.
    with_engine(core_ptr, |engine| {
        let state = match engine.export_state() {
            Ok(state) => state,
            Err(e) => {
                log::warn!("could not export mesh engine state: {e}");
                return 0;
            }
        };
        match persistence::save(&persistence::state_path(&dir), &seed_array, &state) {
            Ok(()) => 1,
            Err(e) => {
                log::warn!("could not save mesh engine state: {e}");
                0
            }
        }
    })
    .unwrap_or(0)
}

#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeProcessIncoming(
    mut env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
    packet: JByteArray,
    rssi: jint,
    timestamp_us: jlong,
) -> jbyteArray {
    let bytes = match jbytearray_to_vec(&mut env, &packet) {
        Ok(b) => b,
        Err(e) => {
            let _ = env.throw_new("java/lang/IllegalArgumentException", e);
            return std::ptr::null_mut();
        }
    };

    let all_actions = match with_engine(core_ptr, |engine| {
        engine.process_incoming_durable(&bytes, rssi, timestamp_us as u64)
    }) {
        Some(actions) => actions,
        None => return std::ptr::null_mut(),
    };

    if all_actions.is_empty() {
        return std::ptr::null_mut();
    }

    let serialized = action::serialize_actions(&all_actions);
    vec_to_jbytearray(&mut env, &serialized).unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeTick(
    mut env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
) -> jbyteArray {
    let actions = match with_engine(core_ptr, |engine| engine.tick()) {
        Some(actions) => actions,
        None => return std::ptr::null_mut(),
    };

    if actions.is_empty() {
        return std::ptr::null_mut();
    }

    let serialized = action::serialize_actions(&actions);
    vec_to_jbytearray(&mut env, &serialized).unwrap_or(std::ptr::null_mut())
}

/// Production clock source: Android elapsedRealtime includes device sleep.
#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeTickElapsed(
    mut env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
    elapsed_ms: jlong,
) -> jbyteArray {
    if elapsed_ms < 0 {
        return std::ptr::null_mut();
    }
    let Some(actions) = with_engine(core_ptr, |engine| engine.tick_elapsed(elapsed_ms as u64))
    else {
        return std::ptr::null_mut();
    };
    if actions.is_empty() {
        return std::ptr::null_mut();
    }
    let serialized = action::serialize_actions(&actions);
    vec_to_jbytearray(&mut env, &serialized).unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeAdvanceElapsed(
    _env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
    elapsed_ms: jlong,
) {
    if elapsed_ms >= 0 {
        with_engine(core_ptr, |engine| engine.advance_elapsed(elapsed_ms as u64));
    }
}

#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeGetResourceSnapshot(
    mut env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
) -> jbyteArray {
    let Some(snapshot) = with_engine(core_ptr, |engine| engine.resource_snapshot()) else {
        return std::ptr::null_mut();
    };
    vec_to_jbytearray(&mut env, &snapshot).unwrap_or(std::ptr::null_mut())
}

/// Return only buffered relay actions so Android can checkpoint before dispatch.
#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeDrainRelayQueue(
    mut env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
) -> jbyteArray {
    let Some(actions) = with_engine(core_ptr, |engine| {
        let mut actions = engine.drain_relay_queue();
        actions.extend(engine.drain_channel_sync());
        actions.extend(engine.drain_emergency_receipts());
        actions
    }) else {
        return std::ptr::null_mut();
    };
    if actions.is_empty() {
        return std::ptr::null_mut();
    }
    vec_to_jbytearray(&mut env, &action::serialize_actions(&actions))
        .unwrap_or(std::ptr::null_mut())
}

/// During severe local congestion, keep durable regular entries untouched
/// while still allowing the emergency receipt scheduler to use reserved space.
#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeDrainRelayQueueAdaptive(
    mut env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
    regular_allowed: jboolean,
) -> jbyteArray {
    let Some(actions) = with_engine(core_ptr, |engine| {
        let mut actions = engine.drain_emergency_receipts();
        if regular_allowed != 0 {
            actions.extend(engine.drain_relay_queue());
            actions.extend(engine.drain_channel_sync());
        }
        actions
    }) else {
        return std::ptr::null_mut();
    };
    if actions.is_empty() {
        return std::ptr::null_mut();
    }
    vec_to_jbytearray(&mut env, &action::serialize_actions(&actions))
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeDrainRelayQueueWithBackpressure(
    mut env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
    regular_allowed: jboolean,
    blocked_hops: JByteArray,
) -> jbyteArray {
    let bytes = match jbytearray_to_vec(&mut env, &blocked_hops) {
        Ok(bytes) if bytes.len() <= 2048 && bytes.len().is_multiple_of(8) => bytes,
        _ => return std::ptr::null_mut(),
    };
    let (blocked, _) = bytes.as_chunks::<8>();
    let Some(actions) = with_engine(core_ptr, |engine| {
        let mut actions = engine.drain_emergency_receipts();
        if regular_allowed != 0 {
            actions.extend(engine.drain_relay_queue_excluding(blocked));
            actions.extend(engine.drain_channel_sync_excluding(blocked));
        }
        actions
    }) else {
        return std::ptr::null_mut();
    };
    if actions.is_empty() {
        return std::ptr::null_mut();
    }
    vec_to_jbytearray(&mut env, &action::serialize_actions(&actions))
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativePeekRoomEvent(
    mut env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
) -> jbyteArray {
    let Some(actions) = with_engine(core_ptr, |engine| engine.peek_room_event()) else {
        return std::ptr::null_mut();
    };
    if actions.is_empty() {
        return std::ptr::null_mut();
    }
    vec_to_jbytearray(&mut env, &action::serialize_actions(&actions))
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeConfirmRoomEvent(
    mut env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
    ack: jboolean,
    peer: JByteArray,
    id: JByteArray,
    accepted: jboolean,
) -> jbyteArray {
    let Ok(peer) = jbytearray_to_array::<8>(&mut env, &peer) else {
        return std::ptr::null_mut();
    };
    let Ok(id) = jbytearray_to_array::<16>(&mut env, &id) else {
        return std::ptr::null_mut();
    };
    let Some(actions) = with_engine(core_ptr, |engine| {
        engine.confirm_room_event(ack != 0, peer, id, accepted != 0)
    }) else {
        return std::ptr::null_mut();
    };
    if actions.is_empty() {
        return std::ptr::null_mut();
    }
    vec_to_jbytearray(&mut env, &action::serialize_actions(&actions))
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeSendMessage(
    mut env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
    recipient_id: JByteArray,
    plaintext: JByteArray,
    message_type: jint,
) -> jbyteArray {
    let recipient = match jbytearray_to_array::<8>(&mut env, &recipient_id) {
        Ok(r) => r,
        Err(e) => {
            let _ = env.throw_new("java/lang/IllegalArgumentException", e);
            return std::ptr::null_mut();
        }
    };

    let plain = match jbytearray_to_vec(&mut env, &plaintext) {
        Ok(p) => p,
        Err(e) => {
            let _ = env.throw_new("java/lang/IllegalArgumentException", e);
            return std::ptr::null_mut();
        }
    };

    let actions = match with_engine(core_ptr, |engine| {
        engine.send_message(&recipient, &plain, message_type as u8)
    }) {
        Some(actions) => actions,
        None => return std::ptr::null_mut(),
    };
    if actions.is_empty() {
        return std::ptr::null_mut();
    }

    let serialized = action::serialize_actions(&actions);
    vec_to_jbytearray(&mut env, &serialized).unwrap_or(std::ptr::null_mut())
}

/// Emergency broadcast (packet_type 0x03, signed, sent to every connected
/// peer). Previously there was no JNI export for this at all -- Kotlin's
/// sendBroadcast() was calling nativeSendMessage() with an all-zero
/// recipient instead, which routes through MeshEngine::send_message (the
/// 1:1 Olm-encrypted path). Encrypting to the null NodeId has no
/// established session, so that call silently failed and returned no
/// actions -- emergency broadcasts never actually transmitted anything.
/// Gate 1 direct send. The message ID is created and durably stored by
/// Android before this call; the engine selects a legacy payload fallback when
/// the recipient has not advertised acknowledgement capability.
#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeSendMessageV1(
    mut env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
    recipient_id: JByteArray,
    message_id: JByteArray,
    created_at_ms: jlong,
    message_kind: jint,
    body: JByteArray,
) -> jbyteArray {
    let Ok(message_kind) = u8::try_from(message_kind) else {
        return std::ptr::null_mut();
    };
    if !matches!(
        message_kind,
        rezvan_common::DIRECT_KIND_TEXT
            | rezvan_common::DIRECT_KIND_VOICE
            | rezvan_common::DIRECT_KIND_ATTACHMENT
            | rezvan_common::DIRECT_KIND_MANIFEST
            | rezvan_common::DIRECT_KIND_CHUNK
    ) || created_at_ms <= 0
    {
        return std::ptr::null_mut();
    }
    let recipient = match jbytearray_to_array::<8>(&mut env, &recipient_id) {
        Ok(value) => value,
        Err(error) => {
            let _ = env.throw_new("java/lang/IllegalArgumentException", error);
            return std::ptr::null_mut();
        }
    };
    let message_id = match jbytearray_to_array::<16>(&mut env, &message_id) {
        Ok(value) => value,
        Err(error) => {
            let _ = env.throw_new("java/lang/IllegalArgumentException", error);
            return std::ptr::null_mut();
        }
    };
    if !env
        .get_array_length(&body)
        .is_ok_and(|len| len > 0 && len as usize <= rezvan_common::MAX_DIRECT_BODY)
    {
        return std::ptr::null_mut();
    }
    let body = match jbytearray_to_vec(&mut env, &body) {
        Ok(value) => value,
        Err(error) => {
            let _ = env.throw_new("java/lang/IllegalArgumentException", error);
            return std::ptr::null_mut();
        }
    };
    let actions = match with_engine(core_ptr, |engine| {
        engine.send_message_v1(
            &recipient,
            message_id,
            created_at_ms.max(0) as u64,
            message_kind,
            &body,
        )
    }) {
        Some(actions) => actions,
        None => return std::ptr::null_mut(),
    };
    if actions.is_empty() {
        return std::ptr::null_mut();
    }
    vec_to_jbytearray(&mut env, &action::serialize_actions(&actions))
        .unwrap_or(std::ptr::null_mut())
}

/// Read-only routing lookup so offline retries need not advance the ratchet.
#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeReliableNextHop(
    mut env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
    recipient_id: JByteArray,
) -> jbyteArray {
    let Ok(recipient) = jbytearray_to_array::<8>(&mut env, &recipient_id) else {
        return std::ptr::null_mut();
    };
    let Some(target) = with_engine(core_ptr, |engine| engine.reliable_next_hop(&recipient)) else {
        return std::ptr::null_mut();
    };
    vec_to_jbytearray(&mut env, &target).unwrap_or(std::ptr::null_mut())
}

/// Strict durable send; distinct JNI symbol prevents older bundled libraries
/// from silently falling back to a legacy packet on automatic retry.
#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeSendReliableMessage(
    mut env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
    recipient_id: JByteArray,
    message_id: JByteArray,
    created_at_ms: jlong,
    message_kind: jint,
    body: JByteArray,
) -> jbyteArray {
    let Ok(message_kind) = u8::try_from(message_kind) else {
        return std::ptr::null_mut();
    };
    if !matches!(
        message_kind,
        rezvan_common::DIRECT_KIND_TEXT
            | rezvan_common::DIRECT_KIND_VOICE
            | rezvan_common::DIRECT_KIND_ATTACHMENT
            | rezvan_common::DIRECT_KIND_MANIFEST
            | rezvan_common::DIRECT_KIND_CHUNK
    ) || created_at_ms <= 0
    {
        return std::ptr::null_mut();
    }
    let recipient = match jbytearray_to_array::<8>(&mut env, &recipient_id) {
        Ok(value) => value,
        Err(error) => {
            let _ = env.throw_new("java/lang/IllegalArgumentException", error);
            return std::ptr::null_mut();
        }
    };
    let message_id = match jbytearray_to_array::<16>(&mut env, &message_id) {
        Ok(value) => value,
        Err(error) => {
            let _ = env.throw_new("java/lang/IllegalArgumentException", error);
            return std::ptr::null_mut();
        }
    };
    if !env
        .get_array_length(&body)
        .is_ok_and(|len| len > 0 && len as usize <= rezvan_common::MAX_DIRECT_BODY)
    {
        return std::ptr::null_mut();
    }
    let body = match jbytearray_to_vec(&mut env, &body) {
        Ok(value) => value,
        Err(error) => {
            let _ = env.throw_new("java/lang/IllegalArgumentException", error);
            return std::ptr::null_mut();
        }
    };
    let actions = match with_engine(core_ptr, |engine| {
        engine.send_reliable_message(
            &recipient,
            message_id,
            created_at_ms.max(0) as u64,
            message_kind,
            &body,
        )
    }) {
        Some(actions) => actions,
        None => return std::ptr::null_mut(),
    };
    if actions.is_empty() {
        return std::ptr::null_mut();
    }
    vec_to_jbytearray(&mut env, &action::serialize_actions(&actions))
        .unwrap_or(std::ptr::null_mut())
}

/// Creates a signed encrypted Gate 1 receipt acknowledgement. Android MUST
/// call this only after the matching inbound message row was committed.
#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeBuildMessageReceivedAck(
    mut env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
    original_sender: JByteArray,
    message_id: JByteArray,
    created_at_ms: jlong,
) -> jbyteArray {
    let original_sender = match jbytearray_to_array::<8>(&mut env, &original_sender) {
        Ok(value) => value,
        Err(error) => {
            let _ = env.throw_new("java/lang/IllegalArgumentException", error);
            return std::ptr::null_mut();
        }
    };
    let message_id = match jbytearray_to_array::<16>(&mut env, &message_id) {
        Ok(value) => value,
        Err(error) => {
            let _ = env.throw_new("java/lang/IllegalArgumentException", error);
            return std::ptr::null_mut();
        }
    };
    let actions = match with_engine(core_ptr, |engine| {
        engine.build_received_ack(&original_sender, message_id, created_at_ms.max(0) as u64)
    }) {
        Some(actions) => actions,
        None => return std::ptr::null_mut(),
    };
    if actions.is_empty() {
        return std::ptr::null_mut();
    }
    vec_to_jbytearray(&mut env, &action::serialize_actions(&actions))
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeBuildEmergencyReceipt(
    mut env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
    sender: JByteArray,
    id: JByteArray,
) -> jbyteArray {
    let Ok(sender) = jbytearray_to_array::<8>(&mut env, &sender) else {
        return std::ptr::null_mut();
    };
    let Ok(id) = jbytearray_to_array::<16>(&mut env, &id) else {
        return std::ptr::null_mut();
    };
    let Some(actions) = with_engine(core_ptr, |engine| {
        engine.build_emergency_receipt(sender, id)
    }) else {
        return std::ptr::null_mut();
    };
    if actions.is_empty() {
        return std::ptr::null_mut();
    }
    vec_to_jbytearray(&mut env, &action::serialize_actions(&actions))
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeEmergencyReceiptStatus(
    mut env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
) -> jbyteArray {
    let Some(status) = with_engine(core_ptr, |engine| engine.emergency_receipt_status()) else {
        return std::ptr::null_mut();
    };
    vec_to_jbytearray(&mut env, &status).unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeSendBroadcast(
    mut env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
    message: JByteArray,
) -> jbyteArray {
    let plain = match jbytearray_to_vec(&mut env, &message) {
        Ok(p) => p,
        Err(e) => {
            let _ = env.throw_new("java/lang/IllegalArgumentException", e);
            return std::ptr::null_mut();
        }
    };

    let actions = match with_engine(core_ptr, |engine| engine.send_broadcast(&plain)) {
        Some(actions) => actions,
        None => return std::ptr::null_mut(),
    };
    if actions.is_empty() {
        return std::ptr::null_mut();
    }

    let serialized = action::serialize_actions(&actions);
    vec_to_jbytearray(&mut env, &serialized).unwrap_or(std::ptr::null_mut())
}

/// Send a voice broadcast (packet type 0x10): the audio is split into
/// signed chunk packets and broadcast to the mesh.
/// severity: 1..=5, codec: 0 = AMR-WB, 1 = AAC/MP4, audio: 1..=512 KiB,
/// duration_ms and created_at_ms must be > 0.
#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeSendVoiceBroadcast(
    mut env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
    severity: jint,
    codec: jint,
    audio: JByteArray,
    duration_ms: jlong,
    created_at_ms: jlong,
) -> jbyteArray {
    let Ok(severity) = u8::try_from(severity) else {
        return std::ptr::null_mut();
    };
    let Ok(codec) = u8::try_from(codec) else {
        return std::ptr::null_mut();
    };
    if duration_ms <= 0 || created_at_ms <= 0 {
        return std::ptr::null_mut();
    }
    let audio = match jbytearray_to_vec(&mut env, &audio) {
        Ok(audio) => audio,
        Err(_) => return std::ptr::null_mut(),
    };

    let actions = match with_engine(core_ptr, |engine| {
        engine.send_voice_broadcast(
            severity,
            codec,
            &audio,
            duration_ms as u64,
            created_at_ms as u64,
        )
    }) {
        Some(actions) => actions,
        None => return std::ptr::null_mut(),
    };
    if actions.is_empty() {
        return std::ptr::null_mut();
    }

    let serialized = action::serialize_actions(&actions);
    vec_to_jbytearray(&mut env, &serialized).unwrap_or(std::ptr::null_mut())
}

/// Return the audio of a completed voice broadcast that the Android
/// receive path has not persisted yet (by broadcast id).
#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeGetVoiceBroadcast(
    mut env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
    id: JByteArray,
) -> jbyteArray {
    let Ok(id) = jbytearray_to_array::<16>(&mut env, &id) else {
        return std::ptr::null_mut();
    };
    let pending = with_engine(core_ptr, |engine| {
        engine.get_pending_voice_broadcast(id).cloned()
    })
    .flatten();
    let Some(pending) = pending else {
        return std::ptr::null_mut();
    };
    vec_to_jbytearray(&mut env, &pending.audio).unwrap_or(std::ptr::null_mut())
}

/// Drop a pending voice broadcast audio after the Android receive path
/// confirmed persistence.
#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeConfirmVoiceBroadcast(
    mut env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
    id: JByteArray,
) -> jboolean {
    let Ok(id) = jbytearray_to_array::<16>(&mut env, &id) else {
        return 0;
    };
    let Some(_engine) = with_engine(core_ptr, |engine| engine.confirm_voice_broadcast(id)) else {
        return 0;
    };
    let _ = env;
    1
}

#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeGetKeyBundle(
    mut env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
) -> jbyteArray {
    let bundle = match with_engine(core_ptr, |engine| engine.key_bundle()) {
        Some(bundle) => bundle,
        None => return std::ptr::null_mut(),
    };
    vec_to_jbytearray(&mut env, &bundle).unwrap_or(std::ptr::null_mut())
}

/// Returns this engine's canonical 8-byte Node ID: SHA-256(Ed25519 public
/// key)[0:8], computed once via `rezvan_common::compute_node_id`. Kotlin
/// must call this instead of independently recomputing a Node ID from the
/// seed (see security audit finding #8 -- IdentityBackupHelper previously
/// hashed the *seed* directly, producing a different ID than the one the
/// engine actually uses on the wire as `originator`).
#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeGetNodeId(
    mut env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
) -> jbyteArray {
    let node_id = match with_engine(core_ptr, |engine| engine.node_id()) {
        Some(node_id) => node_id,
        None => return std::ptr::null_mut(),
    };
    vec_to_jbytearray(&mut env, &node_id).unwrap_or(std::ptr::null_mut())
}

/// Derive only the canonical public identity from the seed. History
/// recovery must not initialize a fresh ratchet when native state is blocked.
#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeIdentityNodeId(
    mut env: JNIEnv,
    _class: JClass,
    seed: JByteArray,
) -> jbyteArray {
    let Ok(seed) = jbytearray_to_array::<32>(&mut env, &seed) else {
        return std::ptr::null_mut();
    };
    let identity = rezvan_crypto::CryptoProvider::generate_identity(
        &rezvan_crypto::SodiumCryptoProvider,
        &seed,
    );
    let node_id = rezvan_common::compute_node_id(&identity.public_ed25519);
    vec_to_jbytearray(&mut env, &node_id).unwrap_or(std::ptr::null_mut())
}

/// Produce a signed public contact card without initializing mutable state.
#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeIdentityContactCard(
    mut env: JNIEnv,
    _class: JClass,
    seed: JByteArray,
) -> jbyteArray {
    let Ok(seed) = jbytearray_to_array::<32>(&mut env, &seed) else {
        return std::ptr::null_mut();
    };
    let identity = rezvan_crypto::CryptoProvider::generate_identity(
        &rezvan_crypto::SodiumCryptoProvider,
        &seed,
    );
    vec_to_jbytearray(&mut env, &contact_qr::encode(&identity)).unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeVerifyContactCard(
    mut env: JNIEnv,
    _class: JClass,
    card: JByteArray,
) -> jboolean {
    let Ok(card) = jbytearray_to_array::<{ contact_qr::SIZE }>(&mut env, &card) else {
        return 0;
    };
    contact_qr::verify(&card).is_some() as jboolean
}

#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativePinContactCard(
    mut env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
    card: JByteArray,
) -> jboolean {
    let Ok(card) = jbytearray_to_array::<{ contact_qr::SIZE }>(&mut env, &card) else {
        return 0;
    };
    with_engine(core_ptr, |engine| engine.pin_contact_card(&card)).unwrap_or(false) as jboolean
}

#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeContactPin(
    mut env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
    peer: JByteArray,
) -> jbyteArray {
    let Ok(peer) = jbytearray_to_array::<8>(&mut env, &peer) else {
        return std::ptr::null_mut();
    };
    let Some(Some(key)) = with_engine(core_ptr, |engine| engine.contact_pin(&peer)) else {
        return std::ptr::null_mut();
    };
    vec_to_jbytearray(&mut env, &key).unwrap_or(std::ptr::null_mut())
}

/// Diagnostics-only: dump the routing table so the app can show it in the
/// Diagnostics screen. See MeshEngine::routing_snapshot for wire format.
/// Previously there was no way to inspect routing state outside unit tests.
#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeGetRoutingSnapshot(
    mut env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
) -> jbyteArray {
    let snapshot = match with_engine(core_ptr, |engine| engine.routing_snapshot()) {
        Some(snapshot) => snapshot,
        None => return std::ptr::null_mut(),
    };
    vec_to_jbytearray(&mut env, &snapshot).unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeRegisterPeerKeys(
    mut env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
    peer_id: JByteArray,
    bundle: JByteArray,
) -> jboolean {
    let peer = match jbytearray_to_array::<8>(&mut env, &peer_id) {
        Ok(p) => p,
        Err(_) => return 0,
    };
    let b = match jbytearray_to_vec(&mut env, &bundle) {
        Ok(b) => b,
        Err(_) => return 0,
    };
    with_engine(core_ptr, |engine| engine.register_peer_keys(&peer, &b)).unwrap_or(false)
        as jboolean
}

/// Creates a new random shared key for a channel (called when the local
/// user creates a channel) and returns it so the UI can display/export it
/// for other members to join with (QR code, manual entry -- distribution
/// mechanism is intentionally out of scope here, same as sender_key.rs).
#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeCreateChannelKey(
    mut env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
    channel_id: jint,
) -> jbyteArray {
    let key = match with_engine(core_ptr, |engine| {
        engine.create_channel_key(channel_id as u32)
    }) {
        Some(key) => key,
        None => return std::ptr::null_mut(),
    };
    vec_to_jbytearray(&mut env, key.as_ref()).unwrap_or(std::ptr::null_mut())
}

/// Stores a channel key received out-of-band (joining an existing channel
/// with a key shared by another member).
#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeSetChannelKey(
    mut env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
    channel_id: jint,
    key: JByteArray,
) -> jboolean {
    let k = match jbytearray_to_array::<32>(&mut env, &key) {
        Ok(k) => k,
        Err(_) => return 0,
    };
    with_engine(core_ptr, |engine| {
        engine.set_channel_key(channel_id as u32, k)
    });
    1
}

/// Revoke membership of a channel by dropping its sender key.
///
/// Returns true if a key was held and removed. The Android side calls this
/// when the user leaves a channel: clearing the database row alone would leave
/// the engine able to decrypt that channel for the rest of the process's life,
/// and the next engine-state save would write the key straight back out.
#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeRemoveChannelKey(
    _env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
    channel_id: jint,
) -> jboolean {
    with_engine(core_ptr, |engine| {
        engine.remove_channel_key(channel_id as u32)
    })
    .unwrap_or(false) as jboolean
}

/// Channel ids the engine currently holds a sender key for, as a packed
/// big-endian `u32` list.
///
/// The service uses this to reconcile against the authoritative database on
/// start-up: anything still held here but absent from the database is a channel
/// the user has left, and must be revoked rather than silently retained.
///
/// Sorted ascending, so the payload is deterministic.
#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeGetChannelKeyIds(
    mut env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
) -> jbyteArray {
    let ids = match with_engine(core_ptr, |engine| engine.channel_key_ids()) {
        Some(ids) => ids,
        None => return std::ptr::null_mut(),
    };
    let mut packed = Vec::with_capacity(ids.len() * 4);
    for id in ids {
        packed.extend_from_slice(&id.to_be_bytes());
    }
    vec_to_jbytearray(&mut env, &packed).unwrap_or(std::ptr::null_mut())
}

/// Encrypts+signs `message` for the given channel and returns a serialized
/// action envelope (same format as nativeTick/nativeSendMessage) for
/// ActionDispatcher to route -- broadcasts to all connected peers, since
/// there's no channel-membership-aware routing (only actual members have
/// the shared key to decrypt it). Returns null if we don't have a key for
/// this channel yet.
#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeSendChannelMessage(
    mut env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
    channel_id: jint,
    message: JByteArray,
) -> jbyteArray {
    let plain = match jbytearray_to_vec(&mut env, &message) {
        Ok(p) => p,
        Err(e) => {
            let _ = env.throw_new("java/lang/IllegalArgumentException", e);
            return std::ptr::null_mut();
        }
    };

    let actions = match with_engine(core_ptr, |engine| {
        engine.send_channel_message(channel_id as u32, &plain)
    }) {
        Some(actions) => actions,
        None => return std::ptr::null_mut(),
    };
    if actions.is_empty() {
        return std::ptr::null_mut();
    }

    let serialized = action::serialize_actions(&actions);
    vec_to_jbytearray(&mut env, &serialized).unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeGetPowerState(
    _env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
) -> jint {
    with_engine(core_ptr, |engine| engine.get_power_state() as jint).unwrap_or(-1)
}

fn power_state_from_i32(v: i32) -> Option<crate::power::PowerState> {
    use crate::power::PowerState::*;
    match v {
        0 => Some(Emergency),
        1 => Some(Active),
        2 => Some(Balanced),
        3 => Some(PowerSaver),
        4 => Some(Minimal),
        5 => Some(Hibernation),
        6 => Some(Dead),
        _ => None,
    }
}

#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeSetPowerOverride(
    _env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
    state: jint,
) {
    with_engine(core_ptr, |engine| {
        engine.set_user_override(power_state_from_i32(state))
    });
}

#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeClearPowerOverride(
    _env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
) {
    with_engine(core_ptr, |engine| engine.set_user_override(None));
}

#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeUpdateBattery(
    _env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
    level_percent: jint,
    is_charging: jboolean,
) {
    with_engine(core_ptr, |engine| {
        engine.update_battery(level_percent as u8, is_charging != 0)
    });
}

#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeDestroy(
    _env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
) {
    REGISTRY.remove(core_ptr);
}
#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeWifiLinkProof(
    mut env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
    transcript: JByteArray,
) -> jbyteArray {
    let Ok(transcript) = jbytearray_to_array::<65>(&mut env, &transcript) else {
        return std::ptr::null_mut();
    };
    if transcript[0] > 1 {
        return std::ptr::null_mut();
    }
    let Some(proof) = with_engine(core_ptr, |engine| engine.wifi_link_proof(&transcript)) else {
        return std::ptr::null_mut();
    };
    vec_to_jbytearray(&mut env, &proof).unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeVerifyWifiLink(
    mut env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
    transcript: JByteArray,
    proof: JByteArray,
) -> jbyteArray {
    let Ok(transcript) = jbytearray_to_array::<65>(&mut env, &transcript) else {
        return std::ptr::null_mut();
    };
    let Ok(proof) = jbytearray_to_array::<96>(&mut env, &proof) else {
        return std::ptr::null_mut();
    };
    let Some(Some(peer)) = with_engine(core_ptr, |engine| {
        engine.verify_wifi_link(&transcript, &proof)
    }) else {
        return std::ptr::null_mut();
    };
    vec_to_jbytearray(&mut env, &peer).unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeManagedChannelControl(
    mut env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
    op: jint,
    data: JByteArray,
) -> jbyteArray {
    if env.get_array_length(&data).unwrap_or(i32::MAX) > 16384 {
        return std::ptr::null_mut();
    }
    let Ok(data) = jbytearray_to_vec(&mut env, &data) else {
        return std::ptr::null_mut();
    };
    let Some(Some(result)) =
        with_engine(core_ptr, |engine| engine.managed_channel_control(op, &data))
    else {
        return std::ptr::null_mut();
    };
    vec_to_jbytearray(&mut env, &result).unwrap_or(std::ptr::null_mut())
}

#[cfg(test)]
mod registry_tests {
    use super::*;
    use rezvan_crypto::SodiumCryptoProvider;
    use std::sync::atomic::AtomicUsize;
    use std::sync::Arc;

    /// Regression test for the original JNI data race.
    ///
    /// Every JNI entry point used to build its own `&mut MeshEngine` from the
    /// raw `jlong`, so the service's tick loop, its packet coroutines, and the
    /// Bluetooth callback threads could all be inside `MeshEngine` at once --
    /// undefined behaviour that rustc cannot catch but that corrupts Olm
    /// ratchet state in practice.
    ///
    /// The engine now lives behind a `Mutex` in a registry, so hammering the
    /// full set of entry points from many threads at once must be safe. Run
    /// under `cargo test` (and ideally a sanitizer build) this at least proves
    /// the locking discipline is wired up everywhere; the real proof needs
    /// ThreadSanitizer, since a missing lock in ordinary execution often
    /// appears to work.
    #[test]
    fn concurrent_entry_points_are_serialized() {
        let handle = REGISTRY.insert(MeshEngine::new(&[5u8; 32], Box::new(SodiumCryptoProvider)));
        assert_ne!(handle, 0, "a live engine must never be issued handle 0");

        let calls = Arc::new(AtomicUsize::new(0));
        let mut handles = Vec::new();
        for _ in 0..8 {
            handles.push(std::thread::spawn({
                let calls = Arc::clone(&calls);
                move || {
                    for _ in 0..50 {
                        // A representative slice of the mutating entry points:
                        // tick, inbound packet processing, send, channel key
                        // ops, power/battery updates, and read-only snapshots.
                        with_engine(handle, |e| e.tick()).unwrap();
                        with_engine(handle, |e| {
                            e.process_incoming(&[], -50, 0);
                        })
                        .unwrap();
                        with_engine(handle, |e| e.send_broadcast(b"hi")).unwrap();
                        with_engine(handle, |e| e.routing_snapshot()).unwrap();
                        with_engine(handle, |e| e.get_power_state() as i32).unwrap();
                        with_engine(handle, |e| e.update_battery(50, false)).unwrap();
                        with_engine(handle, |e| {
                            e.set_channel_key(1, [7u8; 32]);
                        })
                        .unwrap();
                        with_engine(handle, |e| e.key_bundle()).unwrap();
                        calls.fetch_add(1, Ordering::Relaxed);
                    }
                }
            }));
        }
        for h in handles {
            h.join().expect("worker thread panicked -- lock poisoned?");
        }
        assert_eq!(calls.load(Ordering::Relaxed), 8 * 50);

        // The engine must still be usable and consistent afterwards.
        let tick = with_engine(handle, |e| e.snapshot_tick()).unwrap();
        // 8 threads x 50 iterations, minus the ticks that were skipped because
        // the power state suppressed advertising. Just assert it moved.
        assert!(tick > 0, "ticks should have advanced across the workers");

        REGISTRY.remove(handle);
    }

    /// `nativeDestroy` may run while other threads are still inside calls. The
    /// `Arc` in the registry is what makes that safe: an in-flight caller
    /// keeps the engine alive, and a *new* lookup after removal must fail
    /// cleanly instead of dereferencing freed memory.
    #[test]
    fn destroy_while_in_use_does_not_free_under_a_caller() {
        let handle = REGISTRY.insert(MeshEngine::new(&[6u8; 32], Box::new(SodiumCryptoProvider)));

        let worker = std::thread::spawn({
            move || {
                for _ in 0..200 {
                    if with_engine(handle, |e| e.tick()).is_none() {
                        // Destroyed mid-flight: a clean None, not a crash.
                        return true;
                    }
                    std::thread::yield_now();
                }
                false
            }
        });

        std::thread::sleep(std::time::Duration::from_millis(2));
        REGISTRY.remove(handle);

        let saw_removal = worker.join().expect("worker panicked on a freed engine");
        assert!(
            saw_removal,
            "the worker should eventually observe removal rather than spin forever"
        );

        // Every post-removal lookup must be None, and must stay None.
        assert!(with_engine(handle, |e| e.tick()).is_none());
        // Removing twice is what onDestroy-after-a-crash looks like; it must be
        // a harmless no-op rather than a double free.
        REGISTRY.remove(handle);
    }

    #[test]
    fn handle_zero_is_never_resolvable() {
        assert!(with_engine(0, |e| e.tick()).is_none());
        REGISTRY.remove(0); // must not panic
    }

    #[test]
    fn handles_are_unique() {
        let a = REGISTRY.insert(MeshEngine::new(&[1u8; 32], Box::new(SodiumCryptoProvider)));
        let b = REGISTRY.insert(MeshEngine::new(&[2u8; 32], Box::new(SodiumCryptoProvider)));
        assert_ne!(a, b);
        assert!(with_engine(a, |e| e.tick()).is_some());
        assert!(with_engine(b, |e| e.tick()).is_some());

        // Destroying one must not disturb the other.
        REGISTRY.remove(a);
        assert!(with_engine(a, |e| e.tick()).is_none());
        assert!(with_engine(b, |e| e.tick()).is_some());
        REGISTRY.remove(b);
    }
}

#[cfg(test)]
mod phase00_migration;

/// Local identity controls. Operations must be checkpointed by the caller.
#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativePeerIdentityChanged(
    mut env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
    peer: JByteArray,
) -> jboolean {
    let Ok(peer) = jbytearray_to_array::<8>(&mut env, &peer) else {
        return 0;
    };
    with_engine(core_ptr, |engine| engine.peer_identity_changed(&peer)).unwrap_or(false) as jboolean
}

#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeRevokePeer(
    mut env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
    peer: JByteArray,
) -> jboolean {
    let Ok(peer) = jbytearray_to_array::<8>(&mut env, &peer) else {
        return 0;
    };
    with_engine(core_ptr, |engine| engine.revoke_peer(&peer)).is_some() as jboolean
}

#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeExpireSessions(
    _env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
    now: jlong,
    max_age: jlong,
) {
    if now > 0 && max_age > 0 {
        with_engine(core_ptr, |engine| {
            engine.expire_sessions(now as u64, max_age as u64)
        });
    }
}

#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativeApprovePeer(
    mut env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
    peer: JByteArray,
) -> jboolean {
    let Ok(peer) = jbytearray_to_array::<8>(&mut env, &peer) else {
        return 0;
    };
    with_engine(core_ptr, |engine| engine.approve_peer(&peer)).is_some() as jboolean
}

#[no_mangle]
pub extern "C" fn Java_com_rezvani_mesh_MeshCore_nativePeerFingerprint(
    mut env: JNIEnv,
    _class: JClass,
    core_ptr: jlong,
    peer: JByteArray,
) -> jbyteArray {
    let Ok(peer) = jbytearray_to_array::<8>(&mut env, &peer) else {
        return std::ptr::null_mut();
    };
    let Some(Some(key)) = with_engine(core_ptr, |engine| engine.peer_fingerprint(&peer)) else {
        return std::ptr::null_mut();
    };
    vec_to_jbytearray(&mut env, &key).unwrap_or(std::ptr::null_mut())
}
