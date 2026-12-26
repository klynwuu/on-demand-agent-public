# r1-bridge: Python standard library plus one hash-pinned wheel (Pillow, for photos),
# and a small ffmpeg built here from the signed release source (spoken replies and cropped clips).
# Pinned multi-arch base: python:3.12-slim.
# BASE_IMAGE is overridable only so the image can be built offline from an already
# cached image with the same base; normal builds use the pinned digest.
ARG BASE_IMAGE=python:3.12-slim@sha256:5e2bdb1b0d542d5039cffb8181c65930093949194a65c365dfb1b0fe13a4fa5b

# ---------------------------------------------------------------- stage 1: a small ffmpeg + ffprobe
# Only what the bridge uses: WAV/MP3/AAC/FLAC/Ogg/MP4 in, AAC in MP4 out (spoken replies), H.264 in MP4 in and
# out (cropped clips, x264 linked in statically). About 15 MB instead of Debian's ffmpeg package (430 MB).
# The source tarball is the FFmpeg 9.0.3 release, checked against its SHA-256 (taken from a copy whose signature
# by the FFmpeg release key FCF9 86EA 15E6 E293 A564 4F10 B432 2F04 D676 58D8 was verified).
# With libx264 this ffmpeg is GPL-licensed; it is built into your local image and not distributed by this repo.
FROM ${BASE_IMAGE} AS ffmpeg
USER 0
ARG FFMPEG_VERSION=9.0.3
ARG FFMPEG_SHA256=ca9648b3add91f598ae8fecdddc18d8e58adc210efff22fd14a3ed39664aa7da
RUN apt-get update \
    && apt-get install -y --no-install-recommends gcc libc6-dev make pkgconf libx264-dev \
    && rm -rf /var/lib/apt/lists/* \
    && rm -f /usr/lib/*/libx264.so
WORKDIR /build
RUN python -c "import hashlib, sys, tarfile, urllib.request; \
v, want = sys.argv[1], sys.argv[2]; \
data = urllib.request.urlopen(f'https://ffmpeg.org/releases/ffmpeg-{v}.tar.xz', timeout=120).read(); \
got = hashlib.sha256(data).hexdigest(); \
sys.exit(f'ffmpeg source: SHA-256 {got} is not the pinned {want}') if got != want else None; \
open('src.tar.xz', 'wb').write(data); \
tarfile.open('src.tar.xz').extractall('.', filter='data')" "${FFMPEG_VERSION}" "${FFMPEG_SHA256}"
RUN cd "ffmpeg-${FFMPEG_VERSION}" \
    && ./configure --prefix=/opt/ffmpeg --pkg-config-flags=--static \
        --disable-everything --disable-autodetect --disable-doc --disable-debug --disable-network \
        --disable-ffplay --disable-avdevice --enable-pthreads --enable-gpl --enable-libx264 \
        --enable-protocol=file,pipe \
        --enable-demuxer=wav,w64,mp3,aac,mov,ogg,flac,rawvideo \
        --enable-decoder=pcm_s16le,pcm_s24le,pcm_s32le,pcm_f32le,pcm_f64le,pcm_u8,mp3float,aac,flac,opus,vorbis,h264,rawvideo \
        --enable-parser=mpegaudio,aac,flac,opus,vorbis,h264 \
        --enable-encoder=aac,libx264,rawvideo \
        --enable-muxer=mp4,rawvideo \
        --enable-filter=aresample,aformat,anull,crop,format,null,scale,transpose,hflip,vflip \
        --enable-bsf=h264_mp4toannexb,aac_adtstoasc \
    && make -j"$(nproc)" \
    && make install \
    && /opt/ffmpeg/bin/ffmpeg -hide_banner -encoders 2>/dev/null | grep -q libx264 \
    && python -c "import wave; w = wave.open('/build/t.wav', 'wb'); w.setnchannels(1); w.setsampwidth(2); \
w.setframerate(48000); w.writeframes(bytes(96000)); w.close()" \
    && /opt/ffmpeg/bin/ffmpeg -nostdin -loglevel error -i /build/t.wav -ac 1 -ar 24000 -c:a aac -b:a 48k \
        -movflags +faststart -f mp4 /build/t.m4a \
    && /opt/ffmpeg/bin/ffprobe -v error -show_entries stream=codec_name -of csv=p=0 /build/t.m4a | grep -qx aac

# ---------------------------------------------------------------- stage 2: the bridge
FROM ${BASE_IMAGE}

USER 0
ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    DATA_DIR=/data \
    BOTS_FILE=/config/bots.json \
    HOME=/tmp

COPY --from=ffmpeg /opt/ffmpeg/bin/ffmpeg /opt/ffmpeg/bin/ffprobe /usr/local/bin/
WORKDIR /opt/r1-bridge
COPY requirements.txt ./
RUN PIP_DISABLE_PIP_VERSION_CHECK=1 pip install --no-cache-dir --root-user-action=ignore \
        --require-hashes --only-binary=:all: --no-deps -r requirements.txt \
    && python -c "import PIL.Image, PIL.ImageOps" \
    && ffmpeg -hide_banner -version >/dev/null && ffprobe -hide_banner -version >/dev/null \
    && rm requirements.txt
# bots.example.json is only the image's default; docker-compose mounts your bots.json over /config/bots.json.
COPY bridge.py bots.example.json ./
COPY r1bridge/ ./r1bridge/
RUN mkdir -p /data /config \
    && cp /opt/r1-bridge/bots.example.json /config/bots.json \
    && chown -R 0:0 /opt/r1-bridge /config \
    && chmod -R u=rwX,go=rX /opt/r1-bridge /config \
    && chown 1000:1000 /data && chmod 0700 /data

# Overridden by docker-compose (BRIDGE_UID/BRIDGE_GID); never runs as root.
USER 1000:1000
EXPOSE 4310 4311

HEALTHCHECK --interval=30s --timeout=5s --start-period=20s --retries=3 \
  CMD ["python", "-c", "import sys,urllib.request; sys.exit(0 if urllib.request.urlopen('http://127.0.0.1:4310/healthz', timeout=4).status == 200 else 1)"]

CMD ["python", "-u", "bridge.py"]
