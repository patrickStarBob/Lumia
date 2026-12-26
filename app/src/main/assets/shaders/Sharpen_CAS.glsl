// Contrast-adaptive sharpening (simplified, inspired by AMD FidelityFX CAS).
// Written as an mpv hook shader so it runs in the same pipeline as Anime4K.
//!DESC Sharpen-CAS-lite
//!HOOK MAIN
//!BIND HOOKED
vec4 hook() {
    vec3 a = HOOKED_texOff(vec2(0.0, -1.0)).rgb;
    vec3 b = HOOKED_texOff(vec2(-1.0, 0.0)).rgb;
    vec3 c = HOOKED_texOff(vec2(0.0, 0.0)).rgb;
    vec3 d = HOOKED_texOff(vec2(1.0, 0.0)).rgb;
    vec3 e = HOOKED_texOff(vec2(0.0, 1.0)).rgb;
    vec3 mn = min(min(min(a, b), min(d, e)), c);
    vec3 mx = max(max(max(a, b), max(d, e)), c);
    vec3 amp = clamp(min(mn, 1.0 - mx) / max(mx, 1e-4), 0.0, 1.0);
    amp = sqrt(amp);
    float peak = -1.0 / 5.0;            // sharpness: -1/8 soft ... -1/5 strong
    vec3 w = amp * peak;
    vec3 outc = (c + (a + b + d + e) * w) / (1.0 + 4.0 * w);
    return vec4(clamp(outc, 0.0, 1.0), 1.0);
}
