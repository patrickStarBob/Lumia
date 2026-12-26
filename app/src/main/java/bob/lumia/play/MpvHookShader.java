package bob.lumia.play;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Parser for mpv "user shader" hook files (the format Anime4K ships in).
 * Supports: //!DESC //!HOOK //!BIND //!SAVE //!WIDTH //!HEIGHT //!WHEN //!COMPONENTS
 * and converts each pass to a GLSL ES 3.00 fragment shader.
 */
public final class MpvHookShader {

    /** Texel fetch styles for the generated GLSL (see Pass.fragmentSource). */
    public static final int FETCH_LEGACY = 0, FETCH_OFFSET = 1, FETCH_TEXEL = 2;
    public static final String[] FETCH_NAMES = {"texture() + coord math (v0.7)", "textureOffset", "texelFetch (same-size binds)"};

    public static final class Pass {
        public String desc = "";
        public String hook = "MAIN";
        public final List<String> binds = new ArrayList<>();
        public String save = null;          // null = save over the hooked texture
        public String width = null, height = null, when = null;
        public final StringBuilder body = new StringBuilder();

        public String target() { return save != null ? save : hook; }

        /** Builds the fragment shader source for this pass (legacy fetch path). */
        public String fragmentSource() { return fragmentSource(true, false, FETCH_LEGACY, null, 0, 0); }

        public String fragmentSource(boolean half, boolean finalPass) {
            return fragmentSource(half, finalPass, FETCH_LEGACY, null, 0, 0);
        }

        /**
         * @param half      true = mediump math/storage (fp16); coordinates stay highp.
         * @param fetchMode FETCH_LEGACY: texture(raw, v_pos + pt*o) everywhere (v0.7 behaviour).
         *                  FETCH_OFFSET: constant-offset taps use textureOffset(raw, v_pos, ivec2(x,y)).
         *                  FETCH_TEXEL : like OFFSET, but binds whose texture has exactly the pass output
         *                  size use texelFetch(raw, clamp(ivec2(gl_FragCoord.xy)+ivec2(x,y), 0, size-1), 0).
         *                  Non-constant offsets and differently sized textures keep the general path.
         * @param bindSizes per bind {w,h} of the bound texture (null = unknown -> no texelFetch)
         * @param outW,outH this pass's render-target size
         */
        public String fragmentSource(boolean half, boolean finalPass, int fetchMode, int[][] bindSizes, int outW, int outH) {
            StringBuilder s = new StringBuilder();
            String p = half ? "mediump" : "highp";
            s.append("#version 300 es\nprecision ").append(p).append(" float;\nprecision ").append(p).append(" sampler2D;\n");
            s.append("in highp vec2 v_pos;\nout vec4 fragColor;\n");
            java.util.Set<String> constOk = new java.util.HashSet<>();
            for (int i = 0; i < binds.size(); i++) {
                String b = binds.get(i);
                s.append("uniform sampler2D ").append(b).append("_raw;\n");
                s.append("uniform highp vec2 ").append(b).append("_size;\n");
                s.append("uniform highp vec2 ").append(b).append("_pt;\n");
                s.append("#define ").append(b).append("_pos v_pos\n");
                s.append("#define ").append(b).append("_mul 1.0\n");
                s.append("#define ").append(b).append("_tex(p) texture(").append(b).append("_raw, (p))\n");
                s.append("#define ").append(b).append("_texOff(o) ").append(b).append("_tex(v_pos + ")
                        .append(b).append("_pt * (o))\n");
                if (fetchMode == FETCH_LEGACY) continue;
                boolean same = fetchMode == FETCH_TEXEL && bindSizes != null && i < bindSizes.length && bindSizes[i] != null
                        && bindSizes[i][0] == outW && bindSizes[i][1] == outH && outW > 0;
                if (same) {
                    s.append("#define ").append(b).append("_texOffC(x, y) texelFetch(").append(b)
                     .append("_raw, clamp(ivec2(gl_FragCoord.xy) + ivec2(x, y), ivec2(0), ivec2(")
                     .append(outW - 1).append(", ").append(outH - 1).append(")), 0)\n");
                    s.append("#define ").append(b).append("_texC0 texelFetch(").append(b).append("_raw, ivec2(gl_FragCoord.xy), 0)\n");
                } else {
                    s.append("#define ").append(b).append("_texOffC(x, y) textureOffset(").append(b)
                     .append("_raw, v_pos, ivec2(x, y))\n");
                }
                constOk.add(b);
                if (same) constOk.add(b + "#same");
            }
            s.append("#line 1\n");
            String body = optimizedBody(half ? "mediump" : "highp");
            if (fetchMode != FETCH_LEGACY) body = rewriteFetches(body, constOk);
            s.append(body);
            s.append(finalPass ? "\nvoid main() { fragColor = vec4(clamp(hook().rgb, 0.0, 1.0), 1.0); }\n" : "\nvoid main() { fragColor = hook(); }\n");
            return s.toString();
        }

        /**
         * True when every read of bind b in this pass lands on a texel centre of a texture with the pass's own
         * size: X_tex(X_pos), X_texOff(vec2(int, int)) and go_N macros whose calls all use integer literals.
         * Used to pick GL_NEAREST for intermediates (identical result, no bilinear weights). Anything else
         * (fract()-based depth-to-space lookups, computed offsets, raw texture() calls) returns false.
         */
        public boolean samplesAtTexelCentres(String b) {
            String src = body.toString();
            if (src.contains(b + "_raw")) return false;                  // raw sampler access: unknown coordinates
            boolean goInt = true;
            java.util.regex.Matcher c = GO_CALL.matcher(src);
            int lit = 0;
            while (c.find()) {
                lit++;
                double x = Double.parseDouble(c.group(1)), y = Double.parseDouble(c.group(2));
                if (x != Math.rint(x) || y != Math.rint(y)) goInt = false;
            }
            java.util.regex.Matcher u = GO_USE.matcher(src);
            int calls = 0; while (u.find()) calls++;
            int defs = 0;
            for (String l : src.split("\n")) if (GO_DEF.matcher(l).matches()) defs++;
            if (lit != calls - defs) goInt = false;
            java.util.regex.Pattern use = java.util.regex.Pattern.compile("\\b" + java.util.regex.Pattern.quote(b) + "_tex(Off)?\\(");
            for (String l : src.split("\n")) {
                java.util.regex.Matcher m = use.matcher(l);
                boolean goLine = GO_DEF.matcher(l).matches();
                while (m.find()) {
                    String rest = l.substring(m.start());
                    if (goLine && goInt && rest.startsWith(b + "_texOff(vec2(x_off, y_off))")) continue;
                    java.util.regex.Matcher lt = LIT_TEX.matcher(rest);
                    if (lt.lookingAt() && lt.group(1).equals(b)) {
                        double x = Double.parseDouble(lt.group(2)), y = Double.parseDouble(lt.group(3));
                        if (x == Math.rint(x) && y == Math.rint(y)) continue;
                    }
                    java.util.regex.Matcher ce = CENTER.matcher(rest);
                    if (ce.lookingAt() && ce.group(1).equals(b)) continue;
                    return false;
                }
            }
            return true;
        }

        private static final java.util.regex.Pattern LIT_TEX = java.util.regex.Pattern.compile(
                "([A-Za-z_][A-Za-z0-9_]*)_texOff\\(\\s*vec2\\(\\s*(-?\\d+(?:\\.0*)?)\\s*,\\s*(-?\\d+(?:\\.0*)?)\\s*\\)\\s*\\)");
        private static final java.util.regex.Pattern GO_USE = java.util.regex.Pattern.compile("\\bgo_\\d+\\(");
        private static final java.util.regex.Pattern CENTER = java.util.regex.Pattern.compile(
                "\\b([A-Za-z_][A-Za-z0-9_]*)_tex\\(\\s*\\1_pos\\s*\\)");

        /**
         * Mali fetch rewrite (Lumia Player v0.8): turns texel taps whose offset is a compile-time
         * integer constant into textureOffset()/texelFetch(), so the shader core does no per-tap
         * coordinate math. 1) X_texOff(vec2(a, b)) with integer literals; 2) go_N macros of the form
         * X_texOff(vec2(x_off, y_off)) when every go_N call in the pass uses integer literals;
         * 3) X_tex(X_pos) (the centre tap) when X has the output size (texelFetch mode only).
         * Anything else (fract()-based depth-to-space lookups, loops, resizes) keeps texture().
         */
        static String rewriteFetches(String body, java.util.Set<String> constOk) {
            // 2) go_ macros: all call sites literal integers within textureOffset's [-8, 7]?
            boolean goLiteral = true; int calls = 0, lit = 0;
            java.util.regex.Matcher u = GO_USE.matcher(body);
            while (u.find()) calls++;
            int defs = 0;
            for (String l : body.split("\n")) if (GO_DEF.matcher(l).matches()) defs++;
            java.util.regex.Matcher c = GO_CALL.matcher(body);
            while (c.find()) {
                double x = Double.parseDouble(c.group(1)), y = Double.parseDouble(c.group(2));
                if (x != Math.rint(x) || y != Math.rint(y) || x < -8 || x > 7 || y < -8 || y > 7) goLiteral = false;
                lit++;
            }
            if (lit != calls - defs) goLiteral = false;   // some call with a non-literal argument
            StringBuilder out = new StringBuilder();
            for (String l : body.split("\n", -1)) {
                java.util.regex.Matcher d = GO_DEF.matcher(l);
                if (goLiteral && d.matches()) {
                    java.util.regex.Matcher t = GO_TEX.matcher(l);
                    StringBuffer sb = new StringBuffer();
                    while (t.find()) {
                        String tex = t.group(1);
                        t.appendReplacement(sb, constOk.contains(tex) ? tex + "_texOffC(x_off, y_off)" : java.util.regex.Matcher.quoteReplacement(t.group(0)));
                    }
                    t.appendTail(sb); l = sb.toString();
                }
                out.append(l).append('\n');
            }
            String s = out.substring(0, out.length() - 1);
            // 1) literal taps
            java.util.regex.Matcher m = LIT_TEX.matcher(s);
            StringBuffer sb = new StringBuffer();
            while (m.find()) {
                String tex = m.group(1);
                double x = Double.parseDouble(m.group(2)), y = Double.parseDouble(m.group(3));
                boolean ok = constOk.contains(tex) && x >= -8 && x <= 7 && y >= -8 && y <= 7;
                String rep = !ok ? m.group(0)
                        : (x == 0 && y == 0 && constOk.contains(tex + "#same")) ? tex + "_texC0"
                        : tex + "_texOffC(" + (int) x + ", " + (int) y + ")";
                m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(rep));
            }
            m.appendTail(sb); s = sb.toString();
            // 3) centre taps on same-size textures
            m = CENTER.matcher(s); sb = new StringBuffer();
            while (m.find()) {
                String tex = m.group(1);
                m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(constOk.contains(tex + "#same") ? tex + "_texC0" : m.group(0)));
            }
            m.appendTail(sb);
            return sb.toString();
        }

        private static final java.util.regex.Pattern GO_DEF = java.util.regex.Pattern.compile(
                "^\\s*#define\\s+(go_\\d+)\\(x_off,\\s*y_off\\)\\s+(.*)$");
        private static final java.util.regex.Pattern GO_TEX = java.util.regex.Pattern.compile(
                "([A-Za-z_][A-Za-z0-9_]*)_texOff\\(vec2\\(x_off,\\s*y_off\\)\\)");
        private static final java.util.regex.Pattern GO_CALL = java.util.regex.Pattern.compile(
                "go_\\d+\\(\\s*(-?[0-9.]+)\\s*,\\s*(-?[0-9.]+)\\s*\\)");
        private static final java.util.regex.Pattern DECL = java.util.regex.Pattern.compile(
                "^(\\s*)(vec2|vec3|vec4|mat2|mat3|mat4|float)(\\s+[A-Za-z_][A-Za-z0-9_]*\\s*(=|;|\\[|,).*)$");

        /**
         * Mobile optimisations, written for this project:
         * 1. 3x3 tap cache: Anime4K's CReLU passes call go_0(x,y)=max(t,0) and go_1(x,y)=max(-t,0)
         *    on the same texel, so each pass fetches 18 times for 9 texels. We fetch each texel
         *    once into T_tap[9] and point the macros at the cache (constant index, same math).
         * 2. Explicit precision on every local float declaration, because some drivers (Adreno)
         *    ignore the default "precision mediump float" header on literal-heavy mat4 code.
         *    vec2 locals stay highp: they hold texture coordinates (e.g. depth-to-space fract()).
         */
        public String optimizedBody(String prec) {
            String[] lines = body.toString().split("\n", -1);
            // which textures do the go_ macros read, and are all call offsets inside 3x3?
            java.util.LinkedHashSet<String> tapTex = new java.util.LinkedHashSet<>();
            for (String l : lines) {
                java.util.regex.Matcher d = GO_DEF.matcher(l);
                if (d.matches()) {
                    java.util.regex.Matcher t = GO_TEX.matcher(d.group(2));
                    while (t.find()) tapTex.add(t.group(1));
                }
            }
            boolean ok = !tapTex.isEmpty();
            java.util.regex.Matcher c = GO_CALL.matcher(body);
            while (ok && c.find()) {
                double x = Double.parseDouble(c.group(1)), y = Double.parseDouble(c.group(2));
                if ((x != -1 && x != 0 && x != 1) || (y != -1 && y != 0 && y != 1)) ok = false;
            }
            StringBuilder out = new StringBuilder();
            boolean inserted = false;
            for (String l : lines) {
                String t = l.trim();
                if (ok) {
                    java.util.regex.Matcher d = GO_DEF.matcher(l);
                    if (d.matches()) {
                        l = GO_TEX.matcher(l).replaceAll("$1_tap[int((x_off) + 1.0) * 3 + int((y_off) + 1.0)]");
                        out.append(l).append('\n');
                        continue;
                    }
                }
                if (!t.startsWith("#") && !t.startsWith("//")) {
                    java.util.regex.Matcher m = DECL.matcher(l);
                    if (m.matches()) l = m.group(1) + (m.group(2).equals("vec2") ? "highp " : prec + " ") + m.group(2) + m.group(3);
                }
                out.append(l).append('\n');
                if (ok && !inserted && t.startsWith("vec4 hook()") && t.endsWith("{")) {
                    inserted = true;
                    for (String tex : tapTex) {
                        out.append("    ").append(prec).append(" vec4 ").append(tex).append("_tap[9];\n");
                        for (int xi = -1; xi <= 1; xi++)
                            for (int yi = -1; yi <= 1; yi++)
                                out.append("    ").append(tex).append("_tap[").append((xi + 1) * 3 + (yi + 1))
                                   .append("] = ").append(tex).append("_texOff(vec2(").append(xi).append(".0, ")
                                   .append(yi).append(".0));\n");
                    }
                }
            }
            if (ok && !inserted) return body.toString();   // unexpected layout: leave untouched
            return out.toString();
        }
    }

    /**
     * Resize of MAIN to w x h. Downscaling: 4 bilinear taps at the centres of the four quadrants
     * of each output pixel (an exact box filter at 2x, a close approximation at other ratios).
     * Upscaling: a single bilinear tap.
     */
    public static Pass resizePass(int w, int h) {
        Pass p = new Pass();
        p.desc = "Resize " + w + "x" + h;
        p.binds.add("MAIN");
        p.width = String.valueOf(w); p.height = String.valueOf(h);
        p.body.append("vec4 hook() {\n vec2 q = vec2(").append(0.25 / w).append(", ").append(0.25 / h).append(");\n")
              .append(" if (q.x <= 0.5 * MAIN_pt.x && q.y <= 0.5 * MAIN_pt.y) return MAIN_tex(MAIN_pos);\n")
              .append(" return 0.25 * (MAIN_tex(MAIN_pos + vec2(-q.x,-q.y)) + MAIN_tex(MAIN_pos + vec2(q.x,-q.y))\n")
              .append("      + MAIN_tex(MAIN_pos + vec2(-q.x,q.y)) + MAIN_tex(MAIN_pos + vec2(q.x,q.y)));\n}\n");
        return p;
    }

    public static List<Pass> parse(String src) {
        List<Pass> passes = new ArrayList<>();
        Pass cur = null;
        boolean inHeader = false;
        for (String raw : src.split("\n")) {
            String line = raw.replace("\r", "");
            String t = line.trim();
            if (t.startsWith("//!")) {
                if (cur == null || !inHeader) {
                    cur = new Pass();
                    passes.add(cur);
                    inHeader = true;
                }
                String d = t.substring(3);
                int sp = d.indexOf(' ');
                String key = sp < 0 ? d : d.substring(0, sp);
                String val = sp < 0 ? "" : d.substring(sp + 1).trim();
                switch (key) {
                    case "DESC": cur.desc = val; break;
                    case "HOOK": cur.hook = val; break;
                    case "BIND": cur.binds.add(val); break;
                    case "SAVE": cur.save = val; break;
                    case "WIDTH": cur.width = val; break;
                    case "HEIGHT": cur.height = val; break;
                    case "WHEN": cur.when = val; break;
                    default: break; // COMPONENTS, OFFSET, etc. are ignored
                }
            } else {
                if (cur == null) continue;      // license header before first pass
                inHeader = false;
                cur.body.append(line).append('\n');
            }
        }
        return passes;
    }

    /** Evaluates mpv's RPN size/condition expressions, e.g. "conv2d_tf.w 2 *". */
    public static double eval(String expr, Map<String, int[]> sizes) {
        if (expr == null || expr.isEmpty()) return 1;
        double[] st = new double[64];
        int sp = 0;
        for (String tok : expr.trim().split("\\s+")) {
            switch (tok) {
                case "+": sp--; st[sp - 1] = st[sp - 1] + st[sp]; break;
                case "-": sp--; st[sp - 1] = st[sp - 1] - st[sp]; break;
                case "*": sp--; st[sp - 1] = st[sp - 1] * st[sp]; break;
                case "/": sp--; st[sp - 1] = st[sp - 1] / st[sp]; break;
                case ">": sp--; st[sp - 1] = st[sp - 1] > st[sp] ? 1 : 0; break;
                case "<": sp--; st[sp - 1] = st[sp - 1] < st[sp] ? 1 : 0; break;
                case "=": sp--; st[sp - 1] = st[sp - 1] == st[sp] ? 1 : 0; break;
                case "!": st[sp - 1] = st[sp - 1] == 0 ? 1 : 0; break;
                default:
                    int dot = tok.lastIndexOf('.');
                    if (dot > 0 && (tok.endsWith(".w") || tok.endsWith(".width") || tok.endsWith(".h") || tok.endsWith(".height"))) {
                        int[] sz = sizes.get(tok.substring(0, dot));
                        if (sz == null) throw new IllegalArgumentException("Unknown texture in expr: " + tok);
                        st[sp++] = tok.charAt(dot + 1) == 'w' ? sz[0] : sz[1];
                    } else {
                        st[sp++] = Double.parseDouble(tok);
                    }
            }
        }
        return st[sp - 1];
    }
}
