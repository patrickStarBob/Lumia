package bob.lumia.play;

import android.content.Context;
import android.opengl.GLES20;
import android.opengl.GLES30;
import android.util.Log;

import androidx.annotation.OptIn;
import androidx.media3.common.VideoFrameProcessingException;
import androidx.media3.common.util.Size;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.effect.BaseGlShaderProgram;
import androidx.media3.effect.GlEffect;
import androidx.media3.effect.GlShaderProgram;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Media3 video effect running a chain of mpv-style hook shaders (Anime4K etc.) with our own GL.
 *
 * Performance design:
 *  - procCap: the neural passes run on a frame whose short side is at most procCap
 *    (e.g. 540). Bigger inputs are box-downscaled first, then Anime4K upscales x2.
 *  - half precision math/storage (mediump + RGBA16F); coordinates stay highp.
 *  - the last pass renders straight into Media3's output when sizes match (no extra blit).
 *  - everything is resolved in configure(); drawFrame() does no allocations or lookups.
 *  - v0.9 per-pass overhead cuts, one option ("per-pass fixes"; alpha4: OFF by default on Mali GPUs, where
 *    John's v0.9 Tune measured no gain, Mali HQ 31.02 ms without vs 32.11 ms with): every intermediate FBO is invalidated before it is
 *    drawn (glInvalidateFramebuffer: no tile load from memory), blend/depth/stencil/scissor/dither/cull
 *    are off, the quad lives in a VBO (+VAO on ES3), sampler units and size uniforms are set once at
 *    configure(), texture binds are skipped when unchanged, intermediates are immutable
 *    (glTexStorage2D) and only reallocated when configure() runs (size change / live swap).
 *  - optional GL_NEAREST on intermediates that are only read at texel centres by same-size passes
 *    (identical output; resizes and depth-to-space keep GL_LINEAR).
 */
@OptIn(markerClass = UnstableApi.class)
public final class ShaderChainEffect implements GlEffect {

    public interface StatsListener {
        void onConfigured(int inW, int inH, int procW, int procH, int outW, int outH, int activePasses, String glVersion, String glRenderer);
        /** Source frame rate measured from the presentation timestamps reaching the effect. */
        default void onSourceFps(float fps) { }
        /** GPU timing summary, ~every 30 frames, when GL_EXT_disjoint_timer_query is available. */
        default void onTimings(String summary) { }
    }

    /** Shaders that are post-filters: they run after the chain has been resized to the output size. */
    public static boolean isPostFilter(String file) { return file.startsWith("Sharpen_"); }
    /** Upscalers: with "AI at display size" they only run when the source is smaller than the display. */
    public static boolean isUpscale(String file) { return file.contains("Upscale"); }
    /** procCap value meaning "run the AI so that its result lands at the output (display) size". */
    public static final int PROC_OUTPUT = -1;

    /** The chain to run; swapped live with setChain() without rebuilding the player. */
    private static final class Config {
        final List<String> files; final int procCap; final int version; final int fetchMode;
        final boolean invalidate, nearest;
        Config(List<String> f, int c, int v, int fm, boolean inv, boolean near) {
            files = f; procCap = c; version = v; fetchMode = fm; invalidate = inv; nearest = near;
        }
    }
    private volatile Config cfg;

    // ---- ambient mode sampling (1.0-alpha2): a tiny async readback of the Lumia output, so ambient works on the
    // hardware/effects path where PixelCopy of the SurfaceView is not reliable. Off unless the UI asks for it.
    private volatile boolean ambientWanted = false;
    private volatile int[] ambientPx = null;        // 16x9 ARGB, top row first
    private volatile long ambientAtMs = 0;
    /** Ask the GL thread to sample the output every ~250 ms (two tiny draws + an async PBO read, no stall). */
    public void setAmbientSampling(boolean on) { ambientWanted = on; }
    /** Latest 16x9 ARGB sample of the Lumia output (top row first), or null if none in the last [maxAgeMs]. */
    public int[] ambientSample(long maxAgeMs) {
        int[] px = ambientPx;
        return px != null && android.os.SystemClock.uptimeMillis() - ambientAtMs <= maxAgeMs ? px : null;
    }
    /** 64x36 RGBA readback (row 0 = bottom, GL order) to 16x9 ARGB (row 0 = top): 4x4 box average per cell. */
    public static int[] downsampleAmbient(byte[] rgba, int w, int h) {
        int[] out = new int[16 * 9];
        int bx = w / 16, by = h / 9;
        for (int cy = 0; cy < 9; cy++) for (int cx = 0; cx < 16; cx++) {
            int r = 0, g = 0, b = 0, n = 0;
            for (int y = cy * by; y < (cy + 1) * by; y++) for (int x = cx * bx; x < (cx + 1) * bx; x++) {
                int o = ((h - 1 - y) * w + x) * 4;
                r += rgba[o] & 255; g += rgba[o + 1] & 255; b += rgba[o + 2] & 255; n++;
            }
            if (n == 0) n = 1;
            out[cy * 16 + cx] = 0xFF000000 | ((r / n) << 16) | ((g / n) << 8) | (b / n);
        }
        return out;
    }
    private volatile android.content.res.AssetManager assets;
    private final Map<String, String> sourceCache = new java.util.concurrent.ConcurrentHashMap<>();
    private final int maxW, maxH;
    private final boolean half;
    private final StatsListener listener;

    /**
     * maxW x maxH = output box (normally the display size, long x short side); the video is fitted
     * inside it keeping aspect ratio. procCap = max short side for the AI passes (0 = native,
     * PROC_OUTPUT = whatever makes the AI chain's result match the output size).
     */
    public ShaderChainEffect(List<String> assetFiles, int maxW, int maxH, int procCap, boolean half, StatsListener listener) {
        this(assetFiles, maxW, maxH, procCap, half, MpvHookShader.FETCH_OFFSET, listener);
    }

    /** fetchMode: MpvHookShader.FETCH_LEGACY / FETCH_OFFSET / FETCH_TEXEL. */
    public ShaderChainEffect(List<String> assetFiles, int maxW, int maxH, int procCap, boolean half, int fetchMode, StatsListener listener) {
        this(assetFiles, maxW, maxH, procCap, half, fetchMode, true, true, listener);
    }

    /** invalidate: glInvalidateFramebuffer before each intermediate pass; nearest: GL_NEAREST where it is exact. */
    public ShaderChainEffect(List<String> assetFiles, int maxW, int maxH, int procCap, boolean half, int fetchMode,
                             boolean invalidate, boolean nearest, StatsListener listener) {
        this.cfg = new Config(new ArrayList<>(assetFiles), procCap, 0, fetchMode, invalidate, nearest);
        this.maxW = maxW; this.maxH = maxH; this.half = half; this.listener = listener;
    }

    /** Switch shaders / AI size on the fly. Applied on the GL thread at the next frame; playback and buffer are untouched. */
    public synchronized void setChain(List<String> files, int procCap) {
        Config c = cfg;
        cfg = new Config(new ArrayList<>(files), procCap, c.version + 1, c.fetchMode, c.invalidate, c.nearest);
    }

    /** Switch the texel fetch style live (rebuilds the shader programs at the next frame). */
    public synchronized void setFetchMode(int fetchMode) {
        Config c = cfg;
        cfg = new Config(c.files, c.procCap, c.version + 1, fetchMode, c.invalidate, c.nearest);
    }

    /** Switch the v0.9 per-pass options live (applied at the next frame). */
    public synchronized void setPassOptions(boolean invalidate, boolean nearest) {
        Config c = cfg;
        cfg = new Config(c.files, c.procCap, c.version + 1, c.fetchMode, invalidate, nearest);
    }

    private String source(String f) throws java.io.IOException {
        String s = sourceCache.get(f);
        if (s != null) return s;
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(assets.open("shaders/" + f)))) {
            String l; while ((l = r.readLine()) != null) sb.append(l).append('\n');
        }
        s = sb.toString(); sourceCache.put(f, s);
        return s;
    }

    @Override
    public GlShaderProgram toGlShaderProgram(Context context, boolean useHdr) throws VideoFrameProcessingException {
        assets = context.getApplicationContext().getAssets();
        Program p = new Program(useHdr);
        p.load(cfg);
        return p;
    }

    private final class Program extends BaseGlShaderProgram {
        private static final String TAG = "Lumia";
        private static final int SRC_INPUT = -1;
        private static final String VS3 = "#version 300 es\nin vec2 a_pos;\nout highp vec2 v_pos;\nvoid main(){ v_pos = a_pos * 0.5 + 0.5; gl_Position = vec4(a_pos, 0.0, 1.0); }\n";
        private static final String VS2 = "attribute vec2 a_pos;\nvarying highp vec2 v_pos;\nvoid main(){ v_pos = a_pos * 0.5 + 0.5; gl_Position = vec4(a_pos, 0.0, 1.0); }\n";
        private static final String BLIT3 = "#version 300 es\nprecision mediump float;\nin highp vec2 v_pos;\nout vec4 fragColor;\nuniform sampler2D src;\nvoid main(){ fragColor = vec4(clamp(texture(src, v_pos).rgb, 0.0, 1.0), 1.0); }\n";

        private List<MpvHookShader.Pass> parsed = new ArrayList<>(), postParsed = new ArrayList<>(), parsedNoUp = new ArrayList<>();
        private boolean hasUpscale = false;
        private int curCap = 0, appliedVersion = -1, curFetch = MpvHookShader.FETCH_OFFSET;
        private boolean curInvalidate = true, curNearest = true;
        private boolean configured = false;
        private final FloatBuffer quad;
        private boolean es3 = true;
        private String glVersion = "?", glRenderer = "?";
        private final FpsMeter fpsMeter = new FpsMeter();
        private float lastReportedFps = 0f;

        // resolved chain
        private int n;
        private int[] prog, outTex, fbo, outW, outH;
        private boolean[] nearestTex;          // per intermediate: GL_NEAREST (only read at texel centres, same size)
        private int vbo = 0, vao = 0;           // full-screen quad
        private static final int A_POS = 0;     // a_pos is bound to attribute 0 in every program
        private final int[] boundTex = new int[8];
        private int lastInputTex = -1;
        private final int[] attach0 = {GLES30.GL_COLOR_ATTACHMENT0}, prevVao = new int[1];
        private static final int GL_VERTEX_ARRAY_BINDING = 0x85B5;
        private boolean lastDirect;            // last pass draws straight to Media3's FBO
        private int[][] bindSrc;               // per pass, per bind: source pass index or SRC_INPUT
        private int[][] bindW, bindH;
        private int blitProg = 0, finalSrc;
        private int inW, inH, finalW, finalH;
        private final int[] prevFbo = new int[1], vp = new int[4];
        // throttling + profiling
        private final long[] fences = new long[2];   // at most 2 frames in flight
        private boolean timers = false;
        private int[] queries;                 // RING * n
        private static final int RING = 3, TIMER_EVERY = 4;   // time 1 frame in 4 (queries cost a little on tilers)
        private long frameNo = 0;
        private double[] accNs;
        private int accFrames = 0;
        private String[] shortNames;
        private final int[] qv = new int[1];
        private final boolean[] queryUsed = new boolean[RING];
        private static final int GL_TIME_ELAPSED_EXT = 0x88BF;
        // ambient readback
        private static final int AMB_W = 64, AMB_H = 36;
        private int ambTex = 0, ambFbo = 0, ambPbo = 0, ambProg = 0;
        private long ambFence = 0, ambLastMs = 0;
        private boolean ambPending = false, ambFailed = false;
        private final byte[] ambBytes = new byte[AMB_W * AMB_H * 4];
        private final int[] ambQ = new int[1];

        void load(Config c) throws VideoFrameProcessingException {
            List<MpvHookShader.Pass> all = new ArrayList<>(), post = new ArrayList<>(), noUp = new ArrayList<>();
            boolean up = false;
            try {
                for (String f : c.files) {
                    List<MpvHookShader.Pass> ps = MpvHookShader.parse(source(f));
                    if (isPostFilter(f)) { post.addAll(ps); continue; }
                    all.addAll(ps);
                    if (isUpscale(f)) up = true; else noUp.addAll(ps);
                }
            } catch (Exception e) {
                throw new VideoFrameProcessingException(e);
            }
            parsed = all; postParsed = post; parsedNoUp = noUp; hasUpscale = up;
            curCap = c.procCap; appliedVersion = c.version; curFetch = c.fetchMode;
            curInvalidate = c.invalidate; curNearest = c.nearest;
        }

        Program(boolean useHdr) {
            super(useHdr, /* texturePoolCapacity= */ 2);
            float[] v = {-1, -1, 1, -1, -1, 1, 1, 1};
            quad = ByteBuffer.allocateDirect(v.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
            quad.put(v).position(0);
        }

        @Override
        public Size configure(int inputWidth, int inputHeight) throws VideoFrameProcessingException {
            releaseGl();
            // A fresh configure (new size/surface) gets a fresh ambient attempt: a failure against the
            // old target must not disable ambient for the rest of the process. Release any half-created
            // ambient objects so the retry builds them cleanly.
            if (ambFailed) { releaseAmbient(); ambFailed = false; }
            glVersion = GLES20.glGetString(GLES20.GL_VERSION);
            glRenderer = GLES20.glGetString(GLES20.GL_RENDERER);
            fpsMeter.reset(); lastReportedFps = 0f;
            es3 = glVersion == null || !glVersion.startsWith("OpenGL ES 2");
            inW = inputWidth; inH = inputHeight;

            // OUTPUT: the video fitted inside the output box (display size by default), either orientation
            double bw = inW >= inH ? maxW : maxH, bh = inW >= inH ? maxH : maxW;
            double scale = Math.min(bw / inW, bh / inH);
            int ow = Math.max(2, ((int) Math.round(inW * scale)) & ~1), oh = Math.max(2, ((int) Math.round(inH * scale)) & ~1);

            int shortSide = Math.min(inW, inH);
            // processing size: short side <= procCap
            int pw = inW, ph = inH;
            int outShort = Math.min(ow, oh);
            // PROC_OUTPUT ("AI at display size"): upscalers only run when the source is smaller than the
            // display (e.g. 480p on a 720p screen: upscale at the native 480p, then resize to 720p).
            // Otherwise the upscale shaders are dropped and the restore passes run at display size
            // (a 1080p source on a 720p screen is box-downscaled to 720p first).
            List<MpvHookShader.Pass> ai = parsed;
            int cap = curCap;
            if (curCap == PROC_OUTPUT) {
                if (hasUpscale && shortSide < outShort) cap = 0;
                else { ai = parsedNoUp; cap = shortSide > outShort ? outShort : 0; }
            }
            List<MpvHookShader.Pass> chain = new ArrayList<>();
            if (!ai.isEmpty() && cap > 0 && shortSide > cap) {
                double s = (double) cap / shortSide;
                pw = ((int) Math.round(inW * s)) & ~1; ph = ((int) Math.round(inH * s)) & ~1;
                chain.add(MpvHookShader.resizePass(pw, ph));
            }
            chain.addAll(ai);
            // the AI result is resized to the output size, THEN post-filters (CAS...) run at output size
            Resolved pre = resolve(chain, inW, inH, ow, oh);
            int[] am = pre.sizes.get("MAIN");
            if (am[0] != ow || am[1] != oh) chain.add(MpvHookShader.resizePass(ow, oh));
            chain.addAll(postParsed);

            Resolved r = resolve(chain, inW, inH, ow, oh);
            List<MpvHookShader.Pass> act = r.act;
            List<int[]> dims = r.dims;
            List<int[]> srcs = r.srcs;
            Map<String, int[]> sizes = r.sizes;
            Map<String, Integer> owner = r.owner;
            n = act.size();
            finalW = ow; finalH = oh;
            finalSrc = owner.get("MAIN");
            lastDirect = n > 0 && finalSrc == n - 1 && dims.get(n - 1)[0] == ow && dims.get(n - 1)[1] == oh;

            prog = new int[n]; outTex = new int[n]; fbo = new int[n]; outW = new int[n]; outH = new int[n];
            nearestTex = new boolean[n];
            bindSrc = new int[n][];
            bindW = new int[n][]; bindH = new int[n][];
            for (int i = 0; i < n; i++) { outW[i] = dims.get(i)[0]; outH[i] = dims.get(i)[1]; bindSrc[i] = srcs.get(i); }
            // GL_NEAREST is exact for a texture whose every reader has its size and reads it at texel centres only
            for (int i = 0; i < n; i++) {
                boolean ok = curNearest && es3 && !(lastDirect && i == n - 1);
                boolean read = false;
                for (int j = 0; ok && j < n; j++)
                    for (int b = 0; b < bindSrc[j].length; b++) if (bindSrc[j][b] == i) {
                        read = true;
                        if (outW[j] != outW[i] || outH[j] != outH[i] || !act.get(j).samplesAtTexelCentres(act.get(j).binds.get(b))) ok = false;
                    }
                if (!lastDirect && finalSrc == i) { read = true; if (outW[i] != ow || outH[i] != oh) ok = false; }
                nearestTex[i] = ok && read;
            }
            int[] ids = new int[1];
            for (int i = 0; i < n; i++) {
                MpvHookShader.Pass p = act.get(i);
                int nb = p.binds.size();
                bindW[i] = new int[nb]; bindH[i] = new int[nb];
                int[][] bsz = new int[nb][];
                for (int b = 0; b < nb; b++) {
                    int s = bindSrc[i][b];
                    bindW[i][b] = s == SRC_INPUT ? inW : outW[s];
                    bindH[i][b] = s == SRC_INPUT ? inH : outH[s];
                    bsz[b] = new int[]{bindW[i][b], bindH[i][b]};
                }
                boolean direct = lastDirect && i == n - 1;
                // texelFetch addresses by gl_FragCoord, so it is only used where we own the viewport
                int fm = !es3 ? MpvHookShader.FETCH_LEGACY
                        : direct ? Math.min(curFetch, MpvHookShader.FETCH_OFFSET) : curFetch;
                String fs = p.fragmentSource(half, direct, fm, bsz, outW[i], outH[i]);
                prog[i] = link(es3 ? VS3 : VS2, es3 ? fs : toEs2(fs), p.desc);
                // sampler units and sizes never change for this program: set them once here, not per frame
                GLES20.glUseProgram(prog[i]);
                for (int b = 0; b < nb; b++) {
                    String name = p.binds.get(b);
                    int l = GLES20.glGetUniformLocation(prog[i], name + "_raw");
                    if (l >= 0) GLES20.glUniform1i(l, b);
                    l = GLES20.glGetUniformLocation(prog[i], name + "_size");
                    if (l >= 0) GLES20.glUniform2f(l, bindW[i][b], bindH[i][b]);
                    l = GLES20.glGetUniformLocation(prog[i], name + "_pt");
                    if (l >= 0) GLES20.glUniform2f(l, 1f / bindW[i][b], 1f / bindH[i][b]);
                }
                if (i == n - 1 && lastDirect) continue;   // renders into Media3's texture
                GLES20.glGenTextures(1, ids, 0); outTex[i] = ids[0];
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, outTex[i]);
                if (es3) {
                    GLES30.glTexStorage2D(GLES20.GL_TEXTURE_2D, 1, GLES30.GL_RGBA16F, outW[i], outH[i]);   // immutable, allocated once
                } else {
                    GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, outW[i], outH[i], 0, GLES20.GL_RGBA, 0x8D61 /* HALF_FLOAT_OES */, null);
                }
                setTexParams(nearestTex[i]);
                GLES20.glGenFramebuffers(1, ids, 0); fbo[i] = ids[0];
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[i]);
                GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, outTex[i], 0);
                int st = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER);
                if (st != GLES20.GL_FRAMEBUFFER_COMPLETE)
                    throw new VideoFrameProcessingException("Float render target not supported (status " + st + ")");
            }
            if (!lastDirect) {
                blitProg = es3 ? link(VS3, BLIT3, "blit") : link(VS2, toEs2(BLIT3), "blit");
                GLES20.glUseProgram(blitProg);
                GLES20.glUniform1i(GLES20.glGetUniformLocation(blitProg, "src"), 0);
            }
            // full-screen quad in a VBO (+ VAO on ES3), attribute 0
            GLES20.glGenBuffers(1, ids, 0); vbo = ids[0];
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vbo);
            GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, 8 * 4, quad, GLES20.GL_STATIC_DRAW);
            if (es3) {
                GLES20.glGetIntegerv(GL_VERTEX_ARRAY_BINDING, prevVao, 0);
                GLES30.glGenVertexArrays(1, ids, 0); vao = ids[0];
                GLES30.glBindVertexArray(vao);
                GLES20.glEnableVertexAttribArray(A_POS);
                GLES20.glVertexAttribPointer(A_POS, 2, GLES20.GL_FLOAT, false, 0, 0);
                GLES30.glBindVertexArray(prevVao[0]);
            }
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
            lastInputTex = -1;
            String ext = GLES20.glGetString(GLES20.GL_EXTENSIONS);
            timers = es3 && ext != null && ext.contains("GL_EXT_disjoint_timer_query");
            frameNo = 0; accFrames = 0; accNs = new double[n];
            shortNames = new String[n];
            for (int i = 0; i < n; i++) {
                String d = act.get(i).desc;
                int k = d.lastIndexOf(")-");
                shortNames[i] = (d.contains("Restore") ? "R:" : d.contains("Upscale") ? "U:" : "") + (k >= 0 ? d.substring(k + 2) : d);
            }
            if (timers && n > 0) {
                queries = new int[RING * n];
                java.util.Arrays.fill(queryUsed, false);
                GLES30.glGenQueries(queries.length, queries, 0);
            }
            Log.i(TAG, "configured " + inW + "x" + inH + " proc " + pw + "x" + ph + " -> " + ow + "x" + oh
                    + ", passes=" + n + ", direct=" + lastDirect + ", half=" + half + ", fetch=" + curFetch
                    + ", invalidate=" + curInvalidate + ", nearest=" + java.util.Arrays.toString(nearestTex) + ", " + glVersion);
            if (listener != null) listener.onConfigured(inW, inH, pw, ph, ow, oh, n, glVersion, glRenderer);
            configured = true;
            return new Size(ow, oh);
        }

        private final class Resolved {
            final List<MpvHookShader.Pass> act = new ArrayList<>();
            final List<int[]> dims = new ArrayList<>(), srcs = new ArrayList<>();
            final Map<String, int[]> sizes = new HashMap<>();
            final Map<String, Integer> owner = new HashMap<>();   // texture name -> pass index producing it
        }

        /** Resolves sizes, WHEN conditions and texture bindings for a chain. */
        private Resolved resolve(List<MpvHookShader.Pass> chain, int inW, int inH, int ow, int oh) throws VideoFrameProcessingException {
            Resolved r = new Resolved();
            r.sizes.put("MAIN", new int[]{inW, inH}); r.owner.put("MAIN", SRC_INPUT);
            r.sizes.put("NATIVE", new int[]{inW, inH}); r.owner.put("NATIVE", SRC_INPUT);
            r.sizes.put("OUTPUT", new int[]{ow, oh});
            for (MpvHookShader.Pass p : chain) {
                r.sizes.put("HOOKED", r.sizes.get(p.hook)); r.owner.put("HOOKED", r.owner.get(p.hook));
                if (p.when != null && MpvHookShader.eval(p.when, r.sizes) == 0) continue;
                int[] hs = r.sizes.get(p.hook);
                int w = p.width != null ? (int) Math.round(MpvHookShader.eval(p.width, r.sizes)) : hs[0];
                int h = p.height != null ? (int) Math.round(MpvHookShader.eval(p.height, r.sizes)) : hs[1];
                int[] src = new int[p.binds.size()];
                for (int b = 0; b < src.length; b++) {
                    Integer o = r.owner.get(p.binds.get(b));
                    if (o == null) throw new VideoFrameProcessingException("Unbound texture " + p.binds.get(b) + " in " + p.desc);
                    src[b] = o;
                }
                int idx = r.act.size();
                r.act.add(p); r.dims.add(new int[]{w, h}); r.srcs.add(src);
                r.sizes.put(p.target(), new int[]{w, h}); r.owner.put(p.target(), idx);
            }
            return r;
        }

        private void trackFps(long ptsUs) {
            fpsMeter.onFrame(ptsUs);
            float f = fpsMeter.fps();
            if (f > 0 && f != lastReportedFps && listener != null) { lastReportedFps = f; listener.onSourceFps(f); }
        }

        @Override
        public void drawFrame(int inputTexId, long presentationTimeUs) {
            trackFps(presentationTimeUs);
            Config want = cfg;
            if (configured && want.version != appliedVersion) {
                // live swap: same input and output size, only the passes in between change
                try {
                    for (int k = 0; k < 2; k++) if (fences[k] != 0) {
                        GLES30.glClientWaitSync(fences[k], GLES30.GL_SYNC_FLUSH_COMMANDS_BIT, 200_000_000L);
                    }
                    load(want);
                    configure(inW, inH);
                } catch (VideoFrameProcessingException e) {
                    Log.e(TAG, "live shader swap failed", e);
                    appliedVersion = want.version;     // don't retry every frame
                    try { parsed = new ArrayList<>(); postParsed = new ArrayList<>(); configure(inW, inH); } catch (VideoFrameProcessingException ignored) { }
                }
            }
            // Never let more than one enhanced frame sit in the GPU queue: otherwise the queue
            // grows until the system compositor (and the whole UI) is starved -> "hang".
            int fs = (int) (frameNo & 1);
            if (fences[fs] != 0) {   // wait for the frame submitted two frames ago
                GLES30.glClientWaitSync(fences[fs], GLES30.GL_SYNC_FLUSH_COMMANDS_BIT, 200_000_000L);
                GLES30.glDeleteSync(fences[fs]);
                fences[fs] = 0;
            }
            boolean timeThis = timers && n > 0 && frameNo % TIMER_EVERY == 0;
            int slot = (int) ((frameNo / TIMER_EVERY) % RING);
            if (timeThis && queryUsed[slot]) readTimers(slot);
            // Media3 has already bound its output FBO and viewport
            GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, prevFbo, 0);
            GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, vp, 0);
            // fixed-function state off once per frame (blend/depth/stencil/scissor/dither/cull): part of the
            // "per-pass fixes" option (alpha4: off by default on Mali, where it measured no gain)
            if (curInvalidate) {
                GLES20.glDisable(GLES20.GL_BLEND);
                GLES20.glDisable(GLES20.GL_DEPTH_TEST);
                GLES20.glDisable(GLES20.GL_STENCIL_TEST);
                GLES20.glDisable(GLES20.GL_SCISSOR_TEST);
                GLES20.glDisable(GLES20.GL_DITHER);
                GLES20.glDisable(GLES20.GL_CULL_FACE);
            }
            if (inputTexId != lastInputTex) {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, inputTexId);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
                lastInputTex = inputTexId;
            }
            for (int u = 0; u < boundTex.length; u++) boundTex[u] = -1;   // Media3 may have rebound units between frames
            bindQuad();
            // the direct pass / blit cover Media3's whole target when its viewport starts at 0,0 with our output size
            boolean fullTarget = vp[0] == 0 && vp[1] == 0 && vp[2] == finalW && vp[3] == finalH;

            int lastW = -1, lastH = -1;
            for (int i = 0; i < n; i++) {
                boolean direct = lastDirect && i == n - 1;
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, direct ? prevFbo[0] : fbo[i]);
                if (direct) { GLES20.glViewport(vp[0], vp[1], vp[2], vp[3]); lastW = -1; }
                else if (outW[i] != lastW || outH[i] != lastH) { GLES20.glViewport(0, 0, outW[i], outH[i]); lastW = outW[i]; lastH = outH[i]; }
                // every texel is overwritten: tell the tiler not to load the old contents
                if (curInvalidate && es3 && (!direct || fullTarget)) GLES30.glInvalidateFramebuffer(GLES30.GL_FRAMEBUFFER, 1, attach0, 0);
                GLES20.glUseProgram(prog[i]);
                int[] src = bindSrc[i];
                for (int b = 0; b < src.length; b++) {
                    int t = src[b] == SRC_INPUT ? inputTexId : outTex[src[b]];
                    if (b < boundTex.length && boundTex[b] == t) continue;
                    GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + b);
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t);
                    if (b < boundTex.length) boundTex[b] = t;
                }
                if (timeThis) GLES30.glBeginQuery(GL_TIME_ELAPSED_EXT, queries[slot * n + i]);
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
                if (timeThis) GLES30.glEndQuery(GL_TIME_ELAPSED_EXT);
            }
            if (timeThis) queryUsed[slot] = true;

            if (!lastDirect) {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, prevFbo[0]);
                GLES20.glViewport(vp[0], vp[1], vp[2], vp[3]);
                if (curInvalidate && es3 && fullTarget) GLES30.glInvalidateFramebuffer(GLES30.GL_FRAMEBUFFER, 1, attach0, 0);
                GLES20.glUseProgram(blitProg);
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, finalSrc == SRC_INPUT ? inputTexId : outTex[finalSrc]);
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            }
            if (ambientWanted && es3 && !ambFailed) {
                long now = android.os.SystemClock.uptimeMillis();
                if (now - ambLastMs >= 250) { ambLastMs = now; sampleAmbient(); }
            }
            unbindQuad();
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            if (es3) fences[(int) (frameNo & 1)] = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
            frameNo++;
        }

        /**
         * Ambient: (1) collect the previous async read if its fence passed, (2) draw Media3's output texture (the
         * final Lumia result, already bound as prevFbo) into a 64x36 target and start a PBO read. Never waits on the GPU.
         */
        private void sampleAmbient() {
            try {
                if (ambPending) {
                    int st = GLES30.glClientWaitSync(ambFence, 0, 0);
                    if (st == GLES30.GL_ALREADY_SIGNALED || st == GLES30.GL_CONDITION_SATISFIED) {
                        GLES30.glDeleteSync(ambFence); ambFence = 0; ambPending = false;
                        GLES20.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, ambPbo);
                        java.nio.Buffer m = GLES30.glMapBufferRange(GLES30.GL_PIXEL_PACK_BUFFER, 0, ambBytes.length, GLES30.GL_MAP_READ_BIT);
                        if (m instanceof ByteBuffer) {
                            ((ByteBuffer) m).get(ambBytes);
                            GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER);
                            ambientPx = downsampleAmbient(ambBytes, AMB_W, AMB_H);
                            ambientAtMs = android.os.SystemClock.uptimeMillis();
                        }
                        GLES20.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0);
                    } else return;   // still in flight: try again next tick
                }
                // the final picture: the colour attachment of Media3's output framebuffer
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, prevFbo[0]);
                GLES20.glGetFramebufferAttachmentParameteriv(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                        GLES20.GL_FRAMEBUFFER_ATTACHMENT_OBJECT_TYPE, ambQ, 0);
                if (ambQ[0] != GLES20.GL_TEXTURE) { ambFailed = true; return; }
                GLES20.glGetFramebufferAttachmentParameteriv(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                        GLES20.GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME, ambQ, 0);
                int src = ambQ[0];
                if (ambFbo == 0) {
                    int[] id = new int[1];
                    GLES20.glGenTextures(1, id, 0); ambTex = id[0];
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ambTex);
                    GLES30.glTexStorage2D(GLES20.GL_TEXTURE_2D, 1, GLES30.GL_RGBA8, AMB_W, AMB_H);
                    setTexParams(false);
                    GLES20.glGenFramebuffers(1, id, 0); ambFbo = id[0];
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, ambFbo);
                    GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, ambTex, 0);
                    if (GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) != GLES20.GL_FRAMEBUFFER_COMPLETE) { ambFailed = true; return; }
                    GLES20.glGenBuffers(1, id, 0); ambPbo = id[0];
                    GLES20.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, ambPbo);
                    GLES20.glBufferData(GLES30.GL_PIXEL_PACK_BUFFER, ambBytes.length, null, GLES30.GL_STREAM_READ);
                    GLES20.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0);
                    ambProg = link(VS3, BLIT3, "ambient");
                    GLES20.glUseProgram(ambProg);
                    GLES20.glUniform1i(GLES20.glGetUniformLocation(ambProg, "src"), 0);
                }
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, ambFbo);
                GLES20.glViewport(0, 0, AMB_W, AMB_H);
                GLES30.glInvalidateFramebuffer(GLES30.GL_FRAMEBUFFER, 1, attach0, 0);
                GLES20.glUseProgram(ambProg);
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, src);
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
                GLES20.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, ambPbo);
                GLES30.glReadPixels(0, 0, AMB_W, AMB_H, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, 0);
                GLES20.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0);
                ambFence = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
                ambPending = true;
            } catch (Throwable t) {
                Log.w(TAG, "ambient sampling disabled", t);
                ambFailed = true;
            } finally {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, prevFbo[0]);
                GLES20.glViewport(vp[0], vp[1], vp[2], vp[3]);
                for (int u = 0; u < boundTex.length; u++) boundTex[u] = -1;
                // never leave a GL error behind for Media3 to trip over: if sampling raised one, switch it off
                int err, first = 0;
                while ((err = GLES20.glGetError()) != GLES20.GL_NO_ERROR) if (first == 0) first = err;
                if (first != 0) { Log.w(TAG, "ambient sampling off, GL error 0x" + Integer.toHexString(first)); ambFailed = true; }
            }
        }

        private void releaseAmbient() {
            if (ambFence != 0) { GLES30.glDeleteSync(ambFence); ambFence = 0; }
            if (ambPbo != 0) { GLES20.glDeleteBuffers(1, new int[]{ambPbo}, 0); ambPbo = 0; }
            if (ambFbo != 0) { GLES20.glDeleteFramebuffers(1, new int[]{ambFbo}, 0); ambFbo = 0; }
            if (ambTex != 0) { GLES20.glDeleteTextures(1, new int[]{ambTex}, 0); ambTex = 0; }
            if (ambProg != 0) { GLES20.glDeleteProgram(ambProg); ambProg = 0; }
            ambPending = false;
        }

        private void bindQuad() {
            if (!curInvalidate) {                 // v0.8 path: client-array quad (per-pass fixes off)
                GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
                GLES20.glEnableVertexAttribArray(A_POS);
                GLES20.glVertexAttribPointer(A_POS, 2, GLES20.GL_FLOAT, false, 0, quad);
            } else if (es3) {
                GLES20.glGetIntegerv(GL_VERTEX_ARRAY_BINDING, prevVao, 0);
                GLES30.glBindVertexArray(vao);
            } else {
                GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vbo);
                GLES20.glEnableVertexAttribArray(A_POS);
                GLES20.glVertexAttribPointer(A_POS, 2, GLES20.GL_FLOAT, false, 0, 0);
            }
        }

        /** Media3 draws with client-side arrays: give it back VAO 0 / no ARRAY_BUFFER. */
        private void unbindQuad() {
            if (!curInvalidate) GLES20.glDisableVertexAttribArray(A_POS);
            else if (es3) GLES30.glBindVertexArray(prevVao[0]);
            else { GLES20.glDisableVertexAttribArray(A_POS); GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0); }
        }

        private void readTimers(int slot) {
            for (int i = 0; i < n; i++) {
                int id = queries[slot * n + i];
                GLES30.glGetQueryObjectuiv(id, GLES30.GL_QUERY_RESULT_AVAILABLE, qv, 0);
                if (qv[0] == 0) return;            // not ready, skip this sample
            }
            for (int i = 0; i < n; i++) {
                GLES30.glGetQueryObjectuiv(queries[slot * n + i], GLES30.GL_QUERY_RESULT, qv, 0);
                accNs[i] += (qv[0] & 0xffffffffL);
            }
            if (++accFrames >= 30) {
                double total = 0; for (double v : accNs) total += v;
                StringBuilder sb = new StringBuilder();
                sb.append(String.format(java.util.Locale.US, "GPU %.1f ms/frame (max %.0f fps)", total / accFrames / 1e6, 1e9 * accFrames / Math.max(total, 1)));
                Integer[] order = new Integer[n];
                for (int i = 0; i < n; i++) order[i] = i;
                java.util.Arrays.sort(order, (a, b) -> Double.compare(accNs[b], accNs[a]));
                for (int k = 0; k < Math.min(4, n); k++) {
                    int i = order[k];
                    sb.append(String.format(java.util.Locale.US, " | %s %dx%d %.1f", shortNames[i], outW[i], outH[i], accNs[i] / accFrames / 1e6));
                }
                for (int i = 0; i < n; i++) accNs[i] = 0;
                accFrames = 0;
                if (listener != null) listener.onTimings(sb.toString());
            }
        }

        private void setTexParams(boolean nearest) {
            int f = nearest ? GLES20.GL_NEAREST : GLES20.GL_LINEAR;
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, f);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, f);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        }

        private int compile(int type, String src, String name) throws VideoFrameProcessingException {
            int s = GLES20.glCreateShader(type);
            if (s == 0) throw new VideoFrameProcessingException("glCreateShader failed (" + name + ")");
            GLES20.glShaderSource(s, src);
            GLES20.glCompileShader(s);
            int[] ok = new int[1];
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
            if (ok[0] == 0) {
                String log = GLES20.glGetShaderInfoLog(s);
                GLES20.glDeleteShader(s);
                throw new VideoFrameProcessingException("Shader compile failed (" + name + "): " + log);
            }
            return s;
        }

        private int link(String vs, String fs, String name) throws VideoFrameProcessingException {
            int p = GLES20.glCreateProgram();
            if (p == 0) throw new VideoFrameProcessingException("glCreateProgram failed (" + name + ")");
            int v = 0, f = 0;
            try {
                v = compile(GLES20.GL_VERTEX_SHADER, vs, name);
                f = compile(GLES20.GL_FRAGMENT_SHADER, fs, name);
                GLES20.glAttachShader(p, v);
                GLES20.glAttachShader(p, f);
                GLES20.glBindAttribLocation(p, A_POS, "a_pos");
                GLES20.glLinkProgram(p);
                int[] ok = new int[1];
                GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
                if (ok[0] == 0)
                    throw new VideoFrameProcessingException("Link failed (" + name + "): " + GLES20.glGetProgramInfoLog(p));
            } catch (VideoFrameProcessingException e) {
                GLES20.glDeleteProgram(p);   // never leak the program (or, via finally, the shaders) on failure
                throw e;
            } finally {
                if (v != 0) GLES20.glDeleteShader(v);
                if (f != 0) GLES20.glDeleteShader(f);
            }
            return p;
        }

        /** Rough GLSL ES 3.00 -> 1.00 translation for contexts that only expose ES 2. */
        private String toEs2(String s) {
            s = s.replace("#version 300 es\n", "");
            s = s.replace("in highp vec2 v_pos;", "varying highp vec2 v_pos;");
            s = s.replace("out vec4 fragColor;\n", "");
            s = s.replace("fragColor", "gl_FragColor");
            s = s.replace("texture(", "texture2D(");
            s = s.replaceAll("\\)\\[([^\\]]+)\\];", "), vec4(equal(vec4(0.0,1.0,2.0,3.0), vec4(float($1)))));")
                 .replace("float c0 = ", "float c0 = dot(");
            return s;
        }

        private void releaseGl() {
            if (prog != null) {
                for (int i = 0; i < prog.length; i++) {
                    GLES20.glDeleteProgram(prog[i]);
                    if (outTex[i] != 0) GLES20.glDeleteTextures(1, outTex, i);
                    if (fbo[i] != 0) GLES20.glDeleteFramebuffers(1, fbo, i);
                }
            }
            if (blitProg != 0) GLES20.glDeleteProgram(blitProg);
            if (vbo != 0) GLES20.glDeleteBuffers(1, new int[]{vbo}, 0);
            if (vao != 0) GLES30.glDeleteVertexArrays(1, new int[]{vao}, 0);
            vbo = 0; vao = 0;
            if (queries != null) { GLES30.glDeleteQueries(queries.length, queries, 0); queries = null; }
            for (int k = 0; k < 2; k++) if (fences[k] != 0) { GLES30.glDeleteSync(fences[k]); fences[k] = 0; }
            prog = null; blitProg = 0; n = 0;
        }

        @Override
        public void release() throws VideoFrameProcessingException {
            super.release();
            releaseGl();
            releaseAmbient();
        }
    }
}
