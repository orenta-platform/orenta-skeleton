# Orenta skeleton

Minimal native runtime for Orenta (GraalVM Native Image). It loads signed code, types and policies
from the database; the skeleton itself contains no business logic. Also contains the infra maintainer,
the only Orenta component allowed to talk to the raw Docker socket, acting solely on a signed manifest.

Licensed under Apache 2.0. "Orenta" is a name of its owner: "based on Orenta" is fine, a modified
skeleton needs its own name.

## Layout

| Path | Content |
|---|---|
| `trust/` | public keys compiled into every image (owner review required) |
| `signature/` | verification of SSHSIG signatures (`ssh-keygen -Y sign`) against those keys |
| `maintainer/` | infra maintainer (fixed code, signed manifest); so far mode observe |
| `plugins/repo-reflex/` | Claude plugin that runs the hooks described in `.claude/`; its README also says how to maintain it |
| `.claude/` | `repo-reflex.json` (projects), `reflexes.json` (hooks), script that generates patterns from the concept, hook and agents for sessions in this repository |
| `.github/workflows/` | build workflow: native images, ghcr.io, cosign keyless |

## Images

The workflow `maintainer-image` builds `ghcr.io/orenta-platform/orenta-maintainer` as a static Native Image
(musl) `FROM scratch`, tags it `sha-<12 chars>` (and `vX.Y.Z` for tags) and signs it with cosign keyless.
Before the first start the operator verifies the image by its digest (R13):

```
cosign verify ghcr.io/orenta-platform/orenta-maintainer@sha256:<digest> \
  --certificate-oidc-issuer https://token.actions.githubusercontent.com \
  --certificate-identity-regexp '^https://github.com/orenta-platform/orenta-skeleton/\.github/workflows/maintainer-image\.yml@refs/(heads/main|tags/v.+)$'
```

The signed infra manifest names the image by digest, never by tag.
