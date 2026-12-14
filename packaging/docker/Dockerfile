# The Aurora TV server in a container, for NAS boxes and home servers that run
# Docker. It is the native Linux server, built beforehand for each of the
# image's architectures and put in the build context (the server workflow does
# this):
#
#   linux/amd64/aurora-tv-server, and the libraries built beside it
#   linux/arm64/aurora-tv-server, and the libraries built beside it
#
# Run it with the library mounted read-only and the settings on a volume:
#
#   docker run -d --name aurora-tv -p 8642:8642 \
#     -v /volume1/video:/media/video:ro -v aurora-tv:/config \
#     ghcr.io/jbachorik/aurora-tv-server
#
# then open http://<host>:8642/settings and add /media/video as a folder.
FROM debian:bookworm-slim

# ffmpeg makes photographs small and plays music as video.
RUN apt-get update \
    && apt-get install -y --no-install-recommends ffmpeg ca-certificates \
    && rm -rf /var/lib/apt/lists/* \
    && useradd --uid 1000 --create-home --home-dir /home/aurora aurora \
    && mkdir -p /config /media \
    && chown aurora:aurora /config

ARG TARGETARCH
COPY --chmod=0755 linux/${TARGETARCH}/ /opt/aurora-tv-server/

# The server keeps tv.json and its state in $XDG_CONFIG_HOME/SimpleMediaCenter.
ENV XDG_CONFIG_HOME=/config
VOLUME /config
EXPOSE 8642
USER aurora
ENTRYPOINT ["/opt/aurora-tv-server/aurora-tv-server"]
