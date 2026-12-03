# Test-only TLS fixtures

Throwaway certificates and private keys for `TlsTest`. **They are public, test-only and must never be trusted or used
anywhere else.** All are for `CN=localhost` with `subjectAltName=DNS:localhost,IP:127.0.0.1`, valid for 100 years
unless noted.

| File | What |
| --- | --- |
| `ec-cert.pem`, `ec-key.pem` | self-signed P-256 certificate, PKCS#8 key |
| `rsa-chain.pem`, `rsa-key.pem` | RSA 2048 leaf signed by `ca-cert.pem`, chain leaf first; PKCS#8 key |
| `ca-cert.pem` | the test CA of `rsa-chain.pem` (its key was deleted) |
| `ed25519-cert.pem`, `ed25519-key.pem` | self-signed Ed25519 certificate, PKCS#8 key |
| `rsa-key-pkcs1.pem`, `ec-key-sec1.pem` | the same keys in the traditional PKCS#1 / SEC1 forms (refused) |
| `ec-key-encrypted.pem` | `ec-key.pem` as an encrypted PKCS#8 key, passphrase `test-only` (refused) |
| `other-ec-key.pem` | a P-256 key that matches no certificate |
| `expired-cert.pem`, `expired-key.pem` | self-signed P-256, valid January 2020 only |

Made with `openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -days 36500 -subj /CN=localhost
-addext subjectAltName=DNS:localhost,IP:127.0.0.1 ...` (and the like); `openssl pkey -traditional` for the old forms,
`openssl pkcs8 -topk8` for the encrypted key, `-not_before 20200101000000Z -not_after 20200201000000Z` for the expired one.
