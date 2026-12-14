package ch.orenta.signature;

import java.math.BigInteger;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PublicKey;
import java.security.spec.ECFieldFp;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.EllipticCurve;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;

/**
 * A public key in OpenSSH format, {@code ssh-ed25519 AAAA… comment} or {@code ecdsa-sha2-nistp256 AAAA… comment}.
 *
 * @param name    label, e.g. {@code orenta_main}
 * @param type    key type; which namespace accepts it is decided by {@link Namespace#allows(KeyType)}
 * @param blob    key in SSH wire format, compared byte by byte with the key inside a signature
 * @param key     the same key for {@link java.security.Signature}
 */
public record TrustedKey(String name, KeyType type, byte[] blob, PublicKey key) {

    /** SubjectPublicKeyInfo prefix for a raw 32 byte Ed25519 key (RFC 8410). */
    private static final byte[] X509_PREFIX = HexFormat.of().parseHex("302a300506032b6570032100");

    private static final String NISTP256 = "nistp256";

    public TrustedKey {
        blob = blob.clone();
    }

    /** Parses one line of an OpenSSH {@code .pub} file. */
    public static TrustedKey parse(String name, String openSshLine) throws SignatureException {
        String[] parts = openSshLine.trim().split("\\s+");
        if (parts.length < 2 || KeyType.fromSshName(parts[0]).isEmpty()) {
            throw new SignatureException("only ssh-ed25519 and ecdsa-sha2-nistp256 keys are accepted: " + name);
        }
        byte[] blob;
        try {
            blob = Base64.getDecoder().decode(parts[1]);
        } catch (IllegalArgumentException e) {
            throw new SignatureException("key is not valid base64: " + name, e);
        }
        TrustedKey key = fromBlob(name, blob);
        if (!key.type.sshName().equals(parts[0])) {
            throw new SignatureException("key type does not match its label: " + name);
        }
        return key;
    }

    static TrustedKey fromBlob(String name, byte[] blob) throws SignatureException {
        SshWire.Reader reader = new SshWire.Reader(blob);
        KeyType type = KeyType.fromSshName(reader.utf8())
                .orElseThrow(() -> new SignatureException("unsupported key type: " + name));
        PublicKey key = switch (type) {
            case ED25519 -> ed25519(name, reader);
            case ECDSA_P256 -> p256(name, reader);
        };
        return new TrustedKey(name, type, blob, key);
    }

    private static PublicKey ed25519(String name, SshWire.Reader reader) throws SignatureException {
        byte[] raw = reader.string();
        if (raw.length != 32 || !reader.done()) {
            throw new SignatureException("not an ssh-ed25519 key: " + name);
        }
        byte[] encoded = new byte[X509_PREFIX.length + raw.length];
        System.arraycopy(X509_PREFIX, 0, encoded, 0, X509_PREFIX.length);
        System.arraycopy(raw, 0, encoded, X509_PREFIX.length, raw.length);
        try {
            return KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(encoded));
        } catch (GeneralSecurityException e) {
            throw new SignatureException("cannot load key: " + name, e);
        }
    }

    /** Key blob: string "ecdsa-sha2-nistp256", string "nistp256", string Q (uncompressed point, RFC 5656). */
    private static PublicKey p256(String name, SshWire.Reader reader) throws SignatureException {
        String curve = reader.utf8();
        byte[] q = reader.string();
        if (!NISTP256.equals(curve) || q.length != 65 || q[0] != 0x04 || !reader.done()) {
            throw new SignatureException("not an ecdsa-sha2-nistp256 key: " + name);
        }
        BigInteger x = new BigInteger(1, Arrays.copyOfRange(q, 1, 33));
        BigInteger y = new BigInteger(1, Arrays.copyOfRange(q, 33, 65));
        try {
            AlgorithmParameters parameters = AlgorithmParameters.getInstance("EC");
            parameters.init(new ECGenParameterSpec("secp256r1"));
            ECParameterSpec spec = parameters.getParameterSpec(ECParameterSpec.class);
            if (!onCurve(spec.getCurve(), x, y)) {
                throw new SignatureException("point is not on curve P-256: " + name);
            }
            return KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(new ECPoint(x, y), spec));
        } catch (GeneralSecurityException e) {
            throw new SignatureException("cannot load key: " + name, e);
        }
    }

    /** y² = x³ + ax + b (mod p), with x and y in [0, p). */
    private static boolean onCurve(EllipticCurve curve, BigInteger x, BigInteger y) {
        BigInteger p = ((ECFieldFp) curve.getField()).getP();
        if (x.compareTo(p) >= 0 || y.compareTo(p) >= 0) {
            return false;
        }
        BigInteger left = y.multiply(y).mod(p);
        BigInteger right = x.pow(3).add(curve.getA().multiply(x)).add(curve.getB()).mod(p);
        return left.equals(right);
    }

    @Override
    public byte[] blob() {
        return blob.clone();
    }

    boolean matches(byte[] otherBlob) {
        return MessageDigest.isEqual(blob, otherBlob);
    }

    /** Fingerprint as printed by {@code ssh-keygen -l}, e.g. {@code SHA256:PgAO4y8j…}. */
    public String fingerprint() {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(blob);
            return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof TrustedKey that && name.equals(that.name) && Arrays.equals(blob, that.blob);
    }

    @Override
    public int hashCode() {
        return 31 * name.hashCode() + Arrays.hashCode(blob);
    }

    @Override
    public String toString() {
        return name + " " + fingerprint();
    }
}
