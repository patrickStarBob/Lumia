/*
 * Lumia Player: FFmpeg software video decoder JNI (our own code, Apache-2.0 like the Media3 glue it sits next to).
 * Links FFmpeg (LGPL-2.1+) dynamically: libavcodec.so / libavutil.so ship as separate, replaceable libraries.
 *
 * Decoded frames are copied into a Media3 VideoDecoderOutputBuffer as 8-bit I420 and drawn to the Surface
 * as YV12 through ANativeWindow (the same approach Media3's libvpx/libgav1 extensions use).
 */
#include <jni.h>
#include <stdint.h>
#include <string.h>
#include <stdlib.h>
#include <unistd.h>
#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <libavcodec/avcodec.h>
#include <libavutil/imgutils.h>
#include <libavutil/pixdesc.h>

#define TAG "LumiaFfVideo"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)
#define FUNC(RT, NAME, ...) JNIEXPORT RT JNICALL Java_androidx_media3_decoder_ffmpeg_LumiaFfmpegVideoDecoder_##NAME(JNIEnv *env, jobject thiz, ##__VA_ARGS__)

#define QMAX 8
typedef struct {
  AVCodecContext *cc;
  AVPacket *pkt;
  AVFrame *q[QMAX];
  int qn;
  ANativeWindow *win;
  jobject surface;   /* global ref */
  int winW, winH;
} Ctx;

static jmethodID midInitForYuv;
static jfieldID fidData, fidTimeUs;

static int ensure_ids(JNIEnv *env, jobject out) {
  if (midInitForYuv) return 1;
  jclass c = (*env)->GetObjectClass(env, out);
  jclass vc = (*env)->FindClass(env, "androidx/media3/decoder/VideoDecoderOutputBuffer");
  jclass dc = (*env)->FindClass(env, "androidx/media3/decoder/DecoderOutputBuffer");
  if (!vc || !dc) return 0;
  midInitForYuv = (*env)->GetMethodID(env, vc, "initForYuvFrame", "(IIIII)Z");
  fidData = (*env)->GetFieldID(env, vc, "data", "Ljava/nio/ByteBuffer;");
  fidTimeUs = (*env)->GetFieldID(env, dc, "timeUs", "J");
  (void)c;
  return midInitForYuv && fidData && fidTimeUs;
}

FUNC(jlong, nInit, jstring jname, jbyteArray extra, jint threads) {
  const char *name = (*env)->GetStringUTFChars(env, jname, 0);
  const AVCodec *codec = avcodec_find_decoder_by_name(name);
  (*env)->ReleaseStringUTFChars(env, jname, name);
  if (!codec) { LOGE("decoder not found"); return 0; }
  Ctx *x = calloc(1, sizeof(Ctx));
  if (!x) return 0;
  x->cc = avcodec_alloc_context3(codec);
  x->pkt = av_packet_alloc();
  if (!x->cc || !x->pkt) goto fail;
  if (extra) {
    int n = (*env)->GetArrayLength(env, extra);
    if (n > 0 && n <= (16 << 20)) {   /* codec config (SPS/PPS, esds...) is tiny; refuse absurd sizes */
      x->cc->extradata = av_mallocz(n + AV_INPUT_BUFFER_PADDING_SIZE);
      if (!x->cc->extradata) goto fail;
      x->cc->extradata_size = n;
      (*env)->GetByteArrayRegion(env, extra, 0, n, (jbyte *)x->cc->extradata);
      if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); goto fail; }
    }
  }
  x->cc->thread_count = threads > 0 ? threads : 0;
  x->cc->thread_type = FF_THREAD_FRAME | FF_THREAD_SLICE;
  x->cc->flags2 |= AV_CODEC_FLAG2_FAST;
  int r = avcodec_open2(x->cc, codec, NULL);
  if (r < 0) {
    char b[128]; av_strerror(r, b, sizeof b); LOGE("avcodec_open2: %s", b);
    goto fail;
  }
  return (jlong)(intptr_t)x;
fail:
  /* avcodec_free_context also frees extradata */
  av_packet_free(&x->pkt); avcodec_free_context(&x->cc); free(x); return 0;
}

static void drain(Ctx *x) {
  while (x->qn < QMAX) {
    AVFrame *f = av_frame_alloc();
    if (!f) break;
    if (avcodec_receive_frame(x->cc, f) < 0) { av_frame_free(&f); break; }
    x->q[x->qn++] = f;
  }
}

/* Returns 0: frame written to out, 1: no frame yet, -1: decode error (skip), -2: fatal. */
FUNC(jint, nDecode, jlong h, jobject data, jint size, jlong ptsUs, jboolean key, jobject out) {
  Ctx *x = (Ctx *)(intptr_t)h;
  if (!x) return -2;
  int err = 0;
  if (data && size > 0) {
    uint8_t *p = (*env)->GetDirectBufferAddress(env, data);
    jlong cap = (*env)->GetDirectBufferCapacity(env, data);
    if (!p || cap < 0 || (jlong)size > cap) return -1;   /* JNI bounds: never read past the input buffer */
    x->pkt->data = p;
    x->pkt->size = size;
    x->pkt->pts = ptsUs;
    x->pkt->flags = key ? AV_PKT_FLAG_KEY : 0;
    for (int tries = 0; tries < 4; tries++) {
      int r = avcodec_send_packet(x->cc, x->pkt);
      if (r == AVERROR(EAGAIN)) { drain(x); if (x->qn >= QMAX) break; continue; }
      if (r < 0) err = -1;
      break;
    }
    av_packet_unref(x->pkt);
  }
  drain(x);
  if (x->qn == 0) return err ? -1 : 1;
  AVFrame *f = x->q[0];
  memmove(x->q, x->q + 1, sizeof(AVFrame *) * (x->qn - 1));
  x->qn--;
  if (!ensure_ids(env, out)) { av_frame_free(&f); return -2; }
  const AVPixFmtDescriptor *d = av_pix_fmt_desc_get(f->format);
  if (!d || (d->flags & AV_PIX_FMT_FLAG_RGB) || d->nb_components < 3 || (d->flags & AV_PIX_FMT_FLAG_PAL)) {
    LOGE("unsupported pixel format %d", f->format); av_frame_free(&f); return -1;
  }
  int w = f->width, hh = f->height;
  if (w <= 0 || hh <= 0 || w > 16384 || hh > 16384) { av_frame_free(&f); return -1; }
  int ys = (w + 15) & ~15, uvs = (((w + 1) / 2) + 15) & ~15;
  int cs = f->colorspace == AVCOL_SPC_BT709 ? 2 : (f->colorspace == AVCOL_SPC_BT2020_NCL || f->colorspace == AVCOL_SPC_BT2020_CL) ? 3 : 1;
  jboolean ok = (*env)->CallBooleanMethod(env, out, midInitForYuv, w, hh, ys, uvs, cs);
  if (!ok || (*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); av_frame_free(&f); return -2; }
  jobject buf = (*env)->GetObjectField(env, out, fidData);
  uint8_t *dst = buf ? (*env)->GetDirectBufferAddress(env, buf) : NULL;
  jlong dcap = buf ? (*env)->GetDirectBufferCapacity(env, buf) : -1;
  if (buf) (*env)->DeleteLocalRef(env, buf);
  int ch = (hh + 1) / 2, cw = (w + 1) / 2;
  /* the output buffer must hold Y (ys * hh) + U and V (uvs * ch each) */
  if (!dst || dcap < (jlong)ys * hh + 2LL * uvs * ch) { av_frame_free(&f); return -2; }
  int hi = d->comp[0].depth > 8, sh = d->comp[0].depth - 8;   /* 10/12-bit -> 8-bit */
  int lx = d->log2_chroma_w, ly = d->log2_chroma_h;            /* chroma subsampling of the source */
  /* Y */
  for (int y = 0; y < hh; y++) {
    uint8_t *o = dst + (size_t)y * ys;
    if (!hi) memcpy(o, f->data[0] + (size_t)y * f->linesize[0], w);
    else { const uint16_t *s = (const uint16_t *)(f->data[0] + (size_t)y * f->linesize[0]); for (int i = 0; i < w; i++) o[i] = s[i] >> sh; }
  }
  /* U, V (planar sources; semi-planar NV12/P010 handled via comp offsets) */
  for (int p = 0; p < 2; p++) {
    const AVComponentDescriptor *c = &d->comp[1 + p];
    uint8_t *base = dst + (size_t)ys * hh + (size_t)p * uvs * ch;
    for (int y = 0; y < ch; y++) {
      int sy = (y << 1) >> ly; if (sy >= AV_CEIL_RSHIFT(hh, ly)) sy = AV_CEIL_RSHIFT(hh, ly) - 1;
      const uint8_t *row = f->data[c->plane] + (size_t)sy * f->linesize[c->plane];
      uint8_t *o = base + (size_t)y * uvs;
      for (int i = 0; i < cw; i++) {
        int sx = (i << 1) >> lx;
        const uint8_t *px = row + c->offset + (size_t)sx * c->step;
        o[i] = hi ? (uint8_t)((px[0] | (px[1] << 8)) >> (c->shift + c->depth - 8)) : px[0];
      }
    }
  }
  int64_t pts = f->best_effort_timestamp != AV_NOPTS_VALUE ? f->best_effort_timestamp : f->pts;
  (*env)->SetLongField(env, out, fidTimeUs, pts);
  av_frame_free(&f);
  return 0;
}

FUNC(void, nFlush, jlong h) {
  Ctx *x = (Ctx *)(intptr_t)h;
  if (!x) return;
  for (int i = 0; i < x->qn; i++) av_frame_free(&x->q[i]);
  x->qn = 0;
  avcodec_flush_buffers(x->cc);
}

static void release_window(JNIEnv *env, Ctx *x) {
  if (x->win) { ANativeWindow_release(x->win); x->win = NULL; }
  if (x->surface) { (*env)->DeleteGlobalRef(env, x->surface); x->surface = NULL; }
}

FUNC(void, nRelease, jlong h) {
  Ctx *x = (Ctx *)(intptr_t)h;
  if (!x) return;
  for (int i = 0; i < x->qn; i++) av_frame_free(&x->q[i]);
  release_window(env, x);
  av_packet_free(&x->pkt);
  avcodec_free_context(&x->cc);
  free(x);
}

#define ALIGN16(v) (((v) + 15) & ~15)
/* YV12 into the window: Y, then V (Cr), then U (Cb); chroma stride = ALIGN16(stride / 2). */
FUNC(jint, nRender, jlong h, jobject surface, jobject data, jint w, jint hh, jint ys, jint uvs) {
  Ctx *x = (Ctx *)(intptr_t)h;
  if (!x || !surface || !data) return -1;
  if (w <= 0 || hh <= 0 || w > 16384 || hh > 16384 || ys < w || uvs < (w + 1) / 2) return -1;
  const uint8_t *src = (*env)->GetDirectBufferAddress(env, data);
  jlong scap = (*env)->GetDirectBufferCapacity(env, data);
  if (!src || scap < (jlong)ys * hh + 2LL * uvs * ((hh + 1) / 2)) return -1;   /* JNI bounds */
  if (!x->surface || !(*env)->IsSameObject(env, x->surface, surface)) {
    release_window(env, x);
    x->win = ANativeWindow_fromSurface(env, surface);
    if (!x->win) return -1;
    x->surface = (*env)->NewGlobalRef(env, surface);
    x->winW = x->winH = 0;
  }
  if (x->winW != w || x->winH != hh) {
    if (ANativeWindow_setBuffersGeometry(x->win, w, hh, 0x32315659 /* YV12 */)) return -1;
    x->winW = w; x->winH = hh;
  }
  ANativeWindow_Buffer b;
  if (ANativeWindow_lock(x->win, &b, NULL)) return -1;
  if (!b.bits) { ANativeWindow_unlockAndPost(x->win); return -1; }
  uint8_t *dst = b.bits;
  int ch = (hh + 1) / 2, cw = (w + 1) / 2;
  int rows = hh < b.height ? hh : b.height;
  int cols = w < b.width ? w : b.width;
  if (cw > (cols + 1) / 2) cw = (cols + 1) / 2;
  for (int y = 0; y < rows; y++) memcpy(dst + (size_t)y * b.stride, src + (size_t)y * ys, cols);
  int dcs = ALIGN16(b.stride / 2);
  int bch = (b.height + 1) / 2;
  uint8_t *dv = dst + (size_t)b.stride * b.height;
  uint8_t *du = dv + (size_t)dcs * bch;
  const uint8_t *su = src + (size_t)ys * hh, *sv = su + (size_t)uvs * ch;
  int crow = ch < bch ? ch : bch;
  for (int y = 0; y < crow; y++) {
    memcpy(dv + (size_t)y * dcs, sv + (size_t)y * uvs, cw);
    memcpy(du + (size_t)y * dcs, su + (size_t)y * uvs, cw);
  }
  ANativeWindow_unlockAndPost(x->win);
  return 0;
}

JNIEXPORT jint JNICALL Java_androidx_media3_decoder_ffmpeg_LumiaFfmpegVideoDecoder_nCpuCount(JNIEnv *env, jclass c) {
  long n = sysconf(_SC_NPROCESSORS_ONLN); return n > 0 ? (jint)n : 2;
}
