# Web Proxy runtime configuration

This directory keeps the active Nginx configuration for the standalone Web Proxy. The deployment's
Compose project, environment values and TLS material are operator-managed and are not stored here.

The Web service must use the same release channel as the Node gateway. Its environment supplies the
Node target and media-host allowlist; the proxy configuration uses those values for gRPC-Web, upload,
ping and signed media relay routes. LiveKit WebRTC media continues directly to the Node's LiveKit
server.

Keep the proxy hostname and certificate paths aligned with the operator-managed Nginx deployment.
The retained `nginx/sites/proxy.conf` is the site configuration; no Compose or environment example
is provided in this repository.
