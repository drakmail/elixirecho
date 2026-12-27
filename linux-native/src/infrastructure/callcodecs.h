#pragma once
#include <QImage>
#include <QVideoFrame>
#include <memory>

namespace echo {
class CallEncoder {
public:
    CallEncoder(bool video, bool group);
    ~CallEncoder();
    static constexpr int Samples = 960;
    static constexpr int Rate = 48000;
    QByteArray audio(const QByteArray &pcm);
    QByteArray video(const QImage &image, bool forceKeyframe);

private:
    struct Impl;
    std::unique_ptr<Impl> impl;
};

class CallDecoder {
public:
    explicit CallDecoder(bool video);
    ~CallDecoder();
    QByteArray audio(const QByteArray &data);
    QVideoFrame video(const QByteArray &data);

private:
    struct Impl;
    std::unique_ptr<Impl> impl;
};
} // namespace echo
