mod telemetry_wire;

use std::slice;

use jni::objects::{JByteBuffer, JClass, JFloatArray};
use jni::sys::{jfloat, jint, jlong};
use jni::JNIEnv;
use parking_lot::Mutex;
use tracker_core::yuv::{yuv420_to_yolo_chw_tensor, LetterboxInfo, LumaFrame};
use tracker_core::{FrameMeta, LensCalibration, LensRole, MultiCamTrackerEngine};

struct EngineHandle {
    inner: Mutex<MultiCamTrackerEngine>,
}

fn with_handle<F, R>(ptr: jlong, f: F) -> Option<R>
where
    F: FnOnce(&mut MultiCamTrackerEngine) -> R,
{
    if ptr == 0 {
        return None;
    }
    let handle = unsafe { &*(ptr as *const EngineHandle) };
    let mut guard = handle.inner.lock();
    Some(f(&mut guard))
}

#[no_mangle]
pub extern "system" fn Java_com_example_multicamtracker_jni_NativeTrackerBridge_nativeCreate(
    _env: JNIEnv,
    _class: JClass,
) -> jlong {
    android_logger::init_once(
        android_logger::Config::default()
            .with_max_level(log::LevelFilter::Info)
            .with_tag("RustTracker"),
    );
    let handle = Box::new(EngineHandle {
        inner: Mutex::new(MultiCamTrackerEngine::new()),
    });
    Box::into_raw(handle) as jlong
}

#[no_mangle]
pub extern "system" fn Java_com_example_multicamtracker_jni_NativeTrackerBridge_nativeDestroy(
    _env: JNIEnv,
    _class: JClass,
    handle_ptr: jlong,
) {
    if handle_ptr != 0 {
        unsafe {
            let _ = Box::from_raw(handle_ptr as *mut EngineHandle);
        }
    }
}

#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_com_example_multicamtracker_jni_NativeTrackerBridge_nativeConfigureLens(
    env: JNIEnv,
    _class: JClass,
    handle_ptr: jlong,
    role_id: jint,
    focal_mm: jfloat,
    sensor_w_mm: jfloat,
    sensor_h_mm: jfloat,
    hfov_deg: jfloat,
    vfov_deg: jfloat,
    intrinsic_arr: JFloatArray,
    pose_rot_arr: JFloatArray,
    pose_trans_arr: JFloatArray,
    active_w: jint,
    active_h: jint,
    sensor_orientation: jint,
) {
    let mut intrinsic = [0.0f32; 5];
    let mut pose_rot = [0.0f32; 4];
    let mut pose_trans = [0.0f32; 3];

    let _ = env.get_float_array_region(&intrinsic_arr, 0, &mut intrinsic);
    let _ = env.get_float_array_region(&pose_rot_arr, 0, &mut pose_rot);
    let _ = env.get_float_array_region(&pose_trans_arr, 0, &mut pose_trans);

    let cal = LensCalibration {
        role: LensRole::from_u8(role_id as u8),
        focal_length_mm: focal_mm,
        sensor_width_mm: sensor_w_mm,
        sensor_height_mm: sensor_h_mm,
        hfov_deg,
        vfov_deg,
        intrinsic,
        pose_rotation: pose_rot,
        pose_translation: pose_trans,
        active_w: active_w.max(1) as u32,
        active_h: active_h.max(1) as u32,
        sensor_orientation: sensor_orientation.clamp(0, 360) as u16,
    };

    with_handle(handle_ptr, |engine| {
        engine.configure_lens(cal);
    });
}

#[no_mangle]
pub extern "system" fn Java_com_example_multicamtracker_jni_NativeTrackerBridge_nativeSetStreamMode(
    _env: JNIEnv,
    _class: JClass,
    handle_ptr: jlong,
    stream_mode: jint,
    active_main_role: jint,
) {
    with_handle(handle_ptr, |engine| {
        engine.set_stream_mode(stream_mode as u8, LensRole::from_u8(active_main_role as u8));
    });
}

#[no_mangle]
pub extern "system" fn Java_com_example_multicamtracker_jni_NativeTrackerBridge_nativeSetThermalStatus(
    _env: JNIEnv,
    _class: JClass,
    handle_ptr: jlong,
    thermal_status: jint,
) {
    with_handle(handle_ptr, |engine| {
        engine.set_thermal_status(thermal_status.clamp(0, 6) as u8);
    });
}

#[no_mangle]
pub extern "system" fn Java_com_example_multicamtracker_jni_NativeTrackerBridge_nativeSetClassFilter(
    _env: JNIEnv,
    _class: JClass,
    handle_ptr: jlong,
    filter_code: jint,
) {
    with_handle(handle_ptr, |engine| {
        engine.set_class_filter(filter_code.clamp(0, 4) as u8);
    });
}

#[no_mangle]
pub extern "system" fn Java_com_example_multicamtracker_jni_NativeTrackerBridge_nativeSetGyro(
    _env: JNIEnv,
    _class: JClass,
    handle_ptr: jlong,
    gx: jfloat,
    gy: jfloat,
    gz: jfloat,
) {
    with_handle(handle_ptr, |engine| {
        engine.set_gyro(gx, gy, gz);
    });
}

#[no_mangle]
pub extern "system" fn Java_com_example_multicamtracker_jni_NativeTrackerBridge_nativeSetTargetTap(
    _env: JNIEnv,
    _class: JClass,
    handle_ptr: jlong,
    norm_x: jfloat,
    norm_y: jfloat,
) {
    with_handle(handle_ptr, |engine| {
        engine.set_target_tap(norm_x, norm_y);
    });
}

#[no_mangle]
pub extern "system" fn Java_com_example_multicamtracker_jni_NativeTrackerBridge_nativeClearTarget(
    _env: JNIEnv,
    _class: JClass,
    handle_ptr: jlong,
) {
    with_handle(handle_ptr, |engine| {
        engine.clear_target();
    });
}

#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_com_example_multicamtracker_jni_NativeTrackerBridge_nativeSubmitYPlane(
    env: JNIEnv,
    _class: JClass,
    handle_ptr: jlong,
    role_id: jint,
    y_buffer: JByteBuffer,
    width: jint,
    height: jint,
    row_stride: jint,
    timestamp_ns: jlong,
    focus_diopters: jfloat,
    af_state: jint,
    focal_mm: jfloat,
    zoom_ratio: jfloat,
    jni_latency_ms: jfloat,
) {
    let ptr = match env.get_direct_buffer_address(&y_buffer) {
        Ok(p) if !p.is_null() => p,
        _ => return,
    };
    let cap = match env.get_direct_buffer_capacity(&y_buffer) {
        Ok(c) if c > 0 => c,
        _ => return,
    };

    let y_slice = unsafe { slice::from_raw_parts(ptr as *const u8, cap) };
    let role = LensRole::from_u8(role_id as u8);
    let rotation_deg = with_handle(handle_ptr, |e| e.lens_orientation(role)).unwrap_or(90);

    let (dst_w, dst_h) = (120, 160);
    let luma = LumaFrame::from_y_plane_rotated(
        y_slice,
        width.max(1) as usize,
        height.max(1) as usize,
        row_stride.max(width) as usize,
        dst_w,
        dst_h,
        rotation_deg,
    );

    let meta = FrameMeta {
        role,
        timestamp_ns,
        width: width.max(1) as u32,
        height: height.max(1) as u32,
        focus_distance_diopters: focus_diopters,
        af_state,
        focal_length_mm: focal_mm,
        zoom_ratio,
        jni_latency_ms,
    };

    with_handle(handle_ptr, |engine| {
        engine.process_frame(meta, luma);
    });
}

#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_com_example_multicamtracker_jni_NativeTrackerBridge_nativePrepareYoloTensor(
    env: JNIEnv,
    _class: JClass,
    handle_ptr: jlong,
    role_id: jint,
    y_buf: JByteBuffer,
    u_buf: JByteBuffer,
    v_buf: JByteBuffer,
    width: jint,
    height: jint,
    y_row_stride: jint,
    uv_row_stride: jint,
    uv_pixel_stride: jint,
    input_size: jint,
    out_tensor_buf: JByteBuffer,
    out_meta_arr: JFloatArray,
) {
    let y_ptr = match env.get_direct_buffer_address(&y_buf) { Ok(p) if !p.is_null() => p, _ => return };
    let y_cap = match env.get_direct_buffer_capacity(&y_buf) { Ok(c) if c > 0 => c, _ => return };
    let u_ptr = match env.get_direct_buffer_address(&u_buf) { Ok(p) if !p.is_null() => p, _ => return };
    let u_cap = match env.get_direct_buffer_capacity(&u_buf) { Ok(c) if c > 0 => c, _ => return };
    let v_ptr = match env.get_direct_buffer_address(&v_buf) { Ok(p) if !p.is_null() => p, _ => return };
    let v_cap = match env.get_direct_buffer_capacity(&v_buf) { Ok(c) if c > 0 => c, _ => return };

    let out_ptr = match env.get_direct_buffer_address(&out_tensor_buf) { Ok(p) if !p.is_null() => p, _ => return };
    let out_cap = match env.get_direct_buffer_capacity(&out_tensor_buf) { Ok(c) if c > 0 => c, _ => return };

    let role = LensRole::from_u8(role_id as u8);
    let rotation_deg = with_handle(handle_ptr, |e| e.lens_orientation(role)).unwrap_or(90);

    let y_slice = unsafe { slice::from_raw_parts(y_ptr as *const u8, y_cap) };
    let u_slice = unsafe { slice::from_raw_parts(u_ptr as *const u8, u_cap) };
    let v_slice = unsafe { slice::from_raw_parts(v_ptr as *const u8, v_cap) };
    let out_f32 = unsafe { slice::from_raw_parts_mut(out_ptr as *mut f32, out_cap / 4) };

    let lb = yuv420_to_yolo_chw_tensor(
        y_slice,
        u_slice,
        v_slice,
        width.max(1) as usize,
        height.max(1) as usize,
        y_row_stride.max(width) as usize,
        uv_row_stride.max(1) as usize,
        uv_pixel_stride.max(1) as usize,
        rotation_deg,
        input_size.max(32) as usize,
        out_f32,
    );

    let meta_out = [lb.scale, lb.pad_x, lb.pad_y, lb.upright_w, lb.upright_h];
    let _ = env.set_float_array_region(&out_meta_arr, 0, &meta_out);
}

#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_com_example_multicamtracker_jni_NativeTrackerBridge_nativeIngestYoloOutput(
    env: JNIEnv,
    _class: JClass,
    handle_ptr: jlong,
    role_id: jint,
    raw_output: JFloatArray,
    input_size: jint,
    scale: jfloat,
    pad_x: jfloat,
    pad_y: jfloat,
    upright_w: jfloat,
    upright_h: jfloat,
    infer_ms: jfloat,
    timestamp_ns: jlong,
) {
    let len = match env.get_array_length(&raw_output) {
        Ok(n) if n > 0 => n as usize,
        _ => return,
    };
    let mut buf = vec![0.0f32; len];
    if env.get_float_array_region(&raw_output, 0, &mut buf).is_err() {
        return;
    }
    let lb = LetterboxInfo {
        input_size: input_size.max(32) as usize,
        scale,
        pad_x,
        pad_y,
        upright_w,
        upright_h,
    };
    let role = LensRole::from_u8(role_id as u8);
    with_handle(handle_ptr, |engine| {
        engine.ingest_yolo_output(role, &buf, lb, infer_ms, timestamp_ns);
    });
}

#[no_mangle]
pub extern "system" fn Java_com_example_multicamtracker_jni_NativeTrackerBridge_nativePollTelemetry(
    env: JNIEnv,
    _class: JClass,
    handle_ptr: jlong,
    out_buffer: JByteBuffer,
) -> jint {
    let ptr = match env.get_direct_buffer_address(&out_buffer) {
        Ok(p) if !p.is_null() => p,
        _ => return 0,
    };
    let cap = match env.get_direct_buffer_capacity(&out_buffer) {
        Ok(c) if c >= 1536 => c,
        _ => return 0,
    };

    let out_slice = unsafe { slice::from_raw_parts_mut(ptr as *mut u8, cap) };
    with_handle(handle_ptr, |engine| {
        let snap = engine.snapshot();
        telemetry_wire::write_telemetry_to_buf(&snap, out_slice) as jint
    })
    .unwrap_or(0)
}
