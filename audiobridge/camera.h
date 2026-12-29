/*
 * Android's front and back cameras as PipeWire video sources, for
 * Chrome's PipeWire camera (its Camera portal is the app's SayaPortal).
 * Part of tawc-audio, whose daemon is there whenever Chrome is.
 *
 * The shared screen is a third node of the same kind, there only while
 * the app shares (its ScreenCast portal): AUDIO_SCREEN_ADD and _REMOVE,
 * RGBA of the size the app asks for.
 *
 * Both nodes are always there, so that pages can list them, but the app
 * opens a camera only while a program watches its node: AUDIO_CAMERA_OPEN
 * and _CLOSE. The app then sends NV12 frames of a fixed size over the
 * socket, in parts (protocol.h); each whole frame goes out as a buffer
 * at once, the node being its own driver. Errors here leave the sound be.
 */
#pragma once
#include <spa/buffer/meta.h>
#include <spa/param/video/format-utils.h>

#include "protocol.h"

/* A test build may list the screen among the cameras. */
#ifndef SCREEN_ROLE
#define SCREEN_ROLE "Screen"
#endif

struct camera {
    struct cameras *all;
    struct pw_stream *stream;
    struct spa_hook listener;
    uint32_t index;
    uint32_t width, height, size;
    enum spa_video_format format;
    bool open;
    bool told; /* the screen's node id */
    bool fresh; /* a whole frame not yet sent */
    uint32_t got; /* bytes of the frame so far */
    uint32_t turns; /* clockwise, of the newest frame */
    uint8_t *frame;
};

struct cameras {
    int sock;
    struct pw_loop *loop;
    struct pw_core *core;
    struct spa_source *source;
    struct camera node[3];
    struct { struct audio_msg m; uint8_t part[CAMERA_PART]; } packet;
};

static void camera_tell(struct camera *c, uint32_t op, uint32_t a) {
    struct audio_msg m = {.op = op, .a = a};
    if (c->all->sock >= 0 && write(c->all->sock, &m, sizeof m) < 0) {} /* a gone app is noticed by the sound */
}

static uint32_t camera_stride(const struct camera *c) {
    return c->format == SPA_VIDEO_FORMAT_NV12 ? c->width : c->width * 4;
}

static void camera_remove(struct camera *c);
static void screen_add(struct cameras *all, uint32_t width, uint32_t height);

static void camera_put(struct cameras *all, const struct audio_msg *m, uint32_t size) {
    uint32_t index = m->a & 0xff, offset = m->b;
    if (index > CAMERA_SCREEN) return;
    struct camera *c = &all->node[index];
    if (!c->open || !c->frame) return;
    if (offset == 0) c->got = 0;
    /* A part lost (a full socket on the app's side): wait for the next frame. */
    if (offset != c->got || size > c->size - offset) {
        c->got = UINT32_MAX;
        return;
    }
    memcpy(c->frame + offset, all->packet.part, size);
    c->got += size;
    if (c->got < c->size) return;
    c->turns = (m->a >> 8) & 3;
    c->fresh = true;
    pw_stream_trigger_process(c->stream);
}

static void camera_on_socket(void *data, int fd, uint32_t mask) {
    struct cameras *all = data;
    if (mask & (SPA_IO_HUP | SPA_IO_ERR)) {
        pw_loop_destroy_source(all->loop, all->source);
        all->source = NULL;
        close(all->sock);
        all->sock = -1;
        return;
    }
    for (;;) {
        ssize_t n = read(fd, &all->packet, sizeof all->packet);
        if (n < 0 && errno == EINTR) continue;
        if (n < (ssize_t)sizeof all->packet.m) return;
        struct audio_msg *m = &all->packet.m;
        if (m->op == AUDIO_CAMERA_FRAME) camera_put(all, m, n - sizeof *m);
        else if (m->op == AUDIO_SCREEN_ADD) screen_add(all, m->a, m->b);
        else if (m->op == AUDIO_SCREEN_REMOVE) camera_remove(&all->node[CAMERA_SCREEN]);
    }
}

static void camera_on_process(void *data) {
    struct camera *c = data;
    if (!c->fresh) return;
    struct pw_buffer *pw = pw_stream_dequeue_buffer(c->stream);
    if (!pw) return;
    c->fresh = false;
    struct spa_data *d = &pw->buffer->datas[0];
    if (d->data && d->maxsize >= c->size) {
        memcpy(d->data, c->frame, c->size);
        d->chunk->offset = 0;
        d->chunk->stride = camera_stride(c);
        d->chunk->size = c->size;
    }
    struct spa_meta_videotransform *t = spa_buffer_find_meta_data(pw->buffer, SPA_META_VideoTransform, sizeof *t);
    if (t) t->transform = SPA_META_TRANSFORMATION_None + c->turns;
    pw_stream_queue_buffer(c->stream, pw);
}

static void camera_on_param(void *data, uint32_t id, const struct spa_pod *param) {
    struct camera *c = data;
    if (id != SPA_PARAM_Format || !param) return;
    uint8_t raw[512];
    struct spa_pod_builder pod = SPA_POD_BUILDER_INIT(raw, sizeof raw);
    const struct spa_pod *params[] = {
        spa_pod_builder_add_object(&pod, SPA_TYPE_OBJECT_ParamBuffers, SPA_PARAM_Buffers,
            SPA_PARAM_BUFFERS_buffers, SPA_POD_CHOICE_RANGE_Int(4, 2, 8),
            SPA_PARAM_BUFFERS_blocks, SPA_POD_Int(1),
            SPA_PARAM_BUFFERS_size, SPA_POD_Int(c->size),
            SPA_PARAM_BUFFERS_stride, SPA_POD_Int(camera_stride(c)),
            SPA_PARAM_BUFFERS_dataType, SPA_POD_CHOICE_FLAGS_Int(1 << SPA_DATA_MemFd)),
        spa_pod_builder_add_object(&pod, SPA_TYPE_OBJECT_ParamMeta, SPA_PARAM_Meta,
            SPA_PARAM_META_type, SPA_POD_Id(SPA_META_VideoTransform),
            SPA_PARAM_META_size, SPA_POD_Int(sizeof(struct spa_meta_videotransform))),
    };
    pw_stream_update_params(c->stream, params, 2);
}

static void camera_on_state(void *data, enum pw_stream_state old, enum pw_stream_state state, const char *error) {
    struct camera *c = data;
    if (error) say("camera %u: %s\n", c->index, error);
    if (c->index == CAMERA_SCREEN && !c->told && state >= PW_STREAM_STATE_PAUSED) {
        c->told = true;
        camera_tell(c, AUDIO_SCREEN_NODE, pw_stream_get_node_id(c->stream));
    }
    bool open = state == PW_STREAM_STATE_STREAMING;
    if (open == c->open) return;
    c->open = open;
    c->fresh = false;
    c->got = UINT32_MAX;
    camera_tell(c, open ? AUDIO_CAMERA_OPEN : AUDIO_CAMERA_CLOSE, c->index);
}

static const struct pw_stream_events camera_events = {
    PW_VERSION_STREAM_EVENTS,
    .state_changed = camera_on_state,
    .param_changed = camera_on_param,
    .process = camera_on_process,
};

static void camera_remove(struct camera *c) {
    if (c->stream) {
        spa_hook_remove(&c->listener);
        pw_stream_destroy(c->stream);
    }
    free(c->frame);
    *c = (struct camera){.all = c->all, .index = c->index, .got = UINT32_MAX};
}

/* Fills in c, whose all and index are set. The cameras' role is what
 * Chrome looks for among the nodes; the screen's is found by its id. */
static bool camera_add(struct camera *c, struct pw_core *core, const char *name, const char *description,
    enum spa_video_format format, uint32_t width, uint32_t height) {
    c->format = format;
    c->width = width;
    c->height = height;
    c->size = camera_stride(c) * height * (format == SPA_VIDEO_FORMAT_NV12 ? 3 : 2) / 2;
    c->frame = malloc(c->size);
    c->stream = c->frame ? pw_stream_new(core, "tawc-camera", pw_properties_new(
        PW_KEY_MEDIA_TYPE, "Video",
        PW_KEY_MEDIA_CATEGORY, "Capture",
        PW_KEY_MEDIA_ROLE, c->index == CAMERA_SCREEN ? SCREEN_ROLE : "Camera",
        PW_KEY_MEDIA_CLASS, "Video/Source",
        PW_KEY_NODE_NAME, name,
        PW_KEY_NODE_DESCRIPTION, description,
        NULL)) : NULL;
    if (!c->stream) return false;
    pw_stream_add_listener(c->stream, &c->listener, &camera_events, c);
    struct spa_video_info_raw info = {
        .format = format,
        .size = SPA_RECTANGLE(width, height),
        .framerate = SPA_FRACTION(CAMERA_FPS, 1),
    };
    uint8_t raw[512];
    struct spa_pod_builder pod = SPA_POD_BUILDER_INIT(raw, sizeof raw);
    const struct spa_pod *params[] = {spa_format_video_raw_build(&pod, SPA_PARAM_EnumFormat, &info)};
    return pw_stream_connect(c->stream, PW_DIRECTION_OUTPUT, PW_ID_ANY,
        PW_STREAM_FLAG_DRIVER | PW_STREAM_FLAG_MAP_BUFFERS, params, 1) >= 0;
}

/* After the sound's nodes, on the same core. Without the app's cameras
 * connection there are no nodes. */
static void camera_start(struct cameras *all, struct pw_loop *loop, struct pw_core *core, int sock) {
    all->loop = loop;
    all->core = core;
    all->sock = sock;
    if (sock < 0) {
        say("no cameras: %s\n", strerror(errno));
        return;
    }
    for (uint32_t i = 0; i <= CAMERA_SCREEN; i++) all->node[i] = (struct camera){.all = all, .index = i, .got = UINT32_MAX};
    all->source = pw_loop_add_io(loop, sock, SPA_IO_IN | SPA_IO_HUP | SPA_IO_ERR, false, camera_on_socket, all);
    if (!camera_add(&all->node[CAMERA_FRONT], core, "tawc-camera-front", "Android front camera",
            SPA_VIDEO_FORMAT_NV12, CAMERA_WIDTH, CAMERA_HEIGHT) ||
        !camera_add(&all->node[CAMERA_BACK], core, "tawc-camera-back", "Android back camera",
            SPA_VIDEO_FORMAT_NV12, CAMERA_WIDTH, CAMERA_HEIGHT))
        say("no cameras: %s\n", strerror(errno));
}

/* The streams went with the core, their frames stay. */
static void camera_stop(struct cameras *all) {
    for (int i = 0; i <= CAMERA_SCREEN; i++) free(all->node[i].frame);
    if (all->source) pw_loop_destroy_source(all->loop, all->source);
    all->source = NULL;
    if (all->sock >= 0) close(all->sock);
    all->sock = -1;
}

/* Android's RGBA_8888 as it is. */
static void screen_add(struct cameras *all, uint32_t width, uint32_t height) {
    struct camera *c = &all->node[CAMERA_SCREEN];
    camera_remove(c);
    if (!width || !height || width > SCREEN_MAX || height > SCREEN_MAX) return;
    if (!camera_add(c, all->core, "tawc-screen", "Android screen", SPA_VIDEO_FORMAT_RGBA, width, height)) {
        say("no screen: %s\n", strerror(errno));
        camera_remove(c);
    }
}
