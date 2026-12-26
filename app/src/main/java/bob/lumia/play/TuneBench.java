package bob.lumia.play;

import android.content.Context;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.opengl.GLES30;
import android.os.SystemClock;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * "Tune for this GPU": an offscreen micro-benchmark at 1280x720 (about 10 s) with GL timer queries.
 * Measures the shader forms the next model round has to choose between: fetch style
 * (texture()+coord math / textureOffset / texelFetch), intermediate storage (RGBA16F vs RGBA8 with
 * scale/offset), one MRT pass writing 8 channels vs two passes, tap counts 1/5/9/25, mediump vs
 * highp, and the vec4/mat4 layout vs scalar FMAs (plus grey 8->1 as vec4 FMAs vs dot()), then the
 * real shipped chains in each fetch mode. Runs on its own EGL context on a background thread.
 * v0.9 adds: per-pass overhead with the playback fixes (glInvalidateFramebuffer, VBO/VAO quad, fixed-function
 * state off), invalidate on/off and NEAREST/LINEAR on real chains, and packed RGBA32UI (8 fp16 channels per
 * texel, 1 texelFetch per tap) vs 2x RGBA16F for an 8-channel-input layer. Chains run with the fixes on,
 * as playback does.
 */
public final class TuneBench {

    public interface Progress { void onProgress(String line); }

    public static final class Row {
        public final String group, name; public final double ms, minMs; public final int samples;
        Row(String g, String n, double ms, double min, int samples) { group = g; name = n; this.ms = ms; minMs = min; this.samples = samples; }
    }

    public static final class Result {
        public final List<Row> rows = new ArrayList<>();
        public String gpu = "?", glVersion = "?", soc = "?", device = "?", timing = "?", error = null;
        public int bestFetchMode = -1;
        public double seconds;

        public String table() {
            StringBuilder sb = new StringBuilder();
            sb.append("Lumia Player 0.9 GPU tune @1280x720\n");
            sb.append("GPU: ").append(gpu).append("\nSoC: ").append(soc).append("  |  ").append(device).append("\n");
            sb.append(glVersion).append("\nTiming: ").append(timing).append(String.format(Locale.US, ", %.1f s total\n", seconds));
            if (error != null) sb.append("ERROR: ").append(error).append('\n');
            String g = "";
            for (Row r : rows) {
                if (!r.group.equals(g)) { g = r.group; sb.append("\n[").append(g).append("]\n"); }
                sb.append(String.format(Locale.US, "%7.2f ms  (min %6.2f)  %s\n", r.ms, r.minMs, r.name));
            }
            if (bestFetchMode >= 0) sb.append("\nFastest fetch style for the real chains: ").append(MpvHookShader.FETCH_NAMES[bestFetchMode]).append('\n');
            return sb.toString();
        }

        public String json() {
            StringBuilder sb = new StringBuilder("{\n");
            sb.append("  \"app\": \"Lumia Player 0.9-test\",\n  \"resolution\": \"1280x720\",\n");
            sb.append("  \"gpu\": ").append(q(gpu)).append(",\n  \"gl_version\": ").append(q(glVersion)).append(",\n");
            sb.append("  \"soc\": ").append(q(soc)).append(",\n  \"device\": ").append(q(device)).append(",\n");
            sb.append("  \"timing\": ").append(q(timing)).append(",\n  \"seconds\": ").append(String.format(Locale.US, "%.2f", seconds)).append(",\n");
            sb.append("  \"best_fetch_mode\": ").append(bestFetchMode).append(",\n");
            if (error != null) sb.append("  \"error\": ").append(q(error)).append(",\n");
            sb.append("  \"rows\": [\n");
            for (int i = 0; i < rows.size(); i++) {
                Row r = rows.get(i);
                sb.append(String.format(Locale.US, "    {\"group\": %s, \"name\": %s, \"ms_median\": %.3f, \"ms_min\": %.3f, \"samples\": %d}%s\n",
                        q(r.group), q(r.name), r.ms, r.minMs, r.samples, i < rows.size() - 1 ? "," : ""));
            }
            return sb.append("  ]\n}\n").toString();
        }

        private static String q(String s) {
            return "\"" + (s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ")) + "\"";
        }
    }

    // ------------------------------------------------------------------------------------------
    private static final int W = 1280, H = 720;
    private static final int GL_TIME_ELAPSED_EXT = 0x88BF, GL_GPU_DISJOINT_EXT = 0x8FBB;
    private static final String VS = "#version 300 es\nin vec2 a_pos;\nout highp vec2 v_pos;\nvoid main(){ v_pos = a_pos * 0.5 + 0.5; gl_Position = vec4(a_pos, 0.0, 1.0); }\n";
    private static final String NOISE_FS = "#version 300 es\nprecision highp float;\nprecision highp sampler2D;\nin highp vec2 v_pos;\nout vec4 o0;\nuniform float seed;\n"
            + "float h(vec2 p){ return fract(sin(dot(p, vec2(12.9898, 78.233)) + seed) * 43758.5453); }\n"
            + "void main(){ vec2 p = gl_FragCoord.xy; o0 = vec4(h(p), h(p + 17.0), h(p + 31.0), h(p + 47.0)) * 2.0 - 1.0; }\n";

    private final Context ctx;
    private final Progress progress;
    private final FloatBuffer quad;
    private boolean timers;
    private int query;
    private final List<int[]> glObjects = new ArrayList<>();   // {kind, id}: 0 tex, 1 fbo, 2 prog
    private int vbo = 0, vao = 0;                             // quad for the "fixes on" path (attribute 0)
    private static final int[] ATTACH0 = {GLES30.GL_COLOR_ATTACHMENT0};
    static final String MALI60V2 = "Anime4K_Restore_Mali_60_v2.glsl";

    public TuneBench(Context ctx, Progress p) {
        this.ctx = ctx == null ? null : ctx.getApplicationContext(); this.progress = p;
        float[] v = {-1, -1, 1, -1, -1, 1, 1, 1};
        quad = ByteBuffer.allocateDirect(v.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        quad.put(v).position(0);
    }

    /** Blocking; call from a background thread. */
    public Result run() {
        Result res = new Result();
        long t0 = SystemClock.elapsedRealtime();
        EGLDisplay dpy = EGL14.EGL_NO_DISPLAY;
        EGLContext ectx = EGL14.EGL_NO_CONTEXT;
        EGLSurface surf = EGL14.EGL_NO_SURFACE;
        boolean current = false;
        try {
            dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            if (dpy == EGL14.EGL_NO_DISPLAY) throw new RuntimeException("eglGetDisplay failed");
            int[] ver = new int[2];
            if (!EGL14.eglInitialize(dpy, ver, 0, ver, 1))
                throw new RuntimeException("eglInitialize failed: 0x" + Integer.toHexString(EGL14.eglGetError()));
            int[] attr = {EGL14.EGL_RENDERABLE_TYPE, 0x40 /* EGL_OPENGL_ES3_BIT_KHR */, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                    EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_NONE};
            EGLConfig[] cfgs = new EGLConfig[1]; int[] num = new int[1];
            if (!EGL14.eglChooseConfig(dpy, attr, 0, cfgs, 0, 1, num, 0) || num[0] < 1 || cfgs[0] == null)
                throw new RuntimeException("eglChooseConfig failed: 0x" + Integer.toHexString(EGL14.eglGetError()));
            ectx = EGL14.eglCreateContext(dpy, cfgs[0], EGL14.EGL_NO_CONTEXT, new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE}, 0);
            if (ectx == EGL14.EGL_NO_CONTEXT)
                throw new RuntimeException("eglCreateContext failed: 0x" + Integer.toHexString(EGL14.eglGetError()));
            surf = EGL14.eglCreatePbufferSurface(dpy, cfgs[0], new int[]{EGL14.EGL_WIDTH, 16, EGL14.EGL_HEIGHT, 16, EGL14.EGL_NONE}, 0);
            if (surf == EGL14.EGL_NO_SURFACE)
                throw new RuntimeException("eglCreatePbufferSurface failed: 0x" + Integer.toHexString(EGL14.eglGetError()));
            if (!EGL14.eglMakeCurrent(dpy, surf, surf, ectx))
                throw new RuntimeException("eglMakeCurrent failed: 0x" + Integer.toHexString(EGL14.eglGetError()));
            current = true;
            res.gpu = GLES20.glGetString(GLES20.GL_RENDERER);
            res.glVersion = GLES20.glGetString(GLES20.GL_VERSION);
            res.soc = socName();
            res.device = android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL + ", Android " + android.os.Build.VERSION.RELEASE;
            String ext = GLES20.glGetString(GLES20.GL_EXTENSIONS);
            timers = ext != null && ext.contains("GL_EXT_disjoint_timer_query");
            res.timing = timers ? "GL_EXT_disjoint_timer_query, median of N draws after warm-up" : "glFinish wall clock (no timer query extension)";
            if (timers) { int[] q = new int[1]; GLES30.glGenQueries(1, q, 0); query = q[0]; }
            int[] id = new int[1];
            GLES20.glGenBuffers(1, id, 0); vbo = id[0];
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vbo);
            GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, 32, quad, GLES20.GL_STATIC_DRAW);
            GLES30.glGenVertexArrays(1, id, 0); vao = id[0];
            GLES30.glBindVertexArray(vao);
            GLES20.glEnableVertexAttribArray(0);
            GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, 0);
            GLES30.glBindVertexArray(0);
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
            benchAll(res);
        } catch (Throwable e) {
            res.error = e.toString();
        } finally {
            // GL objects belong to our context: only delete them while it is actually current.
            // Deleting with no/wrong context current is at best a no-op, at worst another context's ids.
            if (current) {
                for (int[] o : glObjects) {
                    if (o[0] == 0) GLES20.glDeleteTextures(1, new int[]{o[1]}, 0);
                    else if (o[0] == 1) GLES20.glDeleteFramebuffers(1, new int[]{o[1]}, 0);
                    else GLES20.glDeleteProgram(o[1]);
                }
                glObjects.clear();
                if (query != 0) { GLES30.glDeleteQueries(1, new int[]{query}, 0); query = 0; }
                if (vbo != 0) { GLES20.glDeleteBuffers(1, new int[]{vbo}, 0); vbo = 0; }
                if (vao != 0) { GLES30.glDeleteVertexArrays(1, new int[]{vao}, 0); vao = 0; }
                EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            }
            if (surf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, surf);
            if (ectx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ectx);
            // No eglTerminate: EGL_DEFAULT_DISPLAY is process-shared (Media3's GL thread uses the same
            // display); terminating it would tear down EGL under every other user in the process.
        }
        res.seconds = (SystemClock.elapsedRealtime() - t0) / 1000.0;
        return res;
    }

    static String socName() {
        String s = android.os.Build.HARDWARE;
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            String m = android.os.Build.SOC_MODEL, v = android.os.Build.SOC_MANUFACTURER;
            if (m != null && !m.isEmpty() && !m.equals(android.os.Build.UNKNOWN))
                s = (v != null && !v.equals(android.os.Build.UNKNOWN) ? v + " " : "") + m + " (" + android.os.Build.HARDWARE + ")";
        }
        return s;
    }

    // ------------------------------------------------------------------------------------------
    private void benchAll(Result res) throws Exception {
        int noise = link(VS, NOISE_FS);
        int in16 = tex(GLES30.GL_RGBA16F, W, H), in16b = tex(GLES30.GL_RGBA16F, W, H), in8 = tex(GLES30.GL_RGBA8, W, H);
        int out16 = tex(GLES30.GL_RGBA16F, W, H), out16b = tex(GLES30.GL_RGBA16F, W, H), out8 = tex(GLES30.GL_RGBA8, W, H);
        fill(noise, in16, 1f); fill(noise, in16b, 2f); fill(noise, in8, 3f);
        int fbo16 = fbo(out16), fbo8 = fbo(out8), fboMrt = fbo(out16, out16b);

        String G1 = "Fetch style (3x3 conv 8->4, CReLU, mediump, RGBA16F)";
        String[] fetchNames = {"texture() + coord math", "textureOffset", "texelFetch"};
        for (int f = 0; f < 3; f++) synth(res, G1, "3x3 8->4  " + fetchNames[f], conv(f, "mediump", 9, 4, "mat", false, 1), new int[]{in16}, fbo16, 1);

        String G2 = "Storage (3x3 8->4, textureOffset)";
        synth(res, G2, "RGBA16F in/out", conv(1, "mediump", 9, 4, "mat", false, 1), new int[]{in16}, fbo16, 1);
        synth(res, G2, "RGBA8 in/out, x*0.25+0.5 encoding", conv(1, "mediump", 9, 4, "mat", true, 1), new int[]{in8}, fbo8, 1);

        String G3 = "8 output channels (3x3, CReLU in, textureOffset)";
        synth(res, G3, "1 pass, 2 MRT outputs (8->8)", conv(1, "mediump", 9, 4, "mat", false, 2), new int[]{in16}, fboMrt, 1);
        synth(res, G3, "2 passes of 8->4", conv(1, "mediump", 9, 4, "mat", false, 1), new int[]{in16}, fbo16, 2);

        String G4 = "Tap count (8->4, textureOffset)";
        int[] taps = {1, 5, 9, 25};
        for (int t : taps) synth(res, G4, t + " taps", conv(1, "mediump", t, 4, "mat", false, 1), new int[]{in16}, fbo16, 1);

        String G5 = "Precision (3x3 8->4, textureOffset)";
        synth(res, G5, "mediump", conv(1, "mediump", 9, 4, "mat", false, 1), new int[]{in16}, fbo16, 1);
        synth(res, G5, "highp", conv(1, "highp", 9, 4, "mat", false, 1), new int[]{in16}, fbo16, 1);

        String G6 = "Math layout (3x3, textureOffset, mediump)";
        synth(res, G6, "8->4 mat4 * vec4", conv(1, "mediump", 9, 4, "mat", false, 1), new int[]{in16}, fbo16, 1);
        synth(res, G6, "8->4 scalar FMAs", conv(1, "mediump", 9, 4, "scalar", false, 1), new int[]{in16}, fbo16, 1);
        synth(res, G6, "8->1 grey, vec4 FMAs + 1 dot", conv(1, "mediump", 9, 1, "vec4", false, 1), new int[]{in16}, fbo16, 1);
        synth(res, G6, "8->1 grey, dot() per tap", conv(1, "mediump", 9, 1, "dot", false, 1), new int[]{in16}, fbo16, 1);
        synth(res, G6, "3->4 first layer (mat3x4 * rgb)", conv3(), new int[]{in16}, fbo16, 1);
        synth(res, G6, "copy, 1 tap (pass overhead)", "#version 300 es\nprecision mediump float;\nprecision mediump sampler2D;\nin highp vec2 v_pos;\nout vec4 o0;\nuniform sampler2D T0;\nuniform sampler2D T1;\nvoid main(){ o0 = texture(T0, v_pos); }\n", new int[]{in16}, fbo16, 1);

        // ---- v0.9: per-pass overhead with the playback fixes
        String G8 = "Per-pass overhead, v0.9 fixes (8 passes alternating 2 FBOs, ms per pass)";
        int fbo16b = fbo(out16b);
        String EMPTY = "#version 300 es\nprecision mediump float;\nprecision mediump sampler2D;\nin highp vec2 v_pos;\nout vec4 o0;\nuniform sampler2D T0;\nuniform sampler2D T1;\nvoid main(){ o0 = vec4(v_pos, 0.25, 1.0); }\n";
        String COPY = "#version 300 es\nprecision mediump float;\nprecision mediump sampler2D;\nin highp vec2 v_pos;\nout vec4 o0;\nuniform sampler2D T0;\nuniform sampler2D T1;\nvoid main(){ o0 = texture(T0, v_pos); }\n";
        multi(res, G8, "empty pass, v0.8 path (client-array quad, no invalidate)", EMPTY, in16, new int[]{fbo16, fbo16b}, 8, false);
        multi(res, G8, "empty pass, fixes on (invalidate + VAO quad + state off)", EMPTY, in16, new int[]{fbo16, fbo16b}, 8, true);
        multi(res, G8, "copy 1 tap, v0.8 path", COPY, in16, new int[]{fbo16, fbo16b}, 8, false);
        multi(res, G8, "copy 1 tap, fixes on", COPY, in16, new int[]{fbo16, fbo16b}, 8, true);

        // ---- v0.9: NEAREST vs LINEAR on a texel-centre conv
        String G9 = "Filter (3x3 8->4, textureOffset; same-size input read at texel centres)";
        synth(res, G9, "input GL_LINEAR", conv(1, "mediump", 9, 4, "mat", false, 1), new int[]{in16}, fbo16, 1);
        filter(in16, GLES20.GL_NEAREST);
        synth(res, G9, "input GL_NEAREST", conv(1, "mediump", 9, 4, "mat", false, 1), new int[]{in16}, fbo16, 1);
        filter(in16, GLES20.GL_LINEAR);

        // ---- v0.9: packed RGBA32UI vs 2x RGBA16F for an 8-channel input
        String G10 = "Packed storage (3x3, 8 stored channels in (ReLU) -> 4, mediump)";
        int pk = texU(W, H);
        int pkFill = link(VS, PACK_FS);
        fillPacked(pkFill, pk);
        synth(res, G10, "2x RGBA16F, textureOffset (18 fetches)", conv8(0), new int[]{in16, in16b}, fbo16, 1);
        synth(res, G10, "2x RGBA16F, texelFetch (18 fetches)", conv8(1), new int[]{in16, in16b}, fbo16, 1);
        synth(res, G10, "1x RGBA32UI packHalf2x16, texelFetch + 4 unpackHalf2x16 (9 fetches)", conv8(2), new int[]{pk}, fbo16, 1);
        synth(res, G10, "1x RGBA32UI packHalf2x16, textureOffset NEAREST (9 fetches)", conv8(3), new int[]{pk}, fbo16, 1);
        int outPk = texU(W, H), fboPk = fbo(outPk);
        synth(res, G10, "write side: 8->8 one pass into 1x RGBA32UI (vs MRT row above)", convPackedOut(), new int[]{in16}, fboPk, 1);

        // ---- real chains, each fetch style, with the playback fixes (invalidate + NEAREST where exact)
        String G7 = "Shipped chains (AI at 1280x720 unless noted; v0.9 fixes on)";
        double[] sMs = new double[3];
        for (int f = 0; f < 3; f++) sMs[f] = chain(res, G7, "Restore S, " + fetchNames[f], new String[]{"Anime4K_Restore_CNN_S.glsl"}, W, H, f, in16, true, true);
        int best = 0; for (int f = 1; f < 3; f++) if (sMs[f] > 0 && (sMs[best] <= 0 || sMs[f] < sMs[best])) best = f;
        res.bestFetchMode = sMs[best] > 0 ? best : -1;
        int bf = Math.max(0, res.bestFetchMode);
        if (hasAsset(MALI60V2)) chain(res, G7, "Mali 60 v2, " + fetchNames[bf], new String[]{MALI60V2}, W, H, bf, in16, true, true);
        chain(res, G7, "Lite 3x3, " + fetchNames[bf], new String[]{"Anime4K_Restore_Lite_3x3.glsl"}, W, H, bf, in16, true, true);
        chain(res, G7, "Mali HQ, " + fetchNames[bf], new String[]{"Anime4K_Restore_Mali_HQ.glsl"}, W, H, bf, in16, true, true);
        int lo = tex(GLES30.GL_RGBA16F, 854, 480); fill(noise, lo, 4f, 854, 480);
        chain(res, G7, "Mali Upscale x2, 854x480 -> 1708x960 -> 1280x720, " + fetchNames[bf], new String[]{"Anime4K_Upscale_Mali_x2.glsl"}, 854, 480, bf, lo, true, true);
        chain(res, G7, "Mali HQ + Upscale x2 from 854x480, " + fetchNames[bf], new String[]{"Anime4K_Restore_Mali_HQ.glsl", "Anime4K_Upscale_Mali_x2.glsl"}, 854, 480, bf, lo, true, true);

        // ---- v0.9: the fixes one at a time on real chains
        String G11 = "Invalidate / NEAREST on real chains (" + fetchNames[bf] + ")";
        String[] hq = {"Anime4K_Restore_Mali_HQ.glsl"}, l3 = {"Anime4K_Restore_Lite_3x3.glsl"};
        chain(res, G11, "Mali HQ, v0.8 path (no invalidate, LINEAR)", hq, W, H, bf, in16, false, false);
        chain(res, G11, "Mali HQ, invalidate + VAO + state off, LINEAR", hq, W, H, bf, in16, true, false);
        chain(res, G11, "Mali HQ, invalidate + VAO + state off, NEAREST", hq, W, H, bf, in16, true, true);
        chain(res, G11, "Lite 3x3, v0.8 path (no invalidate, LINEAR)", l3, W, H, bf, in16, false, false);
        chain(res, G11, "Lite 3x3, invalidate + VAO + state off, NEAREST", l3, W, H, bf, in16, true, true);
        if (hasAsset(MALI60V2)) chain(res, G11, "Mali 60 v2, v0.8 path (no invalidate, LINEAR)", new String[]{MALI60V2}, W, H, bf, in16, false, false);
    }

    private boolean hasAsset(String f) {
        try { ctx.getAssets().open("shaders/" + f).close(); return true; } catch (Exception e) { return false; }
    }

    private static void filter(int t, int f) {
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, f);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, f);
    }

    /** Fixed-function state off + invalidate of the bound draw FBO (what playback does per pass in v0.9). */
    private static void fixesBeforeDraw() {
        GLES30.glInvalidateFramebuffer(GLES30.GL_FRAMEBUFFER, 1, ATTACH0, 0);
    }

    private static void stateOff() {
        GLES20.glDisable(GLES20.GL_BLEND); GLES20.glDisable(GLES20.GL_DEPTH_TEST); GLES20.glDisable(GLES20.GL_STENCIL_TEST);
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST); GLES20.glDisable(GLES20.GL_DITHER); GLES20.glDisable(GLES20.GL_CULL_FACE);
    }

    /** `passes` draws of one shader, alternating between FBOs (a new render pass each time); reports ms per pass. */
    private void multi(Result res, String group, String name, String fs, int input, int[] fbos, int passes, boolean fixes) {
        progress.onProgress(name);
        int mark = glObjects.size();
        int p = linkAt0(VS, fs);
        int t0loc = GLES20.glGetUniformLocation(p, "T0");
        Runnable draw = () -> {
            if (fixes) { stateOff(); GLES30.glBindVertexArray(vao); }
            GLES20.glUseProgram(p);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, input);
            if (t0loc >= 0) GLES20.glUniform1i(t0loc, 0);
            for (int k = 0; k < passes; k++) {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbos[k % fbos.length]);
                GLES20.glViewport(0, 0, W, H);
                if (fixes) { fixesBeforeDraw(); GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4); }
                else drawQuad(0);
            }
            if (fixes) GLES30.glBindVertexArray(0);
        };
        double[] t = time(draw, 20);
        res.rows.add(new Row(group, name, t[0] / passes, t[1] / passes, (int) t[2]));
        freeFrom(mark);
    }

    // ---------------------------------------------------------------- synthetic shader generator
    private int wseed = 1;
    private String w() {   // deterministic pseudo-random non-zero weights so nothing constant-folds
        wseed = wseed * 1103515245 + 12345;
        float v = ((wseed >>> 8) & 0xffff) / 65535f * 0.5f - 0.25f;
        if (Math.abs(v) < 0.01f) v += 0.03f;
        return String.format(Locale.US, "%.5f", v);
    }
    private String ws(int n) { StringBuilder s = new StringBuilder(); for (int i = 0; i < n; i++) s.append(i > 0 ? ", " : "").append(w()); return s.toString(); }

    private static int[][] tapList(int n) {
        if (n == 1) return new int[][]{{0, 0}};
        if (n == 5) return new int[][]{{0, 0}, {-1, 0}, {1, 0}, {0, -1}, {0, 1}};
        int r = n == 25 ? 2 : 1; List<int[]> l = new ArrayList<>();
        for (int x = -r; x <= r; x++) for (int y = -r; y <= r; y++) l.add(new int[]{x, y});
        return l.toArray(new int[0][]);
    }

    private static String fetch(int mode, int x, int y) {
        switch (mode) {
            case 0: return "texture(T0, v_pos + pt * vec2(" + x + ".0, " + y + ".0))";
            case 1: return "textureOffset(T0, v_pos, ivec2(" + x + ", " + y + "))";
            default: return "texelFetch(T0, clamp(ivec2(gl_FragCoord.xy) + ivec2(" + x + ", " + y + "), ivec2(0), ivec2(" + (W - 1) + ", " + (H - 1) + ")), 0)";
        }
    }

    /** CReLU conv over one RGBA input (8 effective channels). layout: mat | scalar | vec4 (grey) | dot (grey). */
    private String conv(int fmode, String prec, int ntaps, int nout, String layout, boolean rgba8, int mrt) {
        StringBuilder s = new StringBuilder("#version 300 es\nprecision " + prec + " float;\nprecision " + prec + " sampler2D;\nin highp vec2 v_pos;\n");
        if (mrt == 2) s.append("layout(location = 0) out vec4 o0;\nlayout(location = 1) out vec4 o1;\n"); else s.append("out vec4 o0;\n");
        s.append("uniform sampler2D T0;\nuniform sampler2D T1;\nuniform highp vec2 pt;\nvoid main() {\n");
        boolean grey = nout == 1;
        if (layout.equals("scalar")) s.append(" float r0 = ").append(w()).append(", r1 = ").append(w()).append(", r2 = ").append(w()).append(", r3 = ").append(w()).append(";\n");
        else if (layout.equals("dot")) s.append(" float r = ").append(w()).append(";\n");
        else s.append(" vec4 r = vec4(").append(ws(4)).append(");\n");
        if (mrt == 2) s.append(" vec4 r2 = vec4(").append(ws(4)).append(");\n");
        int k = 0;
        for (int[] t : tapList(ntaps)) {
            String f = fetch(fmode, t[0], t[1]);
            s.append(" vec4 t").append(k).append(" = ").append(rgba8 ? "(" + f + " * 4.0 - 2.0)" : f).append(";\n");
            s.append(" vec4 a").append(k).append(" = max(t").append(k).append(", 0.0), b").append(k).append(" = max(-t").append(k).append(", 0.0);\n");
            String a = "a" + k, b = "b" + k;
            switch (layout) {
                case "mat":
                    s.append(" r += mat4(").append(ws(16)).append(") * ").append(a).append(" + mat4(").append(ws(16)).append(") * ").append(b).append(";\n");
                    if (mrt == 2) s.append(" r2 += mat4(").append(ws(16)).append(") * ").append(a).append(" + mat4(").append(ws(16)).append(") * ").append(b).append(";\n");
                    break;
                case "scalar":
                    for (int o = 0; o < 4; o++) {
                        s.append(" r").append(o).append(" += ");
                        String[] comp = {"x", "y", "z", "w"};
                        for (int c = 0; c < 8; c++)
                            s.append(c > 0 ? " + " : "").append(w()).append(" * ").append(c < 4 ? a : b).append('.').append(comp[c % 4]);
                        s.append(";\n");
                    }
                    break;
                case "vec4":
                    s.append(" r += vec4(").append(ws(4)).append(") * ").append(a).append(" + vec4(").append(ws(4)).append(") * ").append(b).append(";\n");
                    break;
                default:   // dot
                    s.append(" r += dot(vec4(").append(ws(4)).append("), ").append(a).append(") + dot(vec4(").append(ws(4)).append("), ").append(b).append(");\n");
            }
            k++;
        }
        String res = layout.equals("scalar") ? "vec4(r0, r1, r2, r3)" : layout.equals("dot") ? "vec4(r)" : grey ? "vec4(dot(r, vec4(1.0)))" : "r";
        s.append(" o0 = ").append(rgba8 ? "clamp(" + res + " * 0.25 + 0.5, 0.0, 1.0)" : res).append(";\n");
        if (mrt == 2) s.append(" o1 = r2;\n");
        return s.append("}\n").toString();
    }

    /** 3x3, 8 stored channels (ReLU) -> 4. form 0/1: two RGBA16F (textureOffset / texelFetch);
     *  2/3: one RGBA32UI holding 8 fp16 (packHalf2x16), texelFetch / textureOffset (NEAREST). */
    private String conv8(int form) {
        boolean packed = form >= 2;
        StringBuilder s = new StringBuilder("#version 300 es\nprecision mediump float;\nprecision mediump sampler2D;\nprecision highp usampler2D;\nin highp vec2 v_pos;\nout vec4 o0;\n");
        s.append(packed ? "uniform highp usampler2D T0;\n" : "uniform sampler2D T0;\nuniform sampler2D T1;\n");
        s.append("uniform highp vec2 pt;\nvoid main() {\n vec4 r = vec4(").append(ws(4)).append(");\n");
        int k = 0;
        for (int[] t : tapList(9)) {
            String c = "clamp(ivec2(gl_FragCoord.xy) + ivec2(" + t[0] + ", " + t[1] + "), ivec2(0), ivec2(" + (W - 1) + ", " + (H - 1) + "))";
            String o = "v_pos, ivec2(" + t[0] + ", " + t[1] + ")";
            if (packed) {
                s.append(" highp uvec4 q").append(k).append(" = ").append(form == 2 ? "texelFetch(T0, " + c + ", 0)" : "textureOffset(T0, " + o + ")").append(";\n");
                s.append(" vec4 a").append(k).append(" = max(vec4(unpackHalf2x16(q").append(k).append(".x), unpackHalf2x16(q").append(k).append(".y)), 0.0);\n");
                s.append(" vec4 b").append(k).append(" = max(vec4(unpackHalf2x16(q").append(k).append(".z), unpackHalf2x16(q").append(k).append(".w)), 0.0);\n");
            } else {
                s.append(" vec4 a").append(k).append(" = max(").append(form == 0 ? "textureOffset(T0, " + o + ")" : "texelFetch(T0, " + c + ", 0)").append(", 0.0);\n");
                s.append(" vec4 b").append(k).append(" = max(").append(form == 0 ? "textureOffset(T1, " + o + ")" : "texelFetch(T1, " + c + ", 0)").append(", 0.0);\n");
            }
            s.append(" r += mat4(").append(ws(16)).append(") * a").append(k).append(" + mat4(").append(ws(16)).append(") * b").append(k).append(";\n");
            k++;
        }
        return s.append(" o0 = r;\n}\n").toString();
    }

    /** 3x3 CReLU 8->8 in one pass, the 8 results packed into one RGBA32UI target (write-side of the packed layout). */
    private String convPackedOut() {
        StringBuilder s = new StringBuilder("#version 300 es\nprecision mediump float;\nprecision mediump sampler2D;\nin highp vec2 v_pos;\nout highp uvec4 o0;\nuniform sampler2D T0;\nuniform sampler2D T1;\nvoid main() {\n");
        s.append(" vec4 r = vec4(").append(ws(4)).append("), r2 = vec4(").append(ws(4)).append(");\n");
        int k = 0;
        for (int[] t : tapList(9)) {
            s.append(" vec4 t").append(k).append(" = textureOffset(T0, v_pos, ivec2(").append(t[0]).append(", ").append(t[1]).append("));\n");
            s.append(" vec4 a").append(k).append(" = max(t").append(k).append(", 0.0), b").append(k).append(" = max(-t").append(k).append(", 0.0);\n");
            s.append(" r += mat4(").append(ws(16)).append(") * a").append(k).append(" + mat4(").append(ws(16)).append(") * b").append(k).append(";\n");
            s.append(" r2 += mat4(").append(ws(16)).append(") * a").append(k).append(" + mat4(").append(ws(16)).append(") * b").append(k).append(";\n");
            k++;
        }
        return s.append(" o0 = uvec4(packHalf2x16(r.xy), packHalf2x16(r.zw), packHalf2x16(r2.xy), packHalf2x16(r2.zw));\n}\n").toString();
    }

    static final String PACK_FS = "#version 300 es\nprecision highp float;\nin highp vec2 v_pos;\nout highp uvec4 o0;\nuniform float seed;\n"
            + "float h(vec2 p){ return fract(sin(dot(p, vec2(12.9898, 78.233)) + seed) * 43758.5453) * 2.0 - 1.0; }\n"
            + "void main(){ vec2 p = gl_FragCoord.xy; o0 = uvec4(packHalf2x16(vec2(h(p), h(p + 17.0))), packHalf2x16(vec2(h(p + 31.0), h(p + 47.0))),"
            + " packHalf2x16(vec2(h(p + 59.0), h(p + 71.0))), packHalf2x16(vec2(h(p + 83.0), h(p + 97.0)))); }\n";

    private String conv3() {
        StringBuilder s = new StringBuilder("#version 300 es\nprecision mediump float;\nprecision mediump sampler2D;\nin highp vec2 v_pos;\nout vec4 o0;\nuniform sampler2D T0;\nuniform sampler2D T1;\nvoid main() {\n vec4 r = vec4(" + ws(4) + ");\n");
        for (int[] t : tapList(9)) s.append(" r += mat3x4(").append(ws(12)).append(") * ").append(fetch(1, t[0], t[1])).append(".rgb;\n");
        return s.append(" o0 = r;\n}\n").toString();
    }

    // ---------------------------------------------------------------- timing
    private void synth(Result res, String group, String name, String fs, int[] inputs, int fboId, int repeat) throws Exception {
        progress.onProgress(name);
        int mark = glObjects.size();
        int p = link(VS, fs);
        int pos = GLES20.glGetAttribLocation(p, "a_pos");
        int ptLoc = GLES20.glGetUniformLocation(p, "pt");
        Runnable draw = () -> {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboId);
            GLES20.glViewport(0, 0, W, H);
            GLES20.glUseProgram(p);
            for (int i = 0; i < 2; i++) {
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + i);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, inputs[Math.min(i, inputs.length - 1)]);
                GLES20.glUniform1i(GLES20.glGetUniformLocation(p, "T" + i), i);
            }
            if (ptLoc >= 0) GLES20.glUniform2f(ptLoc, 1f / W, 1f / H);
            for (int r = 0; r < repeat; r++) drawQuad(pos);
        };
        double[] t = time(draw, 20);
        res.rows.add(new Row(group, name, t[0], t[1], (int) t[2]));
        freeFrom(mark);
    }

    /** Runs a real chain of hook shaders through the app's own generator. Returns median ms or -1. */
    private double chain(Result res, String group, String name, String[] files, int inW, int inH, int fetchMode, int inputTex,
                         boolean fixes, boolean nearest) {
        progress.onProgress(name);
        int mark = glObjects.size();
        try {
            List<MpvHookShader.Pass> passes = new ArrayList<>();
            for (String f : files) passes.addAll(MpvHookShader.parse(asset(f)));
            Map<String, int[]> sizes = new HashMap<>();
            Map<String, Integer> texOf = new HashMap<>();
            sizes.put("MAIN", new int[]{inW, inH}); sizes.put("NATIVE", new int[]{inW, inH}); sizes.put("OUTPUT", new int[]{W, H});
            texOf.put("MAIN", inputTex); texOf.put("NATIVE", inputTex);
            final List<int[]> steps = new ArrayList<>();          // {prog, fbo, w, h, pos}
            final List<int[]> stepTex = new ArrayList<>();
            final List<float[]> stepSize = new ArrayList<>();
            final List<MpvHookShader.Pass> stepPass = new ArrayList<>();
            List<MpvHookShader.Pass> all = new ArrayList<>(passes);
            // resize to 1280x720 at the end if the chain changes the size (upscale)
            for (int pass = 0; pass <= all.size(); pass++) {
                MpvHookShader.Pass p;
                if (pass == all.size()) {
                    int[] m = sizes.get("MAIN");
                    if (m[0] == W && m[1] == H) break;
                    p = MpvHookShader.resizePass(W, H); all.add(p);
                } else p = all.get(pass);
                sizes.put("HOOKED", sizes.get(p.hook)); texOf.put("HOOKED", texOf.get(p.hook));
                if (p.when != null && MpvHookShader.eval(p.when, sizes) == 0) continue;
                int[] hs = sizes.get(p.hook);
                int w = p.width != null ? (int) Math.round(MpvHookShader.eval(p.width, sizes)) : hs[0];
                int h = p.height != null ? (int) Math.round(MpvHookShader.eval(p.height, sizes)) : hs[1];
                int[][] bs = new int[p.binds.size()][];
                int[] bt = new int[p.binds.size()];
                float[] bsz = new float[p.binds.size() * 2];
                for (int b = 0; b < bs.length; b++) {
                    bs[b] = sizes.get(p.binds.get(b)); bt[b] = texOf.get(p.binds.get(b));
                    bsz[2 * b] = bs[b][0]; bsz[2 * b + 1] = bs[b][1];
                }
                int prog = linkAt0(VS, p.fragmentSource(true, false, fetchMode, bs, w, h));
                int out = tex(GLES30.GL_RGBA16F, w, h), fb = fbo(out);
                // uniform locations: per bind raw, size, pt
                int[] locs = new int[bt.length * 3];
                for (int b = 0; b < bt.length; b++) {
                    String n = p.binds.get(b);
                    locs[3 * b] = GLES20.glGetUniformLocation(prog, n + "_raw");
                    locs[3 * b + 1] = GLES20.glGetUniformLocation(prog, n + "_size");
                    locs[3 * b + 2] = GLES20.glGetUniformLocation(prog, n + "_pt");
                }
                steps.add(new int[]{prog, fb, w, h, GLES20.glGetAttribLocation(prog, "a_pos"), out});
                int[] tl = new int[bt.length * 4];
                for (int b = 0; b < bt.length; b++) { tl[4 * b] = bt[b]; tl[4 * b + 1] = locs[3 * b]; tl[4 * b + 2] = locs[3 * b + 1]; tl[4 * b + 3] = locs[3 * b + 2]; }
                stepTex.add(tl); stepSize.add(bsz); stepPass.add(p);
                sizes.put(p.target(), new int[]{w, h}); texOf.put(p.target(), out);
            }
            // NEAREST where exact: every reader of a step's output has its size and reads texel centres only
            int nNear = 0;
            for (int k = 0; k < steps.size(); k++) {
                int outTex = stepOutTex(steps.get(k));
                boolean ok = nearest, read = false;
                for (int i = 0; ok && i < steps.size(); i++) {
                    int[] tl = stepTex.get(i);
                    for (int b = 0; b < tl.length / 4; b++) if (tl[4 * b] == outTex) {
                        read = true;
                        int[] st = steps.get(i);
                        if (st[2] != steps.get(k)[2] || st[3] != steps.get(k)[3] || !stepPass.get(i).samplesAtTexelCentres(stepPass.get(i).binds.get(b))) ok = false;
                    }
                }
                filter(outTex, ok && read ? GLES20.GL_NEAREST : GLES20.GL_LINEAR);
                if (ok && read) nNear++;
            }
            final int nearCount = nNear;
            Runnable draw = () -> {
                if (fixes) { stateOff(); GLES30.glBindVertexArray(vao); }
                for (int i = 0; i < steps.size(); i++) {
                    int[] st = steps.get(i), tl = stepTex.get(i); float[] sz = stepSize.get(i);
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, st[1]);
                    GLES20.glViewport(0, 0, st[2], st[3]);
                    if (fixes) fixesBeforeDraw();
                    GLES20.glUseProgram(st[0]);
                    for (int b = 0; b < tl.length / 4; b++) {
                        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + b);
                        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tl[4 * b]);
                        if (!fixes) {   // v0.8 path: uniforms every frame
                            GLES20.glUniform1i(tl[4 * b + 1], b);
                            GLES20.glUniform2f(tl[4 * b + 2], sz[2 * b], sz[2 * b + 1]);
                            GLES20.glUniform2f(tl[4 * b + 3], 1f / sz[2 * b], 1f / sz[2 * b + 1]);
                        }
                    }
                    if (fixes) GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4); else drawQuad(st[4]);
                }
                if (fixes) GLES30.glBindVertexArray(0);
            };
            if (fixes) {   // v0.9 path: uniforms set once
                for (int i = 0; i < steps.size(); i++) {
                    int[] st = steps.get(i), tl = stepTex.get(i); float[] sz = stepSize.get(i);
                    GLES20.glUseProgram(st[0]);
                    for (int b = 0; b < tl.length / 4; b++) {
                        GLES20.glUniform1i(tl[4 * b + 1], b);
                        GLES20.glUniform2f(tl[4 * b + 2], sz[2 * b], sz[2 * b + 1]);
                        GLES20.glUniform2f(tl[4 * b + 3], 1f / sz[2 * b], 1f / sz[2 * b + 1]);
                    }
                }
            }
            double[] t = time(draw, 10);
            res.rows.add(new Row(group, name + "  (" + steps.size() + " passes" + (nearest ? ", " + nearCount + " NEAREST" : "") + ")", t[0], t[1], (int) t[2]));
            return t[0];
        } catch (Throwable e) {
            res.rows.add(new Row(group, name + "  FAILED: " + e.getMessage(), -1, -1, 0));
            return -1;
        } finally {
            freeFrom(mark);   // chains allocate full-size RGBA16F targets: free them right away
        }
    }

    private static int stepOutTex(int[] st) { return st[5]; }

    private void freeFrom(int mark) {
        while (glObjects.size() > mark) {
            int[] o = glObjects.remove(glObjects.size() - 1);
            if (o[0] == 0) GLES20.glDeleteTextures(1, new int[]{o[1]}, 0);
            else if (o[0] == 1) GLES20.glDeleteFramebuffers(1, new int[]{o[1]}, 0);
            else GLES20.glDeleteProgram(o[1]);
        }
    }

    /** Returns {median ms, min ms, samples}. Warm-up first; disjoint samples are dropped. */
    private double[] time(Runnable draw, int n) {
        for (int i = 0; i < 4; i++) draw.run();
        GLES20.glFinish();
        // a first timed draw tells how heavy this is; keep each variant around 0.3 s
        double[] ms = new double[n];
        int got = 0;
        int[] v = new int[1];
        for (int i = 0; i < n; i++) {
            double t;
            if (timers) {
                GLES20.glGetIntegerv(GL_GPU_DISJOINT_EXT, v, 0);   // clears the disjoint flag
                GLES30.glBeginQuery(GL_TIME_ELAPSED_EXT, query);
                draw.run();
                GLES30.glEndQuery(GL_TIME_ELAPSED_EXT);
                GLES30.glGetQueryObjectuiv(query, GLES30.GL_QUERY_RESULT, v, 0);
                long ns = v[0] & 0xffffffffL;
                GLES20.glGetIntegerv(GL_GPU_DISJOINT_EXT, v, 0);
                if (v[0] != 0) continue;
                t = ns / 1e6;
            } else {
                long a = System.nanoTime();
                draw.run();
                GLES20.glFinish();
                t = (System.nanoTime() - a) / 1e6;
            }
            ms[got++] = t;
            if (i == 2 && t > 40) n = Math.min(n, 6);
        }
        if (got == 0) return new double[]{-1, -1, 0};
        double[] s = Arrays.copyOf(ms, got);
        Arrays.sort(s);
        return new double[]{s[got / 2], s[0], got};
    }

    // ---------------------------------------------------------------- GL helpers
    private void drawQuad(int loc) {
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
        GLES20.glEnableVertexAttribArray(loc);
        GLES20.glVertexAttribPointer(loc, 2, GLES20.GL_FLOAT, false, 0, quad);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(loc);
    }

    private int tex(int fmt, int w, int h) {
        int[] id = new int[1];
        GLES20.glGenTextures(1, id, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id[0]);
        GLES30.glTexStorage2D(GLES20.GL_TEXTURE_2D, 1, fmt, w, h);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        glObjects.add(new int[]{0, id[0]});
        return id[0];
    }

    /** RGBA32UI texture (integer: NEAREST only). */
    private int texU(int w, int h) {
        int[] id = new int[1];
        GLES20.glGenTextures(1, id, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id[0]);
        GLES30.glTexStorage2D(GLES20.GL_TEXTURE_2D, 1, GLES30.GL_RGBA32UI, w, h);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        glObjects.add(new int[]{0, id[0]});
        return id[0];
    }

    private void fillPacked(int prog, int t) {
        int f = fbo(t);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, f);
        GLES20.glViewport(0, 0, W, H);
        GLES20.glUseProgram(prog);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "seed"), 5f);
        drawQuad(GLES20.glGetAttribLocation(prog, "a_pos"));
        GLES20.glFinish();
    }

    private int fbo(int... texs) {
        int[] id = new int[1];
        GLES20.glGenFramebuffers(1, id, 0);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, id[0]);
        int[] bufs = new int[texs.length];
        for (int i = 0; i < texs.length; i++) {
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0 + i, GLES20.GL_TEXTURE_2D, texs[i], 0);
            bufs[i] = GLES20.GL_COLOR_ATTACHMENT0 + i;
        }
        GLES30.glDrawBuffers(bufs.length, bufs, 0);
        int st = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER);
        if (st != GLES20.GL_FRAMEBUFFER_COMPLETE) throw new RuntimeException("FBO incomplete " + st);
        glObjects.add(new int[]{1, id[0]});
        return id[0];
    }

    private void fill(int noiseProg, int t, float seed) { fill(noiseProg, t, seed, W, H); }

    private void fill(int noiseProg, int t, float seed, int w, int h) {
        int f = fbo(t);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, f);
        GLES20.glViewport(0, 0, w, h);
        GLES20.glUseProgram(noiseProg);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(noiseProg, "seed"), seed);
        drawQuad(GLES20.glGetAttribLocation(noiseProg, "a_pos"));
        GLES20.glFinish();
    }

    private int link(String vs, String fs) throws RuntimeException { return linkAt0(vs, fs); }

    /** a_pos is bound to attribute 0, so the shared VAO quad works with every program. */
    private int linkAt0(String vs, String fs) throws RuntimeException {
        int p = GLES20.glCreateProgram();
        if (p == 0) throw new RuntimeException("glCreateProgram failed");
        int v = 0, f = 0;
        try {
            v = compile(GLES20.GL_VERTEX_SHADER, vs);
            f = compile(GLES20.GL_FRAGMENT_SHADER, fs);
            GLES20.glAttachShader(p, v); GLES20.glAttachShader(p, f);
            GLES20.glBindAttribLocation(p, 0, "a_pos");
            GLES20.glLinkProgram(p);
            int[] ok = new int[1];
            GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
            if (ok[0] == 0) throw new RuntimeException("link: " + GLES20.glGetProgramInfoLog(p));
        } catch (RuntimeException e) {
            GLES20.glDeleteProgram(p);
            throw e;
        } finally {
            if (v != 0) GLES20.glDeleteShader(v);
            if (f != 0) GLES20.glDeleteShader(f);
        }
        glObjects.add(new int[]{2, p});
        return p;
    }

    private int compile(int type, String src) {
        int s = GLES20.glCreateShader(type);
        if (s == 0) throw new RuntimeException("glCreateShader failed");
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) { String log = GLES20.glGetShaderInfoLog(s); GLES20.glDeleteShader(s); throw new RuntimeException("compile: " + log); }
        return s;
    }

    private String asset(String f) throws java.io.IOException {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(ctx.getAssets().open("shaders/" + f)))) {
            String l; while ((l = r.readLine()) != null) sb.append(l).append('\n');
        }
        return sb.toString();
    }

    /** Writes the synthetic shaders to dir (dev check with glslang); not used by the app. */
    public static Map<String, String> synthSources() {
        TuneBench b = new TuneBench(null, null);
        Map<String, String> m = new java.util.LinkedHashMap<>();
        for (int f = 0; f < 3; f++) m.put("conv_f" + f, b.conv(f, "mediump", 9, 4, "mat", false, 1));
        m.put("rgba8", b.conv(1, "mediump", 9, 4, "mat", true, 1));
        m.put("mrt", b.conv(1, "mediump", 9, 4, "mat", false, 2));
        for (int t : new int[]{1, 5, 25}) m.put("taps" + t, b.conv(1, "mediump", t, 4, "mat", false, 1));
        m.put("highp", b.conv(1, "highp", 9, 4, "mat", false, 1));
        m.put("scalar", b.conv(1, "mediump", 9, 4, "scalar", false, 1));
        m.put("grey_vec4", b.conv(1, "mediump", 9, 1, "vec4", false, 1));
        m.put("grey_dot", b.conv(1, "mediump", 9, 1, "dot", false, 1));
        m.put("conv3", b.conv3());
        for (int f = 0; f < 4; f++) m.put("conv8_form" + f, b.conv8(f));
        m.put("packed_out", b.convPackedOut());
        m.put("pack_fill", PACK_FS);
        m.put("noise", NOISE_FS);
        return m;
    }
}
