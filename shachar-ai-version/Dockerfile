FROM golang:1.25-alpine AS build
WORKDIR /src
COPY go.mod go.sum ./
RUN go mod download
COPY cmd ./cmd
COPY internal ./internal
RUN CGO_ENABLED=0 go build -trimpath -o /dynamo ./cmd/dynamo

FROM alpine:3.22
COPY --from=build /dynamo /usr/local/bin/dynamo
RUN mkdir /data && chown nobody:nobody /data
USER nobody
ENTRYPOINT ["/usr/local/bin/dynamo"]
