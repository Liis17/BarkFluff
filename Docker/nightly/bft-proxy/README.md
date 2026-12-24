# BFT Proxy deployment ownership

BFT Proxy Exit and Relay are independent operator-managed deployments. Their Compose manifests,
environment samples, static keys and client records are not stored in the repository. The image
build definition is `Backend/BarkFluff.BftProxy/Dockerfile`; protocol, required variables and
security boundaries are documented in `Obsidian/BarkFluffVault/Backend/BftProxy.md`.

Keep Exit and Relay on their intended separate hosts. Restrict Exit's Relay listener to the Relay
source IP and keep the Relay-to-Exit key, Exit origin secret, Exit private key and client records
private. The origin Nginx checks remain in `Docker/nightly/nginx/`; operator-supplied private maps
must not be committed.
