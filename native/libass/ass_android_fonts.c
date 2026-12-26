/*
 * Lumia Player: fontconfig-free system font provider for libass on Android.
 * Copyright (c) 2026 Lumia Player authors. MIT licence (see NOTICES).
 *
 * Android has no fontconfig. This provider scans the system font directories once per process
 * (/system/fonts, /product/fonts, /system/product/fonts), reads each face's names with libass's own
 * get_font_info(), and registers the files by path, so FreeType opens them lazily (nothing is read
 * into memory up front, unlike ass_set_fonts_dir). Font files embedded in an MKV are added separately
 * with ass_add_font() and go through libass's embedded provider.
 *
 *  - generic families (sans-serif, serif, monospace) and common Windows names map to Android fonts;
 *  - get_fallback picks a system font that has the missing codepoint (CJK, Arabic, Thai, ...), with a
 *    small cache per 256-codepoint block.
 */
#include "config.h"
#include "ass_compat.h"

#include <dirent.h>
#include <stdio.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>

#include "ass_fontselect.h"
#include "ass_utils.h"

/* exported from ass_fontselect.c by the build patch */
bool get_font_info(FT_Library lib, FT_Face face, const char *fallback_family_name, ASS_FontProviderMetaData *info);
void free_font_info(ASS_FontProviderMetaData *meta);

typedef struct {
    char *path;
    int index;
    int rank;                 /* fallback preference: lower first */
    ASS_FontProviderMetaData meta;
    FT_Face face;             /* opened lazily for check_glyph / get_fallback */
    int face_failed;
} AFont;

static pthread_mutex_t g_mx = PTHREAD_MUTEX_INITIALIZER;
static FT_Library g_ft;
static AFont *g_fonts;
static int g_n, g_cap, g_scanned;

#define BLOCKS 0x1100   /* codepoint >> 8 up to U+10FFFF */
static short *g_block_fallback;   /* index+1 into g_fonts, 0 = unknown, -1 = none */

static int has_ext(const char *n)
{
    const char *d = strrchr(n, '.');
    return d && (!strcasecmp(d, ".ttf") || !strcasecmp(d, ".otf") || !strcasecmp(d, ".ttc") || !strcasecmp(d, ".otc"));
}

static int rank_of(const char *file, const ASS_FontProviderMetaData *m)
{
    /* regular upright text faces first; emoji and symbol fonts last */
    int r = 50;
    if (strstr(file, "Roboto-Regular") || strstr(file, "Roboto[") || !strcmp(file, "Roboto.ttf")) r = 0;
    else if (strstr(file, "NotoSans-Regular")) r = 1;
    else if (strstr(file, "NotoSansCJK") && strstr(file, "Regular")) r = 5;
    else if (strstr(file, "NotoSans") && strstr(file, "Regular")) r = 10;
    else if (strstr(file, "Noto") && strstr(file, "Regular")) r = 15;
    else if (strstr(file, "DroidSans")) r = 20;
    if (strstr(file, "Emoji") || strstr(file, "Symbol")) r = 90;
    if (m->weight != 400 && m->weight != 0) r += 30;
    if (m->style_flags & FT_STYLE_FLAG_ITALIC) r += 30;
    return r;
}

static void add_file(const char *dir, const char *name)
{
    char path[1024];
    snprintf(path, sizeof path, "%s/%s", dir, name);
    for (int i = 0; i < g_n; i++)   /* same file under two directories (symlinks): keep one */
        if (!strcmp(strrchr(g_fonts[i].path, '/') + 1, name)) return;
    int faces = 1;
    for (int idx = 0; idx < faces && idx < 64; idx++) {
        FT_Face face;
        if (FT_New_Face(g_ft, path, idx, &face)) break;
        faces = face->num_faces;
        ASS_FontProviderMetaData m = {0};
        if (get_font_info(g_ft, face, NULL, &m)) {
            if (m.postscript_name) m.postscript_name = strdup(m.postscript_name);  /* owned by the face */
            if (m.n_family > 0) m.extended_family = strdup(m.families[0]);
            if (g_n == g_cap) {
                g_cap = g_cap ? g_cap * 2 : 256;
                AFont *nf = realloc(g_fonts, g_cap * sizeof(AFont));
                if (!nf) { free_font_info(&m); FT_Done_Face(face); return; }
                g_fonts = nf;
            }
            AFont *f = &g_fonts[g_n++];
            memset(f, 0, sizeof *f);
            f->path = strdup(path); f->index = idx; f->meta = m; f->rank = rank_of(name, &m);
        }
        FT_Done_Face(face);
    }
}

static int cmp_rank(const void *a, const void *b) { return ((const AFont *)a)->rank - ((const AFont *)b)->rank; }

static void scan_once(void)
{
    if (g_scanned) return;
    g_scanned = 1;
    if (FT_Init_FreeType(&g_ft)) return;
#ifdef Lumia_TEST_FONT_DIR
    static const char *dirs[] = { Lumia_TEST_FONT_DIR, NULL };   /* host smoke test only */
#else
    static const char *dirs[] = { "/system/fonts", "/product/fonts", "/system/product/fonts", NULL };
#endif
    for (int d = 0; dirs[d]; d++) {
        DIR *dp = opendir(dirs[d]);
        if (!dp) continue;
        struct dirent *e;
        while ((e = readdir(dp))) if (e->d_name[0] != '.' && has_ext(e->d_name)) add_file(dirs[d], e->d_name);
        closedir(dp);
    }
    qsort(g_fonts, g_n, sizeof(AFont), cmp_rank);
    g_block_fallback = calloc(BLOCKS, sizeof(short));
}

static int open_face(AFont *f)
{
    if (f->face) return 1;
    if (f->face_failed) return 0;
    if (FT_New_Face(g_ft, f->path, f->index, &f->face)) { f->face = NULL; f->face_failed = 1; return 0; }
    return 1;
}

static bool check_glyph(void *priv, uint32_t cp)
{
    if (!cp) return true;
    AFont *f = priv;
    pthread_mutex_lock(&g_mx);
    bool ok = open_face(f) && FT_Get_Char_Index(f->face, cp) != 0;
    pthread_mutex_unlock(&g_mx);
    return ok;
}

static void destroy_font(void *priv) { (void)priv; /* entries are process-wide and shared by every renderer */ }

static void get_substitutions(void *priv, const char *name, ASS_FontProviderMetaData *meta)
{
    (void)priv;
    static const ASS_FontMapping map[] = {
        { "sans-serif", "Roboto" }, { "sans", "Roboto" }, { "serif", "Noto Serif" }, { "monospace", "Droid Sans Mono" },
        { "Arial", "Roboto" }, { "Helvetica", "Roboto" }, { "Tahoma", "Roboto" }, { "Verdana", "Roboto" }, { "Segoe UI", "Roboto" },
        { "Calibri", "Roboto" }, { "Trebuchet MS", "Roboto" }, { "Open Sans", "Roboto" }, { "Times New Roman", "Noto Serif" },
        { "Times", "Noto Serif" }, { "Georgia", "Noto Serif" }, { "Courier New", "Droid Sans Mono" }, { "Consolas", "Droid Sans Mono" },
        { "MS Gothic", "Noto Sans CJK JP" }, { "MS PGothic", "Noto Sans CJK JP" }, { "MS UI Gothic", "Noto Sans CJK JP" },
        { "Meiryo", "Noto Sans CJK JP" }, { "Yu Gothic", "Noto Sans CJK JP" }, { "SimHei", "Noto Sans CJK SC" },
        { "Microsoft YaHei", "Noto Sans CJK SC" }, { "SimSun", "Noto Serif CJK SC" }, { "Malgun Gothic", "Noto Sans CJK KR" },
    };
    ass_map_font(map, sizeof map / sizeof map[0], name, meta);
}

static char *get_fallback(void *priv, ASS_Library *lib, const char *family, uint32_t cp)
{
    (void)priv; (void)lib; (void)family;
    char *res = NULL;
    pthread_mutex_lock(&g_mx);
    uint32_t blk = cp >> 8;
    if (g_block_fallback && blk < BLOCKS && g_block_fallback[blk] > 0) {
        AFont *f = &g_fonts[g_block_fallback[blk] - 1];
        if (open_face(f) && FT_Get_Char_Index(f->face, cp)) res = f->meta.extended_family ? strdup(f->meta.extended_family) : NULL;
    }
    for (int i = 0; !res && i < g_n; i++) {
        AFont *f = &g_fonts[i];
        if (!f->meta.extended_family || !open_face(f)) continue;
        if (FT_Get_Char_Index(f->face, cp)) {
            res = strdup(f->meta.extended_family);
            if (g_block_fallback && blk < BLOCKS && i < 32766) g_block_fallback[blk] = (short)(i + 1);
        }
    }
    pthread_mutex_unlock(&g_mx);
    return res;
}

static ASS_FontProviderFuncs funcs = {
    .check_glyph = check_glyph,
    .destroy_font = destroy_font,
    .get_substitutions = get_substitutions,
    .get_fallback = get_fallback,
};

ASS_FontProvider *ass_android_add_provider(ASS_Library *lib, ASS_FontSelector *selector, const char *config, FT_Library ftlib)
{
    (void)config; (void)ftlib;
    pthread_mutex_lock(&g_mx);
    scan_once();
    pthread_mutex_unlock(&g_mx);
    ASS_FontProvider *p = ass_font_provider_new(selector, &funcs, NULL);
    if (!p) return NULL;
    for (int i = 0; i < g_n; i++)
        ass_font_provider_add_font(p, &g_fonts[i].meta, g_fonts[i].path, g_fonts[i].index, &g_fonts[i]);
    ass_msg(lib, MSGL_INFO, "android font provider: %d faces", g_n);
    return p;
}

int lumia_android_font_count(void) { return g_n; }

/** Scans the system fonts now (called on the libass thread before any track, outside the renderer's lock). */
void lumia_android_fonts_prewarm(void)
{
    pthread_mutex_lock(&g_mx);
    scan_once();
    pthread_mutex_unlock(&g_mx);
}
