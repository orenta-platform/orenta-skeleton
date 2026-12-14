package ch.orenta.signature;

import java.util.Set;

/**
 * SSHSIG namespaces: one per purpose, so a signature is only valid for what it was made for (R45). Each
 * namespace also says which key types it accepts: the infra manifest and the key list only from the owner's
 * Ed25519 anchors, packages also from domain keys with ECDSA P-256 (E57, E58).
 */
public enum Namespace {
    /** Packages, including the start package. */
    PACKAGE("orenta-package", Set.of(KeyType.ED25519, KeyType.ECDSA_P256)),
    /** Manifest of the infrastructure, read by the maintainer. */
    INFRA("orenta-infra", Set.of(KeyType.ED25519)),
    /** Signed list of additional keys, with a version number. */
    KEYLIST("orenta-keylist", Set.of(KeyType.ED25519));

    private final String value;
    private final Set<KeyType> keyTypes;

    Namespace(String value, Set<KeyType> keyTypes) {
        this.value = value;
        this.keyTypes = keyTypes;
    }

    public String value() {
        return value;
    }

    /** Whether a signature in this namespace may be made with a key of this type. */
    public boolean allows(KeyType type) {
        return keyTypes.contains(type);
    }
}
