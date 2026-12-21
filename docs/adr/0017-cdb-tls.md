# 17. cdb serves TLS on both doors from one keystore folder

| Date | Status | Decided by |
|---|---|---|
| 2026-12-21 | accepted | Miguel |

## 1. Context

[ADR 0013](0013-cdb-column-changes-backup-and-in-subqueries.md) left TLS out while the server listened on loopback.
The Docker image binds every address inside its container, and clients on another machine send the owner secret in
clear over HTTP and the PostgreSQL wire.

## 2. Decision

| Question | Decision |
|---|---|
| Where the identity comes from | `--tls-dir <folder>`: `keystore.p12` (PKCS12, read by the JDK) and `keystore.password`. A folder without a keystore serves plain; the start line prints `tls=true` or `tls=false`. PEM files would need a parser of cdb's own: the JDK's PEM API is a preview in JDK 25. |
| Plain clients when TLS is on | Refused on both doors: HTTP is HTTPS only; the PostgreSQL wire refuses a startup that did not ask for TLS (`28000`). A cancel request is taken either way, as PostgreSQL takes it. |
| Binding beyond loopback | Requires `--auth-dir`, as before, not TLS: the Docker image binds `0.0.0.0` inside its container. |
| Client certificates | None asked; the secrets admit clients. |
| Docker | The entrypoint passes `--tls-dir /data/tls`; two files there turn TLS on. |

The PostgreSQL wire refuses bytes sent between the SSL request and the handshake, which would otherwise be read as if
they came over TLS (PostgreSQL's CVE-2021-23214).

## 3. Consequences

- One keystore serves both doors; rotating it is replacing the two files and restarting.
- TLS 1.2 and 1.3 with the JDK's default suites; no option narrows them.
- A client that sends its ClientHello without an SSL request first (PostgreSQL 17's `sslnegotiation=direct`) is
  refused.
