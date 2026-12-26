/*
 * Lumia Player: JNI glue for libass (bob.lumia.play.subs.LibAss).
 * Copyright (c) 2026 Lumia Player authors. MIT licence (see NOTICES).
 *
 * One handle = one ASS_Library + ASS_Renderer + the current ASS_Track + an RGBA (premultiplied) frame
 * buffer at the overlay's size. The overlay's render thread calls nRender(); the UI thread copies the
 * changed rows into its Bitmap with nBlit() (trylock: it never waits for a slow render). The playback
 * thread feeds events with nChunk(). Everything that touches libass holds the handle's mutex.
 */
#include <jni.h>
#include <android/bitmap.h>
#include <android/log.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include "ass.h"

#define TAG "Lumia-ASS"
#define EXPORT __attribute__((visibility("default")))
#define FN(name) Java_bob_lumia_play_subs_LibAss_##name

int lumia_android_font_count(void);
void lumia_android_fonts_prewarm(void);

typedef struct {
    ASS_Library *lib;
    ASS_Renderer *r;
    ASS_Track *track;
    pthread_mutex_t mx;
    int fonts_dirty;
    int fw, fh, sw, sh;
    double font_scale;
    uint8_t *buf;          /* fw*fh*4, RGBA premultiplied, same layout as ANDROID_BITMAP_FORMAT_RGBA_8888 */
    int by0, by1;          /* rows currently drawn in buf */
    int dy0, dy1;          /* rows changed since the last blit */
    int pending, force;
    char def_family[128]; /* 1.0-alpha5: default (fallback) family, "" = sans-serif */
} H;

static void msg_cb(int level, const char *fmt, va_list va, void *data)
{
    (void)data;
    if (level > 4) return;   /* errors, warnings and info only */
    __android_log_vprint(level <= 1 ? ANDROID_LOG_ERROR : level <= 2 ? ANDROID_LOG_WARN : ANDROID_LOG_INFO, TAG, fmt, va);
}

EXPORT JNIEXPORT jlong JNICALL FN(nCreate)(JNIEnv *env, jclass c)
{
    H *h = calloc(1, sizeof(H));
    if (!h) return 0;
    h->lib = ass_library_init();
    if (!h->lib) { free(h); return 0; }
    ass_set_message_cb(h->lib, msg_cb, NULL);
    ass_set_extract_fonts(h->lib, 1);   /* fonts embedded in [Fonts] sections of .ass files */
    h->r = ass_renderer_init(h->lib);
    if (!h->r) { ass_library_done(h->lib); free(h); return 0; }
    ass_set_shaper(h->r, ASS_SHAPING_COMPLEX);
    ass_set_hinting(h->r, ASS_HINTING_NONE);
    h->font_scale = 1.0;
    h->fonts_dirty = 1;
    pthread_mutex_init(&h->mx, NULL);
    return (jlong)(intptr_t)h;
}

EXPORT JNIEXPORT void JNICALL FN(nRelease)(JNIEnv *env, jclass c, jlong hp)
{
    H *h = (H *)(intptr_t)hp; if (!h) return;
    pthread_mutex_lock(&h->mx);
    if (h->track) ass_free_track(h->track);
    ass_renderer_done(h->r);
    ass_library_done(h->lib);
    free(h->buf);
    pthread_mutex_unlock(&h->mx);
    pthread_mutex_destroy(&h->mx);
    free(h);
}

static jbyte *bytes(JNIEnv *env, jbyteArray a, jsize *n) { *n = a ? (*env)->GetArrayLength(env, a) : 0; return a ? (*env)->GetByteArrayElements(env, a, NULL) : NULL; }

/** MKV font attachment (or any font file the app wants libass to know). */
EXPORT JNIEXPORT void JNICALL FN(nAddFont)(JNIEnv *env, jclass c, jlong hp, jstring jname, jbyteArray data)
{
    H *h = (H *)(intptr_t)hp; if (!h || !data) return;
    jsize n; jbyte *p = bytes(env, data, &n);
    const char *name = jname ? (*env)->GetStringUTFChars(env, jname, NULL) : "attachment";
    pthread_mutex_lock(&h->mx);
    ass_add_font(h->lib, name, (const char *)p, n);   /* libass copies the data */
    h->fonts_dirty = 1;
    pthread_mutex_unlock(&h->mx);
    if (jname) (*env)->ReleaseStringUTFChars(env, jname, name);
    (*env)->ReleaseByteArrayElements(env, data, p, JNI_ABORT);
}

static void drop_track(H *h)
{
    if (h->track) { ass_free_track(h->track); h->track = NULL; }
    h->force = 1;
}

/** Empty track for an embedded (Matroska) stream, then its CodecPrivate (script info + styles). */
EXPORT JNIEXPORT jboolean JNICALL FN(nNewTrack)(JNIEnv *env, jclass c, jlong hp, jbyteArray header)
{
    H *h = (H *)(intptr_t)hp; if (!h) return JNI_FALSE;
    jsize n; jbyte *p = bytes(env, header, &n);
    pthread_mutex_lock(&h->mx);
    drop_track(h);
    h->track = ass_new_track(h->lib);
    if (h->track && p && n > 0) ass_process_codec_private(h->track, (char *)p, n);
    jboolean ok = h->track != NULL;
    pthread_mutex_unlock(&h->mx);
    if (p) (*env)->ReleaseByteArrayElements(env, header, p, JNI_ABORT);
    return ok;
}

/** One Matroska block: "ReadOrder, Layer, Style, Name, MarginL, MarginR, MarginV, Effect, Text". Duplicates are dropped by libass. */
EXPORT JNIEXPORT void JNICALL FN(nChunk)(JNIEnv *env, jclass c, jlong hp, jbyteArray data, jint off, jint len, jlong startMs, jlong durMs)
{
    H *h = (H *)(intptr_t)hp; if (!h || !data) return;
    jsize n = (*env)->GetArrayLength(env, data);
    if (off < 0 || len <= 0 || off > n - len) return;
    jbyte *p = (*env)->GetByteArrayElements(env, data, NULL);
    pthread_mutex_lock(&h->mx);
    if (h->track) ass_process_chunk(h->track, (char *)p + off, len, startMs, durMs);
    pthread_mutex_unlock(&h->mx);
    (*env)->ReleaseByteArrayElements(env, data, p, JNI_ABORT);
}

/** A whole .ass/.ssa script (external file, UTF-8). */
EXPORT JNIEXPORT jboolean JNICALL FN(nLoadScript)(JNIEnv *env, jclass c, jlong hp, jbyteArray data)
{
    H *h = (H *)(intptr_t)hp; if (!h || !data) return JNI_FALSE;
    jsize n; jbyte *p = bytes(env, data, &n);
    pthread_mutex_lock(&h->mx);
    drop_track(h);
    h->track = ass_read_memory(h->lib, (char *)p, n, NULL);
    jboolean ok = h->track != NULL;
    if (ok) h->fonts_dirty = 1;    /* the script may carry [Fonts] */
    pthread_mutex_unlock(&h->mx);
    (*env)->ReleaseByteArrayElements(env, data, p, JNI_ABORT);
    return ok;
}

EXPORT JNIEXPORT void JNICALL FN(nClear)(JNIEnv *env, jclass c, jlong hp)
{
    H *h = (H *)(intptr_t)hp; if (!h) return;
    pthread_mutex_lock(&h->mx); drop_track(h); pthread_mutex_unlock(&h->mx);
}

/** Overlay size (the video's on-screen rectangle), the video's storage size and a font scale (PiP). */
EXPORT JNIEXPORT void JNICALL FN(nSetSize)(JNIEnv *env, jclass c, jlong hp, jint w, jint hh, jint sw, jint sh, jfloat scale)
{
    H *h = (H *)(intptr_t)hp; if (!h || w <= 0 || hh <= 0 || w > 8192 || hh > 8192) return;
    pthread_mutex_lock(&h->mx);
    if (w != h->fw || hh != h->fh) {
        free(h->buf);
        h->buf = calloc((size_t)w * hh, 4);
        h->fw = h->buf ? w : 0; h->fh = h->buf ? hh : 0;
        h->by0 = h->by1 = 0;
    }
    h->sw = sw; h->sh = sh; h->font_scale = scale > 0 ? scale : 1.0;
    ass_set_frame_size(h->r, h->fw, h->fh);
    if (sw > 0 && sh > 0) ass_set_storage_size(h->r, sw, sh);
    ass_set_font_scale(h->r, h->font_scale);
    h->force = 1;
    pthread_mutex_unlock(&h->mx);
}

static inline void blend(H *h, const ASS_Image *img)
{
    uint32_t col = img->color;
    uint32_t r = col >> 24, g = (col >> 16) & 255, b = (col >> 8) & 255, opacity = 255 - (col & 255);
    if (!opacity) return;
    int x0 = img->dst_x, y0 = img->dst_y, w = img->w, hh = img->h;
    int sx = 0, sy = 0;
    if (x0 < 0) { sx = -x0; w += x0; x0 = 0; }
    if (y0 < 0) { sy = -y0; hh += y0; y0 = 0; }
    if (x0 + w > h->fw) w = h->fw - x0;
    if (y0 + hh > h->fh) hh = h->fh - y0;
    if (w <= 0 || hh <= 0) return;
    for (int y = 0; y < hh; y++) {
        const uint8_t *src = img->bitmap + (size_t)(y + sy) * img->stride + sx;
        uint8_t *d = h->buf + ((size_t)(y0 + y) * h->fw + x0) * 4;
        for (int x = 0; x < w; x++, d += 4) {
            uint32_t a = src[x] * opacity;          /* 0..65025 */
            if (!a) continue;
            a = (a + 127) / 255;                    /* 0..255 */
            uint32_t ia = 255 - a;
            d[0] = (uint8_t)((r * a + d[0] * ia + 127) / 255);
            d[1] = (uint8_t)((g * a + d[1] * ia + 127) / 255);
            d[2] = (uint8_t)((b * a + d[2] * ia + 127) / 255);
            d[3] = (uint8_t)(a + (d[3] * ia + 127) / 255);
        }
    }
    if (h->by1 <= h->by0) { h->by0 = y0; h->by1 = y0 + hh; }
    else { if (y0 < h->by0) h->by0 = y0; if (y0 + hh > h->by1) h->by1 = y0 + hh; }
}

/**
 * 1.0-alpha5: default font family. libass uses it only when the family a style names is not found (the style's
 * own font always wins). "sans-serif" / "serif" / "monospace" map to Android fonts in ass_android_fonts.c; a font
 * file the user picked is added with nAddFont first and named here by its family name. NULL/"" = sans-serif.
 */
EXPORT JNIEXPORT void JNICALL FN(nSetDefaultFamily)(JNIEnv *env, jclass c, jlong hp, jstring jfamily)
{
    H *h = (H *)(intptr_t)hp; if (!h) return;
    const char *f = jfamily ? (*env)->GetStringUTFChars(env, jfamily, NULL) : NULL;
    pthread_mutex_lock(&h->mx);
    h->def_family[0] = 0;
    if (f) { strncpy(h->def_family, f, sizeof(h->def_family) - 1); h->def_family[sizeof(h->def_family) - 1] = 0; }
    h->fonts_dirty = 1;
    pthread_mutex_unlock(&h->mx);
    if (f) (*env)->ReleaseStringUTFChars(env, jfamily, f);
}

/** Renders the subtitles at [timeMs] into the frame buffer. -1 = no track/size, 0 = unchanged, 1 = changed. */
EXPORT JNIEXPORT jint JNICALL FN(nRender)(JNIEnv *env, jclass c, jlong hp, jlong timeMs)
{
    H *h = (H *)(intptr_t)hp; if (!h) return -1;
    pthread_mutex_lock(&h->mx);
    if (!h->buf || !h->fw) { pthread_mutex_unlock(&h->mx); return -1; }
    if (h->fonts_dirty) {
        ass_set_fonts(h->r, NULL, h->def_family[0] ? h->def_family : "sans-serif", ASS_FONTPROVIDER_AUTODETECT, NULL, 1);
        h->fonts_dirty = 0; h->force = 1;
    }
    int change = 0;
    ASS_Image *img = h->track ? ass_render_frame(h->r, h->track, timeMs, &change) : NULL;
    if (h->force) { change = 2; h->force = 0; }
    if (!change) { pthread_mutex_unlock(&h->mx); return 0; }
    int oy0 = h->by0, oy1 = h->by1;
    if (oy1 > oy0) memset(h->buf + (size_t)oy0 * h->fw * 4, 0, (size_t)(oy1 - oy0) * h->fw * 4);
    h->by0 = h->by1 = 0;
    for (; img; img = img->next) blend(h, img);
    int ny0 = h->by0, ny1 = h->by1;
    int u0 = oy1 > oy0 ? oy0 : ny0, u1 = oy1 > oy0 ? oy1 : ny1;
    if (ny1 > ny0) { if (ny0 < u0) u0 = ny0; if (ny1 > u1) u1 = ny1; }
    if (h->pending) { if (h->dy0 < u0) u0 = h->dy0; if (h->dy1 > u1) u1 = h->dy1; }
    h->dy0 = u0; h->dy1 = u1; h->pending = 1;
    pthread_mutex_unlock(&h->mx);
    return 1;
}

/** UI thread: copies the changed rows into [bitmap] (same size, RGBA_8888). False when busy or the sizes differ. */
EXPORT JNIEXPORT jboolean JNICALL FN(nBlit)(JNIEnv *env, jclass c, jlong hp, jobject bitmap)
{
    H *h = (H *)(intptr_t)hp; if (!h || !bitmap) return JNI_FALSE;
    if (pthread_mutex_trylock(&h->mx)) return JNI_FALSE;
    jboolean ok = JNI_FALSE;
    AndroidBitmapInfo info;
    if (h->pending && h->buf && AndroidBitmap_getInfo(env, bitmap, &info) == ANDROID_BITMAP_RESULT_SUCCESS &&
        (int)info.width == h->fw && (int)info.height == h->fh && info.format == ANDROID_BITMAP_FORMAT_RGBA_8888) {
        void *px;
        if (AndroidBitmap_lockPixels(env, bitmap, &px) == ANDROID_BITMAP_RESULT_SUCCESS) {
            int y0 = h->dy0 < 0 ? 0 : h->dy0, y1 = h->dy1 > h->fh ? h->fh : h->dy1;
            for (int y = y0; y < y1; y++) memcpy((uint8_t *)px + (size_t)y * info.stride, h->buf + (size_t)y * h->fw * 4, (size_t)h->fw * 4);
            AndroidBitmap_unlockPixels(env, bitmap);
            h->pending = 0; h->dy0 = h->dy1 = 0;
            ok = JNI_TRUE;
        }
    }
    pthread_mutex_unlock(&h->mx);
    return ok;
}

/** Bitmap was (re)created: copy everything on the next blit. */
EXPORT JNIEXPORT void JNICALL FN(nInvalidate)(JNIEnv *env, jclass c, jlong hp)
{
    H *h = (H *)(intptr_t)hp; if (!h) return;
    pthread_mutex_lock(&h->mx); h->force = 1; pthread_mutex_unlock(&h->mx);
}

/** System font scan (~0.3-1 s once per process); call on a background thread before the first render. */
EXPORT JNIEXPORT void JNICALL FN(nPrewarm)(JNIEnv *env, jclass c) { lumia_android_fonts_prewarm(); }

EXPORT JNIEXPORT jint JNICALL FN(nFontCount)(JNIEnv *env, jclass c) { return lumia_android_font_count(); }

EXPORT JNIEXPORT jstring JNICALL FN(nVersion)(JNIEnv *env, jclass c)
{
    char s[64]; int v = ass_library_version();
    snprintf(s, sizeof s, "libass %d.%d.%d", (v >> 28) & 15, (v >> 20) & 255, (v >> 12) & 255);
    return (*env)->NewStringUTF(env, s);
}
