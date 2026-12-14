package ch.orenta.signature;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Fixtures in src/test/resources/sshsig were made with OpenSSH 9.6 using throwaway keys (private parts not
 * kept), e.g. {@code ssh-keygen -Y sign -f main -n orenta-package message.txt}; the fach-p256 fixtures with
 * {@code ssh-keygen -t ecdsa -b 256}.
 */
class SshSignatureVerifierTest {

    private TrustedKey main;
    private SshSignatureVerifier verifier;
    private byte[] message;

    @BeforeEach
    void setUp() throws Exception {
        main = TrustedKey.parse("test_main", text("main.pub"));
        verifier = new SshSignatureVerifier(TrustAnchors.of(List.of(main)));
        message = bytes("message.txt");
    }

    @Test
    void acceptsSha512Signature() throws Exception {
        SshSignatureVerifier.Verified result =
                verifier.verify(message, text("main-package-sha512.sig"), Namespace.PACKAGE);
        assertEquals(main, result.key());
        assertEquals("sha512", result.hashAlgorithm());
    }

    @Test
    void acceptsSha256Signature() throws Exception {
        SshSignatureVerifier.Verified result =
                verifier.verify(message, text("main-package-sha256.sig"), Namespace.PACKAGE);
        assertEquals("sha256", result.hashAlgorithm());
    }

    @Test
    void fingerprintMatchesSshKeygen() {
        assertEquals("SHA256:PgAO4y8jshlesBMsHwyLp5b2DVZuQz02wigiGG6KghQ", main.fingerprint());
    }

    @Test
    void rejectsOtherNamespace() {
        SignatureException e = assertThrows(SignatureException.class,
                () -> verifier.verify(message, text("main-package-sha512.sig"), Namespace.INFRA));
        assertTrue(e.getMessage().contains("namespace"));
    }

    @Test
    void rejectsChangedMessage() {
        byte[] changed = "hello orenta!\n".getBytes(StandardCharsets.UTF_8);
        SignatureException e = assertThrows(SignatureException.class,
                () -> verifier.verify(changed, text("main-package-sha512.sig"), Namespace.PACKAGE));
        assertTrue(e.getMessage().contains("does not match"));
    }

    @Test
    void rejectsUntrustedKey() {
        SignatureException e = assertThrows(SignatureException.class,
                () -> verifier.verify(message, text("other-package-sha512.sig"), Namespace.PACKAGE));
        assertTrue(e.getMessage().contains("not trusted"));
    }

    @Test
    void acceptsSecondTrustedKey() throws Exception {
        TrustedKey other = TrustedKey.parse("test_other", text("other.pub"));
        SshSignatureVerifier both = new SshSignatureVerifier(TrustAnchors.of(List.of(main, other)));
        assertEquals(other, both.verify(message, text("other-package-sha512.sig"), Namespace.PACKAGE).key());
    }

    @Test
    void rejectsTamperedSignature() throws Exception {
        String sig = text("main-package-sha512.sig");
        int pos = sig.indexOf('\n', sig.indexOf("-----\n") + 6) - 2;
        char c = sig.charAt(pos);
        String tampered = sig.substring(0, pos) + (c == 'A' ? 'B' : 'A') + sig.substring(pos + 1);
        assertThrows(SignatureException.class, () -> verifier.verify(message, tampered, Namespace.PACKAGE));
    }

    @Test
    void rejectsGarbage() {
        assertThrows(SignatureException.class, () -> verifier.verify(message, null, Namespace.PACKAGE));
        assertThrows(SignatureException.class, () -> verifier.verify(message, "nonsense", Namespace.PACKAGE));
        assertThrows(SignatureException.class, () -> verifier.verify(message,
                "-----BEGIN SSH SIGNATURE-----\nAAAA\n-----END SSH SIGNATURE-----", Namespace.PACKAGE));
    }

    @Test
    void rejectsRsaKey() {
        assertThrows(SignatureException.class,
                () -> TrustedKey.parse("rsa", "ssh-rsa AAAAB3NzaC1yc2EAAAADAQABAAABAQ== x"));
    }

    @Test
    void parsesP256Key() throws Exception {
        TrustedKey fach = TrustedKey.parse("test_fach", text("fach-p256.pub"));
        assertEquals(KeyType.ECDSA_P256, fach.type());
        assertEquals("SHA256:8mRBWezOU+g02ySEQZ6ctT1ZnzA9sXw9mWFW9TrwzQs", fach.fingerprint());
    }

    @Test
    void acceptsP256PackageSignatures() throws Exception {
        TrustedKey fach = TrustedKey.parse("test_fach", text("fach-p256.pub"));
        SshSignatureVerifier withFach = new SshSignatureVerifier(TrustAnchors.of(List.of(main, fach)));
        assertEquals(fach, withFach.verify(message, text("fach-p256-package-sha512.sig"), Namespace.PACKAGE).key());
        assertEquals("sha256",
                withFach.verify(message, text("fach-p256-package-sha256.sig"), Namespace.PACKAGE).hashAlgorithm());
    }

    @Test
    void rejectsChangedMessageWithP256() throws Exception {
        TrustedKey fach = TrustedKey.parse("test_fach", text("fach-p256.pub"));
        SshSignatureVerifier withFach = new SshSignatureVerifier(TrustAnchors.of(List.of(fach)));
        byte[] changed = "hello orenta!\n".getBytes(StandardCharsets.UTF_8);
        SignatureException e = assertThrows(SignatureException.class,
                () -> withFach.verify(changed, text("fach-p256-package-sha512.sig"), Namespace.PACKAGE));
        assertTrue(e.getMessage().contains("does not match"));
    }

    @Test
    void infraAndKeylistAcceptOnlyEd25519() throws Exception {
        // even a trusted P-256 key with a valid signature must not sign the infra manifest (E57, E58)
        TrustedKey fach = TrustedKey.parse("test_fach", text("fach-p256.pub"));
        SshSignatureVerifier withFach = new SshSignatureVerifier(TrustAnchors.of(List.of(main, fach)));
        SignatureException e = assertThrows(SignatureException.class,
                () -> withFach.verify(message, text("fach-p256-infra-sha512.sig"), Namespace.INFRA));
        assertTrue(e.getMessage().contains("does not accept"));
        assertTrue(Namespace.PACKAGE.allows(KeyType.ECDSA_P256));
        assertFalse(Namespace.INFRA.allows(KeyType.ECDSA_P256));
        assertFalse(Namespace.KEYLIST.allows(KeyType.ECDSA_P256));
    }

    @Test
    void rejectsP256PointNotOnCurve() throws Exception {
        String line = text("fach-p256.pub").trim();
        byte[] blob = java.util.Base64.getDecoder().decode(line.split("\\s+")[1]);
        blob[blob.length - 1] ^= 0x01;
        String broken = "ecdsa-sha2-nistp256 " + java.util.Base64.getEncoder().encodeToString(blob);
        SignatureException e = assertThrows(SignatureException.class, () -> TrustedKey.parse("broken", broken));
        assertTrue(e.getMessage().contains("not on curve"));
    }

    @Test
    void rejectsKeyWithWrongLabel() throws Exception {
        String line = text("fach-p256.pub").trim();
        String relabelled = "ssh-ed25519 " + line.split("\\s+")[1];
        assertThrows(SignatureException.class, () -> TrustedKey.parse("relabelled", relabelled));
    }

    @Test
    void builtInLoadsOwnerKeys() throws SignatureException {
        // trust/ holds the owner's keys; fingerprints as printed by ssh-keygen -l when they were made (R43, R45)
        List<TrustedKey> keys = TrustAnchors.builtIn().keys();
        assertEquals(List.of(TrustAnchors.MAIN, TrustAnchors.EMERGENCY), keys.stream().map(TrustedKey::name).toList());
        assertEquals("SHA256:i7Jz6ZqEd8c23ZnPw8fl6v7geDZB1p7ONE87ccRYnjk", keys.get(0).fingerprint());
        assertEquals("SHA256:CPM01dcpGXnOzDsBLFqrb/UJv1Le0SbEkT1aEGqXD30", keys.get(1).fingerprint());
    }

    private static String text(String name) throws IOException {
        return new String(bytes(name), StandardCharsets.UTF_8);
    }

    private static byte[] bytes(String name) throws IOException {
        try (InputStream in = SshSignatureVerifierTest.class.getResourceAsStream("/sshsig/" + name)) {
            if (in == null) {
                throw new IOException("missing fixture " + name);
            }
            return in.readAllBytes();
        }
    }
}
