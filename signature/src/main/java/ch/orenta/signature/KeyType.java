package ch.orenta.signature;

import java.util.Arrays;
import java.util.Optional;

/**
 * Key types accepted in SSHSIG signatures. The owner's anchors in {@code trust/} are always Ed25519; ECDSA P-256
 * is for domain keys from the signed key list, whose private key stays in the device key store (Secure Enclave,
 * TPM), which offers P-256 but not Ed25519 (E57, E58). Which namespace accepts which type is decided by
 * {@link Namespace#allows(KeyType)}.
 */
public enum KeyType {
    ED25519("ssh-ed25519"),
    ECDSA_P256("ecdsa-sha2-nistp256");

    private final String sshName;

    KeyType(String sshName) {
        this.sshName = sshName;
    }

    /** Name as it appears in OpenSSH keys and signatures, e.g. {@code ssh-ed25519}. */
    public String sshName() {
        return sshName;
    }

    static Optional<KeyType> fromSshName(String name) {
        return Arrays.stream(values()).filter(t -> t.sshName.equals(name)).findFirst();
    }
}
