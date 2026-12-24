// VC-1 视频软件解码：FFmpeg 解码，OpenGL ES 输出到播放器的 Surface。
#include <EGL/egl.h>
#include <GLES2/gl2.h>
#include <android/log.h>
#include <android/native_window_jni.h>
#include <jni.h>
#include <string.h>

#include "libavcodec/avcodec.h"
#include "libavutil/mem.h"

#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "CyberVc1", __VA_ARGS__)
#define JNI(type, name) JNIEXPORT type JNICALL Java_com_purewo_cyberstream_player_Vc1Native_##name

// ---- 解码（解码线程） ----

typedef struct {
    AVCodecContext *codec;
    AVFrame *frame;
    AVPacket *packet;
} Decoder;

static void free_decoder(Decoder *d) {
    if (!d) return;
    avcodec_free_context(&d->codec);
    av_frame_free(&d->frame);
    av_packet_free(&d->packet);
    av_free(d);
}

JNI(jlong, open)(JNIEnv *env, jobject thiz, jbyteArray extra, jint width, jint height) {
    const AVCodec *codec = avcodec_find_decoder(AV_CODEC_ID_VC1);
    Decoder *d = av_mallocz(sizeof(*d));
    if (!codec || !d) goto fail;
    d->codec = avcodec_alloc_context3(codec);
    d->frame = av_frame_alloc();
    d->packet = av_packet_alloc();
    if (!d->codec || !d->frame || !d->packet) goto fail;
    jsize size = (*env)->GetArrayLength(env, extra);
    d->codec->extradata = av_mallocz(size + AV_INPUT_BUFFER_PADDING_SIZE);
    if (!d->codec->extradata) goto fail;
    d->codec->extradata_size = size;
    (*env)->GetByteArrayRegion(env, extra, 0, size, (jbyte *) d->codec->extradata);
    d->codec->codec_tag = MKTAG('W', 'V', 'C', '1');
    d->codec->width = d->codec->coded_width = width;
    d->codec->height = d->codec->coded_height = height;
    d->codec->pkt_timebase = (AVRational) {1, 1000000};
    int result = avcodec_open2(d->codec, codec, NULL);
    if (result < 0) {
        LOGE("avcodec_open2: %s", av_err2str(result));
        goto fail;
    }
    return (jlong) (intptr_t) d;
fail:
    free_decoder(d);
    return 0;
}

// 返回 1 表示得到一帧，info 为宽、高、时间、是否 BT.709、是否全范围；0 表示暂无画面；负数为 FFmpeg 错误码。
JNI(jint, decode)(JNIEnv *env, jobject thiz, jlong handle, jobject input, jint size, jlong time_us,
                  jboolean reset, jlongArray info) {
    Decoder *d = (Decoder *) (intptr_t) handle;
    if (reset) avcodec_flush_buffers(d->codec);
    const uint8_t *data = (*env)->GetDirectBufferAddress(env, input);
    if (!data) return AVERROR(EINVAL);
    int result = av_new_packet(d->packet, size);
    if (result < 0) return result;
    memcpy(d->packet->data, data, size);
    // MKV 中的 VC-1 时间可能是显示顺序，也可能是解码顺序。两者都交给 FFmpeg，由它判断哪一种连续。
    d->packet->pts = d->packet->dts = time_us;
    result = avcodec_send_packet(d->codec, d->packet);
    av_packet_unref(d->packet);
    if (result < 0) return result;
    result = avcodec_receive_frame(d->codec, d->frame);
    if (result == AVERROR(EAGAIN)) return 0;
    if (result < 0) return result;
    AVFrame *f = d->frame;
    if (f->format != AV_PIX_FMT_YUV420P) return AVERROR_PATCHWELCOME;
    int bt709 = f->colorspace == AVCOL_SPC_UNSPECIFIED ? f->height >= 720 : f->colorspace == AVCOL_SPC_BT709;
    jlong values[5] = {f->width, f->height, f->best_effort_timestamp == AV_NOPTS_VALUE ? time_us : f->best_effort_timestamp, bt709,
                       f->color_range == AVCOL_RANGE_JPEG};
    (*env)->SetLongArrayRegion(env, info, 0, 5, values);
    return 1;
}

static uint8_t *copy_plane(uint8_t *out, const uint8_t *in, int stride, int width, int height) {
    for (int y = 0; y < height; y++, in += stride, out += width) memcpy(out, in, width);
    return out;
}

// 把当前帧按 Y、U、V 紧密排列写入 output。
JNI(jboolean, copyFrame)(JNIEnv *env, jobject thiz, jlong handle, jobject output) {
    Decoder *d = (Decoder *) (intptr_t) handle;
    AVFrame *f = d->frame;
    int cw = (f->width + 1) / 2, ch = (f->height + 1) / 2;
    uint8_t *out = (*env)->GetDirectBufferAddress(env, output);
    if (!out || (*env)->GetDirectBufferCapacity(env, output) < (jlong) f->width * f->height + 2LL * cw * ch)
        return JNI_FALSE;
    out = copy_plane(out, f->data[0], f->linesize[0], f->width, f->height);
    out = copy_plane(out, f->data[1], f->linesize[1], cw, ch);
    copy_plane(out, f->data[2], f->linesize[2], cw, ch);
    return JNI_TRUE;
}

JNI(void, close)(JNIEnv *env, jobject thiz, jlong handle) {
    free_decoder((Decoder *) (intptr_t) handle);
}

// ---- 显示（播放线程） ----

typedef struct {
    EGLDisplay display;
    EGLContext context;
    EGLSurface surface;
    ANativeWindow *window;
    GLuint program, textures[3];
    GLint matrix, offset;
    int width, height;
} Output;

static const char *VERTEX =
    "attribute vec2 p; varying vec2 t;"
    "void main() { t = vec2(p.x + 1.0, 1.0 - p.y) * 0.5; gl_Position = vec4(p, 0.0, 1.0); }";
static const char *FRAGMENT =
    "precision highp float; varying vec2 t; uniform sampler2D y, u, v; uniform mat3 m; uniform vec3 o;"
    "void main() { gl_FragColor = vec4(m * (vec3(texture2D(y, t).r, texture2D(u, t).r, texture2D(v, t).r) - o), 1.0); }";

static void close_output(Output *o) {
    if (!o) return;
    if (o->display != EGL_NO_DISPLAY) {
        eglMakeCurrent(o->display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        if (o->surface != EGL_NO_SURFACE) eglDestroySurface(o->display, o->surface);
        if (o->context != EGL_NO_CONTEXT) eglDestroyContext(o->display, o->context);
        eglReleaseThread();
    }
    if (o->window) ANativeWindow_release(o->window);
    av_free(o);
}

static GLuint shader(GLenum type, const char *source) {
    GLuint id = glCreateShader(type);
    glShaderSource(id, 1, &source, NULL);
    glCompileShader(id);
    return id;
}

JNI(jlong, openOutput)(JNIEnv *env, jobject thiz, jobject surface) {
    const EGLint config_attributes[] = {EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT, EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
                                        EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_NONE};
    const EGLint context_attributes[] = {EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE};
    static const GLfloat quad[] = {-1, -1, 1, -1, -1, 1, 1, 1};
    EGLConfig config;
    EGLint count = 0;
    Output *o = av_mallocz(sizeof(*o));
    if (!o) return 0;
    o->display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    o->window = ANativeWindow_fromSurface(env, surface);
    if (!o->window || !eglInitialize(o->display, NULL, NULL) ||
        !eglChooseConfig(o->display, config_attributes, &config, 1, &count) || !count) goto fail;
    o->context = eglCreateContext(o->display, config, EGL_NO_CONTEXT, context_attributes);
    o->surface = eglCreateWindowSurface(o->display, config, o->window, NULL);
    if (o->context == EGL_NO_CONTEXT || o->surface == EGL_NO_SURFACE ||
        !eglMakeCurrent(o->display, o->surface, o->surface, o->context)) goto fail;
    // 播放时机由播放器控制，这里不再等待垂直同步。
    eglSwapInterval(o->display, 0);

    o->program = glCreateProgram();
    glAttachShader(o->program, shader(GL_VERTEX_SHADER, VERTEX));
    glAttachShader(o->program, shader(GL_FRAGMENT_SHADER, FRAGMENT));
    glBindAttribLocation(o->program, 0, "p");
    glLinkProgram(o->program);
    GLint linked = 0;
    glGetProgramiv(o->program, GL_LINK_STATUS, &linked);
    if (!linked) goto fail;
    glUseProgram(o->program);
    o->matrix = glGetUniformLocation(o->program, "m");
    o->offset = glGetUniformLocation(o->program, "o");
    glGenTextures(3, o->textures);
    const char *names[] = {"y", "u", "v"};
    for (int i = 0; i < 3; i++) {
        glActiveTexture(GL_TEXTURE0 + i);
        glBindTexture(GL_TEXTURE_2D, o->textures[i]);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        glUniform1i(glGetUniformLocation(o->program, names[i]), i);
    }
    glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 0, quad);
    glEnableVertexAttribArray(0);
    return (jlong) (intptr_t) o;
fail:
    LOGE("openOutput: egl 0x%x", eglGetError());
    close_output(o);
    return 0;
}

JNI(jboolean, render)(JNIEnv *env, jobject thiz, jlong handle, jobject buffer, jint width, jint height,
                      jboolean bt709, jboolean full_range) {
    Output *o = (Output *) (intptr_t) handle;
    const uint8_t *data = (*env)->GetDirectBufferAddress(env, buffer);
    if (!data) return JNI_FALSE;
    int cw = (width + 1) / 2, ch = (height + 1) / 2;
    const uint8_t *planes[] = {data, data + width * height, data + width * height + cw * ch};
    for (int i = 0; i < 3; i++) {
        int w = i ? cw : width, h = i ? ch : height;
        glActiveTexture(GL_TEXTURE0 + i);
        if (o->width == width && o->height == height)
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, GL_LUMINANCE, GL_UNSIGNED_BYTE, planes[i]);
        else
            glTexImage2D(GL_TEXTURE_2D, 0, GL_LUMINANCE, w, h, 0, GL_LUMINANCE, GL_UNSIGNED_BYTE, planes[i]);
    }
    o->width = width;
    o->height = height;

    float kr = bt709 ? 0.2126f : 0.299f, kb = bt709 ? 0.0722f : 0.114f, kg = 1 - kr - kb;
    float ys = full_range ? 1 : 255.0f / 219, cs = full_range ? 1 : 255.0f / 224;
    const GLfloat matrix[] = {
        ys, ys, ys,
        0, -2 * kb * (1 - kb) / kg * cs, 2 * (1 - kb) * cs,
        2 * (1 - kr) * cs, -2 * kr * (1 - kr) / kg * cs, 0,
    };
    glUniformMatrix3fv(o->matrix, 1, GL_FALSE, matrix);
    glUniform3f(o->offset, full_range ? 0 : 16 / 255.0f, 128 / 255.0f, 128 / 255.0f);
    EGLint vw = 0, vh = 0;
    eglQuerySurface(o->display, o->surface, EGL_WIDTH, &vw);
    eglQuerySurface(o->display, o->surface, EGL_HEIGHT, &vh);
    glViewport(0, 0, vw, vh);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    return eglSwapBuffers(o->display, o->surface);
}

JNI(void, closeOutput)(JNIEnv *env, jobject thiz, jlong handle) {
    close_output((Output *) (intptr_t) handle);
}
