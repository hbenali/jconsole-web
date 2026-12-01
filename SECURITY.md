# Security policy

## Supported versions

Only the latest release receives security fixes. Please upgrade before reporting an issue you found in an older version.

| Version | Supported |
| --- | --- |
| Latest release ([GitHub releases](https://github.com/hbenali/jconsole-web/releases/latest)) | yes |
| Anything older | no |

## Reporting a vulnerability

**Please don't open a public issue or pull request for a security problem.** Report it privately, either:

- through GitHub: **[Report a vulnerability](https://github.com/hbenali/jconsole-web/security/advisories/new)** (private vulnerability reporting), or
- by email to **hbenali.tn@gmail.com** with the subject `jconsole-web security`.

Include what you can of:

- the affected version and how it is run (install method, flags, environment);
- what an attacker can do and what they need (network access, valid credentials, ...);
- steps or a proof of concept to reproduce it.

## What to expect

- an acknowledgement within **3 working days**;
- an assessment and, if it is a vulnerability, a fix plan within **10 working days**;
- a fix released as soon as it is ready and verified, with the release notes describing the problem and how to mitigate it, crediting you if you wish;
- coordinated disclosure: please keep details private until a fixed release is available.

This is a volunteer-maintained project; there is no bug bounty.

## Scope

In scope: jconsole-web itself, its Docker image and its release artifacts. Typical findings: authentication or authorization bypass (any `--auth` mode, the trusted-proxy check, OIDC state/nonce handling, session handling), CSRF or cross-origin access to the API, the write API reachable without `--allow-write` or an admin role, injection (LDAP DN, header, JSON), XSS in the UI (JVM-provided strings must never reach `innerHTML`), reaching JVMs or hosts that were not configured (SSRF through `--allow-connect`), denial of service from a single request, secrets handling (tokens and passwords in argv, logs or responses, the `_FILE` secret loading), deserialization of data from monitored JVMs, the typed-URL restrictions of `--allow-connect`. Out of scope: what an authenticated admin can do with `--allow-write` by design (JMX can run code in the target JVM), and missing TLS when you chose to expose the plain-HTTP port.

Out of scope: issues that require an already-compromised host; missing hardening with no concrete impact; vulnerabilities in third-party dependencies with no demonstrated impact on jconsole-web (report those upstream; Dependabot and Trivy track them here).

## How security is checked here

CodeQL (code scanning, including the GitHub Actions workflows), Trivy (dependencies, secrets, Dockerfile and image), OpenSSF Scorecard and Dependabot run on every push and on a schedule; results are in the repository's Security tab. Release tags are signed and releases are immutable.

## Past security fixes

Fixed vulnerabilities are described in the [release notes](https://github.com/hbenali/jconsole-web/releases).
