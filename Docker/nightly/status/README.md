# BarkFluff Status runtime configuration

This directory retains the active Nginx template used in Status deployments. The release image is
built from `Backend/BarkFluff.Status/Dockerfile.slim`; the operator owns the Compose project, `.env`
values, TLS certificate and persistent `status-data` volume. No deployable Compose file or example
environment file is stored under `Docker/`.

The Nginx template resolves the Status service through Docker DNS and proxies the public status page
and API. Set the deployment's `STATUS_SERVER_NAME`, TLS mount and upstream service name to match the
operator's project. Status listens on HTTP inside the deployment; Nginx terminates TLS.

CI-only Compose and Nginx fixtures are kept in
`Tests/BarkFluff.Status.Tests/DeploymentSmoke/`. They create disposable mock services with a test
CA and are not deployment configuration.
