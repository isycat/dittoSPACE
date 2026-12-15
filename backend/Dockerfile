# Build context: backend/, with the built web bundle copied to backend/web-dist
# (deploy/CLOUDRUN.md step 6). Without it the build stops at the COPY below.
FROM golang:1.25 AS build
WORKDIR /src
COPY go.mod go.sum ./
RUN go mod download
COPY . .
RUN CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /dittospace ./cmd/dittospace
COPY web-dist /web
RUN test -f /web/index.html && gzip -9 -k /web/app.js

FROM gcr.io/distroless/static-debian12:nonroot
COPY --from=build /dittospace /dittospace
COPY --from=build /web /web
COPY testdata/config /config
ENV DS_CONFIG_DIR=/config DS_WEB_DIR=/web
USER nonroot:nonroot
ENTRYPOINT ["/dittospace"]
