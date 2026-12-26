//! Lumia Player "Stable volume": RMS loudness leveller + zero-latency peak limiter, written in Zig, called over JNI.
//! No libc, no allocation: state and audio live in direct NIO buffers owned by Kotlin (ZigDsp.kt).
//! Mirrors the Kotlin fallback in StableVolumeProcessor.kt sample for sample.
const std = @import("std");

// ---- minimal JNI: GetDirectBufferAddress (index 230) and GetDirectBufferCapacity (231) of the JNINativeInterface table.
const JObject = ?*anyopaque;
const GetDirectBufferAddress = *const fn (env: *anyopaque, buf: JObject) callconv(.C) ?*anyopaque;
fn directAddr(env: *anyopaque, obj: JObject) ?*anyopaque {
    const table: *const [*]const ?*const anyopaque = @ptrCast(@alignCast(env));
    const f: GetDirectBufferAddress = @ptrCast(@alignCast(table.*[230].?));
    return f(env, obj);
}

const GetDirectBufferCapacity = *const fn (env: *anyopaque, buf: JObject) callconv(.C) i64;
/// Capacity in elements (floats for a FloatBuffer), -1 if not a direct buffer.
fn directCap(env: *anyopaque, obj: JObject) i64 {
    const table: *const [*]const ?*const anyopaque = @ptrCast(@alignCast(env));
    const f: GetDirectBufferCapacity = @ptrCast(@alignCast(table.*[231].?));
    return f(env, obj);
}

// State layout (f32 slots), shared with Kotlin:
pub const S = struct {
    pub const env = 0; // mean-square envelope (channel-linked)
    pub const gain = 1; // current smoothed gain (linear)
    pub const target = 2; // target gain (linear), updated every BLOCK frames
    pub const lim = 3; // limiter gain (linear)
    pub const count = 4; // frames until the next gain-computer update
    pub const a_env_att = 5;
    pub const a_env_rel = 6;
    pub const a_gain_down = 7;
    pub const a_gain_up = 8;
    pub const a_lim_rel = 9;
    pub const target_db = 10;
    pub const strength = 11;
    pub const max_boost_db = 12;
    pub const max_cut_db = 13;
    pub const gate_db = 14;
    pub const ceiling = 15;
    pub const enabled = 16; // 0 = bypass (still limits nothing; passes through)
};
const BLOCK: f32 = 32;

inline fn db2lin(db: f32) f32 {
    return std.math.pow(f32, 10.0, db / 20.0);
}

pub fn process(st: [*]f32, x: [*]f32, frames: usize, ch: usize) void {
    if (st[S.enabled] == 0 or ch == 0) return;
    var e = st[S.env];
    var g = st[S.gain];
    var gt = st[S.target];
    var lim = st[S.lim];
    var cnt = st[S.count];
    const aA = st[S.a_env_att];
    const aR = st[S.a_env_rel];
    const gD = st[S.a_gain_down];
    const gU = st[S.a_gain_up];
    const lR = st[S.a_lim_rel];
    const ceil = st[S.ceiling];
    const inv_ch = 1.0 / @as(f32, @floatFromInt(ch));
    var i: usize = 0;
    while (i < frames) : (i += 1) {
        const fr = x + i * ch;
        var ms: f32 = 0;
        var c: usize = 0;
        while (c < ch) : (c += 1) ms += fr[c] * fr[c];
        ms *= inv_ch;
        e += (if (ms > e) aA else aR) * (ms - e);
        cnt -= 1;
        if (cnt <= 0) {
            cnt = BLOCK;
            const level_db = 10.0 * std.math.log10(e + 1e-10);
            var want_db: f32 = 0;
            if (level_db > st[S.gate_db]) {
                want_db = (st[S.target_db] - level_db) * st[S.strength];
                want_db = std.math.clamp(want_db, -st[S.max_cut_db], st[S.max_boost_db]);
            }
            gt = db2lin(want_db);
        }
        g += (if (gt < g) gD else gU) * (gt - g);
        var peak: f32 = 0;
        c = 0;
        while (c < ch) : (c += 1) {
            const a = @abs(fr[c] * g);
            if (a > peak) peak = a;
        }
        if (peak * lim > ceil) {
            lim = ceil / peak; // instant attack: never exceeds the ceiling
        } else {
            lim += (1.0 - lim) * lR;
        }
        const k = g * lim;
        c = 0;
        while (c < ch) : (c += 1) fr[c] = std.math.clamp(fr[c] * k, -1.0, 1.0);
    }
    st[S.env] = e;
    st[S.gain] = g;
    st[S.target] = gt;
    st[S.lim] = lim;
    st[S.count] = cnt;
}

/// static native void nProcess(FloatBuffer state, FloatBuffer interleaved, int frames, int channels)
export fn Java_bob_lumia_play_audio_ZigDsp_nProcess(env: *anyopaque, cls: JObject, state: JObject, data: JObject, frames: i32, channels: i32) callconv(.C) void {
    _ = cls;
    const sp = directAddr(env, state) orelse return;
    const dp = directAddr(env, data) orelse return;
    if (frames <= 0 or channels <= 0 or channels > 64) return;
    // bounds: never touch memory outside the two buffers Kotlin handed us
    if (directCap(env, state) < 17) return;
    if (directCap(env, data) < @as(i64, frames) * @as(i64, channels)) return;
    process(@ptrCast(@alignCast(sp)), @ptrCast(@alignCast(dp)), @intCast(frames), @intCast(channels));
}

/// static native int nVersion()
export fn Java_bob_lumia_play_audio_ZigDsp_nVersion(env: *anyopaque, cls: JObject) callconv(.C) i32 {
    _ = env;
    _ = cls;
    return 1;
}

test "limiter never clips and quiet input is boosted" {
    var st = [_]f32{0} ** 20;
    const fs: f32 = 48000;
    st[S.gain] = 1;
    st[S.target] = 1;
    st[S.lim] = 1;
    st[S.count] = 1;
    st[S.a_env_att] = 1 - @exp(-1.0 / (0.2 * fs));
    st[S.a_env_rel] = 1 - @exp(-1.0 / (0.6 * fs));
    st[S.a_gain_down] = 1 - @exp(-1.0 / (0.08 * fs));
    st[S.a_gain_up] = 1 - @exp(-1.0 / (1.5 * fs));
    st[S.a_lim_rel] = 1 - @exp(-1.0 / (0.1 * fs));
    st[S.target_db] = -21;
    st[S.strength] = 0.75;
    st[S.max_boost_db] = 12;
    st[S.max_cut_db] = 12;
    st[S.gate_db] = -50;
    st[S.ceiling] = 0.944;
    st[S.enabled] = 1;
    var buf: [2 * 4800]f32 = undefined;
    var n: usize = 0;
    var peak_out: f32 = 0;
    while (n < 100) : (n += 1) { // 10 s of loud square-ish tone at 0 dBFS
        for (&buf, 0..) |*s, j| s.* = if ((j / 2 / 50) % 2 == 0) 1.0 else -1.0;
        process(&st, &buf, 4800, 2);
        for (buf) |s| peak_out = @max(peak_out, @abs(s));
    }
    try std.testing.expect(peak_out <= 0.9441);
    n = 0;
    while (n < 100) : (n += 1) { // then 10 s of quiet tone at -40 dBFS
        for (&buf, 0..) |*s, j| s.* = 0.01 * @sin(@as(f32, @floatFromInt(j / 2)) * 0.05);
        process(&st, &buf, 4800, 2);
    }
    try std.testing.expect(st[S.gain] > 2.0); // boosted toward +12 dB
}
