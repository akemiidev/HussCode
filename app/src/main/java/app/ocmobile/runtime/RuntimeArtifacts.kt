package app.ocmobile.runtime

internal object RuntimeArtifacts {
    const val NODE_VERSION = "22.23.5"
    const val OC_VERSION = "2.4.5"
    const val NODE_DIR = "node-v$NODE_VERSION-linux-arm64"
    const val NODE_URL = "https://nodejs.org/dist/v$NODE_VERSION/$NODE_DIR.tar.gz"
    const val NODE_SHA = "8bd3dc69eee8f3f226315a80d7d1d4faccf217a4c8fae500168ac2e38f3bdba3"

    // Docker Official Image debian:12-slim, linux/arm64/v8, manifest 2c7d65be…9f.
    // It contains a single OCI tar+gzip layer, not zstd or an overlay that needs whiteouts.
    const val DEBIAN_SHA = "7f1aa0b5c351d0542b2066749ed47608e5873bcdd1fd14f4df6f0a05cac02f8e"
    const val DEBIAN_URL = "https://registry-1.docker.io/v2/library/debian/blobs/sha256:$DEBIAN_SHA"
    const val DEBIAN_TOKEN = "https://auth.docker.io/token?service=registry.docker.io&scope=repository:library/debian:pull"

    // Platform dependency selected by @opencode/cli@2.4.5; no npm lifecycle scripts run.
    const val OC_URL = "https://registry.npmjs.org/@opencode/cli-linux-arm64/-/cli-linux-arm64-$OC_VERSION.tgz"
    const val OC_SHA = "057ac6274a93efb63f6356d4f3f32b3c76873a787abcdbd913a540c841939bfa"
}
