# A push server of Echo together with its own Tor. How to run it: android-native/docs/push-operators.md
#
# A new base needs a new tag and a new digest: docker buildx imagetools inspect alpine:3.25

FROM --platform=$BUILDPLATFORM golang:1.27.5-alpine3.25@sha256:8a75a689dd0c842764e6df05ff6d8a06fd2c2824f3668352f747bef28e6b39fa AS build
WORKDIR /src
COPY go.mod go.sum ./
RUN go mod download
COPY . .
ARG TARGETOS TARGETARCH VERSION=unreleased
RUN CGO_ENABLED=0 GOOS=$TARGETOS GOARCH=$TARGETARCH \
    go build -trimpath -ldflags "-s -w -X main.version=$VERSION" -o /echo-push .

# The program alone, for a server without Docker.
FROM scratch AS program
COPY --from=build /echo-push /echo-push

# Alpine, because it gets a new Tor sooner than Debian. The version is the least one: a later build takes
# a newer Tor, and the repository does not keep the old ones anyway. The countries of relays are half of
# the package and cost Tor 30 MB of memory, and this server does not use them.
FROM alpine:3.25@sha256:deacde40308b959536d03736c06b3d40e090189155a25fe244ec5c606cf9dc2e
RUN apk add --no-cache ca-certificates-bundle 'tor>=0.4.9.18' && \
    rm /usr/share/tor/geoip /usr/share/tor/geoip6 && \
    adduser -D -H -u 10001 echo-push && \
    install -d -o echo-push -g echo-push -m 700 /data
COPY --from=build /echo-push /usr/local/bin/echo-push
ENV ECHO_PUSH_FOLDER=/data ECHO_PUSH_TOR=/usr/bin/tor
USER 10001:10001
VOLUME /data
# Only this server counts here. Whether the others answer is in the text of the same command.
HEALTHCHECK --interval=1m --timeout=10s --start-period=1m --start-interval=5s CMD ["echo-push", "status"]
ENTRYPOINT ["echo-push"]
CMD ["run"]
