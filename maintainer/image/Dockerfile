# infra-maintainer: one static binary, nothing else (R13, E30).
# Built only in the workflow maintainer-image; the binary is copied in from maintainer/target.
FROM scratch
COPY orenta-maintainer /orenta-maintainer
ENTRYPOINT ["/orenta-maintainer"]
