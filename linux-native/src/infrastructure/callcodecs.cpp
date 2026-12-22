#include "callcodecs.h"
#include <opus/opus.h>
#include <vpx/vp8cx.h>
#include <vpx/vp8dx.h>
#include <vpx/vpx_decoder.h>
#include <vpx/vpx_encoder.h>
#include <cstring>

namespace echo {
namespace {
void check(bool ok) {
    if (!ok)
        throw std::runtime_error("Cannot start call codec");
}

struct Codec {
    vpx_codec_ctx_t ctx{};

    ~Codec() {
        if (ctx.iface)
            vpx_codec_destroy(&ctx);
    }
};

// Convert Qt's RGB samples to limited-range BT.601 4:2:0, including the
// average of each 2x2 block in the two chroma planes.
void yuv(const QImage &image, vpx_image_t *v) {
    const int width = v->d_w, height = v->d_h;
    auto rgb = image.scaled(width, height, Qt::KeepAspectRatioByExpanding, Qt::FastTransformation)
                   .convertToFormat(QImage::Format_RGB32);
    const int x0 = (rgb.width() - width) / 2, y0 = (rgb.height() - height) / 2;
    for (int y = 0; y < height; y += 2) {
        auto *u = v->planes[1] + (y / 2) * v->stride[1];
        auto *w = v->planes[2] + (y / 2) * v->stride[2];
        for (int x = 0; x < width; x += 2) {
            int r = 0, g = 0, b = 0;
            for (int j = 0; j < 2; ++j) {
                const auto *in = reinterpret_cast<const QRgb *>(rgb.constScanLine(y0 + y + j)) + x0 + x;
                auto *luma = v->planes[0] + (y + j) * v->stride[0] + x;
                for (int i = 0; i < 2; ++i) {
                    const int red = qRed(in[i]), green = qGreen(in[i]), blue = qBlue(in[i]);
                    luma[i] = 16 + ((66 * red + 129 * green + 25 * blue + 128) >> 8);
                    r += red;
                    g += green;
                    b += blue;
                }
            }
            u[x / 2] = 128 + ((-38 * r - 74 * g + 112 * b + 512) >> 10);
            w[x / 2] = 128 + ((112 * r - 94 * g - 18 * b + 512) >> 10);
        }
    }
}
} // namespace

struct CallEncoder::Impl {
    std::unique_ptr<OpusEncoder, decltype(&opus_encoder_destroy)> sound{nullptr, opus_encoder_destroy};
    Codec video;
    std::unique_ptr<vpx_image_t, decltype(&vpx_img_free)> image{nullptr, vpx_img_free};
    qint64 index = 0;
};

CallEncoder::CallEncoder(bool video, bool group) : impl(std::make_unique<Impl>()) {
    int error = 0;
    impl->sound.reset(opus_encoder_create(Rate, 1, OPUS_APPLICATION_VOIP, &error));
    check(error == OPUS_OK && impl->sound);
    opus_encoder_ctl(impl->sound.get(), OPUS_SET_BITRATE(group ? 24000 : 32000));
    opus_encoder_ctl(impl->sound.get(), OPUS_SET_INBAND_FEC(1));
    opus_encoder_ctl(impl->sound.get(), OPUS_SET_PACKET_LOSS_PERC(10));
    if (!video)
        return;
    vpx_codec_enc_cfg_t cfg{};
    auto *vp8 = vpx_codec_vp8_cx();
    check(vpx_codec_enc_config_default(vp8, &cfg, 0) == VPX_CODEC_OK);
    cfg.g_w = group ? 160 : 640;
    cfg.g_h = group ? 120 : 360;
    cfg.g_timebase = {1, group ? 5 : 15};
    cfg.g_threads = 2;
    cfg.g_lag_in_frames = 0;
    cfg.rc_target_bitrate = group ? 60 : 520;
    cfg.rc_end_usage = VPX_CBR;
    cfg.kf_max_dist = group ? 10 : 30;
    cfg.g_error_resilient = VPX_ERROR_RESILIENT_DEFAULT;
    impl->image.reset(vpx_img_alloc(nullptr, VPX_IMG_FMT_I420, cfg.g_w, cfg.g_h, 16));
    check(impl->image && vpx_codec_enc_init(&impl->video.ctx, vp8, &cfg, 0) == VPX_CODEC_OK);
    vpx_codec_control(&impl->video.ctx, VP8E_SET_CPUUSED, 8);
}

CallEncoder::~CallEncoder() = default;

QByteArray CallEncoder::audio(const QByteArray &pcm) {
    if (pcm.size() != Samples * 2)
        return {};
    QByteArray packet(1275, Qt::Uninitialized);
    const auto count = opus_encode(impl->sound.get(), reinterpret_cast<const opus_int16 *>(pcm.constData()),
                                   Samples, reinterpret_cast<uchar *>(packet.data()), packet.size());
    if (count <= 0)
        return {};
    packet.truncate(count);
    return packet;
}

QByteArray CallEncoder::video(const QImage &input, bool keyframe) {
    if (!impl->image || input.isNull())
        return {};
    yuv(input, impl->image.get());
    if (vpx_codec_encode(&impl->video.ctx, impl->image.get(), impl->index++, 1,
                         keyframe ? VPX_EFLAG_FORCE_KF : 0, VPX_DL_REALTIME) != VPX_CODEC_OK)
        return {};
    vpx_codec_iter_t iter = nullptr;
    while (auto *packet = vpx_codec_get_cx_data(&impl->video.ctx, &iter)) {
        if (packet->kind == VPX_CODEC_CX_FRAME_PKT)
            return QByteArray(static_cast<const char *>(packet->data.frame.buf), packet->data.frame.sz);
    }
    return {};
}

struct CallDecoder::Impl {
    std::unique_ptr<OpusDecoder, decltype(&opus_decoder_destroy)> sound{nullptr, opus_decoder_destroy};
    Codec video;
    bool started = false;
};

CallDecoder::CallDecoder(bool video) : impl(std::make_unique<Impl>()) {
    int error = 0;
    impl->sound.reset(opus_decoder_create(CallEncoder::Rate, 1, &error));
    check(impl->sound && error == OPUS_OK);
    if (!video)
        return;
    vpx_codec_dec_cfg_t cfg{2, 0, 0};
    check(vpx_codec_dec_init(&impl->video.ctx, vpx_codec_vp8_dx(), &cfg, 0) == VPX_CODEC_OK);
}

CallDecoder::~CallDecoder() = default;

QByteArray CallDecoder::audio(const QByteArray &data) {
    if (data.size() > 4096)
        return {};
    constexpr int max = 5760;
    QByteArray pcm(max * 2, Qt::Uninitialized);
    const auto n = opus_decode(impl->sound.get(),
                               data.isEmpty() ? nullptr : reinterpret_cast<const uchar *>(data.constData()),
                               data.size(), reinterpret_cast<opus_int16 *>(pcm.data()),
                               data.isEmpty() ? CallEncoder::Samples : max, 0);
    if (n <= 0)
        return {};
    pcm.truncate(2 * n);
    return pcm;
}

QVideoFrame CallDecoder::video(const QByteArray &data) {
    if (!impl->video.ctx.iface || data.isEmpty() || data.size() > 1024 * 1024)
        return {};
    const auto *bytes = reinterpret_cast<const uchar *>(data.constData());
    if ((bytes[0] & 1) == 0) {
        vpx_codec_stream_info_t info{};
        info.sz = sizeof(info);
        if (vpx_codec_peek_stream_info(vpx_codec_vp8_dx(), bytes, data.size(), &info) != VPX_CODEC_OK ||
            !info.w || !info.h || info.w > 1920 || info.h > 1920 || info.w * info.h > 2073600)
            return {};
        impl->started = true;
    }
    if (!impl->started ||
        vpx_codec_decode(&impl->video.ctx, bytes, data.size(), nullptr, VPX_DL_REALTIME) != VPX_CODEC_OK)
        return {};
    vpx_codec_iter_t iter = nullptr;
    const auto *frame = vpx_codec_get_frame(&impl->video.ctx, &iter);
    if (!frame || frame->fmt != VPX_IMG_FMT_I420)
        return {};
    QVideoFrameFormat format(QSize(frame->d_w, frame->d_h), QVideoFrameFormat::Format_YUV420P);
    format.setColorSpace(QVideoFrameFormat::ColorSpace_BT601);
    format.setColorRange(QVideoFrameFormat::ColorRange_Video);
    QVideoFrame output(format);
    if (!output.map(QVideoFrame::WriteOnly))
        return {};
    for (int i = 0; i < 3; ++i) {
        const int rows = i ? (frame->d_h + 1) / 2 : frame->d_h;
        const int cols = i ? (frame->d_w + 1) / 2 : frame->d_w;
        if (output.bytesPerLine(i) < cols ||
            output.mappedBytes(i) < (rows - 1) * output.bytesPerLine(i) + cols) {
            output.unmap();
            return {};
        }
        for (int y = 0; y < rows; ++y)
            std::memcpy(output.bits(i) + y * output.bytesPerLine(i), frame->planes[i] + y * frame->stride[i],
                        cols);
    }
    output.unmap();
    return output;
}
} // namespace echo
