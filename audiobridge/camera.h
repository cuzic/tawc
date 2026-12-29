/*
 * Android's front and back cameras as PipeWire video sources, for
 * Chrome's PipeWire camera (its Camera portal is the app's SayaPortal).
 * Part of tawc-audio, whose daemon is there whenever Chrome is.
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

struct camera {
    struct cameras *all;
    struct pw_stream *stream;
    struct spa_hook listener;
    uint32_t index;
    bool open;
    bool fresh; /* a whole frame not yet sent */
    uint32_t got; /* bytes of the frame so far */
    uint32_t turns; /* clockwise, of the newest frame */
    uint8_t frame[CAMERA_FRAME_SIZE];
};

struct cameras {
    int sock;
    struct pw_loop *loop;
    struct spa_source *source;
    struct camera node[2];
    struct { struct audio_msg m; uint8_t part[CAMERA_PART]; } packet;
};

static void camera_tell(struct camera *c, uint32_t op) {
    struct audio_msg m = {.op = op, .a = c->index};
    if (c->all->sock >= 0 && write(c->all->sock, &m, sizeof m) < 0) {} /* a gone app is noticed by the sound */
}

static void camera_put(struct cameras *all, const struct audio_msg *m, uint32_t size) {
    struct camera *c = &all->node[m->a & 1];
    uint32_t offset = m->b;
    if ((m->a & 0xfe) || !c->open) return;
    if (offset == 0) c->got = 0;
    /* A part lost (a full socket on the app's side): wait for the next frame. */
    if (offset != c->got || size > CAMERA_FRAME_SIZE - offset) {
        c->got = UINT32_MAX;
        return;
    }
    memcpy(c->frame + offset, all->packet.part, size);
    c->got += size;
    if (c->got < CAMERA_FRAME_SIZE) return;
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
        if (all->packet.m.op == AUDIO_CAMERA_FRAME) camera_put(all, &all->packet.m, n - sizeof all->packet.m);
    }
}

static void camera_on_process(void *data) {
    struct camera *c = data;
    if (!c->fresh) return;
    struct pw_buffer *pw = pw_stream_dequeue_buffer(c->stream);
    if (!pw) return;
    c->fresh = false;
    struct spa_data *d = &pw->buffer->datas[0];
    if (d->data && d->maxsize >= CAMERA_FRAME_SIZE) {
        memcpy(d->data, c->frame, CAMERA_FRAME_SIZE);
        d->chunk->offset = 0;
        d->chunk->stride = CAMERA_WIDTH;
        d->chunk->size = CAMERA_FRAME_SIZE;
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
            SPA_PARAM_BUFFERS_size, SPA_POD_Int(CAMERA_FRAME_SIZE),
            SPA_PARAM_BUFFERS_stride, SPA_POD_Int(CAMERA_WIDTH),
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
    bool open = state == PW_STREAM_STATE_STREAMING;
    if (open == c->open) return;
    c->open = open;
    c->fresh = false;
    c->got = UINT32_MAX;
    camera_tell(c, open ? AUDIO_CAMERA_OPEN : AUDIO_CAMERA_CLOSE);
}

static const struct pw_stream_events camera_events = {
    PW_VERSION_STREAM_EVENTS,
    .state_changed = camera_on_state,
    .param_changed = camera_on_param,
    .process = camera_on_process,
};

static bool camera_add(struct camera *c, struct pw_core *core, const char *name, const char *description) {
    c->stream = pw_stream_new(core, "tawc-camera", pw_properties_new(
        PW_KEY_MEDIA_TYPE, "Video",
        PW_KEY_MEDIA_CATEGORY, "Capture",
        /* What Chrome looks for. */
        PW_KEY_MEDIA_ROLE, "Camera",
        PW_KEY_MEDIA_CLASS, "Video/Source",
        PW_KEY_NODE_NAME, name,
        PW_KEY_NODE_DESCRIPTION, description,
        NULL));
    if (!c->stream) return false;
    pw_stream_add_listener(c->stream, &c->listener, &camera_events, c);
    struct spa_video_info_raw info = {
        .format = SPA_VIDEO_FORMAT_NV12,
        .size = SPA_RECTANGLE(CAMERA_WIDTH, CAMERA_HEIGHT),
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
    all->sock = sock;
    if (sock < 0) {
        say("no cameras: %s\n", strerror(errno));
        return;
    }
    for (uint32_t i = 0; i < 2; i++) all->node[i] = (struct camera){.all = all, .index = i, .got = UINT32_MAX};
    all->source = pw_loop_add_io(loop, sock, SPA_IO_IN | SPA_IO_HUP | SPA_IO_ERR, false, camera_on_socket, all);
    if (!camera_add(&all->node[CAMERA_FRONT], core, "tawc-camera-front", "Android front camera") ||
        !camera_add(&all->node[CAMERA_BACK], core, "tawc-camera-back", "Android back camera"))
        say("no cameras: %s\n", strerror(errno));
}

/* The streams go with the core. */
static void camera_stop(struct cameras *all) {
    if (all->source) pw_loop_destroy_source(all->loop, all->source);
    all->source = NULL;
    if (all->sock >= 0) close(all->sock);
    all->sock = -1;
}
